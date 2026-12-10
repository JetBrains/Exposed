package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.jdbc.LazySizedCollection
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.SizedIterable
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.util.*

private val entityCacheKey = Key<EntityCache>()

/** The [EntityCache] belonging to [this][Transaction], created on first access. */
val Transaction.entityCache: EntityCache
    get() = getOrCreate(entityCacheKey) { EntityCache(this) }

/**
 * Class responsible for the storage of [Entity] instances in a specific [transaction].
 */
@Suppress("UNCHECKED_CAST", "TooManyFunctions")
class EntityCache(private val transaction: Transaction) {
    private val identityMap = LinkedHashMap<IdTable<*>, MutableMap<Any, Entity<*>>>()

    private var flushingEntities = false
    private var initializingEntities: LinkedIdentityHashSet<Entity<*>> = LinkedIdentityHashSet()
    internal val pendingInitializationLambdas = IdentityHashMap<Entity<*>, MutableList<(Entity<*>) -> Unit>>()

    /**
     * The mapping of [IdTable]s to associated [Entity] instances (as a mapping of entity id values to entities).
     *
     * Owned by the session and stored inside root transaction.
     */
    val data: LinkedHashMap<IdTable<*>, MutableMap<Any, Entity<*>>>
        get() = sessionScope.identityMap

    internal val inserts = LinkedHashMap<IdTable<*>, MutableSet<Entity<*>>>()
    internal val updates = LinkedHashMap<IdTable<*>, MutableSet<Entity<*>>>()
    internal val referrers = HashMap<Column<*>, MutableMap<EntityID<*>, SizedIterable<*>>>()

    private val staged = IdentityHashMap<Entity<*>, StagedValues>()

    private val createdInScope = LinkedIdentityHashSet<Entity<*>>()

    private val outerScope: EntityCache?
        get() = transaction.outerTransaction?.entityCache

    private val scopeChain: Sequence<EntityCache>
        get() = generateSequence(this) { it.outerScope }

    /** The top-level transaction's cache, which owns everything the chain shares. */
    private val sessionScope: EntityCache by lazy { outerScope?.sessionScope ?: this }

    private var maxEntitiesLimit = transaction.db.config.maxEntitiesToStoreInCachePerEntity

    /**
     * The amount of entities to store in this [EntityCache] per [Entity] class.
     *
     * By default, this value is configured by `DatabaseConfig.maxEntitiesToStoreInCachePerEntity`,
     * which defaults to storing all entities.
     *
     * On setting a new value, all data stored in the cache will be adjusted to the new size. If the new value
     * is less than the current cache size by N, the first N entities stored will be removed. If the new value
     * is greater than the current cache size, the adjusted cache will only be filled with more entities after
     * they are retrieved, for example by calling [EntityClass.all].
     *
     * The limit applies to [data], so it is shared by a transaction and the transactions nested in it.
     *
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityCacheTests.changeEntityCacheMaxEntitiesToStoreInMiddleOfTransaction
     */
    var maxEntitiesToStore: Int
        get() = sessionScope.maxEntitiesLimit
        set(value) {
            val session = sessionScope
            val diff = value - session.maxEntitiesLimit
            session.maxEntitiesLimit = value
            if (diff < 0) {
                data.values.forEach { it.trimToFirst(value) }
            }
        }

    private fun getMap(f: EntityClass<*, *>): MutableMap<Any, Entity<*>> = getMap(f.table)

    private fun getMap(table: IdTable<*>): MutableMap<Any, Entity<*>> = data.getOrPut(table) {
        sessionScope.LimitedHashMap()
    }

    /** Removes [entity] only if it is the instance currently mapped. Another instance can have taken its place. */
    private fun removeFromIdentityMap(entity: Entity<*>) {
        val id = entity.id._value ?: return
        val map = data[entity.klass.table] ?: return
        if (map[id] === entity) map.remove(id)
    }

    /**
     * Returns a [SizedIterable] containing all child [Entity] instances that reference the parent entity with
     * the provided [sourceId] using the specified [key] column.
     *
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityTests.preloadReferrersOnAnEntity
     */
    fun <R : Entity<*>> getReferrers(sourceId: EntityID<*>, key: Column<*>): SizedIterable<R>? {
        return referrers[key]?.get(sourceId) as? SizedIterable<R>
    }

