package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.dao.exceptions.EntityNotFoundException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.atomic.AtomicInteger
import kotlin.properties.Delegates
import kotlin.reflect.KProperty

/**
 * Class responsible for enabling [Entity] field transformations, which may be useful when advanced database
 * type conversions are necessary for entity mappings.
 */
open class EntityFieldWithTransform<Unwrapped, Wrapped>(
    /** The original column that will be transformed */
    val column: Column<Unwrapped>,
    /** Instance of [ColumnTransformer] with the transformation logic */
    private val transformer: ColumnTransformer<Unwrapped, Wrapped>,
    /**
     * The function used to convert a transformed value to a value that can be stored in the original column type.
     * Whether the original and transformed values should be cached to avoid multiple conversion calls.
     */
    protected val cacheResult: Boolean = false
) : ColumnTransformer<Unwrapped, Wrapped> {
    private var cache: Pair<Unwrapped, Wrapped>? = null

    override fun unwrap(value: Wrapped): Unwrapped {
        return transformer.unwrap(value)
    }

    /** The function used to transform a value stored in the original column type. */
    override fun wrap(value: Unwrapped): Wrapped {
        return if (cacheResult) {
            val localCache = cache
            if (localCache != null && localCache.first == value) {
                localCache.second
            } else {
                transformer.wrap(value).also { cache = value to it }
            }
        } else {
            transformer.wrap(value)
        }
    }
}

/**
 * A row of [EntityClass.table], with the columns it should expose declared as delegated properties.
 *
 * Subclass one of the typed variants — [IntEntity], [LongEntity], [UuidEntity], [CompositeEntity] — and
 * give the class a companion object of the matching [EntityClass]:
 *
 * ```kotlin
 * class Film(id: EntityID<Int>) : IntEntity(id) {
 *     var title by Films.title
 *     var director by Director referencedOn Films.director
 *
 *     companion object : IntEntityClass<Film>(Films)
 * }
 * ```
 *
 * A write to such a property is staged in the current transaction's [EntityCache] until the entity is flushed: by
 * [flush], by the next statement in the transaction that touches the same table, or by the commit. Values a
 * transaction has sent but not committed stay in its cache too, so a rollback leaves the entity as it was before.
 *
 * @param id The unique stored identity value for the mapped record.
 */
open class Entity<ID : Any>(val id: EntityID<ID>) {
    /** The associated [EntityClass] that manages this [Entity] instance. */
    var klass: EntityClass<ID, Entity<ID>> by Delegates.notNull()
        internal set

    /** The [Database] associated with the record mapped to this [Entity] instance. */
    var db: Database by Delegates.notNull()
        internal set

    /**
     * The column values assigned to this [Entity] instance in the current transaction that have not been sent to
     * the database yet.
     *
     * The map is held by the current transaction's [EntityCache]: once the values are flushed they move out of it,
     * and a rollback drops them. Outside a transaction the map is empty and detached.
     */
    val writeValues: LinkedHashMap<Column<Any?>, Any?>
        get() = TransactionManager.currentOrNull()?.entityCache?.writableDirtyValues(this) ?: LinkedHashMap()

    @Suppress("VariableNaming")
    var _readValues: ResultRow? = null

    /**
     * The final column-value mapping for this [Entity] instance after being flushed and retrieved from the database:
     * its committed values, overlaid with the ones the current transaction has flushed but not committed yet.
     */
    val readValues: ResultRow
        get() {
            val committed = committedValues
            val flushed = if (stagedScopeCount.get() == 0) {
                emptyMap()
            } else {
                TransactionManager.currentOrNull()?.entityCache?.flushedValues(this).orEmpty()
            }
            if (flushed.isEmpty()) return committed

            val merged = LinkedHashMap<Expression<*>, Any?>()
            committed.fieldIndex.keys.forEach { merged[it] = committed.getOrNull(it) }
            merged.putAll(flushed)
            return ResultRow.createAndFillValues(unwrapColumnValues(merged))
        }

    private val committedValues: ResultRow
        get() = _readValues ?: run {
            val table = klass.table
            _readValues = klass.searchQuery(table.id eq id).firstOrNull()
                ?: table.selectAll().where { table.id eq id }.first()
            _readValues!!
        }

