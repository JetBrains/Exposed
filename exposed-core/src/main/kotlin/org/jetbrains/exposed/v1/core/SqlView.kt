package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.transactions.currentTransaction

/**
 * A SQL view defined by a [query] and mapped to a [table].
 *
 * Declare the view's columns on [table] in the same order as the query's projections.
 * Their names become the view's output column names, so they may differ from the source names.
 * Use the table in queries after executing the view's [ddl]. Do not create it as a physical table.
 *
 * The definition is rendered in the current transaction. Query parameters become literals
 * in the stored view definition.
 */
class SqlView<T : Table>(val table: T, private val query: AbstractQuery<*>) : DdlAware {
    /** Returns the CREATE VIEW statement for this view. */
    @OptIn(InternalApi::class)
    override fun createStatement(): List<String> {
        val transaction = currentTransaction()
        val sql = buildString {
            append("CREATE VIEW ")
            append(transaction.identity(table))
            if (table.columns.isNotEmpty()) {
                table.columns.joinTo(this, prefix = " (", postfix = ")") { transaction.identity(it) }
            }
            append(" AS ")
            append(query.prepareSQL(transaction, prepared = false))
        }
        return listOf(sql)
    }

    /** Returns statements to drop and recreate this view. */
    override fun modifyStatement(): List<String> = dropStatement() + createStatement()

    /** Returns the DROP VIEW statement for this view. */
    @OptIn(InternalApi::class)
    override fun dropStatement(): List<String> = listOf("DROP VIEW ${currentTransaction().identity(table)}")
}
