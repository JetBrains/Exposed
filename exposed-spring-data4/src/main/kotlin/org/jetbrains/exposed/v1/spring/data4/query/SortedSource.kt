package org.jetbrains.exposed.v1.spring.data4.query

import org.jetbrains.exposed.v1.core.Alias
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.spring.data4.mapping.orderBy
import org.springframework.data.domain.Sort

/**
 * The table to select from for [sort]: the repository's [table], plus one `LEFT JOIN` per referenced table that a sort property
 * goes through (e.g. `customer.name`), under an alias, so the same table can be joined more than once.
 *
 * Only to-one paths can be sorted by (see [PropertyPathResolver.resolveSort]), so the joins never change the number of rows,
 * and counting, paging and scrolling work as without them.
 */
internal class SortedSource(private val table: Table, paths: PropertyPathResolver, private val sort: Sort) {
    private val aliases = LinkedHashMap<List<Hop>, Alias<Table>>()

    var columnSet: ColumnSet = table
        private set

    /** The (aliased) column of each sort property. */
    val columns: Map<String, Column<Any?>> = sort.associate { it.property to column(paths.resolveSort(it.property)) }

    fun select(selected: List<Expression<*>>): Query = columnSet.select(selected).apply { orderBy(sort, columns) }

    /**
     * Selects each combination of values of [selected] one time, in the order of the sort.
     *
     * PostgreSQL, MySQL and H2 reject `SELECT DISTINCT` with an `ORDER BY` expression that isn't in the select list.
     * Such an expression is a column of a joined table, a column outside [selected], or `LOWER(column)` of a case-insensitive order.
     * A sort with such an expression gets one of two queries:
     *
     * - [selected] has the primary key of the table: `SELECT DISTINCT` with the sort columns and the sort expressions
     *   added to the select list. The primary key makes each row unique, so the added expressions don't change the rows.
     * - Otherwise: `GROUP BY` [selected]. A group is ordered by its smallest value of an ascending sort expression
     *   and by its largest value of a descending sort expression.
     */
    fun selectDistinct(selected: List<Column<*>>): Query {
        val query = select(selected)
        // PostgreSQL needs the sort expression itself in the select list.
        // MySQL orders NULLs with `expression IS NULL`, so it needs the column of the expression.
        val unselected = (columns.values + query.orderByExpressions.map { it.first }).distinct().filterNot { it in selected }
        val key = table.primaryKey?.columns.orEmpty()
        return when {
            unselected.isEmpty() -> query.withDistinct()
            key.isNotEmpty() && key.all { it in selected } -> query.adjustSelect { select(selected + unselected) }.withDistinct()
            else -> columnSet.select(selected).apply {
                selected.forEach { groupBy(it) }
                groupOrders(query, selected).forEach { (expression, direction) -> orderBy(expression, direction) }
            }
        }
    }

    /** The `ORDER BY` expressions of [query] for a query that groups by [grouped]: `MIN` or `MAX` of each expression outside [grouped]. */
    @Suppress("UNCHECKED_CAST")
    private fun groupOrders(query: Query, grouped: List<Expression<*>>): List<Pair<Expression<*>, SortOrder>> =
        sort.toList().zip(query.orderByExpressions) { order, (expression, direction) ->
            val groupExpression = when {
                expression in grouped -> expression
                order.isAscending -> (expression as ExpressionWithColumnType<Any?>).min<Any, Any?>()
                else -> (expression as ExpressionWithColumnType<Any?>).max<Any, Any?>()
            }
            groupExpression to direction
        }

    @Suppress("UNCHECKED_CAST")
    private fun column(path: ResolvedPath): Column<Any?> {
        var current: Alias<Table>? = null
        path.hops.indices.forEach { i ->
            val hop = path.hops[i]
            val parentKey = current?.get(hop.parentKey as Column<Any?>) ?: hop.parentKey
            current = aliases.getOrPut(path.hops.subList(0, i + 1).toList()) {
                hop.childTable.alias("sort_${aliases.size}").also { alias ->
                    columnSet = columnSet.join(alias, JoinType.LEFT, onColumn = parentKey, otherColumn = alias[hop.childKey as Column<Any?>])
                }
            }
        }
        return current?.get(path.leaf) ?: path.leaf
    }
}
