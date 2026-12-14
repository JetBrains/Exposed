package org.jetbrains.exposed.v1.spring.data4.query

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.spring.data4.mapping.EntityMetadata
import org.jetbrains.exposed.v1.spring.data4.mapping.toDbValue
import org.springframework.data.domain.Sort
import org.springframework.data.repository.query.ParameterAccessor
import org.springframework.data.repository.query.parser.AbstractQueryCreator
import org.springframework.data.repository.query.parser.Part
import org.springframework.data.repository.query.parser.Part.Type.*
import org.springframework.data.repository.query.parser.PartTree
import java.util.regex.Pattern
import java.lang.reflect.Array as ReflectArray

internal class ExposedQueryCreator(
    tree: PartTree,
    parameterAccessor: ParameterAccessor,
    private val metadata: EntityMetadata<*, *>,
    private val paths: PropertyPathResolver,
    private val columns: List<Column<*>>,
    private val selectSortColumns: Boolean = false,
    private val sortCustomizer: (Sort) -> Sort = { it },
) : AbstractQueryCreator<Query, Op<Boolean>>(tree, parameterAccessor) {
    companion object {
        val SUPPORTED = setOf(
            SIMPLE_PROPERTY,
            NEGATING_SIMPLE_PROPERTY,
            BETWEEN,
            IS_NULL,
            IS_NOT_NULL,
            LESS_THAN,
            LESS_THAN_EQUAL,
            GREATER_THAN,
            GREATER_THAN_EQUAL,
            BEFORE,
            AFTER,
            LIKE,
            NOT_LIKE,
            STARTING_WITH,
            ENDING_WITH,
            CONTAINING,
            NOT_CONTAINING,
            IN,
            NOT_IN,
            REGEX,
            TRUE,
            FALSE,
            IS_EMPTY,
            IS_NOT_EMPTY,
        )

        /** Part types on a path that ends on a to-many property, see [PropertyPathResolver.resolveToMany]. */
        val EMPTINESS_TYPES = setOf(IS_EMPTY, IS_NOT_EMPTY)

        /** Part types whose argument is matched as a string and can therefore be compared case-insensitively. */
        private val STRING_TYPES = setOf(
            SIMPLE_PROPERTY,
            NEGATING_SIMPLE_PROPERTY,
            LIKE,
            NOT_LIKE,
            STARTING_WITH,
            ENDING_WITH,
            CONTAINING,
            NOT_CONTAINING,
            IN,
            NOT_IN,
        )

        private const val ESCAPE_CHAR = '\\'

        internal fun Column<*>.isStringColumn() = columnType is StringColumnType

        internal fun ignoreCase(part: Part, column: Column<*>): Boolean = when (part.shouldIgnoreCase()) {
            Part.IgnoreCaseType.NEVER -> false
            Part.IgnoreCaseType.ALWAYS -> true
            Part.IgnoreCaseType.WHEN_POSSIBLE -> part.type in STRING_TYPES && column.isStringColumn()
        }
    }

    private val distinct = tree.isDistinct

    /** The (aliased) column of each sort property of the created query, see [SortedSource]. */
    var sortColumns: Map<String, Column<Any?>> = emptyMap()
        private set

    override fun create(
        part: Part,
        iterator: Iterator<Any>
    ): Op<Boolean> = Conjunction(listOf(predicate(part, iterator)))

    override fun and(
        part: Part,
        base: Op<Boolean>,
        iterator: Iterator<Any>
    ): Op<Boolean> = Conjunction((base as Conjunction).parts + predicate(part, iterator))

    override fun or(
        base: Op<Boolean>,
        criteria: Op<Boolean>
    ): Op<Boolean> = base.combined() or criteria.combined()

    override fun complete(
        criteria: Op<Boolean>?,
        sort: Sort
    ): Query {
        val source = SortedSource(metadata.table, paths, sortCustomizer(sort))
        sortColumns = source.columns
        val query = when {
            distinct -> source.selectDistinct(columns)
            selectSortColumns -> source.select((columns + source.columns.values).distinct())
            else -> source.select(columns)
        }

        return query.apply {
            criteria?.let { where(it.combined()) }
        }
    }

    private fun predicate(part: Part, values: Iterator<Any?>): Pair<List<Hop>, Op<Boolean>> {
        if (part.type in EMPTINESS_TYPES) {
            val hops = paths.resolveToMany(part.property)
            return hops.dropLast(1) to emptiness(hops.last(), empty = part.type == IS_EMPTY)
        }
        val path = paths.resolve(part.property)
        return path.hops to leafPredicate(part, path.leaf, values)
    }

    /**
     * The parts of one `Or` branch. They are combined when the branch is complete, so parts on the same path share one subquery
     * per hop: `findByItemsNameAndItemsQuantity` matches orders with one item that has both the name and the quantity.
     */
    private class Conjunction(val parts: List<Pair<List<Hop>, Op<Boolean>>>) : Op<Boolean>() {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) = combine(parts).toQueryBuilder(queryBuilder)
    }

    private fun Op<Boolean>.combined(): Op<Boolean> = if (this is Conjunction) combine(parts) else this

    @Suppress("UNCHECKED_CAST", "CyclomaticComplexMethod")
    private fun leafPredicate(part: Part, column: Column<Any?>, values: Iterator<Any?>): Op<Boolean> {
        val ignoreCase = ignoreCase(part, column)
        val expr: ExpressionWithColumnType<Any?> =
            if (ignoreCase) (column as Column<String?>).lowerCase() as ExpressionWithColumnType<Any?> else column

        fun nextValue(): Any? = column.toDbValue(paths.parameterValue(column, values.next())).let { if (ignoreCase && it is String) it.lowercase() else it }
        fun nextString(): String = nextValue() as String
        fun nextCollection(): List<Any?> {
            val value = values.next()
            val collection = when {
                value is Iterable<*> -> value.toList()
                value != null && value.javaClass.isArray ->
                    List(ReflectArray.getLength(value)) { ReflectArray.get(value, it) }
                else -> listOf(value)
            }
            return collection.map { value ->
                column.toDbValue(paths.parameterValue(column, value)).let {
                    if (ignoreCase && it is String) it.lowercase() else it
                }
            }
        }

        fun nextRegex(): Pair<Expression<String>, Boolean> = when (val value = values.next()) {
            is String -> stringParam(value) to !ignoreCase
            is Pattern -> stringParam(value.pattern()) to
                (!ignoreCase && (value.flags() and Pattern.CASE_INSENSITIVE) == 0)
            null -> throw IllegalArgumentException("REGEX query parameter must not be null")
            else -> throw IllegalArgumentException(
                "REGEX query parameter must be a String or Pattern, but was ${value::class.qualifiedName}"
            )
        }
        val stringExpr = expr as Expression<String?>
        return when (part.type) {
            SIMPLE_PROPERTY -> expr eq nextValue()
            NEGATING_SIMPLE_PROPERTY -> expr neq nextValue()
            BETWEEN -> Between(expr, column.wrap(nextValue()), column.wrap(nextValue()))
            IS_NULL -> column.isNull()
            IS_NOT_NULL -> column.isNotNull()
            LESS_THAN, BEFORE -> LessOp(expr, column.wrap(nextValue()))
            LESS_THAN_EQUAL -> LessEqOp(expr, column.wrap(nextValue()))
            GREATER_THAN, AFTER -> GreaterOp(expr, column.wrap(nextValue()))
            GREATER_THAN_EQUAL -> GreaterEqOp(expr, column.wrap(nextValue()))
            LIKE -> stringExpr like nextString()
            NOT_LIKE -> stringExpr notLike nextString()
            STARTING_WITH -> stringExpr like (LikePattern.ofLiteral(nextString(), ESCAPE_CHAR) + "%")
            ENDING_WITH -> stringExpr like (LikePattern("%", ESCAPE_CHAR) + LikePattern.ofLiteral(nextString(), ESCAPE_CHAR))
            CONTAINING -> stringExpr like containing(nextString())
            NOT_CONTAINING -> stringExpr notLike containing(nextString())
            IN -> expr inList nextCollection()
            NOT_IN -> expr notInList nextCollection()
            REGEX -> nextRegex().let { (pattern, caseSensitive) -> stringExpr.regexp(pattern, caseSensitive) }
            TRUE -> column eq true
            FALSE -> column eq false
            else -> error("${part.type} is not supported")
        }
    }

    /**
     * Whether the current table's rows have rows of the to-many [hop]: `parentKey [NOT] IN (SELECT childKey FROM childTable)`.
     * `NULL` keys are left out of the subquery, a single one would make `NOT IN` match no row.
     */
    private fun emptiness(hop: Hop, empty: Boolean): Op<Boolean> {
        val children = hop.childTable.select(hop.childKey)
        return if (empty) hop.parentKey notInSubQuery children.where { hop.childKey.isNotNull() } else hop.parentKey inSubQuery children
    }

    private fun containing(text: String): LikePattern =
        LikePattern("%", ESCAPE_CHAR) + LikePattern.ofLiteral(text, ESCAPE_CHAR) + "%"
}

/**
 * Combines the predicates of [parts] with `AND`, each one built on the last table of its hops: parts with the same first hop
 * are matched in one subquery `parentKey IN (SELECT childKey FROM childTable WHERE ...)`, recursively for the following hops.
 * An `IsEmpty` or `IsNotEmpty` part has the hops before its last one, so it shares the subqueries of its prefix:
 * `findByOrdersNumberAndOrdersItemsIsEmpty` matches shops with one order that has the number and no items.
 *
 * Subqueries instead of joins keep the query on the repository's table, so every root row is returned at most once,
 * and count, exists, delete and paging work unchanged.
 */
private fun combine(parts: List<Pair<List<Hop>, Op<Boolean>>>): Op<Boolean> {
    val groups = LinkedHashMap<Any, MutableList<Pair<List<Hop>, Op<Boolean>>>>()
    parts.forEach { part -> groups.getOrPut(part.first.firstOrNull() ?: Any()) { mutableListOf() } += part }
    return groups.values.map { group ->
        val hop = group.first().first.firstOrNull() ?: return@map group.single().second
        hop.parentKey inSubQuery hop.childTable.select(hop.childKey).where(combine(group.map { it.first.drop(1) to it.second }))
    }.reduce { acc, op -> acc and op }
}
