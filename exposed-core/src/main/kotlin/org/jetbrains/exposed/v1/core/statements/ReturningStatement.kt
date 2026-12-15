package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.api.ResultApi

/**
 * Represents the underlying SQL [mainStatement] that returns a result with data from any modified rows.
 *
 * @param table Table to perform the main statement on and return results from.
 * @param returningExpressions Columns or expressions to include in the returned result.
 * @param mainStatement The statement to append the RETURNING clause to. This may be an insert, update, or delete statement.
 */
open class ReturningStatement(
    val table: Table,
    val returningExpressions: List<Expression<*>>,
    val mainStatement: Statement<*>
) : Statement<ResultApi>(mainStatement.type, listOf(table)) {
    override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> {
        // The RETURNING clause is appended after the main statement's SQL, so any arguments registered by
        // the returned expressions must also come after the main statement's arguments.
        val returningArgs = QueryBuilder(true).apply {
            returningExpressions.forEach { it.toQueryBuilder(this) }
        }.args
        if (returningArgs.isEmpty()) return mainStatement.arguments()
        // A main statement without parameters of its own (such as a full-table delete or a
        // default-values insert) produces an empty argument list rather than a list containing
        // one empty group, so mapping over it would drop the RETURNING arguments entirely.
        val mainArgs = mainStatement.arguments().toList()
        if (mainArgs.isEmpty()) return listOf(returningArgs)
        return mainArgs.map { it + returningArgs }
    }

    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String {
        val mainSql = mainStatement.prepareSQL(transaction, prepared)
        return transaction.db.dialect.functionProvider.returning(mainSql, returningExpressions, transaction)
    }
}