    /**
     * Returns a [SizedIterable] containing all child [Entity] instances that reference the parent entity with
     * the provided [sourceId] using the specified [key] column.
     *
     * If either the [key] column is not present or a value does not exist for the parent entity, the default [refs]
     * will be called and its result will be put into the map under the given keys and the call result returned.
     */
    fun <ID : Any, R : Entity<ID>> getOrPutReferrers(sourceId: EntityID<*>, key: Column<*>, refs: () -> SizedIterable<R>): SizedIterable<R> {
        return referrers.getOrPut(key) { HashMap() }.getOrPut(sourceId) { LazySizedCollection(refs()) } as SizedIterable<R>
    }

    /**
     * Searches this [EntityCache] for an [Entity] by its [EntityID] value using its associated [EntityClass] as the key.
     *
     * @return The entity that has this wrapped id value, or `null` if no entity was found.
     */
    fun <ID : Any, T : Entity<ID>> find(f: EntityClass<ID, T>, id: EntityID<ID>): T? =
        getMap(f)[id.value] as T?
            ?: scopeChain.firstNotNullOfOrNull { scope ->
                scope.inserts[f.table]?.firstOrNull { it.id == id } as? T
                    ?: scope.initializingEntities.firstOrNull { it.klass == f && it.id == id } as? T
            }

    /**
     * Gets all [Entity] instances in this [EntityCache] that match the associated [EntityClass].
     *
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityCacheTests.testPerTransactionEntityCacheLimit
     */
    fun <ID : Any, T : Entity<ID>> findAll(f: EntityClass<ID, T>): Collection<T> = getMap(f).values as Collection<T>

    /** Stores the specified [Entity] in this [EntityCache] using its associated [EntityClass] as the key. */
    fun <ID : Any, T : Entity<ID>> store(f: EntityClass<ID, T>, o: T) {
        getMap(f)[o.id.value] = o
    }

    /**
     * Stores the specified [Entity] in this [EntityCache].
     *
     * The [EntityClass] associated with this entity will be inferred based on its [Entity.klass] property.
     */
    fun store(o: Entity<*>) {
        getMap(o.klass.table)[o.id.value] = o
    }

    /** Removes the specified [Entity] from this [EntityCache] using its associated [table] as the key. */
    fun <ID : Any, T : Entity<ID>> remove(table: IdTable<ID>, o: T) {
        val id = o.id._value ?: return
        getMap(table).remove(id)
    }

    /** The innermost scope's staged value for [entity] and [column] wins, and an unissued assignment beats an issued one. */
    internal fun stagedValue(entity: Entity<*>, column: Column<Any?>): Any? {
        var scope: EntityCache? = this
        while (scope != null) {
            val values = scope.staged[entity]
            if (values != null) {
                val staged = values.valueOrNone(column)
                if (staged !== NoStagedValue) return staged
            }
            scope = scope.outerScope
        }
        return NoStagedValue
    }

    internal fun stageWrite(entity: Entity<*>, column: Column<Any?>, value: Any?) {
        if (column.referee != null) {
            val stagedPrevious = stagedValue(entity, column)
            val previous = if (stagedPrevious === NoStagedValue) entity._readValues?.getOrNull(column) else stagedPrevious

            val staleParents = listOfNotNull(value, previous)
                .filterIsInstance<EntityID<*>>()
                .filter { it._value != null }

            for (scope in scopeChain) {
                val columnReferrers = scope.referrers[column] ?: continue
                staleParents.forEach { columnReferrers.remove(it) }
            }
        }

        staged.acquire(entity, transaction).dirty[column] = value
    }

    internal fun isDirty(entity: Entity<*>, column: Column<Any?>): Boolean =
        staged[entity]?.dirty?.containsKey(column) == true

    internal fun dirtyValues(entity: Entity<*>): Map<Column<Any?>, Any?> = staged[entity]?.dirty.orEmpty()

    /** The live map of [entity]'s unissued assignments in this scope, which backs [Entity.writeValues]. */
    internal fun writableDirtyValues(entity: Entity<*>): LinkedHashMap<Column<Any?>, Any?> =
        staged.acquire(entity, transaction).dirty

    /** Every value the chain has sent to the database for [entity] but not committed, the innermost scope winning. */
    internal fun flushedValues(entity: Entity<*>): Map<Column<Any?>, Any?> {
        val merged = LinkedHashMap<Column<Any?>, Any?>()
        scopeChain.toList().asReversed().forEach { scope -> scope.staged[entity]?.let { merged.putAll(it.flushed) } }
        return merged
    }

    internal fun markFlushed(entity: Entity<*>) {
        val values = staged[entity] ?: return
        val lazyColumns = LazyEntityField.lazyColumns[entity.klass.table].orEmpty()
        // A lazy column never reaches [Entity.readValues]. Its next access re-reads it from the database.
        values.dirty.forEach { (column, value) ->
            if (column !in lazyColumns) values.flushed[column] = value
        }
        values.dirty.clear()
    }

