package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Transaction
import java.util.IdentityHashMap

/** Distinguishes a column with no staged value from one staged as `null`. */
internal object NoStagedValue

/**
 * The column values one transaction holds for a single [Entity] beyond its committed snapshot: [dirty]
 * assignments still need a statement, [flushed] ones have had theirs but aren't committed.
 */
internal class StagedValues {
    val dirty = LinkedHashMap<Column<Any?>, Any?>()
    val flushed = LinkedHashMap<Column<Any?>, Any?>()

    fun valueOrNone(column: Column<Any?>): Any? {
        if (dirty.containsKey(column)) return dirty[column]
        if (flushed.containsKey(column)) return flushed[column]
        return NoStagedValue
    }

    fun discardUnissued(columns: Set<Column<Any?>>) {
        columns.forEach { dirty.remove(it) }
    }

    /** Takes every value [row] reports as flushed. Unissued assignments stay unchanged. */
    fun stageRow(row: ResultRow) {
        row.fieldIndex.keys.filterIsInstance<Column<*>>().forEach { column ->
            @Suppress("UNCHECKED_CAST")
            val typed = column as Column<Any?>
            if (row.hasValue(column) && !dirty.containsKey(typed)) {
                flushed[typed] = row[column]
            }
        }
    }
}

internal class StagedMemo(val owner: Transaction, val values: StagedValues)

internal fun IdentityHashMap<Entity<*>, StagedValues>.acquire(
    entity: Entity<*>,
    owner: Transaction
): StagedValues {
    this[entity]?.let { return it }

    val values = StagedValues()
    put(entity, values)
    entity.stagedMemo = if (entity.stagedScopeCount.incrementAndGet() == 1) {
        StagedMemo(owner, values)
    } else {
        null
    }
    return values
}

internal fun IdentityHashMap<Entity<*>, StagedValues>.release(entity: Entity<*>) {
    if (remove(entity) == null) return
    entity.stagedScopeCount.decrementAndGet()
    entity.stagedMemo = null
}

internal fun IdentityHashMap<Entity<*>, StagedValues>.releaseAll() {
    keys.forEach {
        it.stagedScopeCount.decrementAndGet()
        it.stagedMemo = null
    }
    clear()
}
