package org.jetbrains.exposed.v1.spring.data4.mapping

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.EntityIDColumnType
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.StringColumnType
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.RedshiftDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.Query
import org.springframework.data.domain.Sort

internal fun Any?.unwrapEntityId(): Any? = if (this is EntityID<*>) value else this

@Suppress("UNCHECKED_CAST")
internal fun Column<*>.toDbValue(value: Any?): Any? {
    val idColumnType = columnType as? EntityIDColumnType<*> ?: return value
    if (value == null || value is EntityID<*>) return value
    return EntityID(value, idColumnType.idColumn.table as IdTable<Any>)
}

@Suppress("UNCHECKED_CAST")
internal fun Column<*>.sortExpression(order: Sort.Order): ExpressionWithColumnType<Any?> =
    if (order.isIgnoreCase && columnType is StringColumnType) {
        (this as Column<String?>).lowerCase() as ExpressionWithColumnType<Any?>
    } else {
        this as ExpressionWithColumnType<Any?>
    }

internal fun Column<*>.sortValue(order: Sort.Order, value: Any?): Any? = toDbValue(value).let {
    if (order.isIgnoreCase && columnType is StringColumnType && it is String) it.lowercase() else it
}

internal fun Query.orderBy(sort: Sort, metadata: EntityMetadata<*, *>): Query = apply {
    sort.forEach { order ->
        val column = requireNotNull(metadata.columnFor(order.property)) {
            "Unknown sort property '${order.property}' for table ${metadata.table.tableName}"
        }
        orderBy(column.sortExpression(order), order.toSortOrder())
    }
}

/** Orders by the [columns] of the properties of [sort]. */
internal fun Query.orderBy(sort: Sort, columns: Map<String, Column<*>>): Query = apply {
    sort.forEach { order -> orderBy(columns.getValue(order.property).sortExpression(order), order.toSortOrder()) }
}

private fun Sort.Order.toSortOrder(): SortOrder = when (nullHandling) {
    Sort.NullHandling.NULLS_FIRST -> if (isAscending) SortOrder.ASC_NULLS_FIRST else SortOrder.DESC_NULLS_FIRST
    Sort.NullHandling.NULLS_LAST -> if (isAscending) SortOrder.ASC_NULLS_LAST else SortOrder.DESC_NULLS_LAST
    else -> if (isAscending) SortOrder.ASC else SortOrder.DESC
}

internal fun nullsSortHigh(): Boolean = when (val dialect = currentDialect) {
    is PostgreSQLDialect, is OracleDialect, is RedshiftDialect -> true
    is H2Dialect -> dialect.h2Mode == H2Dialect.H2CompatibilityMode.PostgreSQL || dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle
    else -> false
}
