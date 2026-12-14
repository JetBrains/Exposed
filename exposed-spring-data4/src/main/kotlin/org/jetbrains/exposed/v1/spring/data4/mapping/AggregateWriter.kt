package org.jetbrains.exposed.v1.spring.data4.mapping

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isAutoInc
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.springframework.dao.InvalidDataAccessApiUsageException
import org.springframework.data.annotation.CreatedBy
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedBy
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.annotation.Version
import java.math.BigDecimal
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.jvmErasure

/**
 * Writes what an object of [type] stored in [table] holds besides its plain column values:
 *
 * - **to-one references** (a [reference type][isReferenceType] in a foreign key column, e.g. `customer: Customer`): [dbValue] stores
 *   the key of the referenced object. The referenced row itself is never written, so a referenced entity must be saved before.
 * - **owned to-many rows** ([OwnedRelation], inferred or annotated with `@ExposedCollection`, see [ExposedMappings.relationFor]): [syncCollections] makes the rows
 *   of the relation match the collection.
 * - **many-to-many rows** ([JoinRelation]): [syncCollections] makes the rows of the join table link the row of the object to the elements
 *   of the collection. The rows of the elements are never written, so an element must be saved before.
 *
 * There is no delete cascade in the application. An owned row that is removed from its collection is deleted alone, and so is a
 * parent deleted by the repository. The rows that reference the deleted row follow the `onDelete` rule of their foreign key
 * (`CASCADE` deletes them, `RESTRICT` makes the delete fail). The foreign key of an owned relation, and the foreign key of a join table
 * to the table of the object, must declare that rule.
 *
 * The element type of an owned collection can't have a `@Version` property. Only the row of the entity of a repository has a version.
 * The repository writes that row on every save, so its version check covers the owned rows.
 * Entity callbacks, lifecycle events and auditing run only for the entity of a repository, so auditing annotations are rejected as well.
 *
 * How the rows of an owned collection are matched with its elements:
 *
 * - The element type maps all primary key columns of the table: by key. Rows that are no longer in the collection are deleted,
 *   missing rows are inserted, and a row is updated if one of its values changed. Rows keep their identity.
 * - Otherwise: by all their values. Surplus rows are deleted and missing rows are inserted. If the table has no primary key,
 *   rows with the same values can't be told apart. All of them are deleted and the wanted number is inserted again.
 */
internal class AggregateWriter(private val table: Table, private val type: Class<*>, private val mappings: ExposedMappings) {
    private val entity = mappings.persistentEntity(type)

    private val propertyTypes: Map<String, KType> =
        runCatching { type.kotlin.memberProperties.associate { it.name to it.returnType } }.getOrDefault(emptyMap())

    private inner class Reference(val property: ExposedPersistentProperty, val referee: Column<Any?>, val target: Class<*>) {
        private val readKey = keyReader(target, referee)

        /** The key of the referenced object [value]. Fails if it has none, because the referenced row is not written here. */
        fun key(value: Any): Any = readKey?.invoke(value) ?: throw unsaved(property, target, referee)
    }

    private class OwnedCollection(
        val property: ExposedPersistentProperty,
        val relation: OwnedRelation,
        val element: Class<*>,
        val writer: AggregateWriter,
    )

    /** A many-to-many collection. [key] gives the key of an element that the join table stores, and fails for an element without one. */
    private class JoinCollection(val property: ExposedPersistentProperty, val relation: JoinRelation, val key: (Any) -> Any)

    /** The to-many relations of the type, annotated or inferred (see [ExposedMappings.relationFor]). */
    private val relations: Map<ExposedPersistentProperty, ToManyRelation> = entity
        .mapNotNull { property -> mappings.relationFor(table, type, property.name)?.let { property to it } }
        .toMap()

    private val columns: Map<ExposedPersistentProperty, Column<Any?>> = entity
        .filter { it !in relations }
        .mapNotNull { property -> mappings.columnFor(table, type, property.name)?.let { property to it } }
        .toMap()

    private val references: Map<String, Reference> = columns.mapNotNull { (property, column) ->
        val referee = column.referee ?: return@mapNotNull null
        val target = propertyTypes[property.name]?.jvmErasure?.java ?: property.type
        if (!isReferenceType(target)) return@mapNotNull null
        @Suppress("UNCHECKED_CAST")
        property.name to Reference(property, referee as Column<Any?>, target)
    }.toMap()

