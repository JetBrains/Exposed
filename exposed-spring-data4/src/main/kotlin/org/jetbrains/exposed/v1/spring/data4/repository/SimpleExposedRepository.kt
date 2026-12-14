package org.jetbrains.exposed.v1.spring.data4.repository

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.spring.data4.ExposedCrudRepository
import org.jetbrains.exposed.v1.spring.data4.mapping.AggregateWriter
import org.jetbrains.exposed.v1.spring.data4.mapping.IN_LIST_CHUNK_SIZE
import org.jetbrains.exposed.v1.spring.data4.mapping.ProjectionResolver
import org.jetbrains.exposed.v1.spring.data4.mapping.unwrapEntityId
import org.jetbrains.exposed.v1.spring.data4.query.SortedSource
import org.springframework.dao.IncorrectUpdateSemanticsDataAccessException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Persistable
import org.springframework.data.domain.Sort
import org.springframework.data.repository.core.EntityInformation
import org.springframework.data.support.PageableExecutionUtils
import org.springframework.transaction.annotation.Transactional
import java.util.*

@Suppress("UNCHECKED_CAST")
@Transactional(readOnly = true)
internal open class SimpleExposedRepository<T : Any, ID : Any>(
    private val entityInformation: EntityInformation<T, ID>,
    private val projectionResolver: ProjectionResolver<T, ID>,
) : ExposedCrudRepository<T, ID> {
    private val metadata = projectionResolver.metadata
    private val table = metadata.table
    private val entityConverter = projectionResolver.entityConverter
    private val lifecycle = projectionResolver.lifecycle

    // created with the repository, so an entity that can't be written fails at repository creation
    private val writer = projectionResolver.writer

    private val versionColumn: Column<Any?>? = metadata.versionColumn
    private val databaseGeneratedColumns = table.columns.filter {
        it != table.id && (it.defaultValueInDb() != null || it.isDatabaseGenerated())
    }
    private val idIsPrimitive: Boolean = metadata.persistentEntity
        .getPersistentProperty(metadata.idProperty)
        ?.type
        ?.isPrimitive == true

    /**
     * New entities are inserted with one batch insert per shape (with or without an assigned id), existing ones are updated
     * one by one (each update needs its own row count for the checks). Returned statement values are used to build the result;
     * rows are read back only when the table has database-generated columns the driver doesn't return or a new
     * [Persistable] entity's transient newness state must be reset.
     *
     * The `BeforeConvert` and `BeforeSave` callbacks run for each entity before any statement, the `AfterSave` callbacks
     * for each saved row after all statements, both in the order of [entities].
     *
     * Referenced entities (e.g. `customer: Customer`) and the elements of many-to-many collections are not saved, only their key
     * is stored. Owned to-many rows and the rows of join tables are saved after the row of their entity, see [AggregateWriter].
     */
    @Transactional
    override fun <S : T> saveAll(entities: Iterable<S>): List<S> {
        val passed = entities.toList()
        if (passed.isEmpty()) return emptyList()

        val isNew = passed.map(entityInformation::isNew)
        val toSave = passed.map(::prepareSave)
        val savedRows = MutableList<SavedRow<ID>?>(toSave.size) { null }
        val (newIndices, existingIndices) = toSave.indices.partition { isNew[it] }
        newIndices.groupBy { idForInsert(toSave[it]) != null }.values.forEach { indices ->
            insertRows(indices.map(toSave::get)).forEachIndexed { i, savedRow -> savedRows[indices[i]] = savedRow }
        }
        existingIndices.forEach { index ->
            savedRows[index] = SavedRow(updateRow(toSave[index]), null)
        }
        val resultById = LinkedHashMap<ID, T>()
        savedRows.forEachIndexed { index, savedRow ->
            val row = checkNotNull(savedRow)
            val savedEntity = persistedEntity(toSave[index], row, isNew[index])
            resultById[row.id] = saveOwnedRows(savedEntity, row.id, isNew[index])
        }
        val readBackIds = savedRows.mapIndexedNotNull { index, savedRow ->
            savedRow?.takeIf { requiresReadBack(toSave[index], isNew[index], it) }?.id
        }.distinct()
        val readBackRows = if (readBackIds.isEmpty()) emptyMap() else findRowsWithoutAfterConvert(readBackIds)
        return savedRows.map { savedRow ->
            val id = checkNotNull(savedRow).id
            val entity = readBackRows[id] ?: checkNotNull(resultById[id])
            lifecycle.afterSave(entity) as S
        }
    }

    @Transactional
    override fun <S : T> save(entity: S): S {
        val isNew = entityInformation.isNew(entity)
        val toSave = prepareSave(entity)
        val savedRow = if (isNew) insertRow(toSave) else SavedRow(updateRow(toSave), null)
        val savedEntity = saveOwnedRows(persistedEntity(toSave, savedRow, isNew), savedRow.id, isNew)
        val result = if (requiresReadBack(savedEntity, isNew, savedRow)) {
            findRowWithoutAfterConvert(savedRow.id)
                ?: error("Saved row with id ${savedRow.id} not found in table ${table.tableName}")
        } else {
            savedEntity
        }
        return lifecycle.afterSave(result) as S
    }

    private fun prepareSave(entity: T): T = lifecycle.beforeSave(lifecycle.beforeConvert(entity)).also(writer::requireSavedElements)

    @Suppress("UNCHECKED_CAST")
    private fun saveOwnedRows(entity: T, id: ID, isNew: Boolean): T =
        writer.syncCollections(entity, isNew) { column -> if (column == table.id) id else null } as T

    override fun findAll(): List<T> = table
        .selectAll()
        .toEntities()

    override fun findAll(sort: Sort): List<T> = sorted(sort).toEntities()

    override fun findAll(pageable: Pageable): Page<T> {
        val query = sorted(pageable.sort)
        if (pageable.isPaged) query.limit(pageable.pageSize).offset(pageable.offset)
        return PageableExecutionUtils.getPage(query.toEntities(), pageable) { count() }
    }

    /** All rows ordered by [sort], which may go through referenced tables (see [SortedSource]). */
    private fun sorted(sort: Sort): Query = SortedSource(table, projectionResolver.paths, sort).select(table.columns)

    override fun findAllById(ids: Iterable<ID>): List<T> =
        ids.distinct().chunked(IN_LIST_CHUNK_SIZE).flatMap { chunk ->
            table.selectAll().where { table.id inList chunk }.toEntities()
        }

    override fun findById(id: ID): Optional<T> = Optional.ofNullable(findRow(id))

    override fun existsById(id: ID): Boolean = !table
        .select(table.id)
        .where { table.id eq id }
        .empty()

    override fun count(): Long = table
        .selectAll()
        .count()

    // deletes only rows of the table: the rows referencing them follow the ON DELETE rule of their foreign key
    @Transactional
    override fun deleteById(id: ID) {
        table.deleteWhere { table.id eq id }
    }

    @Transactional
    override fun delete(entity: T) {
        val toDelete = lifecycle.beforeDelete(entity)
        deleteRow(toDelete)
        lifecycle.afterDelete(toDelete)
    }

    private fun deleteRow(entity: T) {
        val id = entityInformation.getRequiredId(entity)
        if (versionColumn == null) return deleteById(id)

        val deleted = table.deleteWhere { matchesIdAndVersion(id, entity, versionColumn) }
        if (deleted == 0) throw OptimisticLockingFailureException(versionConflict(id, entity))
    }

    @Transactional
    override fun deleteAllById(ids: Iterable<ID>) {
        ids.distinct().chunked(IN_LIST_CHUNK_SIZE).forEach { chunk ->
            table.deleteWhere { table.id inList chunk }
        }
    }

    @Transactional
    override fun deleteAll(entities: Iterable<T>) {
        val toDelete = entities.map(lifecycle::beforeDelete)
        if (versionColumn != null) toDelete.forEach(::deleteRow) else deleteAllById(toDelete.map(entityInformation::getRequiredId))
        toDelete.forEach { lifecycle.afterDelete(it) }
    }

    @Transactional
    override fun deleteAll() {
        table.deleteAll()
    }

    private fun insertRow(entity: T): SavedRow<ID> {
        val statement = table.insert { writeInsert(it, entity) }
        return SavedRow(statement[table.id].value, statement.resultedValues?.firstOrNull())
    }

    private fun insertRows(entities: List<T>): List<SavedRow<ID>> {
        if (entities.size == 1) return listOf(insertRow(entities.single()))
        val rows = table.batchInsert(entities, shouldReturnGeneratedValues = true) { writeInsert(this, it) }
        check(rows.size == entities.size) { "Batch insert into ${table.tableName} returned ${rows.size} rows for ${entities.size} entities" }
        return rows.map { SavedRow(it[table.id].value, it) }
    }

    private fun requiresReadBack(entity: T, isNew: Boolean, savedRow: SavedRow<ID>): Boolean {
        if (isNew && entity is Persistable<*>) return true
        if (databaseGeneratedColumns.isEmpty()) return false
        return savedRow.returnedValues == null ||
            databaseGeneratedColumns.any { it !in savedRow.returnedValues.fieldIndex } ||
            !currentDialect.supportsGeneratedKeysRetrieval ||
            currentDialect.supportsOnlyIdentifiersInGeneratedKeys
    }

    private fun persistedEntity(entity: T, savedRow: SavedRow<ID>, isNew: Boolean): T {
        var result = metadata.withValue(entity, metadata.idProperty, savedRow.id)
        metadata.versionProperty?.let { property ->
            val version = if (isNew) metadata.initialVersion() else metadata.nextVersion(checkNotNull(metadata.versionOf(entity)))
            result = metadata.withValue(result, property, version)
        }
        savedRow.returnedValues?.let { row ->
            metadata.mappedProperties.forEach { (property, column) ->
                if (column in databaseGeneratedColumns && row.fieldIndex.containsKey(column)) {
                    result = metadata.withValue(result, property, row[column].unwrapEntityId())
                }
            }
        }
        return result
    }

    private fun writeInsert(statement: UpdateBuilder<*>, entity: T) {
        projectionResolver.fillInsert(statement, entity)
        idForInsert(entity)?.let { statement[table.id] = it }
        versionColumn?.let { statement[it] = metadata.initialVersion() }
    }

    private fun idForInsert(entity: T): ID? {
        val id = entityInformation.getId(entity) ?: return null
        val isPrimitiveZero = entity !is Persistable<*> && idIsPrimitive && id is Number && id.toLong() == 0L
        return if (isPrimitiveZero) null else id
    }

    private fun updateRow(entity: T): ID {
        val id = entityInformation.getRequiredId(entity)
        if (versionColumn == null) {
            val updated = table.update({ table.id eq id }) { projectionResolver.fillUpdate(it, entity) }
            if (updated == 0) throw IncorrectUpdateSemanticsDataAccessException("No row with id $id in table ${table.tableName}")
        } else {
            val updated = table.update({ matchesIdAndVersion(id, entity, versionColumn) }) {
                projectionResolver.fillUpdate(it, entity)
                it[versionColumn] = metadata.nextVersion(requiredVersion(entity))
            }
            if (updated == 0) throw OptimisticLockingFailureException(versionConflict(id, entity))
        }
        return id
    }

    private fun matchesIdAndVersion(id: ID, entity: T, versionColumn: Column<Any?>): Op<Boolean> =
        (table.id eq id) and (versionColumn eq requiredVersion(entity))

    private fun requiredVersion(entity: T): Number = checkNotNull(metadata.versionOf(entity)) {
        "${metadata.domainType.simpleName} with id ${entityInformation.getId(entity)} is not new, but has no version"
    }

    private fun versionConflict(id: ID, entity: T): String =
        "No row with id $id and version ${metadata.versionOf(entity)} in table ${table.tableName}: it was changed or deleted in the meantime"

    private fun findRow(id: ID): T? = table
        .selectAll()
        .where { table.id eq id }
        .singleOrNull()
        ?.let(entityConverter::convert)

    private fun findRowWithoutAfterConvert(id: ID): T? = table
        .selectAll()
        .where { table.id eq id }
        .singleOrNull()
        ?.let(entityConverter::convertWithoutAfterConvert)

    private fun findRowsWithoutAfterConvert(ids: List<ID>): Map<ID, T> =
        ids.distinct().chunked(IN_LIST_CHUNK_SIZE).flatMap { chunk ->
            val rows = table.selectAll().where { table.id inList chunk }.toList()
            rows.map { it[table.id].value }.zip(entityConverter.convertAllWithoutAfterConvert(rows))
        }.toMap()

    private data class SavedRow<ID : Any>(val id: ID, val returnedValues: ResultRow?)

    private fun Query.toEntities(): List<T> = entityConverter.convertAll(toList())
}
