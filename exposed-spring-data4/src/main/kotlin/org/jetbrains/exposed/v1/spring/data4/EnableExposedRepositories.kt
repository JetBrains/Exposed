package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.spring.data4.repository.ExposedRepositoriesRegistrar
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AliasFor
import org.springframework.data.repository.config.BootstrapMode
import java.lang.annotation.Inherited
import kotlin.reflect.KClass

/**
 * Enables scanning for Spring Data repositories backed by Exposed tables.
 *
 * Each repository interface must be annotated with [ExposedRepository]. Its configured transaction manager must be an
 * Exposed [org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager]; a regular JDBC or JPA transaction
 * manager does not manage Exposed transactions. For plain Spring configuration, register an Exposed manager under the
 * bean name selected by [transactionManagerRef], which defaults to `transactionManager`. The Spring Boot 4 Data starter's
 * auto-configured repositories use `springTransactionManager` directly (the starter also exposes a `transactionManager`
 * alias for manual configuration).
 *
 * If neither [value] nor [basePackages] or [basePackageClasses] are set, Spring Data scans the package of the class
 * annotated with this annotation and its subpackages. Use the filters to narrow or customize that scan.
 *
 * ## Ahead-of-time processing and native images
 *
 * Spring AOT registers runtime hints for each repository's table, entity, and statically declared query projections. This
 * includes projections returned from `query { }` default methods and wrapper types such as `List`, `Optional`, `Page`,
 * `Slice`, `Window`, and `Stream`.
 *
 * Spring AOT also registers runtime hints for what the relations need:
 *
 * - The nested types of the entities and projections: the types of references and the element types of collections.
 * - The table objects in the scanned packages.
 * - The table objects that [ExposedCollection] names.
 * - The table objects that a foreign key of these tables references.
 *
 * An application that Spring AOT processed doesn't scan the class path for table objects when it starts. Spring AOT finds
 * the table objects in the scanned packages at build time, so the initializers of these table objects run at build time.
 *
 * Spring AOT can't find projection types that are known only at runtime, such as dynamic projections or a generic
 * `query<T> { }` result. List these types in [ExposedProjections] on the repository interface.
 *
 * To build a GraalVM native image, use the Spring Boot 4 Data starter (`exposed-spring-boot4-data-starter`). This module
 * registers the hints for the repositories only. The starter also registers the hints that Exposed itself needs.
 *
 * @property value Alias for [basePackages].
 * @property basePackages Packages to scan for repository interfaces.
 * @property basePackageClasses Marker classes whose packages are scanned.
 * @property includeFilters Additional component-scan filters for repository detection.
 * @property excludeFilters Component-scan filters that exclude repositories from detection.
 * @property repositoryImplementationPostfix Suffix used to find custom repository implementations.
 * @property considerNestedRepositories Whether nested repository interfaces should be considered.
 * @property bootstrapMode When repository instances are initialized.
 * @property transactionManagerRef Name of the Exposed [org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager] bean.
 */
@OptIn(InternalApi::class)
@ExposedRepositoriesConfig
@Suppress("LongParameterList")
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
@Inherited
@Import(ExposedRepositoriesRegistrar::class)
annotation class EnableExposedRepositories(
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "value")
    vararg val value: String = [],
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "basePackages")
    val basePackages: Array<String> = [],
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "basePackageClasses")
    val basePackageClasses: Array<KClass<*>> = [],
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "includeFilters")
    val includeFilters: Array<ComponentScan.Filter> = [],
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "excludeFilters")
    val excludeFilters: Array<ComponentScan.Filter> = [],
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "repositoryImplementationPostfix")
    val repositoryImplementationPostfix: String = "Impl",
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "considerNestedRepositories")
    val considerNestedRepositories: Boolean = false,
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "bootstrapMode")
    val bootstrapMode: BootstrapMode = BootstrapMode.DEFAULT,
    @get:AliasFor(annotation = ExposedRepositoriesConfig::class, attribute = "transactionManagerRef")
    val transactionManagerRef: String = "transactionManager",
)
