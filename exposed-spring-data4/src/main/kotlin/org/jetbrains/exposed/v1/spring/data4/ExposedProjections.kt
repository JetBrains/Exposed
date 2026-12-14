package org.jetbrains.exposed.v1.spring.data4

import kotlin.reflect.KClass

/**
 * Lists projection types of a repository that Spring AOT can't find, so that they get runtime hints in a GraalVM native image.
 *
 * Spring AOT finds a projection type when a repository method returns it. Put this annotation on the repository interface
 * for a projection type that is known only when a method is called:
 *
 * - The `Class<T>` argument of a dynamic projection.
 * - The type argument of `query<T> { }` in a generic method.
 *
 * ```kotlin
 * @ExposedRepository(table = Customers::class)
 * @ExposedProjections(CustomerAge::class, CustomerContact::class)
 * interface CustomerRepository : ExposedCrudRepository<Customer, Long> {
 *     fun <T : Any> findByEmail(email: String, type: Class<T>): T?
 * }
 * ```
 *
 * A class gets the same hints as a projection class that a method returns. An interface also gets the hint for its
 * projection proxy.
 *
 * The annotation has an effect only during ahead-of-time processing.
 *
 * @property value The projection classes and interfaces.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ExposedProjections(
    vararg val value: KClass<*>,
)