    internal fun stageWrite(column: Column<Any?>, value: Any?) {
        TransactionManager.current().entityCache.stageWrite(this, column, value)
    }

    internal fun updateByCommittedValues(values: Map<Column<Any?>, Any?>) {
        // Nothing loaded yet: the next read fetches the committed row, which already holds these values.
        val committed = _readValues ?: return
        if (values.keys.all { it in committed.fieldIndex }) {
            for ((column, value) in unwrapColumnValues(values)) {
                committed[column] = value
            }
        } else {
            val merged = LinkedHashMap<Expression<*>, Any?>()
            committed.fieldIndex.keys.forEach { merged[it] = committed.getOrNull(it) }
            merged.putAll(values)
            _readValues = ResultRow.createAndFillValues(unwrapColumnValues(merged))
        }
        dropIncompleteReadValues()
    }

    private fun dropIncompleteReadValues() {
        val committed = _readValues ?: return
        if (klass.dependsOnColumns.any { it.table == klass.table && !committed.hasValue(it) }) {
            _readValues = null
        }
    }

    /** How many cache scopes hold staged values for this entity. A stale, too-high count only costs a lookup. */
    internal val stagedScopeCount = AtomicInteger(0)

    internal var stagedMemo: StagedMemo? = null

    internal fun stagedValueOrNone(column: Column<Any?>): Any? {
        val stagingScopes = stagedScopeCount.get()
        if (stagingScopes == 0) return NoStagedValue

        val current = TransactionManager.currentOrNull() ?: return NoStagedValue

        val memo = stagedMemo
        if (stagingScopes == 1 && memo != null && memo.owner === current) {
            return memo.values.valueOrNone(column)
        }

        return current.entityCache.stagedValue(this, column)
    }

    internal fun hasUnissuedWrites(): Boolean =
        TransactionManager.currentOrNull()?.entityCache?.dirtyValues(this)?.isNotEmpty() == true

    private val referenceCache by lazy { HashMap<Column<*>, Any?>() }

    /**
     * Cache for lazy-loaded field values.
     */
    private val lazyFieldCache by lazy { HashMap<Column<*>, Any?>() }

    /**
     * Checks if a lazy field value is cached.
     *
     * @param column The column to check
     * @return `true` if the value is cached, `false` otherwise
     * @suppress
     */
    @InternalApi
    fun isLazyFieldCached(column: Column<*>): Boolean = column in lazyFieldCache

    /**
     * Gets a cached lazy field value, or null if not yet loaded.
     *
     * @param column The column to get the cached value for
     * @return The cached value, or null if not cached
     * @suppress
     */
    @InternalApi
    fun getLazyFieldValue(column: Column<*>): Any? = lazyFieldCache[column]

    /**
     * Stores a lazy field value in the cache.
     *
     * Lazy field values are always cached (regardless of keepLoadedReferencesOutOfTransaction config)
     * to avoid redundant queries within the same transaction and across transactions.
     * Use [refresh] to clear the cache and reload fresh values.
     *
     * @param column The column to cache the value for
     * @param value The value to cache
     * @suppress
     */
    @InternalApi
    fun storeLazyFieldValue(column: Column<*>, value: Any?) {
        lazyFieldCache[column] = value
    }

    internal fun isNewEntity(cache: EntityCache = TransactionManager.current().entityCache): Boolean {
        return cache.inserts[klass.table]?.contains(this) ?: false
    }

    /**
     * Whether this entity maps to a row that already exists in the database of the provided [transaction].
     *
     * The result is `false` for an entity that belongs to a different [Database], that has not been assigned an
     * id value, that is scheduled for insert, or that is still running its initialization block and so has not
     * been scheduled yet.
     */
    internal fun isPersistedIn(transaction: Transaction, cache: EntityCache): Boolean {
        if (transaction.db != db || id._value == null) return false
        return !cache.isScheduledForInsert(this) && !cache.isEntityInInitializationState(this)
    }

