package org.jetbrains.exposed.v1.spring.data4

/**
 * Maps a property to the column that the property [name] of the table object holds, instead of the column property with the same name:
 *
 * ```kotlin
 * object Orders : LongIdTable("orders") {
 *     val billingCustomer = reference("billing_customer_id", Customers)
 *     val shippingCustomer = reference("shipping_customer_id", Customers)
 * }
 *
 * data class Order(
 *     val id: Long? = null,
 *     @ExposedProperty("billingCustomer") val billing: Customer,
 *     @ExposedProperty("shippingCustomer") val shipping: Long,
 * )
 * ```
 *
 * [name] is the Kotlin property name of the column on the table object (`"billingCustomer"`), not the database column name
 * (`"billing_customer_id"`). The annotation works for every column, and on entities, DTO and interface projections and nested types.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
annotation class ExposedProperty(val name: String)
