package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.Table
import kotlin.reflect.KClass

/**
 * Sets the to-many relation of a collection property: the rows of [table] that reference the owning table with a foreign key.
 *
 * Most collection properties don't need this annotation. The repository infers the relation from the foreign keys of the
 * table objects in the packages of the Exposed repositories. Use the annotation in these cases:
 *
 * - The relation is ambiguous: more than one foreign key or join target fits. Repository creation fails with a message
 *   that lists the candidates and names the attribute to set ([table], [property] or [targetProperty]).
 * - No relation is found, for example because [table] isn't in a scanned package.
 * - You need a different relation than the inferred one.
 *
 * An annotated property always uses the annotation, and inference is skipped.
 *
 * `Transfers` has two foreign keys to `Accounts`, so the relation is ambiguous and needs [property]:
 *
 * ```kotlin
 * object Transfers : LongIdTable("transfers") {
 *     val from = reference("from_id", Accounts)
 *     val to = reference("to_id", Accounts)
 *     val amount = long("amount")
 * }
 *
 * data class Account(
 *     val id: Long? = null,
 *     @ExposedCollection(Transfers::class, property = "from") val outgoing: List<Transfer> = emptyList(),
 *     @ExposedCollection(Transfers::class, property = "to") val incoming: List<Transfer> = emptyList(),
 * )
 * ```
 *
 * The relation is one of two kinds:
 *
 * - Without [targetProperty], the rows of [table] are the elements and are **owned** by the parent (one-to-many). They are loaded
 *   with the parent. Saving the parent inserts, updates and deletes them to match the collection.
 * - With [targetProperty], [table] is a join table (many-to-many). The elements are the rows referenced by its foreign key column [targetProperty].
 *   These rows and the rows of [table] are only loaded, never written.
 *
 * Entity callbacks, lifecycle events and auditing run only for the entity of the repository, not for the elements of its collections.
 * Repository creation fails if the element type of an owned collection has one of these annotations:
 *
 * - `@Version`. The `@Version` of the parent covers the owned rows, because every save writes the parent row.
 * - `@CreatedDate`, `@CreatedBy`, `@LastModifiedDate` or `@LastModifiedBy`.
 *
 * Deleting the parent deletes only the parent row. The rows of [table] follow the `onDelete` rule of their foreign key:
 *
 * - `CASCADE`: the database deletes them with the parent.
 * - `RESTRICT` or `NO_ACTION`: the delete of a parent that has rows fails.
 * - `SET_NULL`: the rows stay, without a parent.
 *
 * The foreign key of an owned relation must declare the rule, for example
 * `reference("order_id", Orders, onDelete = ReferenceOption.CASCADE)`. Repository creation fails without it.
 *
 * [property] and [targetProperty] are Kotlin property names of columns of the [table] object (for example `"order"`), not
 * database column names (`"order_id"`). If [table] has exactly one foreign key to the owning table, [property] can stay empty.
 * [table] doesn't need an id column. The collection can be a `List`, `Set`, `Collection` or `Iterable`.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
annotation class ExposedCollection(
    val table: KClass<out Table>,
    val property: String = "",
    val targetProperty: String = "",
)
