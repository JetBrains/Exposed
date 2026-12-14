package org.jetbrains.exposed.v1.spring.data4.query

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.ops.SingleValueInListOp
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.spring.data4.mapping.IN_LIST_CHUNK_SIZE
import org.jetbrains.exposed.v1.spring.data4.mapping.ProjectionResolver
import org.jetbrains.exposed.v1.spring.data4.mapping.RowConverter
import org.jetbrains.exposed.v1.spring.data4.mapping.nullsSortHigh
import org.jetbrains.exposed.v1.spring.data4.mapping.sortExpression
import org.jetbrains.exposed.v1.spring.data4.mapping.sortValue
import org.jetbrains.exposed.v1.spring.data4.mapping.unwrapEntityId
import org.jetbrains.exposed.v1.spring.data4.query.ExposedQueryCreator.Companion.isStringColumn
import org.springframework.dao.IncorrectResultSizeDataAccessException
import org.springframework.data.domain.*
import org.springframework.data.repository.query.ParametersParameterAccessor
import org.springframework.data.repository.query.QueryMethod
import org.springframework.data.repository.query.RepositoryQuery
import org.springframework.data.repository.query.parser.Part
import org.springframework.data.repository.query.parser.PartTree
import org.springframework.data.support.PageableExecutionUtils