    internal fun discardDirty(entity: Entity<*>) {
        staged[entity]?.dirty?.clear()
    }

    internal fun forget(entity: Entity<*>) {
        staged.release(entity)
        createdInScope.remove(entity)
    }

    private fun markCreatedInTheCurrentScope(entity: Entity<*>) {
        createdInScope.add(entity)
    }

    private fun holdsUncommittedValues(entity: Entity<*>): Boolean =
        scopeChain.any { entity in it.staged }

    /**
     * Takes a freshly fetched [row] into this scope's staged values when [entity] already holds uncommitted
     * ones, since the row then reflects writes no transaction has committed. Reports whether it did.
     */
    internal fun stageFreshRow(entity: Entity<*>, row: ResultRow): Boolean {
        if (!holdsUncommittedValues(entity)) return false

        staged.acquire(entity, transaction).stageRow(row)
        return true
    }

    internal fun promoteUncommittedState() {
        val outer = outerScope
        if (outer != null) {
            staged.forEach { (entity, values) ->
                val target = outer.staged.acquire(entity, outer.transaction)

                // Staged value from inner transaction should overwrite dirty values from outer transactions
                val superseded = values.flushed.keys + values.dirty.keys
                outer.scopeChain.forEach { it.staged[entity]?.discardUnissued(superseded) }

                target.flushed.putAll(values.flushed)
                target.dirty.putAll(values.dirty)
            }
            outer.createdInScope.addAll(createdInScope)
        } else {
            staged.forEach { (entity, values) -> entity.updateByCommittedValues(values.flushed + values.dirty) }
        }
        staged.releaseAll()
        createdInScope.clear()
    }

    internal fun discardUncommittedState() {
        createdInScope.forEach { entity ->
            removeFromIdentityMap(entity)
        }
        staged.releaseAll()
        createdInScope.clear()
    }

    internal fun addNotInitializedEntityToQueue(entity: Entity<*>) {
        require(initializingEntities.add(entity)) { "Entity ${entity::class.simpleName} already in initialization process" }
    }

    internal fun finishEntityInitialization(entity: Entity<*>) {
        require(initializingEntities.lastOrNull() == entity) {
            "Can't finish initialization for entity ${entity::class.simpleName} - the initialization order is broken"
        }
        initializingEntities.remove(entity)
    }

    internal fun isEntityInInitializationState(entity: Entity<*>) = scopeChain.any { entity in it.initializingEntities }

    internal fun isScheduledForInsert(entity: Entity<*>): Boolean =
        scopeChain.any { it.inserts[entity.klass.table]?.contains(entity) == true }

    /** Stores the specified [Entity] in this [EntityCache] as scheduled to be inserted into the database. */
    fun <ID : Any, T : Entity<ID>> scheduleInsert(f: EntityClass<ID, T>, o: T) {
        markCreatedInTheCurrentScope(o)
        inserts.getOrPut(f.table) { LinkedIdentityHashSet() }.add(o as Entity<*>)
    }

    /** Stores the specified [Entity] in this [EntityCache] as scheduled to be updated in the database. */
    fun <ID : Any, T : Entity<ID>> scheduleUpdate(f: EntityClass<ID, T>, o: T) {
        updates.getOrPut(f.table) { LinkedIdentityHashSet() }.add(o as Entity<*>)
    }

    /** Sends all pending inserts and updates for all [Entity] instances in this [EntityCache] to the database. */
    fun flush() {
        val toFlush = when {
            inserts.isEmpty() && updates.isEmpty() -> emptyList()
            inserts.isNotEmpty() && updates.isNotEmpty() -> inserts.keys + updates.keys
            inserts.isNotEmpty() -> inserts.keys
            else -> updates.keys
        }
        flush(toFlush)
    }

    private fun updateEntities(idTable: IdTable<*>) {
        val update = updates.remove(idTable) ?: return
        if (update.isEmpty()) return

        val updatedEntities = HashSet<Entity<*>>()
        val batch = EntityBatchUpdate(update.first().klass)

        for (entity in update) {
            if (entity.flush(batch)) {
                check(entity.klass !is ImmutableEntityClass<*, *>) { "Update on immutable entity ${entity.javaClass.simpleName} ${entity.id}" }
                updatedEntities.add(entity)
            }
        }

        executeAsPartOfEntityLifecycle {
            batch.execute(transaction)
        }

        updatedEntities.forEach {
            transaction.registerChange(it.klass, it.id, EntityChangeType.Updated)
        }
    }

