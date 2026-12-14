package org.jetbrains.exposed.v1.spring.data4.query

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.spring.data4.mapping.EntityMetadata
import org.jetbrains.exposed.v1.spring.data4.mapping.orderBy
import org.jetbrains.exposed.v1.spring.data4.mapping.toDbValue
import org.springframework.data.domain.Sort
import org.springframework.data.repository.query.ParameterAccessor
import org.springframework.data.repository.query.parser.AbstractQueryCreator
import org.springframework.data.repository.query.parser.Part
import org.springframework.data.repository.query.parser.Part.Type.*
import org.springframework.data.repository.query.parser.PartTree
import java.lang.reflect.Array as ReflectArray
import java.util.regex.Pattern

internal class ExposedQueryCreator(
    tree: PartTree,
    parameterAccessor: ParameterAccessor,
    private val metadata: EntityMetadata<*, *>,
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
        )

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

    override fun create(
        part: Part,
        iterator: Iterator<Any>
    ): Op<Boolean> = predicate(part, iterator)

    override fun and(
        part: Part,
        base: Op<Boolean>,
        iterator: Iterator<Any>
    ): Op<Boolean> = base and predicate(part, iterator)

    override fun or(
        base: Op<Boolean>,
        criteria: Op<Boolean>
    ): Op<Boolean> = base or criteria

    override fun complete(
        criteria: Op<Boolean>?,
        sort: Sort
    ): Query {
        val finalSort = sortCustomizer(sort)
        val selected = if (selectSortColumns) {
            (columns + finalSort.mapNotNull { metadata.columnFor(it.property) }).distinct()
        } else {
            columns
        }

        return metadata.table.select(selected).apply {
            criteria?.let { where(it) }
            orderBy(finalSort, metadata)
        }
    }

    @Suppress("UNCHECKED_CAST", "CyclomaticComplexMethod")
    private fun predicate(part: Part, values: Iterator<Any?>): Op<Boolean> {
        val column = metadata.requireColumn(part.property.segment)
        val ignoreCase = ignoreCase(part, column)
        val expr: ExpressionWithColumnType<Any?> =
            if (ignoreCase) (column as Column<String?>).lowerCase() as ExpressionWithColumnType<Any?> else column

        fun nextValue(): Any? = column.toDbValue(values.next()).let { if (ignoreCase && it is String) it.lowercase() else it }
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
                column.toDbValue(value).let { if (ignoreCase && it is String) it.lowercase() else it }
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

    private fun containing(text: String): LikePattern =
        LikePattern("%", ESCAPE_CHAR) + LikePattern.ofLiteral(text, ESCAPE_CHAR) + "%"
}
