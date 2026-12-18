package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable

/**
 * Represents the SQL statement that batch updates rows of a table.
 *
 * @param table Identity table to update values from.
 */
open class BatchUpdateStatement(val table: IdTable<*>) : UpdateStatement(table, null) {
    /** The mappings of columns to update with their updated values for each entity in the batch. */
    val data = ArrayList<Pair<EntityID<*>, Map<Column<*>, Any?>>>()
    override val firstDataSet: List<Pair<Column<*>, Any?>> get() = data.first().second.toList()

    /**
     * Adds the specified entity [id] to the current list of update statements, using the mapping of columns to update
     * provided for this `BatchUpdateStatement`.
     */
    fun addBatch(id: EntityID<*>) {
        val lastBatch = data.lastOrNull()
        val different by lazy {
            val set1 = firstDataSet.map { it.first }.toSet()
            val set2 = lastBatch!!.second.keys
            (set1 - set2) + (set2 - set1)
        }

        if (data.size > 1 && different.isNotEmpty()) {
            throw BatchDataInconsistentException("Some values missing for batch update. Different columns: $different")
        }

        @OptIn(InternalApi::class)
        if (data.isNotEmpty()) {
            data[data.size - 1] = lastBatch!!.copy(second = values.toMap())
            values.clear()
            hasBatchedValues = true
        }
        @OptIn(InternalApi::class)
        data.add(id to values)
    }

    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String {
        val updateSql = super.prepareSQL(transaction, prepared)
        val idEqCondition = if (table is CompositeIdTable) {
            table.idColumns.joinToString(separator = " AND ") { "${transaction.identity(it)} = ?" }
        } else {
            "${transaction.identity(table.id)} = ?"
        }
        return "$updateSql WHERE $idEqCondition"
    }

    /**
     * Returns the arguments of each batched row.
     *
     * The SQL of this statement is rendered once, from the first row in [data], and reused for every row.
     * So any value that is an [Expression] must render the same SQL in every row, so that only the bound arguments
     * differ between rows (for example, `amount + 10` and `amount + 20`, but not `amount + 10` and `amount * 2`).
     *
     * @throws BatchDataInconsistentException If a column's value renders different SQL in a row than in the first row.
     */
    override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> {
        val firstRow = data.firstOrNull()?.second ?: return emptyList()
        val columns = firstDataSet.map { it.first }
        val firstRowSql = HashMap<Column<*>, String>()

        return data.mapIndexed { rowIndex, (id, row) ->
            val builder = QueryBuilder(true)
            columns.forEach { column ->
                val value = row[column]
                val firstValue = firstRow[column]
                if (rowIndex > 0 && (value is Expression<*> || firstValue is Expression<*>)) {
                    val expectedSql = firstRowSql.getOrPut(column) { renderArgument(column, firstValue) }
                    val actualSql = renderArgument(column, value)
                    if (actualSql != expectedSql) {
                        throw BatchDataInconsistentException(
                            "Batch update row at index $rowIndex sets column $column to SQL `$actualSql`, " +
                                "but the first row sets it to `$expectedSql`. All rows must use the same SQL shape."
                        )
                    }
                }
                builder.registerArgument(column, value)
            }
            val idArgs = (id.value as? CompositeID)?.values?.map {
                it.key.columnType to it.value
            } ?: listOf(table.id.columnType to id)
            builder.args + idArgs
        }
    }

    private fun renderArgument(column: Column<*>, value: Any?): String =
        QueryBuilder(true).apply { registerArgument(column, value) }.toString()
}
