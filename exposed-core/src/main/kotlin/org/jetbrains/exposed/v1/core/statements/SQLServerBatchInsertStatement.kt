package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.autoIncColumnType

private const val OUTPUT_ROW_LIMIT = 1000

/**
 * Represents the SQL statement that batch inserts new rows into a table, specifically for the SQL Server database.
 *
 * Before adding each new batch, the class validates that the database's maximum number of inserted rows (1000)
 * is not being exceeded.
 */
open class SQLServerBatchInsertStatement(
    table: Table,
    ignore: Boolean = false,
    shouldReturnGeneratedValues: Boolean = true
) : BatchInsertStatement(table, ignore, shouldReturnGeneratedValues) {
    override val rendersEveryRowInSQL: Boolean get() = true

    @OptIn(InternalApi::class)
    override fun validateLastBatch() {
        super.validateLastBatch()
        if (data.size > OUTPUT_ROW_LIMIT) {
            throw BatchDataInconsistentException("Too much rows in one batch. Exceed $OUTPUT_ROW_LIMIT limit")
        }
    }

    /** @suppress */
    @InternalApi
    val columnToReturnValue = table.autoIncColumn?.takeIf {
        shouldReturnGeneratedValues && it.autoIncColumnType?.nextValExpression == null
    }

    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String {
        val values = arguments!!
        val columns = values.firstOrNull()?.map { it.first }.orEmpty()

        @OptIn(InternalApi::class)
        val output = columnToReturnValue?.let {
            " OUTPUT inserted.${transaction.identity(it)} INTO $GENERATED_KEYS_TABLE ($GENERATED_KEYS_COLUMN)"
        }.orEmpty()

        val insert = when {
            values.isEmpty() -> transaction.db.dialect.functionProvider.insert(isIgnore, table, columns, "", transaction)
            // Rows without any explicit values can't be inserted with a VALUES list, so each one gets its own statement
            columns.isEmpty() && output.isNotEmpty() -> List(values.size) {
                "INSERT INTO ${transaction.identity(table)}$output DEFAULT VALUES"
            }.joinToString("; ")
            else -> {
                val sql = QueryBuilder(prepared).apply {
                    values.appendTo(prefix = "$output VALUES") {
                        it.appendTo(prefix = "(", postfix = ")") { (col, value) ->
                            registerArgument(col, value)
                        }
                    }
                }.toString()
                transaction.db.dialect.functionProvider.insert(isIgnore, table, columns, sql, transaction)
            }
        }

        @OptIn(InternalApi::class)
        val returnColumn = columnToReturnValue
        if (returnColumn == null || values.isEmpty()) return insert

        val keyType = returnColumn.autoIncColumnType?.delegate?.sqlType() ?: returnColumn.columnType.sqlType()
        // SQL Server rejects an OUTPUT clause without INTO on a table with enabled triggers, so the generated keys are
        // collected in a temporary table instead. A table variable can't be used, because R2DBC treats @names as parameters.
        return "CREATE TABLE $GENERATED_KEYS_TABLE ($GENERATED_KEYS_ORDER INT IDENTITY(1,1), $GENERATED_KEYS_COLUMN $keyType); " +
            "$insert; " +
            "SELECT $GENERATED_KEYS_COLUMN FROM $GENERATED_KEYS_TABLE ORDER BY $GENERATED_KEYS_ORDER; " +
            "DROP TABLE $GENERATED_KEYS_TABLE"
    }

    private companion object {
        const val GENERATED_KEYS_TABLE = "#exposed_generated_keys"
        const val GENERATED_KEYS_COLUMN = "GENERATED_KEYS"
        const val GENERATED_KEYS_ORDER = "row_order"
    }

    override fun arguments() = listOfNotNull(
        @OptIn(InternalApi::class)
        super.arguments().flatten().takeIf { data.isNotEmpty() }
    )
}
