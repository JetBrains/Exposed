package org.jetbrains.exposed.v1.spring.data4.aot

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.spring.data4.ExposedCollection
import org.jetbrains.exposed.v1.spring.data4.ExposedProjections
import org.jetbrains.exposed.v1.spring.data4.ExposedRepository
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.jetbrains.exposed.v1.spring.data4.mapping.isReferenceType
import org.jetbrains.exposed.v1.spring.data4.mapping.readPropertyAnnotation
import org.slf4j.LoggerFactory
import org.springframework.aop.SpringProxy
import org.springframework.aot.generate.GenerationContext
import org.springframework.aot.hint.RuntimeHints
import org.springframework.core.DecoratingProxy
import org.springframework.core.ResolvableType
import org.springframework.data.projection.TargetAware
import org.springframework.data.repository.config.AotRepositoryContext
import org.springframework.data.repository.config.RepositoryRegistrationAotProcessor
import org.springframework.data.repository.core.RepositoryInformation
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.reflect.full.memberProperties

/**
 * Registers the runtime hints an Exposed repository needs in a native image, in addition to the ones of
 * [RepositoryRegistrationAotProcessor]:
 *
 * - the table `object` of [ExposedRepository]: its `INSTANCE` field and the properties of its columns, read with kotlin-reflect;
 *   like for the domain type and the projections, also every type kotlin-reflect resolves by name, see
 *   [registerTypesResolvedByKotlinReflect];
 * - the domain type: constructors, fields and methods, used to create, read and write entities;
 * - every static projection returned by a method of the repository, also by `query { }` default methods, after unwrapping
 *   `List`, `Optional`, `Page`, `Slice`, `Window`, `Stream` etc.: a DTO gets constructors, fields and methods, an interface
 *   gets its methods and the JDK proxy that the projection factory creates for it;
 * - every projection listed in [ExposedProjections] on the repository interface, with the same hints as a returned projection;
 * - every nested type of the domain type and of the projections, with the same hints as a projection: the type of a reference
 *   (`buyer: Buyer`), the element type of a collection (`lines: List<PurchaseLine>`) and their nested types;
 * - every table `object` that [ExposedCollection] names on a property of these types, with the same hints as the table of
 *   the repository;
 * - every table that a foreign key of these tables references, see [registerTableObjects].
 *
 * [ExposedTableRegistryAotProcessor] registers the table objects in the base packages of the repositories.
 */
internal class ExposedRepositoryRegistrationAotProcessor : RepositoryRegistrationAotProcessor() {
    override fun configureTypeContributions(repositoryContext: AotRepositoryContext, generationContext: GenerationContext) {
        super.configureTypeContributions(repositoryContext, generationContext)

        val information = repositoryContext.repositoryInformation
        val hints = generationContext.runtimeHints

        information.repositoryInterface.getAnnotation(ExposedRepository::class.java)?.let { registerTable(it.table.java, hints) }
        val registered = HashSet<Class<*>>()
        (listOf(information.domainType) + projectionTypes(information)).forEach { registerMappedType(it, hints, registered) }
    }

    /** Registers [type], the tables that [ExposedCollection] names on its properties and, recursively, its nested types. */
    private fun registerMappedType(type: Class<*>, hints: RuntimeHints, registered: MutableSet<Class<*>>) {
        if (!registered.add(type)) return
        if (type.isInterface) {
            hints.registerInterfaceHierarchy(type)
            // the interfaces ProxyProjectionFactory gives the opaque projection proxy, see AotTypeConfiguration.usedAsProjectionInterface()
            hints.proxies().registerJdkProxy(type, TargetAware::class.java, SpringProxy::class.java, DecoratingProxy::class.java)
        } else {
            hints.registerClassHierarchy(type)
        }
        collectionTables(type).forEach { registerTable(it, hints) }
        nestedTypes(type).forEach { registerMappedType(it, hints, registered) }
    }

    /** Registers the table object [type] and the tables that its foreign keys reference. A class that isn't an object has no foreign keys to follow. */
    private fun registerTable(type: Class<*>, hints: RuntimeHints) {
        val table = ExposedTableRegistry.tableObject(type)
        if (table != null) hints.registerTableObjects(listOf(table)) else hints.registerTableClass(type)
    }

    /** The tables that [ExposedCollection] names on the properties of [type]. */
    private fun collectionTables(type: Class<*>): List<Class<*>> =
        runCatching { type.kotlin.memberProperties.map { it.name } }.getOrDefault(emptyList())
            .mapNotNull { readPropertyAnnotation(type, it, ExposedCollection::class.java)?.table?.java }

    /**
     * The types that the mapping reads as nested objects of [type]: the [reference types][isReferenceType] among the types of its
     * fields (the getters of an interface) and among the element types of its collections.
     */
    private fun nestedTypes(type: Class<*>): List<Class<*>> {
        val memberTypes = if (type.isInterface) {
            type.methods.filter { it.parameterCount == 0 }.map { ResolvableType.forMethodReturnType(it) }
        } else {
            generateSequence(type) { it.superclass }
                .takeWhile { !isPlatformType(it) }
                .flatMap { it.declaredFields.asSequence() }
                .filterNot { Modifier.isStatic(it.modifiers) }
                .map { ResolvableType.forField(it) }
                .toList()
        }
        return memberTypes.mapNotNull(::elementOrSelf).filter(::isReferenceType).distinct()
    }

    private fun elementOrSelf(type: ResolvableType): Class<*>? =
        if (Iterable::class.java.isAssignableFrom(type.toClass())) type.`as`(Iterable::class.java).getGeneric(0).resolve() else type.resolve()

    private fun projectionTypes(information: RepositoryInformation): Set<Class<*>> =
        (returnedTypes(information) + listedProjections(information.repositoryInterface))
            .filter { isProjectionCandidate(it, information.domainType) }
            .toCollection(LinkedHashSet())

    private fun returnedTypes(information: RepositoryInformation): Sequence<Class<*>> =
        information.repositoryInterface.methods
            .asSequence()
            .filterNot { it.isBridge || it.isSynthetic }
            .mapNotNull { returnedType(information, it) }

    private fun listedProjections(repositoryInterface: Class<*>): List<Class<*>> =
        repositoryInterface.getAnnotation(ExposedProjections::class.java)?.value?.map { it.java }.orEmpty()

    // methods whose return type can't be resolved (e.g. raw wrappers) have no static projection
    private fun returnedType(information: RepositoryInformation, method: Method): Class<*>? =
        runCatching { information.getReturnedDomainClass(method) }
            .onFailure {
                logger.debug(
                    "No projection hints for {}, because its return type can't be resolved. " +
                        "If the method returns a projection, list the projection type in @ExposedProjections.",
                    method,
                    it
                )
            }
            .getOrNull()

    private fun isProjectionCandidate(type: Class<*>, domainType: Class<*>): Boolean =
        !type.isPrimitive &&
            !type.isArray &&
            !type.isEnum &&
            !type.isAnnotation &&
            type != ResultRow::class.java &&
            !type.isAssignableFrom(domainType) &&
            !isPlatformType(type)

    private companion object {
        private val logger = LoggerFactory.getLogger(ExposedRepositoryRegistrationAotProcessor::class.java)
    }
}
