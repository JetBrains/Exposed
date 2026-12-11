package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * A mutable view of the many-to-many relationship between a source entity and its linked target entities.
 *
 * Changes made through [MutableSizedIterable] operations are kept in memory and applied to the
 * intermediate table when the transaction flushes entities.
 */
internal class MutableReferenceCollection<SID : Any, Source : Entity<SID>, ID : Any, Target : Entity<ID>>(
    private val source: Source,
    private val link: InnerTableLink<SID, Source, ID, Target>
) : MutableSizedIterable<Target> {
    private val pendingAdditions = mutableSetOf<EntityID<ID>>()
    private val pendingRemovals = mutableSetOf<EntityID<ID>>()
    private var clearPending = false
    private var flushing = false

    /** The loaded database state of the relationship, re-read on every access to respect cache invalidation. */
    private fun delegate(): SizedIterable<Target> = link.fetchDelegate(source)

    /** The database state of the relationship with all pending changes applied. */
    private fun currentState(): List<Target> {
        if (pendingAdditions.any { it._value == null }) {
            // flushes entities scheduled for insert so their ids can be resolved below
            TransactionManager.current().entityCache.flush()
        }
        if (!hasPendingChanges()) return delegate().toList()

        val current = if (clearPending) emptyList() else delegate().toList()

        // existing items keep their order, newly added items follow
        val result = mutableListOf<Target>()
        if (!clearPending) {
            current.forEach { entity -> if (entity.id !in pendingRemovals) result.add(entity) }
        }
        if (pendingAdditions.isNotEmpty()) {
            val additions = link.target.find { link.target.table.id inList pendingAdditions }.associateBy { it.id }
            pendingAdditions.forEach { id -> additions[id]?.let { result.add(it) } }
        }
        return result
    }

    override fun add(element: Target): Boolean {
        val elementId = element.id
        return if (clearPending) {
            pendingAdditions.add(elementId)
        } else {
            val alreadyPresent = delegate().any { it.id == elementId }
            if (alreadyPresent) {
                // linked already: the add only takes effect by cancelling a pending removal
                pendingRemovals.remove(elementId)
            } else {
                pendingAdditions.add(elementId)
            }
        }
    }

    override fun remove(element: Target): Boolean {
        val elementId = element.id
        return if (clearPending) {
            pendingAdditions.remove(elementId)
        } else {
            val currentlyPresent = delegate().any { it.id == elementId }
            if (currentlyPresent) {
                pendingRemovals.add(elementId)
            } else {
                // not linked: the remove only takes effect by cancelling a pending addition
                pendingAdditions.remove(elementId)
            }
        }
    }

    override fun addAll(elements: Collection<Target>): Boolean {
        var modified = false
        elements.forEach { if (add(it)) modified = true }
        return modified
    }

    override fun removeAll(elements: Collection<Target>): Boolean {
        var modified = false
        elements.forEach { if (remove(it)) modified = true }
        return modified
    }

    override fun clear() {
        clearPending = true
        pendingAdditions.clear()
        pendingRemovals.clear()
    }

    override fun iterator(): Iterator<Target> = currentState().iterator()

    override fun limit(count: Int): SizedIterable<Target> = if (hasPendingChanges()) {
        SizedCollection(currentState().take(count))
    } else {
        delegate().limit(count)
    }

    override fun offset(start: Long): SizedIterable<Target> = if (hasPendingChanges()) {
        if (start >= Int.MAX_VALUE) {
            EmptySizedIterable()
        } else {
            SizedCollection(currentState().drop(start.toInt()))
        }
    } else {
        delegate().offset(start)
    }

    override fun count(): Long = if (hasPendingChanges()) currentState().size.toLong() else delegate().count()

    override fun empty(): Boolean = if (hasPendingChanges()) currentState().isEmpty() else delegate().empty()

    override fun copy(): SizedIterable<Target> = if (hasPendingChanges()) {
        SizedCollection(currentState())
    } else {
        delegate().copy()
    }

    // with no pending changes the operations are forwarded to the delegate, preserving the behaviour
    // of the wrapped collection (locking reads, SQL-level ordering, count without loading elements)

    override fun orderBy(vararg order: Pair<Expression<*>, SortOrder>): SizedIterable<Target> = delegate().orderBy(*order)

    override fun forUpdate(option: ForUpdateOption): SizedIterable<Target> = delegate().forUpdate(option)

    override fun notForUpdate(): SizedIterable<Target> = delegate().notForUpdate()

    /** Whether there are changes that have not been applied to the database yet. */
    internal fun hasPendingChanges(): Boolean =
        clearPending || pendingAdditions.isNotEmpty() || pendingRemovals.isNotEmpty()

    /** Applies the pending changes to the intermediate table and resets the pending state. */
    internal fun flush() {
        if (flushing || !hasPendingChanges()) return
        try {
            flushing = true
            val targetIds = if (clearPending) {
                pendingAdditions.toList()
            } else {
                val currentIds = delegate().mapTo(mutableSetOf()) { it.id }
                currentIds.removeAll(pendingRemovals)
                currentIds.addAll(pendingAdditions)
                currentIds.toList()
            }
            link.applyChanges(source, targetIds)
            clearPending = false
            pendingAdditions.clear()
            pendingRemovals.clear()
        } finally {
            flushing = false
        }
    }
}