    /**
     * Updates the fields of this [Entity] instance with values retrieved from the database.
     * Override this function to refresh some additional state, if any.
     *
     * @param flush Whether pending entity changes should be flushed prior to updating.
     * @throws EntityNotFoundException If the entity no longer exists in the database.
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityTests.testNewWithIdAndRefresh
     */
    open fun refresh(flush: Boolean = false) {
        val transaction = TransactionManager.current()
        val cache = transaction.entityCache
        val isNewEntity = isNewEntity()
        when {
            isNewEntity && flush -> cache.flushInserts(klass.table)
            flush -> flush()
            isNewEntity -> throw EntityNotFoundException(this.id, this.klass)
            else -> cache.discardDirty(this)
        }

        klass.removeFromCache(this)
        val reloaded = klass[id]
        cache.store(this)
        if (!cache.stageFreshRow(this, reloaded.committedValues)) {
            _readValues = reloaded.committedValues
        }
        db = transaction.db
        lazyFieldCache.clear()
    }

    internal fun <T> getReferenceFromCache(ref: Column<*>): T {
        return referenceCache[ref] as T
    }

    internal fun hasInReferenceCache(ref: Column<*>): Boolean {
        return ref in referenceCache
    }

    internal fun storeReferenceInCache(ref: Column<*>, value: Any?) {
        if (db.config.keepLoadedReferencesOutOfTransaction) {
            referenceCache[ref] = value
        }
    }

    @Suppress("UNCHECKED_CAST")
    operator fun <REF : Any, RID : Any, T : Entity<RID>> Reference<REF, RID, T>.getValue(
        o: Entity<ID>,
        desc: KProperty<*>
    ): T {
        val outOfTransaction = TransactionManager.currentOrNull() == null
        if (outOfTransaction && reference in referenceCache) return getReferenceFromCache(reference)
        return executeAsPartOfEntityLifecycle {
            val isSingleIdReference = hasSingleReferenceWithReferee(allReferences)
            val refValue = if (isSingleIdReference) {
                reference.getValue(o, desc)
            } else {
                getCompositeID {
                    allReferences.map { (child, parent) -> parent to child.getValue(o, desc) }
                }
            }
            when (refValue) {
                is EntityID<*> if reference.referee<REF>() == factory.table.id -> {
                    factory.findById(refValue.value as RID).also {
                        storeReferenceInCache(reference, it)
                    }
                }
                is CompositeID if allReferencesMatch(allReferences, factory.table) -> {
                    factory.findById(refValue as RID).also {
                        storeReferenceInCache(reference, it)
                    }
                }
                else -> {
                    val castReferee = reference.referee<REF>()!!
                    val baseReferee = (castReferee.columnType as? EntityIDColumnType<REF>)?.idColumn ?: castReferee
                    factory.findWithCacheCondition({
                        if (isSingleIdReference) {
                            reference.referee!!.getValue(this, desc) == refValue
                        } else {
                            allReferences.all {
                                it.value.getValue(this, desc) == (refValue as CompositeID)[it.key as Column<EntityID<Any>>]
                            }
                        }
                    }) {
                        baseReferee eq (refValue as REF)
                    }.singleOrNull()?.also {
                        storeReferenceInCache(reference, it)
                    }
                }
            } ?: error("Cannot find ${factory.table.tableName} WHERE id=$refValue")
        }
    }

    operator fun <REF : Any, RID : Any, T : Entity<RID>> Reference<REF, RID, T>.setValue(
        o: Entity<ID>,
        desc: KProperty<*>,
        value: T
    ) {
        if (db != value.db) error("Can't link entities from different databases.")
        value.id.value // flush before creating reference on it
        allReferences.forEach { (childColumn, parentColumn) ->
            val refValue = value.run { parentColumn.getValue(this, desc) }
            if (childColumn == reference) storeReferenceInCache(reference, value)
            (childColumn as Column<Any?>).setValue(o, desc, refValue)
        }
    }

