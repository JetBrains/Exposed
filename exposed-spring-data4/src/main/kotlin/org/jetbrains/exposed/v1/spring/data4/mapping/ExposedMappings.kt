package org.jetbrains.exposed.v1.spring.data4.mapping

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.spring.data4.ExposedCollection
import org.jetbrains.exposed.v1.spring.data4.ExposedProperty
import org.jetbrains.exposed.v1.spring.data4.event.EntityLifecycle
import org.slf4j.LoggerFactory
import org.springframework.data.annotation.Transient
import org.springframework.data.projection.ProjectionFactory
import org.springframework.data.projection.SpelAwareProxyProjectionFactory
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.full.memberProperties

/**
 * The mappings of all types to tables of one repository factory, shared by its repositories, so nested types can be read and written:
 *
 * - [resolver]: the entity [type][Class] stored in an [IdTable], as if it had its own repository
 * - [converter]: reads rows of any table as a nested type (an entity, a DTO or an interface projection)
 * - [writer]: stores the keys of to-one references and writes the owned to-many rows of a type, see [AggregateWriter]
 * - [relationFor]: the to-many relation of a property, declared with [ExposedCollection] or inferred from the foreign keys of [tables]
 *
 * [tables] are all known tables, the candidates for the to-many relations of a type.
 *
 * Everything that is read with reflection from a class or a table object is cached here, not in a global cache,
 * so the classes can be unloaded with the repository factory.
 */