    /**
     * Sends all pending inserts and updates for [Entity] instances in this [EntityCache] to the database.
     *
     * The only entities that will be flushed are those that can be associated with any of the specified [tables].
     */
    fun flush(tables: Iterable<IdTable<*>>) {
        if (flushingEntities) return
        try {
            flushingEntities = true
            val insertedTables = inserts.keys

            val updateBeforeInsert = SchemaUtils.sortTablesByReferences(insertedTables).filterIsInstance<IdTable<*>>()
            updateBeforeInsert.forEach(::updateEntities)

            SchemaUtils.sortTablesByReferences(tables).filterIsInstance<IdTable<*>>().forEach { flushInserts(it) }

            val updateTheRestTables = tables - updateBeforeInsert.toSet()
            for (t in updateTheRestTables) {
                updateEntities(t)
            }

            if (insertedTables.isNotEmpty()) {
                removeTablesReferrers(insertedTables, true)
            }
        } finally {
            flushingEntities = false
        }
    }

    /**
     * Drops cached referrer lists a write to [tables] may have invalidated, across the whole scope chain
     * since it shares one connection. Over-invalidating only costs a re-query.
     */
    internal fun removeTablesReferrers(tables: Collection<Table>, isInsert: Boolean) {
        val insertedTablesSet = tables.toSet()
        val columnsToInvalidate = tables.flatMapTo(hashSetOf()) { table ->
            table.columns.mapNotNull { column -> column.takeIf { it.referee != null } }
        }

        for (scope in scopeChain) {
            val scopeReferrers = scope.referrers

            columnsToInvalidate.forEach {
                scopeReferrers.remove(it)
            }

            scopeReferrers.keys.filter { refColumn ->
                when {
                    isInsert -> false
                    refColumn.referee?.table in insertedTablesSet -> true
                    refColumn.table.columns.any { it.referee?.table in tables } -> true
                    else -> false
                }
            }.forEach {
                scopeReferrers.remove(it)
            }
        }
    }