    private val collections: List<OwnedCollection> = relations.mapNotNull { (property, relation) ->
        if (relation !is OwnedRelation) return@mapNotNull null
        val where = "${type.simpleName}.${property.name}"
        val elementType = requireNotNull(propertyTypes[property.name]) { "$where has no Kotlin type" }
        val element = collectionElement(elementType, where).first
        requireNoEntityOnlyAnnotation(element, where)
        requireDeleteRule(relation, where)
        OwnedCollection(property, relation, element, mappings.writer(relation.table, element))
    }

    private val joins: List<JoinCollection> = relations.mapNotNull { (property, relation) ->
        if (relation !is JoinRelation) return@mapNotNull null
        val where = "${type.simpleName}.${property.name}"
        val elementType = requireNotNull(propertyTypes[property.name]) { "$where has no Kotlin type" }
        val element = collectionElement(elementType, where).first
        requireDeleteRule(relation, where)
        requireOnlyKeysRequired(relation, where)
        val referee = relation.referee
        val readKey = requireNotNull(keyReader(element, referee)) {
            "$where: ${element.simpleName} has no property for the column '${referee.name}' of ${referee.table.tableName}, " +
                "which the join table references. The repository needs it to write the links"
        }
        JoinCollection(property, relation) { target -> readKey(target) ?: throw unsaved(property, element, referee) }
    }

    /**
     * Reads the value of [column] from an object of [target], a type that is read from the table of [column].
     * `null` if [target] has no property for the column. The reader gives `null` for a primitive id that is zero, like the id of a new entity.
     */
    private fun keyReader(target: Class<*>, column: Column<*>): ((Any) -> Any?)? {
        val properties = runCatching { mappings.persistentEntity(target) }.getOrNull() ?: return null
        val isId = (column.table as? IdTable<*>)?.id == column
        val property = properties.idProperty?.takeIf { isId }
            ?: properties.firstOrNull { runCatching { mappings.columnFor(column.table, target, it.name) }.getOrNull() == column }
            ?: return null
        val zeroIsNoKey = isId && property.type.isPrimitive
        return { obj -> properties.getPropertyAccessor(obj).getProperty(property)?.takeUnless { zeroIsNoKey && it is Number && it.toLong() == 0L } }
    }

    private fun unsaved(property: ExposedPersistentProperty, target: Class<*>, key: Column<*>): InvalidDataAccessApiUsageException {
        val missing = if ((key.table as? IdTable<*>)?.id == key) "id" else "value for '${key.name}'"
        return InvalidDataAccessApiUsageException(
            "${type.simpleName}.${property.name} holds a ${target.simpleName} that has no $missing. " +
                "Save it with its own repository first: save does not write referenced entities"
        )
    }

    /**
     * Fails if the join table of [relation], the relation of the collection [where], has a column besides its two keys
     * that an insert must set: the repository has no value for it.
     */
    private fun requireOnlyKeysRequired(relation: JoinRelation, where: String) {
        val required = relation.table.columns.firstOrNull { column ->
            column != relation.foreignKey && column != relation.targetKey &&
                !column.columnType.nullable && !column.columnType.isAutoInc &&
                column.defaultValueFun == null && column.defaultValueInDb() == null && !column.isDatabaseGenerated()
        } ?: return
        throw IllegalArgumentException(
            "$where: the join table ${relation.table.tableName} has the column '${required.name}', which is required and has no default. " +
                "The repository writes only the two keys of a link. Give the column a default, " +
                "or map the rows of ${relation.table::class.simpleName} as the elements of an owned collection"
        )
    }

    /**
     * Fails if the foreign key of [relation], the relation of the collection [where], declares no `onDelete` rule.
     * The repository deletes only the row of [type], so the rule is what removes the rows of the relation or keeps the delete from succeeding.
     */
    private fun requireDeleteRule(relation: ToManyRelation, where: String) {
        require(relation.constraint.declaresDeleteRule()) {
            "$where: the foreign key ${kotlinName(relation.foreignKey)} has no onDelete rule. The repository deletes only the ${type.simpleName} row, " +
                "and the rule decides what happens to the rows of ${relation.table.tableName}. " +
                "Declare the rule, for example `onDelete = ReferenceOption.CASCADE` to delete them with the ${type.simpleName} row"
        }
    }