internal class ExposedMappings(
    val mappingContext: ExposedMappingContext = ExposedMappingContext(),
    val tables: ExposedTableRegistry = ExposedTableRegistry.EMPTY,
    val projectionFactory: ProjectionFactory = SpelAwareProxyProjectionFactory(),
    private val lifecycle: (IdTable<Any>) -> EntityLifecycle<Any> = { EntityLifecycle(it) },
    private val keepCreatedOnUpdate: Boolean = false,
) {
    /** Tables are equal if their names are, so they are compared by identity here. */
    private class Key(val table: Table, val type: Class<*>) {
        override fun equals(other: Any?): Boolean = other is Key && other.table === table && other.type == type

        override fun hashCode(): Int = System.identityHashCode(table) * 31 + type.hashCode()
    }

    private val resolvers = ConcurrentHashMap<Key, ProjectionResolver<Any, Any>>()
    private val converters = ConcurrentHashMap<Key, RowConverter<*>>()
    private val writers = ConcurrentHashMap<Key, AggregateWriter>()
    private val relations = ConcurrentHashMap<RelationKey, Optional<ToManyRelation>>()

    private class RelationKey(val table: Table, val type: Class<*>, val property: String) {
        override fun equals(other: Any?): Boolean = other is RelationKey && other.table === table && other.type == type && other.property == property

        override fun hashCode(): Int = (System.identityHashCode(table) * 31 + type.hashCode()) * 31 + property.hashCode()
    }

    // by identity, because tables are equal if their names are
    private val tableColumns = Collections.synchronizedMap(IdentityHashMap<Table, TableColumns>())
    private val annotations = ConcurrentHashMap<AnnotationKey, Optional<Annotation>>()
    private val storedProperties = ConcurrentHashMap<Class<*>, List<String>>()

    private data class AnnotationKey(val owner: Class<*>, val property: String, val type: Class<*>)

    /** The types being mapped on this thread, each with the property that led to it (`Owner.property`), to find cycles of types. */
    private val mapping = ThreadLocal.withInitial { ArrayList<Pair<Key, String?>>() }

    @Suppress("UNCHECKED_CAST")
    fun persistentEntity(type: Class<*>): ExposedPersistentEntity<Any> = mappingContext.getRequiredPersistentEntity(type) as ExposedPersistentEntity<Any>

    /** The mapping of the entity [type] stored in [table]. Fails with an [IllegalArgumentException] if the types it reads form a cycle. */
    fun resolver(table: IdTable<*>, type: Class<*>): ProjectionResolver<Any, Any> {
        val key = Key(table, type)
        return resolvers[key] ?: mapped(key, null) { createResolver(key, table) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun createResolver(key: Key, table: IdTable<*>): ProjectionResolver<Any, Any> = resolvers.getOrPut(key) {
        val idTable = table as IdTable<Any>
        ProjectionResolver(
            metadata = EntityMetadata(idTable, persistentEntity(key.type), this),
            factory = projectionFactory,
            instantiators = mappingContext.instantiators,
            lifecycle = lifecycle(idTable),
            keepCreatedOnUpdate = keepCreatedOnUpdate,
            mappings = this,
        )
    }

    /**
     * Runs [create] for the type of [key], which the property [via] (`Owner.property`) refers to.
     * A type that refers to itself, directly or through other types, can't be loaded: the load does not end.
     */
    private fun <R> mapped(key: Key, via: String?, create: () -> R): R {
        val path = mapping.get()
        val start = path.indexOfFirst { it.first == key }
        require(start < 0) {
            val steps = (path.drop(start + 1).map { it.second } + via).filterNotNull()
            "The mapped types form a cycle: ${steps.joinToString(" -> ")} -> ${key.type.simpleName}. A cycle can't be loaded. " +
                "Map one of these properties as a key (for example `parent: Long`), or use a type without the property"
        }
        path += key to via
        try {
            return create()
        } finally {
            path.removeAt(path.lastIndex)
        }
    }

    /** The columns of the [table] object by their Kotlin property name. */
    fun columnsOf(table: Table): TableColumns = tableColumns.getOrPut(table) { TableColumns(table) }

    /** The annotation of [type] on the Kotlin property [property] of [owner] (also its getter), or on the Java field or getter. */
    fun <A : Annotation> propertyAnnotation(owner: Class<*>, property: String, type: Class<A>): A? =
        annotations.getOrPut(AnnotationKey(owner, property, type)) { Optional.ofNullable(readPropertyAnnotation(owner, property, type)) }
            .map(type::cast)
            .orElse(null)

    inline fun <reified A : Annotation> propertyAnnotation(owner: Class<*>, property: String): A? = propertyAnnotation(owner, property, A::class.java)

    /** The stored properties of [type]: all properties of an interface, those with a backing field of a class, without `@Transient` ones. */
    fun storedProperties(type: Class<*>): List<String> = storedProperties.getOrPut(type) {
        readStoredProperties(type) { propertyAnnotation<Transient>(type, it) != null }
    }

    /**
     * The column of [table] for [property] of [owner]: the column named by [ExposedProperty], or the one with the same Kotlin name.
     * A name in [ExposedProperty] that isn't a column property of the table object fails with an [IllegalArgumentException].
     */
    fun columnFor(table: Table, owner: Class<*>, property: String): Column<Any?>? {
        val explicit = propertyAnnotation<ExposedProperty>(owner, property)?.name ?: return columnsOf(table).columnFor(property)
        return requireNotNull(columnsOf(table).columnFor(explicit)) {
            "@${ExposedProperty::class.simpleName}(\"$explicit\") on ${owner.simpleName}.$property: ${noColumnProperty(table, explicit)}"
        }
    }

    /** Whether [type] is an entity stored in [table]: its id property is stored in the id column. */
    fun isEntityOf(table: Table, type: Class<*>): Boolean {
        if (table !is IdTable<*> || type.isInterface || !isReferenceType(type)) return false
        val id = persistentEntity(type).idProperty ?: return false
        return columnFor(table, type, id.name) == table.id
    }

    /**
     * Reads rows of [table] as the nested [type]: an entity of the table, a DTO or a closed interface projection, mapped by property names.
     * No `AfterConvert` callback or event runs for a nested entity.
     * [via] is the property that holds the type (`Owner.property`). Fails with an [IllegalArgumentException] if the types form a cycle.
     */
    fun converter(table: Table, type: Class<*>, via: String? = null): RowConverter<*> {
        val key = Key(table, type)
        return converters[key] ?: mapped(key, via) { converters.getOrPut(key) { create(key, table) } }
    }

    private fun create(key: Key, table: Table): RowConverter<*> {
        val type = key.type
        return when {
            type.isInterface -> InterfaceConverter(type, projectionFactory, TableSource(table, this))
            table is IdTable<*> && isEntityOf(table, type) -> NestedEntityConverter(createResolver(key, table).entityConverter, type)
            isReferenceType(type) -> ConstructorConverter(type.kotlin, TableSource(table, this))
            else -> error("Rows of table ${table.tableName} can't be converted to ${type.name}, it needs to be a class or an interface with properties")
        }
    }

    fun writer(table: Table, type: Class<*>): AggregateWriter = writers.getOrPut(Key(table, type)) { AggregateWriter(table, type, this) }

    /**
     * The to-many relation of [property] of [type], stored in [owner]: the one declared with [ExposedCollection], otherwise
     * the one inferred from [tables] (see [inferRelation]) if the property is a collection of a non-simple type without a column of its own.
     * `null` if the property is no relation. Invalid, ambiguous and unresolvable relations fail with an [IllegalArgumentException].
     */
    fun relationFor(owner: Table, type: Class<*>, property: String): ToManyRelation? =
        relations.getOrPut(RelationKey(owner, type, property)) { Optional.ofNullable(resolveRelation(owner, type, property)) }.orElse(null)

    private fun resolveRelation(owner: Table, type: Class<*>, property: String): ToManyRelation? {
        val where = "${type.simpleName}.$property"
        propertyAnnotation<ExposedCollection>(type, property)?.let { return toManyRelation(owner, it, property, where, this) }
        val propertyType = runCatching { type.kotlin.memberProperties.firstOrNull { it.name == property }?.returnType }.getOrNull() ?: return null
        val element = toManyElement(propertyType) ?: return null
        if (columnFor(owner, type, property) != null) return null
        // an inferred relation can change when a property or a table changes, so the log shows what was chosen
        return inferRelation(owner, property, element, this, where)?.also { logger.debug("Inferred the relation of {}: {}", where, it) }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ExposedMappings::class.java)
    }
}