/**
 * What a many-to-many relationship declared with `via` gives back: the entities linked to this one through an
 * intermediate table.
 *
 * ```kotlin
 * class Film(id: EntityID<Int>) : IntEntity(id) {
 *     var actors by Actor via FilmActors
 *
 *     companion object : IntEntityClass<Film>(Films)
 * }
 *
 * film.actors = SizedCollection(actor1, actor2) // replaces the rows in FilmActors
 * val cast = film.actors.toList()
 * ```
 *
 * Unlike the other relationships, this property is a `var`: assigning a collection rewrites the links.
 * Inside a transaction the returned collection is also a [MutableSizedIterable], so single links can be
 * added or removed without reassigning the whole collection; the changes are applied to the intermediate
 * table when the transaction flushes entities:
 * `(film.actors as MutableSizedIterable).add(actor)`.
 *
 * @param table The intermediate table containing reference columns to both child and parent entities.
 * @param sourceTable The [IdTable] associated with the source child entity.
 * @param target The [EntityClass] for the target parent entity.
 * @param _sourceColumn The intermediate table's reference column for the child entity class. If left `null`,
 * this will be inferred from the provided intermediate [table] columns.
 * @param _targetColumn The intermediate table's reference column for the parent entity class. If left `null`,
 * this will be inferred from the provided intermediate [table] columns.
 */
