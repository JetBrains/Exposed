package org.jetbrains.exposed.v1.spring.data4.query

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.spring.data4.ExposedBaseRepository
import org.jetbrains.exposed.v1.spring.data4.mapping.RowConverter

/**
 * Runs [block] and converts its rows to [T], which may be the entity, a DTO, a closed interface projection or [ResultRow].
 *
 * If [block] returns an unmodified `selectAll()` query, only the columns needed by the projection are selected. Rows are
 * materialized while the repository method's transaction is active.
 *
 * In a native image, projection types are registered automatically when they appear in the repository method's return
 * type. List types that are known only at runtime, for example from a generic method or a further mapping step, in
 * [org.jetbrains.exposed.v1.spring.data4.ExposedProjections] on the repository interface.
 */
inline fun <reified T : Any> ExposedBaseRepository<*, *>.query(noinline block: () -> Iterable<ResultRow>): List<T> =
    queryRows(T::class.java, block)

/**
 * Runs [block] and converts its row to [T], which may be the entity, a DTO, a closed interface projection or [ResultRow].
 *
 * The block must return one row; absence of a row is an error. Rows are materialized while the repository method's
 * transaction is active.
 */
inline fun <reified T : Any> ExposedBaseRepository<*, *>.queryOne(noinline block: () -> ResultRow): T =
    checkNotNull(queryRow(T::class.java, block)) { "queryOne { } expected one row, but no row was returned" }

/**
 * Runs [block] and converts its row to [T], which may be the entity, a DTO, a closed interface projection or [ResultRow].
 * Returns `null` when the block returns no row. Rows are materialized while the repository method's transaction is
 * active.
 */
inline fun <reified T : Any> ExposedBaseRepository<*, *>.queryOneOrNull(noinline block: () -> ResultRow?): T? =
    queryRow(T::class.java, block)

/**
 * Runs [block] and returns its already-mapped result without applying entity or projection conversion.
 *
 * If the result is an [Iterable] that is not already a [Collection], it is materialized to a list while the repository
 * method's transaction is active. This keeps lazy database results from escaping the transaction.
 */
@Suppress("UNCHECKED_CAST")
fun <T> ExposedBaseRepository<*, *>.queryMapped(block: () -> T): T {
    requireContext()
    return when (val result = block()) {
        is Collection<*> -> result
        is Iterable<*> -> result.toList()
        else -> result
    } as T
}

@PublishedApi
internal fun <T : Any> ExposedBaseRepository<*, *>.queryRows(type: Class<T>, block: () -> Iterable<ResultRow>): List<T> {
    val ctx = requireContext()
    // resolved before the block runs, so an invalid projection fails without running any SQL
    val converter = ctx.projectionResolver.converterFor(type)
    val rows = when (val result = block()) {
        is Query -> result.narrowedTo(converter, ctx.projectionResolver.metadata.table)
        else -> result
    }
    // read the rows while the transaction of the repository method is still active
    return rows.map(converter::convert)
}

@PublishedApi
internal fun <T : Any> ExposedBaseRepository<*, *>.queryRow(type: Class<T>, block: () -> ResultRow?): T? {
    val ctx = requireContext()
    val converter = ctx.projectionResolver.converterFor(type)
    return block()?.let(converter::convert)
}

/**
 * Selects only the columns of a DTO or interface projection, if the query is a plain `selectAll()` on the repository's table.
 * Explicit select lists, joins, `DISTINCT` and `GROUP BY` are left alone, because narrowing would change their result.
 */
private fun Query.narrowedTo(converter: RowConverter<*>, table: Table): Query {
    val narrow = converter.narrowsSelect &&
        converter.columns.isNotEmpty() &&
        set === table &&
        !distinct &&
        distinctOn == null &&
        groupedByColumns.isEmpty()
    return if (narrow) adjustSelect { select(converter.columns) } else this
}

private fun ExposedBaseRepository<*, *>.requireContext(): ExposedQueryContext {
    val ctx = checkNotNull(ExposedQueryContextHolder.get()) {
        "query { } can only be used inside a default method of an Exposed repository interface"
    }
    check(ctx.repository === this) {
        "query { } was called on a different repository than ${ctx.method.declaringClass.simpleName}.${ctx.method.name}"
    }
    return ctx
}