    /** Fails if [element], the element type of the owned collection [where], has an annotation that only works on the entity of a repository. */
    private fun requireNoEntityOnlyAnnotation(element: Class<*>, where: String) {
        val properties = mappings.persistentEntity(element)
        ENTITY_ONLY_ANNOTATIONS.forEach { annotation ->
            val property = properties.firstOrNull { it.isAnnotationPresent(annotation) } ?: return@forEach
            throw IllegalArgumentException(
                "$where: the element type ${element.simpleName} has the @${annotation.simpleName} property '${property.name}'. " +
                    "@${annotation.simpleName} works only on the entity of a repository, not on the rows that the entity owns. Remove the annotation"
            )
        }
    }

    /** The value to store for [property] with the [value]: the key for references, the value itself otherwise. */
    fun dbValue(property: String, value: Any?): Any? {
        val reference = references[property] ?: return value
        return value?.let(reference::key)
    }

    /** The value [obj] stores in [column], or `null` if no property is stored in it. */
    fun columnValue(obj: Any, column: Column<*>): Any? {
        val property = columns.entries.firstOrNull { it.value == column }?.key ?: return null
        return dbValue(property.name, entity.getPropertyAccessor(obj).getProperty(property))
    }

    /** Fails if a many-to-many collection of [obj] holds an element without a key. Call it before the row of [obj] is written. */
    fun requireSavedElements(obj: Any) {
        joins.forEach { join -> elementsOf(obj, join.property).forEach { join.key(it) } }
    }

    /**
     * Makes the rows of every to-many relation match the collections of [obj]: the owned rows, and the rows of the join tables.
     * [obj] is stored in a row whose key values come from [keyOf], or from [obj] itself if [keyOf] returns `null`.
     * If the row [isNew], it has no such rows yet, so none are selected.
     */
    fun syncCollections(obj: Any, isNew: Boolean, keyOf: (Column<*>) -> Any? = { null }): Any {
        if (collections.isEmpty() && joins.isEmpty()) return obj
        fun parentKey(relation: ToManyRelation, property: ExposedPersistentProperty): Any {
            val key = keyOf(relation.parentKey)?.unwrapEntityId() ?: columnValue(obj, relation.parentKey)?.unwrapEntityId()
            return requireNotNull(key) { "${type.simpleName} has no value for ${relation.parentKey.name}, its ${property.name} can't be saved" }
        }
        var result = obj
        collections.forEach { collection ->
            val elements = entity.getPropertyAccessor(result).getProperty(collection.property) as Iterable<*>?
            val savedElements = collection.writer.sync(
                collection.relation,
                parentKey(collection.relation, collection.property),
                elements?.filterNotNull().orEmpty(),
                isNew,
            )
            val value = if (elements is Set<*>) savedElements.toSet() else savedElements
            result = entity.getPropertyAccessor(result).apply { setProperty(collection.property, value) }.bean
        }
        joins.forEach { join -> syncLinks(join, parentKey(join.relation, join.property), elementsOf(obj, join.property), isNew) }
        return result
    }

    private fun elementsOf(obj: Any, property: ExposedPersistentProperty): List<Any> =
        (entity.getPropertyAccessor(obj).getProperty(property) as Iterable<*>?)?.filterNotNull().orEmpty()

    /**
     * Makes the rows of the join table of [join] link the parent with the key [parentKey] to the [targets], each of them once.
     * The rows of the targets are not written.
     */
    private fun syncLinks(join: JoinCollection, parentKey: Any, targets: List<Any>, parentIsNew: Boolean) {
        val links = join.relation.table
        val foreignKey = join.relation.foreignKey
        val targetKey = join.relation.targetKey
        val parent = foreignKey.toDbValue(parentKey)
        val desired = targets.map { join.key(it).unwrapEntityId() }.distinct()
        val existing = if (parentIsNew) {
            emptySet()
        } else {
            links.select(targetKey).where { foreignKey eq parent }.mapNotNull { it[targetKey].unwrapEntityId() }.toSet()
        }
        (existing - desired.toSet()).chunked(IN_LIST_CHUNK_SIZE).forEach { chunk ->
            links.deleteWhere { (foreignKey eq parent) and (targetKey inList chunk.map { targetKey.toDbValue(it) }) }
        }
        val missing = desired.filterNot { it in existing }
        if (missing.size == 1) {
            links.insert {
                it[foreignKey] = parent
                it[targetKey] = targetKey.toDbValue(missing.single())
            }
        } else if (missing.isNotEmpty()) {
            links.batchInsert(missing, shouldReturnGeneratedValues = false) {
                this[foreignKey] = parent
                this[targetKey] = targetKey.toDbValue(it)
            }
        }
    }

