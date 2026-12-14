package org.jetbrains.exposed.v1.spring.data4.mapping

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import kotlin.reflect.full.isSubtypeOf
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.starProjectedType
import kotlin.reflect.jvm.isAccessible

/**
 * The columns of a table object by their Kotlin property name (e.g. `createdAt`), which is how domain properties are mapped.
 * [Column.name] can't be used for this, because it is the SQL name (e.g. `created_at`).
 * The columns are read with reflection, so use the instance that [ExposedMappings.columnsOf] caches.
 */
internal class TableColumns(val table: Table) {
    /** All columns by their Kotlin property name. */
    @Suppress("UNCHECKED_CAST")
    val columns: Map<String, Column<Any?>> = table::class.memberProperties
        .filter { it.returnType.isSubtypeOf(Column::class.starProjectedType) }
        .associate {
            it.isAccessible = true
            it.name to it.getter.call(table) as Column<Any?>
        }

    fun columnFor(property: String): Column<Any?>? = columns[property]
}