@Suppress("UNCHECKED_CAST")
class InnerTableLink<SID : Any, Source : Entity<SID>, ID : Any, Target : Entity<ID>>(
    val table: Table,
    sourceTable: IdTable<SID>,
    val target: EntityClass<ID, Target>,
    _sourceColumn: Column<EntityID<SID>>? = null,
    _targetColumn: Column<EntityID<ID>>? = null,
) : ReadWriteProperty<Source, SizedIterable<Target>> {
    /** The list of columns and their [SortOrder] for ordering referred entities in many-to-many relationship. */
    private val orderByExpressions: MutableList<Pair<Expression<*>, SortOrder>> = mutableListOf()

    init {
        _targetColumn?.let {
            requireNotNull(_sourceColumn) { "Both source and target columns should be specified" }
            require(_targetColumn.referee?.table == target.table) {
                "Column $_targetColumn point to wrong table, expected ${target.table.tableName}"
            }
            require(_targetColumn.table == _sourceColumn.table) {
                "Both source and target columns should be from the same table"
            }
        }
        _sourceColumn?.let {
            requireNotNull(_targetColumn) { "Both source and target columns should be specified" }
            require(_sourceColumn.referee?.table == sourceTable) {
                "Column $_sourceColumn point to wrong table, expected ${sourceTable.tableName}"
            }
        }
    }

    /** The reference identity column for the child entity class. */
    val sourceColumn = _sourceColumn
        ?: table.columns.singleOrNull { it.referee == sourceTable.id } as? Column<EntityID<SID>>
        ?: error("Table does not reference source")

    /** The reference identity column for the parent entity class. */
    val targetColumn = _targetColumn
        ?: table.columns.singleOrNull { it.referee == target.table.id } as? Column<EntityID<ID>>
        ?: error("Table does not reference target")

    private val columnsAndTables by lazy {
        val alreadyInJoin = (target.dependsOnTables as? Join)?.alreadyInJoin(table) ?: false
        val entityTables =
            if (alreadyInJoin) target.dependsOnTables else target.dependsOnTables.join(table, JoinType.INNER, target.table.id, targetColumn)

        val columns = (target.dependsOnColumns + (if (!alreadyInJoin) table.columns else emptyList()) - sourceColumn).distinct() + sourceColumn

        columns to entityTables
    }

    override operator fun getValue(o: Source, unused: KProperty<*>): SizedIterable<Target> {
        if (o.id._value == null && !o.isNewEntity()) return emptySized()
        val transaction = TransactionManager.currentOrNull()
            ?: return o.getReferenceFromCache(sourceColumn)

        return transaction.entityCache.mutableLinks.getOrPut(sourceColumn) { HashMap() }.getOrPut(o.id) {
            MutableReferenceCollection(o, this)
        } as SizedIterable<Target>
    }

    /**
     * The current database state of the relationship, read through the transaction's referrers cache.
     */
    internal fun fetchDelegate(o: Source): SizedIterable<Target> {
        val (columns, entityTables) = columnsAndTables

        val query = {
            target.wrapRows(
                @Suppress("SpreadOperator")
                entityTables.select(columns)
                    .where { sourceColumn eq o.id }
                    .orderBy(*orderByExpressions.toTypedArray())
            )
        }
        return TransactionManager.current().entityCache.getOrPutReferrers(o.id, sourceColumn, query).also {
            o.storeReferenceInCache(sourceColumn, it)
        }
    }

    override fun setValue(o: Source, unused: KProperty<*>, value: SizedIterable<Target>) {
        val entityCache = TransactionManager.current().entityCache
        if (entityCache.isEntityInInitializationState(o)) {
            entityCache.pendingInitializationLambdas.getOrPut(o) { arrayListOf() }.add {
                setReference(it as Source, value)
            }
        } else {
            setReference(o, value)
        }
    }

    private fun setReference(o: Source, value: SizedIterable<Target>) {
        // the whole relationship is rewritten, so any pending changes are superseded; the mutable
        // collection must be unregistered first to not re-apply its pending state inside applyChanges
        TransactionManager.current().entityCache.mutableLinks[sourceColumn]?.remove(o.id)
        applyChanges(o, value.map { it.id })
    }

    /**
     * Rewrites the rows of the intermediate table so that the target entities linked to [o] are exactly
     * those in [targetIds], and registers the change events for the source and target entities.
     */
    internal fun applyChanges(o: Source, targetIds: List<EntityID<ID>>) {
        val tx = TransactionManager.current()
        val entityCache = tx.entityCache
        entityCache.flush()
        val oldValue = fetchDelegate(o)
        val existingIds = oldValue.map { it.id }.toSet()
        entityCache.referrers[sourceColumn]?.remove(o.id)

        executeAsPartOfEntityLifecycle {
            table.deleteWhere { (sourceColumn eq o.id) and (targetColumn notInList targetIds) }
            table.batchInsert(targetIds.filter { it !in existingIds }, shouldReturnGeneratedValues = false) { targetId ->
                this[sourceColumn] = o.id
                this[targetColumn] = targetId
            }
        }

        // current entity updated
        tx.registerChange(o.klass, o.id, EntityChangeType.Updated)

        // linked entities updated
        (existingIds + targetIds).forEach {
            tx.registerChange(target, it, EntityChangeType.Updated)
        }
    }

    /** Modifies this reference to sort entities based on multiple columns as specified in [order]. **/
    infix fun orderBy(order: List<Pair<Expression<*>, SortOrder>>) = this.also {
        orderByExpressions.addAll(order)
    }

    /** Modifies this reference to sort entities according to the specified [order]. **/
    infix fun orderBy(order: Pair<Expression<*>, SortOrder>) = orderBy(listOf(order))

    /** Modifies this reference to sort entities by a column specified in [expression] using ascending order. **/
    infix fun orderBy(expression: Expression<*>) = orderBy(listOf(expression to SortOrder.ASC))
}