    /** Makes the rows of [relation] (stored in [table]) of the parent with the key [parentKey] match [elements]. */
    private fun sync(relation: OwnedRelation, parentKey: Any, elements: List<Any>, parentIsNew: Boolean): List<Any> {
        val foreignKey = relation.foreignKey
        val existing = if (parentIsNew) emptyList() else table.selectAll().where { foreignKey eq foreignKey.toDbValue(parentKey) }.toList()
        val desired = elements.map { element ->
            val accessor = entity.getPropertyAccessor(element)
            val values = columns.entries.associate { (property, column) ->
                column to column.toDbValue(dbValue(property.name, accessor.getProperty(property)))
            } + (foreignKey to foreignKey.toDbValue(parentKey))
            element to values
        }
        val identity = table.primaryKey?.columns?.toList()?.takeIf { key -> desired.isEmpty() || key.all { it in desired.first().second } }
        return if (identity != null) syncByKey(identity, existing, desired) else syncByValues(foreignKey, existing, desired)
    }

    private fun syncByKey(
        identity: List<Column<*>>,
        existing: List<ResultRow>,
        desired: List<Pair<Any, Map<Column<Any?>, Any?>>>,
    ): List<Any> {
        fun keyOf(values: (Column<*>) -> Any?) = identity.map { values(it).unwrapEntityId() }
        val existingByKey = existing.associateBy { row -> keyOf { row[it] } }
        val desiredKeys = desired.map { (_, values) -> keyOf { values[it] } }
        // Orphan removal comes first, because a new row can have the unique values of a row that it replaces.
        // Only the rows themselves are deleted, the rows they own follow the ON DELETE rule of their foreign key.
        deleteRows(identity, (existingByKey.keys - desiredKeys.toSet()).toList())
        val missing = desired.indices.filterNot { index ->
            val values = desired[index].second
            val key = desiredKeys[index]
            val row = existingByKey[key]
            val written = values.filterKeys { it !in identity }
            key.none { it == null } && when {
                // the loaded row has the same values, so there is nothing to write
                row != null && written.all { (column, value) -> sameValue(value, row[column]) } -> true
                written.isEmpty() -> false
                // also a row with this key that is not loaded: it has an assigned key, or it is a row of another parent
                else -> table.update({ matches(identity, key) }) { it.fill(written) } > 0
            }
        }
        val inserted = missing.zip(insertRows(missing.map { desired[it].second })).toMap()
        return desired.mapIndexed { index, (element, values) ->
            val returned = inserted[index]
            val row = existingByKey[desiredKeys[index]]
            syncCollections(withGeneratedId(element, returned), isNew = returned != null) { column ->
                values[column] ?: row?.getOrNull(column) ?: returned?.invoke(column)
            }
        }
    }

    /**
     * Inserts [rows] in their order and gives, for each of them, the values that its statement returns (for example a generated id).
     * Successive rows that write the same columns go into one batch insert.
     */
    private fun insertRows(rows: List<Map<Column<Any?>, Any?>>): List<(Column<*>) -> Any?> {
        val results = ArrayList<(Column<*>) -> Any?>(rows.size)
        var start = 0
        while (start < rows.size) {
            val columns = writtenColumns(rows[start])
            var end = start + 1
            while (end < rows.size && writtenColumns(rows[end]) == columns) end++
            val batch = rows.subList(start, end)
            if (batch.size == 1) {
                val statement = table.insert { it.fill(batch.single()) }
                results += { column -> runCatching { statement[column] }.getOrNull() }
            } else {
                val returned = table.batchInsert(batch, shouldReturnGeneratedValues = true) { fill(it) }
                check(returned.size == batch.size) { "Batch insert into ${table.tableName} returned ${returned.size} rows for ${batch.size} rows" }
                returned.forEach { row -> results += { column -> row.getOrNull(column) } }
            }
            start = end
        }
        return results
    }

    /** Deletes the rows with the [keys], the values of the [identity] columns: with one statement for a single column. */
    @Suppress("UNCHECKED_CAST")
    private fun deleteRows(identity: List<Column<*>>, keys: List<List<Any?>>) {
        val single = identity.singleOrNull() as Column<Any?>?
        if (single == null) return keys.forEach { key -> table.deleteWhere { matches(identity, key) } }
        keys.chunked(IN_LIST_CHUNK_SIZE).forEach { chunk ->
            table.deleteWhere { single inList chunk.map { single.toDbValue(it.single()) } }
        }
    }