    @Suppress("UNCHECKED_CAST")
    operator fun <REF : Any, RID : Any, T : Entity<RID>> OptionalReference<REF, RID, T>.getValue(
        o: Entity<ID>,
        desc: KProperty<*>
    ): T? {
        val outOfTransaction = TransactionManager.currentOrNull() == null
        if (outOfTransaction && reference in referenceCache) return getReferenceFromCache(reference)
        return executeAsPartOfEntityLifecycle {
            val isSingleIdReference = hasSingleReferenceWithReferee(allReferences)
            val refValue = if (isSingleIdReference) {
                reference.getValue(o, desc)
            } else {
                val childValues = allReferences.map { (child, parent) ->
                    parent to child.getValue(o, desc)
                }
                if (childValues.any { it.second == null }) null else getCompositeID { childValues }
            }
            when (refValue) {
                null -> null
                is EntityID<*> if reference.referee<REF>() == factory.table.id -> {
                    factory.findById(refValue.value as RID).also {
                        storeReferenceInCache(reference, it)
                    }
                }
                is CompositeID if allReferencesMatch(allReferences, factory.table) -> {
                    factory.findById(refValue as RID).also {
                        storeReferenceInCache(reference, it)
                    }
                }
                else -> {
                    factory.findWithCacheCondition({
                        if (isSingleIdReference) {
                            reference.referee!!.getValue(this, desc) == refValue
                        } else {
                            allReferences.all {
                                it.value.getValue(this, desc) == (refValue as CompositeID)[it.key as Column<EntityID<Any>>]
                            }
                        }
                    }) {
                        reference.referee<REF>()!! eq (refValue as REF)
                    }.singleOrNull().also {
                        storeReferenceInCache(reference, it)
                    }
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    operator fun <REF : Any, RID : Any, T : Entity<RID>> OptionalReference<REF, RID, T>.setValue(
        o: Entity<ID>,
        desc: KProperty<*>,
        value: T?
    ) {
        if (value != null && db != value.db) error("Can't link entities from different databases.")
        value?.id?.value // flush before creating reference on it
        allReferences.forEach { (childColumn, parentColumn) ->
            val refValue = value?.run { parentColumn.getValue(this, desc) }
            if (childColumn == reference) storeReferenceInCache(reference, value)
            (childColumn as Column<Any?>).setValue(o, desc, refValue)
        }
    }

    operator fun <T> Column<T>.getValue(o: Entity<ID>, desc: KProperty<*>): T = lookup()

    operator fun <T> CompositeColumn<T>.getValue(o: Entity<ID>, desc: KProperty<*>): T {
        val values = this.getRealColumns().associateWith { it.lookup() }
        return this.restoreValueFromParts(values)
    }

    /**
     * Checks if this column has been assigned a value retrieved from the database, then calls the [found] block
     * with this value as its argument, and returns its result.
     *
     * If a column-value mapping has not been retrieved, the result of calling the [notFound] block is returned instead.
     */
    fun <T, R : Any> Column<T>.lookupInReadValues(found: (T?) -> R?, notFound: () -> R?): R? =
        if (_readValues?.hasValue(this) == true) {
            found(readValues[this])
        } else {
            notFound()
        }

    /**
     * Returns the value assigned to this column mapping.
     *
     * Depending on the state of this [Entity] instance, the value returned may be the initial property assignment,
     * this column's default value, or the value retrieved from the database.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> Column<T>.lookup(): T {
        val staged = stagedValueOrNone(this as Column<Any?>)
        if (staged !== NoStagedValue) return staged as T

        return when {
            id._value == null && _readValues?.hasValue(this)?.not() ?: true -> {
                when {
                    isDatabaseGenerated() -> {
                        flush()
                        // The generated value comes back with the insert, staged as flushed until the commit.
                        val generated = stagedValueOrNone(this)
                        (if (generated !== NoStagedValue) generated else committedValues[this]!!) as T
                    }
                    else -> defaultValueFun?.invoke() as T
                }
            }
            columnType.nullable -> committedValues[this]
            else -> committedValues[this]!!
        }
    }

    @Suppress("UNCHECKED_CAST")
    operator fun <T> Column<T>.setValue(o: Entity<ID>, desc: KProperty<*>, value: T) {
        klass.invalidateEntityInCache(o)
        val transaction = TransactionManager.current()
        val entityCache = transaction.entityCache
        val column = this as Column<Any?>

        val alreadyDirty = entityCache.isDirty(o, column)
        val currentValue = if (alreadyDirty) {
            null
        } else {
            val staged = entityCache.stagedValue(o, column)
            if (staged === NoStagedValue) _readValues?.getOrNull(this) else staged
        }

        if (alreadyDirty || currentValue != value) {
            if (referee != null && value is EntityID<*> && value.table == referee!!.table) value.value // flush

            val valueTypeMismatch = value is EntityID<*> && value.table is CompositeIdTable && this.columnType !is EntityIDColumnType<*>
            entityCache.stageWrite(o, column, if (valueTypeMismatch) (value as EntityID<*>)._value else value)
            if (o.isPersistedIn(transaction, entityCache)) {
                entityCache.scheduleUpdate(klass, o)
            }
        }
    }

    operator fun <T> CompositeColumn<T>.setValue(o: Entity<ID>, desc: KProperty<*>, value: T) {
        with(o) {
            this@setValue.getRealColumnsWithValues(value).forEach {
                (it.key as Column<Any?>).setValue(o, desc, it.value)
            }
        }
    }

    operator fun <Unwrapped, Wrapped> EntityFieldWithTransform<Unwrapped, Wrapped>.getValue(o: Entity<ID>, desc: KProperty<*>): Wrapped =
        wrap(column.getValue(o, desc))

    operator fun <Unwrapped, Wrapped> EntityFieldWithTransform<Unwrapped, Wrapped>.setValue(o: Entity<ID>, desc: KProperty<*>, value: Wrapped) {
        column.setValue(o, desc, unwrap(value))
    }

    /**
     * Registers a reference as a field of the child entity class, which returns a parent object of this [EntityClass],
     * for use in many-to-many relations.
     *
     * The reference should have been defined by the creation of a column using `reference()` on an intermediate table.
     *
     * @param table The intermediate table containing reference columns to both child and parent objects.
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityHookTestData.User
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityHookTestData.City
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityHookTestData.UsersToCities
     */
    infix fun <TID : Any, Target : Entity<TID>> EntityClass<TID, Target>.via(
        table: Table
    ): InnerTableLink<ID, Entity<ID>, TID, Target> =
        InnerTableLink(table, this@Entity.id.table, this@via)

    /**
     * Registers a reference as a field of the child entity class, which returns a parent object of this [EntityClass],
     * for use in many-to-many relations.
     *
     * The reference should have been defined by the creation of a column using `reference()` on an intermediate table.
     *
     * @param sourceColumn The intermediate table's reference column for the child entity class.
     * @param targetColumn The intermediate table's reference column for the parent entity class.
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.ViaTests.NodesTable
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.ViaTests.Node
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.ViaTests.NodeToNodes
     */
    fun <TID : Any, Target : Entity<TID>> EntityClass<TID, Target>.via(
        sourceColumn: Column<EntityID<ID>>,
        targetColumn: Column<EntityID<TID>>
    ) = InnerTableLink(sourceColumn.table, this@Entity.id.table, this@via, sourceColumn, targetColumn)

    /**
     * Deletes this [Entity] instance, both from the cache and from the database.
     *
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityTests.testErrorOnSetToDeletedEntity
     */
    open fun delete() {
        val table = klass.table
        // Capture reference to the field
        val entityId = this.id

        if (!isNewEntity()) {
            TransactionManager.current().registerChange(klass, entityId, EntityChangeType.Removed)
            executeAsPartOfEntityLifecycle {
                table.deleteWhere { table.id eq entityId }
            }
        }
        TransactionManager.current().entityCache.forget(this)
        klass.removeFromCache(this)
    }

    /**
     * Sends all cached inserts and updates for this [Entity] instance to the database.
     *
     * @param batch The [EntityBatchUpdate] instance that should be used to perform a batch update operation
     * for multiple entities. If left `null`, a single update operation will be executed for this entity only.
     * @return `false` if no cached inserts or updates were sent to the database; `true`, otherwise.
     * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityHookTest.testCallingFlushNotifiesEntityHookSubscribers
     */
    open fun flush(batch: EntityBatchUpdate? = null): Boolean {
        val entityCache = TransactionManager.current().entityCache
        if (isNewEntity(entityCache)) {
            entityCache.flushInserts(this.klass.table)
            return true
        }

        val pending = entityCache.dirtyValues(this).toMap()
        if (pending.isEmpty()) return false

        // Store values before update to prevent flush inside UpdateStatement
        storeWrittenValues()

        if (batch == null) {
            val table = klass.table
            // In case of batch all changes will be registered after all entities flushed
            TransactionManager.current().registerChange(klass, id, EntityChangeType.Updated)
            executeAsPartOfEntityLifecycle {
                table.update({ table.id eq id }) {
                    for ((c, v) in pending) {
                        it[c] = v
                    }
                }
            }
        } else {
            batch.addBatch(this)
            for ((c, v) in pending) {
                batch[c] = v
            }
        }

        return true
    }

    /**
     * Marks the values in [writeValues] as sent to the database, which moves them to the values the current
     * transaction has flushed but not committed. They become part of [readValues] at once, and of the committed
     * snapshot when the transaction commits.
     */
    fun storeWrittenValues() {
        TransactionManager.currentOrNull()?.entityCache?.markFlushed(this)
        // A new entity's snapshot only holds client-side defaults. Without the rest of its row it is reloaded on read.
        val committed = _readValues ?: return
        if (id._value != null && klass.dependsOnColumns.any { it.table == klass.table && !committed.hasValue(it) && !isStaged(it) }) {
            _readValues = null
        }
    }

    private fun isStaged(column: Column<*>): Boolean = stagedValueOrNone(column as Column<Any?>) !== NoStagedValue

    /**
     * Stages a [value] for a [table] `id` column in the current transaction's [EntityCache].
     * If the `id` column wraps a composite value, each non-null component value is stored for its component column.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun writeIdColumnValue(table: IdTable<*>, value: EntityID<*>) {
        (value._value as? CompositeID)?.let { id ->
            writeCompositeIdColumnValue(table, id)
            value._value = null
        } ?: run {
            stageWrite(table.id as Column<Any?>, value)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun writeCompositeIdColumnValue(table: IdTable<*>, id: CompositeID) {
        table.idColumns.forEach { column ->
            val wrappedIdColumnType = (column.columnType as EntityIDColumnType<*>).idColumn.columnType
            if (wrappedIdColumnType !is AutoIncColumnType<*> && column.defaultValueFun == null && column !in id) {
                error("Required column $column is not set to composite id")
            }
            if (column in id) { // so we skip autoincrement columns and autogenerated columns
                id[column as Column<EntityID<Any>>]?.let {
                    stageWrite(column as Column<Any?>, it)
                }
            }
        }
    }

    /**
     * Marks this column as lazy-loaded in DAO entities.
     *
     * Lazy-loaded columns are excluded from the default entity query and loaded on-demand when first accessed.
     * This is useful for optimizing performance for large BLOB or TEXT columns and rarely accessed data.
     *
     * The column is registered in a global registry organized by table, allowing [EntityClass] to efficiently
     * exclude lazy columns from queries for each specific table.
     *
     * @return A [LazyEntityField] wrapper that handles lazy loading behavior
     *
     * @sample
     * ```kotlin
     * object Articles : IntIdTable("articles") {
     *     val title = varchar("title", 200)
     *     val summary = text("summary")
     *     val content = text("content")        // Large text column
     *     val rawData = blob("raw_data")       // Large binary column
     * }
     *
     * class Article(id: EntityID<Int>) : IntEntity(id) {
     *     companion object : IntEntityClass<Article>(Articles)
     *
     *     var title by Articles.title
     *     var summary by Articles.summary
     *     var content by Articles.content.lazy()  // Loaded on-demand
     *     var rawData by Articles.rawData.lazy()  // Loaded on-demand
     * }
     *
     * // Usage
     * transaction {
     *     val article = Article.findById(1)!!
     *     // SELECT id, title, summary FROM articles WHERE id = 1
     *
     *     println(article.title)    // No extra query
     *     println(article.summary)  // No extra query
     *
     *     println(article.content)  // SELECT content FROM articles WHERE id = 1
     *     println(article.content)  // Cached - no query
     * }
     * ```
     */
    fun <T> Column<T>.lazy(): LazyEntityField<T> {
        LazyEntityField.lazyColumns.getOrPut(this.table) { mutableSetOf() }.add(this)
        return LazyEntityField(this)
    }
}