    /**
     * Sends the inserts scheduled for [table] in every scope of the chain, outermost first. Each scope flushes
     * in its own transaction, so the values it staged are the ones sent.
     */
    internal fun flushInsertsThroughChain(table: IdTable<*>) {
        for (scope in scopeChain.toList().asReversed()) {
            if (scope.inserts[table].isNullOrEmpty()) continue
            if (scope === this) {
                flushInserts(table)
            } else {
                @OptIn(InternalApi::class)
                withThreadLocalTransaction(scope.transaction) { scope.flushInserts(table) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun <ID : Any> flushInserts(table: IdTable<ID>) {
        var entitiesToInsert = inserts.remove(table)?.toList().orEmpty()

        while (entitiesToInsert.isNotEmpty()) {
            val (currentBatch, nextBatch) = partitionEntitiesForInsert(entitiesToInsert, table)
            entitiesToInsert = nextBatch

            // The snapshot must be taken before the batchInsert lambda reads the live dirty maps, so that
            // drivers returning only generated columns can still get the client-set values back.
            val stagedSnapshots = currentBatch.map { LinkedHashMap(dirtyValues(it)) }

            val genRows = try {
                executeAsPartOfEntityLifecycle {
                    table.batchInsert(currentBatch) { entry ->
                        for ((c, v) in dirtyValues(entry)) {
                            this[c] = v
                        }
                    }
                }
            } catch (cause: ArrayIndexOutOfBoundsException) {
                // EXPOSED-191 Flaky Oracle test on TC build
                // this try/catch should help to get information about the flaky test.
                // try/catch can be safely removed after the fixing the issue
                // TooGenericExceptionCaught suppress also can be removed
                val toFlushString = currentBatch.joinToString("; ") { entry ->
                    dirtyValues(entry).map { writeValue -> "${writeValue.key.name}=${writeValue.value}" }.joinToString { ", " }
                }

                exposedLogger.error("ArrayIndexOutOfBoundsException on attempt to make flush inserts. Table: ${table.tableName}, entries: ($toFlushString)", cause)
                throw cause
            }

            val incompleteIds = currentBatch.mapIndexedNotNull { idx, entity ->
                val complete = adoptGeneratedValues(entity, genRows[idx], stagedSnapshots[idx], table)
                (entity.id as EntityID<ID>).takeIf { !complete }
            }

            // Whatever the driver did not return -- a database-side default, for one -- has to be read back.
            // The ids are known by now, so that is one query for the batch rather than one per row.
            val rereadRows = if (incompleteIds.isEmpty()) {
                emptyMap()
            } else {
                table.selectAll().where { table.id inList incompleteIds }.toList().associateBy { it[table.id] }
            }

            currentBatch.forEachIndexed { idx, entity ->
                val values = staged.acquire(entity, transaction)
                values.dirty.clear()
                values.stageRow(rereadRows[entity.id] ?: genRows[idx])
                // A lazy column never reaches readValues; its next access re-reads it from the database.
                LazyEntityField.lazyColumns[table]?.forEach { values.flushed.remove(it as Column<Any?>) }
                store(entity)
                transaction.registerChange(entity.klass, entity.id, EntityChangeType.Created)
                pendingInitializationLambdas[entity]?.forEach { it(entity) }
            }
        }
        transaction.alertSubscribers()
    }

    private fun <ID : Any> adoptGeneratedValues(
        entity: Entity<*>,
        resultRow: ResultRow,
        stagedSnapshot: Map<Column<Any?>, Any?>,
        table: IdTable<ID>
    ): Boolean {
        val entityId = entity.id as EntityID<ID>
        val generatedId = resultRow[table.id]
        if (entityId._value == null) {
            entityId._value = generatedId.value
            entity.writeIdColumnValue(entity.klass.table, generatedId)
        }

        for ((column, value) in unwrapColumnValues(stagedSnapshot)) {
            if (!resultRow.hasValue(column)) resultRow[column] = value
        }

        return table.columns.all { resultRow.hasValue(it) }
    }

    private fun partitionEntitiesForInsert(entities: List<Entity<*>>, table: IdTable<*>): Pair<List<Entity<*>>, List<Entity<*>>> {
        fun isAwaitingRowOfSameTable(entity: Entity<*>) = dirtyValues(entity).any { (column, value) ->
            column.referee == table.id && value is EntityID<*> && value._value == null
        }

        val anchor = entities.firstOrNull { !isAwaitingRowOfSameTable(it) }
        checkNotNull(anchor) {
            "Cannot flush the inserts scheduled for ${table.tableName}: every one of them has a foreign key " +
                "to a row of that table that has not been inserted yet, so there is none to send first. " +
                "Either those references form a cycle, or one points at an entity whose insert was withdrawn."
        }
        val anchorColumns = dirtyValues(anchor).keys

        return entities.partition { entity ->
            !isAwaitingRowOfSameTable(entity) && dirtyValues(entity).keys == anchorColumns
        }
    }

    /**
     * Clears this [EntityCache] of all stored data, including any reference mappings.
     *
     * @param flush By default, pending inserts and updates for all cached entities will first be sent to the
     * database. If this is set to `false`, any pending operations will not be flushed and will be removed as well.
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityCacheTests.changeEntityCacheMaxEntitiesToStoreInMiddleOfTransaction
     */
    fun clear(flush: Boolean = true) {
        if (flush) flush()
        data.clear()
        inserts.clear()
        updates.clear()
        staged.releaseAll()
        createdInScope.clear()
        clearReferrersCache()
    }

    /** Clears this [EntityCache] of stored data that maps cached parent entities to their referencing child entities. */
    fun clearReferrersCache() {
        referrers.clear()
    }

    private inner class LimitedHashMap<K, V> : LinkedHashMap<K, V>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
            return size > maxEntitiesToStore
        }
    }

    companion object {
        /**
         * Clears the internal cache of any [created] entity that can be associated
         * with an [ImmutableCachedEntityClass].
         */
        fun invalidateGlobalCaches(created: List<Entity<*>>) {
            created.asSequence().mapNotNull { it.klass as? ImmutableCachedEntityClass<*, *> }.distinct().forEach {
                it.expireCache()
            }
        }
    }
}

/**
 * Sends all pending [Entity] inserts and updates stored in this transaction's [EntityCache] to the database.
 *
 * @return A list of all new entities that were stored as scheduled for insert.
 * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityTests.testInsertChildWithFlush
 */
fun Transaction.flushCache(): List<Entity<*>> {
    with(entityCache) {
        val newEntities = inserts.flatMap { it.value }
        flush()
        return newEntities
    }
}

/**
 * Drops entries from the front of this map until its [size] is at most [maxSize].
 *
 * Extracted from `EntityCache.maxEntitiesToStore`'s setter so the setter reads as intent
 * ("trim each per-table map to the new max") rather than carrying the iterator mechanics inline.
 * Relies on insertion-order iteration of the per-table cache (see `EntityCache.LimitedHashMap`)
 * to evict the oldest entries first.
 */
private fun <K, V> MutableMap<K, V>.trimToFirst(maxSize: Int) {
    val sizeExceed = size - maxSize
    if (sizeExceed <= 0) return
    val iterator = iterator()
    repeat(sizeExceed) {
        iterator.next()
        iterator.remove()
    }
}