    private fun syncByValues(
        foreignKey: Column<Any?>,
        existing: List<ResultRow>,
        desired: List<Pair<Any, Map<Column<Any?>, Any?>>>,
    ): List<Any> {
        check(collections.isEmpty() && joins.isEmpty()) {
            "The rows of ${table.tableName} have no primary key mapped by ${type.simpleName}, so its to-many properties can't be saved"
        }
        val compared = (columns.values + foreignKey).distinct()
        fun tuple(values: (Column<*>) -> Any?) = compared.map { values(it).unwrapEntityId() }
        val existingByTuple = existing.groupBy { row -> tuple { row[it] } }
        val desiredByTuple = desired.map { it.second }.groupBy { values -> tuple { values[it] } }
        val key = table.primaryKey?.columns?.toList()
        val surplus = ArrayList<ResultRow>()
        val missing = ArrayList<Map<Column<Any?>, Any?>>()
        (existingByTuple.keys + desiredByTuple.keys).forEach { values ->
            val have = existingByTuple[values].orEmpty()
            val wanted = desiredByTuple[values].orEmpty()
            when {
                wanted.size > have.size -> missing += wanted.drop(have.size)
                wanted.size < have.size && key != null -> surplus += have.drop(wanted.size)
                wanted.size < have.size -> {
                    // without a primary key identical rows can't be told apart, so all of them are deleted and the wanted number inserted again
                    table.deleteWhere { matches(compared, values) }
                    missing += wanted
                }
            }
        }
        if (key != null) deleteRows(key, surplus.map { row -> key.map { row[it].unwrapEntityId() } })
        insertRows(missing)
        return desired.map { it.first }
    }

    /** [element] with the id that the insert statement returned (see [returned]), if the id is generated. */
    @Suppress("UNCHECKED_CAST")
    private fun withGeneratedId(element: Any, returned: ((Column<*>) -> Any?)?): Any {
        val idTable = table as? IdTable<Any> ?: return element
        val idProperty = entity.idProperty ?: return element
        val entityId = returned?.invoke(idTable.id) as? EntityID<*> ?: return element
        val idValue = if (EntityID::class.java.isAssignableFrom(idProperty.type)) entityId else entityId.value
        return mappings.resolver(idTable, type).metadata.withValue(element, idProperty.name, idValue)
    }

    private fun UpdateBuilder<*>.fill(values: Map<Column<Any?>, Any?>) {
        values.forEach { (column, value) -> if (isWritten(column, value)) this[column] = value }
    }

    private fun writtenColumns(values: Map<Column<Any?>, Any?>): Set<Column<Any?>> = values.filter { (column, value) -> isWritten(column, value) }.keys

    // a null for a column that is generated or not nullable is not written, so the database sets the generated or default value
    private fun isWritten(column: Column<*>, value: Any?): Boolean = value != null || column.columnType.nullable && !column.columnType.isAutoInc

    private companion object {
        val ENTITY_ONLY_ANNOTATIONS: List<Class<out Annotation>> = listOf(
            Version::class.java,
            CreatedDate::class.java,
            CreatedBy::class.java,
            LastModifiedDate::class.java,
            LastModifiedBy::class.java,
        )

        @Suppress("UNCHECKED_CAST")
        fun matches(columns: List<Column<*>>, values: List<Any?>): Op<Boolean> = columns.zip(values).map { (column, value) ->
            val typed = column as Column<Any?>
            if (value == null) typed.isNull() else typed eq typed.toDbValue(value)
        }.reduce { acc, op -> acc and op }

        fun ResultRow.getOrNull(column: Column<*>): Any? = if (fieldIndex.containsKey(column)) this[column] else null

        /** Whether the value [written] for a column is the value [loaded] from it. Values that can't be compared reliably are different. */
        fun sameValue(written: Any?, loaded: Any?): Boolean {
            val a = written.unwrapEntityId()
            val b = loaded.unwrapEntityId()
            return when {
                a is BigDecimal && b is BigDecimal -> a.compareTo(b) == 0
                a is ByteArray && b is ByteArray -> a.contentEquals(b)
                else -> a == b
            }
        }
    }
}