internal class PartTreeExposedQuery<T : Any, ID : Any>(
    private val method: QueryMethod,
    private val projectionResolver: ProjectionResolver<T, ID>,
) : RepositoryQuery {
    private val metadata = projectionResolver.metadata
    private val table = metadata.table
    private val tree = PartTree(method.name, method.entityInformation.javaType)
    private val treeMaxResults = tree.maxResults?.takeIf { tree.isLimiting }
    private val paths = projectionResolver.paths

    init {
        tree.parts.forEach { part ->
            require(part.type in ExposedQueryCreator.SUPPORTED) { "${part.type} is not supported yet ($method)" }
            if (part.type in ExposedQueryCreator.EMPTINESS_TYPES) {
                try {
                    paths.resolveToMany(part.property)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("${part.type} is only supported on to-many properties: ${e.message} ($method)", e)
                }
                return@forEach
            }
            val column = try {
                paths.resolve(part.property).leaf
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("${e.message} ($method)", e)
            }
            require(part.shouldIgnoreCase() != Part.IgnoreCaseType.ALWAYS || column.isStringColumn()) {
                "IgnoreCase is only supported for string properties, but ${part.property.toDotPath()} is not ($method)"
            }
        }
        tree.sort.forEach { order ->
            try {
                paths.resolveSort(order.property)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("${e.message} ($method)", e)
            }
        }
    }

    /** Whether the predicate of this delete method has a subquery on [table]: a property path that returns to the table. */
    private val deletesWithSubqueryOnTable: Boolean = tree.isDelete && tree.parts.any { part ->
        val hops = if (part.type in ExposedQueryCreator.EMPTINESS_TYPES) paths.resolveToMany(part.property) else paths.resolve(part.property).hops
        hops.any { it.childTable == table }
    }

    private val staticConverter: RowConverter<*>? = when {
        tree.isCountProjection || tree.isExistsProjection || tree.isDelete -> projectionResolver.entityConverter
        method.parameters.hasDynamicProjection() -> null
        else -> projectionResolver.converterFor(method.returnedObjectType)
    }

    override fun execute(parameters: Array<out Any?>): Any? {
        val accessor = ParametersParameterAccessor(method.parameters, parameters)
        val converter = converter(accessor)
        if (method.isScrollQuery) return scroll(accessor, converter)
        val query = ExposedQueryCreator(tree, accessor, metadata, paths, converter.columns).createQuery()

        return when {
            tree.isCountProjection -> query.count()
            tree.isExistsProjection -> !query.empty()
            tree.isDelete -> delete(query, converter)
            method.isPageQuery -> {
                val pageable = accessor.pageable
                val maxResults = treeMaxResults
                val countQuery = query.copy()
                val content = converter.convertAll(query.paged(pageable, maxResults).toList())
                PageableExecutionUtils.getPage(content, pageable) {
                    val count = countQuery.count()
                    maxResults?.let { minOf(count, it.toLong()) } ?: count
                }
            }
            method.isSliceQuery -> {
                val pageable = accessor.pageable
                val maxResults = treeMaxResults
                if (pageable.isUnpaged) {
                    SliceImpl(converter.convertAll(query.paged(pageable, maxResults).toList()), pageable, false)
                } else {
                    val rows = query.sliced(pageable, maxResults).toList()
                    SliceImpl(converter.convertAll(rows.take(pageable.pageSize)), pageable, rows.size > pageable.pageSize)
                }
            }
            method.isCollectionQuery || method.isStreamQuery -> {
                val pageable = accessor.pageable
                val maxResults = if (pageable.isPaged) treeMaxResults else maxResults(accessor)
                val result = converter.convertAll(query.paged(pageable, maxResults).toList())
                if (method.isStreamQuery) result.stream() else result
            }
            else -> {
                val rows = query.limit(maxResults(accessor) ?: 2).toList()
                if (rows.size > 1) throw IncorrectResultSizeDataAccessException(1, rows.size)
                rows.singleOrNull()?.let { converter.convertAll(listOf(it)).single() }
            }
        }
    }

    override fun getQueryMethod(): QueryMethod = method

    /**
     * Deletes the matching rows and returns them if the method returns a collection, otherwise their number.
     * Only rows of the table are deleted, the rows referencing them follow the `ON DELETE` rule of their foreign key.
     *
     * MySQL rejects a `DELETE` with a subquery on the table that it deletes from (error 1093). If the predicate has
     * such a subquery, the method selects the ids of the matching rows first and deletes the rows by id.
     * It does that on every database, so the statements don't depend on the dialect.
     */
    private fun delete(query: Query, converter: RowConverter<*>): Any = when {
        method.isCollectionQuery -> {
            // converted before deleting, so their to-many rows are still loaded
            val rows = query.toList()
            converter.convertAll(rows).also { deleteByIds(rows.map { it[table.id] }) }
        }
        deletesWithSubqueryOnTable -> deleteByIds(query.adjustSelect { select(table.id) }.map { it[table.id] }).toLong()
        else -> (query.where ?: Op.TRUE).let { where -> table.deleteWhere { where } }.toLong()
    }

    /** Deletes the rows with the [ids] in chunks of [IN_LIST_CHUNK_SIZE] and returns the number of deleted rows. */
    private fun deleteByIds(ids: List<EntityID<ID>>): Int = ids.chunked(IN_LIST_CHUNK_SIZE).sumOf { chunk ->
        val matching = SingleValueInListOp(table.id, chunk, isInList = true)
        table.deleteWhere { matching }
    }

    private fun maxResults(accessor: ParametersParameterAccessor): Int? = listOfNotNull(
        treeMaxResults,
        accessor.limit.takeIf { it.isLimited }?.max(),
    ).minOrNull()

    private fun scroll(accessor: ParametersParameterAccessor, converter: RowConverter<*>): Window<Any> {
        val limit = maxResults(accessor)
        return when (val position = accessor.scrollPosition ?: ScrollPosition.offset()) {
            is OffsetScrollPosition -> offsetScroll(accessor, converter, position, limit)
            is KeysetScrollPosition -> {
                if (tree.isDistinct) throw UnsupportedOperationException("DISTINCT queries cannot use keyset scrolling")
                keysetScroll(accessor, converter, position, limit)
            }
            else -> throw UnsupportedOperationException("Unsupported scroll position ${position::class.qualifiedName}")
        }
    }

    private fun offsetScroll(accessor: ParametersParameterAccessor, converter: RowConverter<*>, position: OffsetScrollPosition, limit: Int?): Window<Any> {
        val start = if (position.isInitial) 0L else position.offset + 1
        val query = ExposedQueryCreator(tree, accessor, metadata, paths, converter.columns).createQuery()
        if (start > 0) query.offset(start)
        limit?.let { query.limit(it + 1) }
        val rows = query.toList()
        val content = converter.convertAll(if (limit != null) rows.take(limit) else rows)
        return Window.from(content, { index -> ScrollPosition.offset(start + index) }, limit != null && rows.size > limit)
    }

    private fun keysetScroll(accessor: ParametersParameterAccessor, converter: RowConverter<*>, position: KeysetScrollPosition, limit: Int?): Window<Any> {
        val backward = position.scrollsBackward()
        val idProperty = metadata.idProperty
        val nullsHigh = nullsSortHigh()
        var sort = Sort.unsorted()
        var effectiveSort = Sort.unsorted()
        val creator = ExposedQueryCreator(tree, accessor, metadata, paths, converter.columns, selectSortColumns = true) { declared ->
            val withId = if (declared.getOrderFor(idProperty) == null) declared.and(Sort.by(idProperty)) else declared
            // NULL positions are made explicit, so the keyset predicate knows on which side of the other values they are
            sort = Sort.by(withId.map { it.withExplicitNullHandling(nullsHigh) }.toList())
            effectiveSort = if (backward) Sort.by(sort.map { it.reversedWithNulls() }.toList()) else sort
            effectiveSort
        }
        val query = creator.createQuery()
        val columns = creator.sortColumns
        if (!position.isInitial) query.andWhere { keysetPredicate(effectiveSort, position, columns) }
        limit?.let { query.limit(it + 1) }

        val fetched = query.toList()
        val rows = (if (limit != null) fetched.take(limit) else fetched).let { if (backward) it.reversed() else it }
        val keys = rows.map { row -> keysOf(row, sort, columns) }
        return Window.from(
            converter.convertAll(rows),
            { index -> ScrollPosition.of(keys[index], position.direction) },
            limit != null && fetched.size > limit,
        )
    }

    /** Pins the position of `NULL`s for nullable columns to what the database does natively, unless the order already sets it. */
    private fun Sort.Order.withExplicitNullHandling(nullsHigh: Boolean): Sort.Order {
        // unknown properties are left as they are, the ORDER BY reports them
        if (nullHandling != Sort.NullHandling.NATIVE || runCatching { paths.resolveSort(property).nullable }.getOrDefault(false) != true) return this
        return if (isAscending != nullsHigh) nullsFirst() else nullsLast()
    }

    /** Reverses the direction and the position of `NULL`s, so the order is exactly the opposite. */
    private fun Sort.Order.reversedWithNulls(): Sort.Order = reverse().with(
        when (nullHandling) {
            Sort.NullHandling.NULLS_FIRST -> Sort.NullHandling.NULLS_LAST
            Sort.NullHandling.NULLS_LAST -> Sort.NullHandling.NULLS_FIRST
            else -> nullHandling
        }
    )

    /**
     * Matches the rows that come strictly after the position's keys in [sort], the order the query actually uses
     * (already reversed when scrolling backward): `(a > ?) OR (a = ? AND b > ?) OR ...`, with explicit handling of `NULL`.
     */
    private fun keysetPredicate(sort: Sort, position: KeysetScrollPosition, columns: Map<String, Column<Any?>>): Op<Boolean> {
        val orders = sort.toList()
        val keys = position.keys
        fun columnAndValue(order: Sort.Order): Triple<Column<Any?>, ExpressionWithColumnType<Any?>, Any?> {
            require(keys.containsKey(order.property)) { "Keyset position $position has no key for sort property '${order.property}'" }
            val column = columns.getValue(order.property)
            return Triple(column, column.sortExpression(order), column.sortValue(order, keys[order.property]))
        }
        return orders.indices.map { i ->
            val equalities = orders.take(i).map { order ->
                val (column, expression, value) = columnAndValue(order)
                if (value == null) column.isNull() else expression eq value
            }
            val (column, expression, value) = columnAndValue(orders[i])
            (equalities + after(orders[i], column, expression, value)).reduce { acc, op -> acc and op }
        }.reduce { acc, op -> acc or op }
    }

    /** Matches the values of [column] that come strictly after [value] in [order]. */
    private fun after(
        order: Sort.Order,
        column: Column<Any?>,
        expression: ExpressionWithColumnType<Any?>,
        value: Any?,
    ): Op<Boolean> {
        val nullsFirst = order.nullHandling == Sort.NullHandling.NULLS_FIRST
        if (value == null) return if (nullsFirst) column.isNotNull() else Op.FALSE
        val comparison: Op<Boolean> = if (order.isAscending) {
            GreaterOp(expression, column.wrap(value))
        } else {
            LessOp(expression, column.wrap(value))
        }
        // with NULLS LAST, the NULLs come after every value; SQL comparisons never match NULL, so add them explicitly
        return if (order.nullHandling == Sort.NullHandling.NULLS_LAST) comparison or column.isNull() else comparison
    }

    private fun keysOf(row: ResultRow, sort: Sort, columns: Map<String, Column<Any?>>): Map<String, Any?> = sort.associate { order ->
        val column = columns.getValue(order.property)
        order.property to column.sortValue(order, row[column].unwrapEntityId())
    }

    private fun Query.paged(pageable: Pageable, maxResults: Int?) = apply {
        val offset = if (pageable.isPaged) pageable.offset else 0L
        val remaining = maxResults?.let { (it.toLong() - offset).coerceAtLeast(0L).toInt() }
        val pageSize = pageable.takeIf { it.isPaged }?.pageSize
        val limit = when {
            pageSize != null && remaining != null -> minOf(pageSize, remaining)
            pageSize != null -> pageSize
            else -> remaining
        }
        limit?.let { limit(it) }
        if (pageable.isPaged) offset(pageable.offset)
    }

    private fun Query.sliced(pageable: Pageable, maxResults: Int?) = apply {
        val remaining = maxResults?.let { (it.toLong() - pageable.offset).coerceAtLeast(0L).toInt() }
        val limit = remaining?.let { minOf(pageable.pageSize + 1, it) } ?: (pageable.pageSize + 1)
        limit(limit).offset(pageable.offset)
    }

    private fun converter(accessor: ParametersParameterAccessor): RowConverter<*> =
        staticConverter ?: projectionResolver.converterFor(
            method.resultProcessor.withDynamicProjection(accessor).returnedType.returnedType
        )
}
