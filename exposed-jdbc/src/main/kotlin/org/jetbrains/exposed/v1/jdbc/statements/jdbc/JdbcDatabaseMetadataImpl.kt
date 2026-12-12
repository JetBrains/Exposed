package org.jetbrains.exposed.v1.jdbc.statements.jdbc

import org.intellij.lang.annotations.Language
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.api.ExposedMetadataUtils
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.utils.CachableMapWithDefault
import org.jetbrains.exposed.v1.core.utils.CacheWithDefault
import org.jetbrains.exposed.v1.core.vendors.*
import org.jetbrains.exposed.v1.core.vendors.H2Dialect.H2CompatibilityMode
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.statements.api.JdbcExposedDatabaseMetadata
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/**
 * Class responsible for retrieving and storing information about the JDBC driver and underlying DBMS, using [metadata].
 */
@Suppress("LargeClass")
class JdbcDatabaseMetadataImpl(database: String, val metadata: DatabaseMetaData) : JdbcExposedDatabaseMetadata(database) {
    override val url: String by lazyMetadata { url }

    override val version: BigDecimal by lazyMetadata { BigDecimal("$databaseMajorVersion.$databaseMinorVersion") }

    override val majorVersion: Int by lazyMetadata { databaseMajorVersion }

    override val minorVersion: Int by lazyMetadata { databaseMinorVersion }

    override val databaseDialectName: String by lazyMetadata {
        when (driverName) {
            "MySQL-AB JDBC Driver", "MySQL Connector/J", "MySQL Connector Java" -> MysqlDialect.dialectName
            "MariaDB Connector/J" -> MariaDBDialect.dialectName
            "SQLite JDBC" -> SQLiteDialect.dialectName
            "H2 JDBC Driver" -> H2Dialect.dialectName
            "pgjdbc-ng" -> PostgreSQLNGDialect.dialectName
            "PostgreSQL JDBC - NG" -> PostgreSQLNGDialect.dialectName
            "PostgreSQL JDBC Driver" -> PostgreSQLDialect.dialectName
            "Oracle JDBC driver" -> OracleDialect.dialectName
            "Redshift JDBC Driver" -> RedshiftDialect.dialectName
            else -> {
                if (driverName.startsWith("Microsoft JDBC Driver ")) {
                    SQLServerDialect.dialectName
                } else {
                    Database.getDialectName(url) ?: error("Unsupported driver $driverName detected")
                }
            }
        }
    }

    private val databaseName
        get() = when (databaseDialectName) {
            MysqlDialect.dialectName, MariaDBDialect.dialectName -> currentSchema!!
            else -> database
        }

    override val databaseDialectMode: String? by lazy {
        val dialect = currentDialect
        if (dialect !is H2Dialect) return@lazy null

        val (settingNameField, settingValueField) = when (dialect.majorVersion) {
            H2Dialect.H2MajorVersion.Two -> "SETTING_NAME" to "SETTING_VALUE"
        }

        @Language("H2")
        val modeQuery = "SELECT $settingValueField FROM INFORMATION_SCHEMA.SETTINGS WHERE $settingNameField = 'MODE'"
        metadata.connection.executeSQL(modeQuery) { rs ->
            rs.iterate { getString(settingValueField) }
        }?.firstOrNull()
    }

    override val databaseProductVersion by lazyMetadata { databaseProductVersion!! }

    override val defaultIsolationLevel: Int by lazyMetadata { defaultTransactionIsolation }

    override val supportsAlterTableWithAddColumn by lazyMetadata { supportsAlterTableWithAddColumn() }

    override val supportsAlterTableWithDropColumn by lazyMetadata { supportsAlterTableWithDropColumn() }

    override val supportsMultipleResultSets by lazyMetadata { supportsMultipleResultSets() }

    override val supportsSelectForUpdate: Boolean by lazyMetadata { supportsSelectForUpdate() }

    override fun supportsLimitWithUpdateOrDelete(): Boolean {
        return when (currentDialect) {
            is SQLiteDialect -> {
                try {
                    metadata.connection.executeSQL("""SELECT sqlite_compileoption_used("ENABLE_UPDATE_DELETE_LIMIT");""") { rs ->
                        rs.next()
                        rs.getBoolean(1)
                    } == true
                } catch (_: SQLException) {
                    false
                }
            }
            is PostgreSQLDialect -> false
            else -> true
        }
    }

    override val identifierManager: IdentifierManagerApi by lazyMetadata {
        identityManagerCache.getOrPut(url) {
            JdbcIdentifierManager(this)
        }
    }

    private var currentSchema: String? = null
        get() {
            if (field == null) {
                field = try {
                    when (databaseDialectName) {
                        MysqlDialect.dialectName, MariaDBDialect.dialectName -> metadata.connection.catalog.orEmpty()
                        OracleDialect.dialectName -> metadata.connection.schema ?: databaseName
                        else -> metadata.connection.schema.orEmpty()
                    }
                } catch (_: Throwable) {
                    ""
                }
            }
            return field!!
        }

    override fun resetCurrentScheme() {
        currentSchema = null
    }

    override val tableNames: CacheWithDefault<String, List<String>>
        @OptIn(InternalApi::class)
        get() = CachableMapWithDefault(default = { schemeName ->
            tableNamesFor(schemeName)
        })

    private fun tableNamesFor(scheme: String): List<String> = with(metadata) {
        val useCatalogInsteadOfScheme = currentDialect is MysqlDialect
        val (catalogName, schemeName) = when {
            useCatalogInsteadOfScheme -> scheme to "%"
            currentDialect is OracleDialect -> databaseName to scheme.ifEmpty { databaseName }
            else -> databaseName to scheme.ifEmpty { "%" }
        }
        val resultSet = getTables(catalogName, schemeName, "%", arrayOf("TABLE"))
        return resultSet.iterate {
            val tableName = getString("TABLE_NAME")!!
            val fullTableName = when {
                useCatalogInsteadOfScheme -> getString("TABLE_CAT")?.let { "$it.$tableName" }
                else -> getString("TABLE_SCHEM")?.let { "$it.$tableName" }
            } ?: tableName
            identifierManager.inProperCase(fullTableName)
        }
    }

    override val schemaNames: List<String> get() = schemaNames()

    /** Returns a list of existing schema names. */
    private fun schemaNames(): List<String> = with(metadata) {
        val useCatalogInsteadOfScheme = currentDialect is MysqlDialect

        val schemas = when {
            useCatalogInsteadOfScheme -> catalogs.iterate { getString("TABLE_CAT") }
            else -> schemas.iterate { getString("TABLE_SCHEM") }
        }

        return schemas.map { identifierManager.inProperCase(it) }
    }

    override fun tableNamesByCurrentSchema(tableNamesCache: CacheWithDefault<String, List<String>>?): SchemaMetadata {
        val tablesInSchema = tableNamesCache?.get(currentSchema!!) ?: tableNames.get(currentSchema!!)
        return SchemaMetadata(currentSchema!!, tablesInSchema)
    }

    @OptIn(InternalApi::class)
    private fun JdbcResult.extractColumns(tableName: String, schemaName: String): List<ColumnMetadata> {
        val prefetchedColumnTypes = fetchAllColumnTypes(tableName, schemaName)
        val result = mutableListOf<ColumnMetadata>()
        while (next()) {
            with(ExposedMetadataUtils) {
                result.add(asColumnMetadata(prefetchedColumnTypes))
            }
        }
        return result
    }

    /**
     * Returns a map of all the columns' names mapped to their type, for the table [tableName] in the schema [schemaName],
     * both as stored by the database and without quotes.
     *
     * Currently, only H2Dialect will actually return a result.
     */
    private fun fetchAllColumnTypes(tableName: String, schemaName: String): Map<String, String> {
        if (currentDialect !is H2Dialect) return emptyMap()

        // Names can't be bound parameters in SHOW COLUMNS, so they are written as quoted identifiers
        fun quoted(identifier: String) = "\"${identifier.trim('"').replace("\"", "\"\"")}\""

        val map = mutableMapOf<String, String>()
        metadata.connection.executeSQL("SHOW COLUMNS FROM ${quoted(tableName)} FROM ${quoted(schemaName)}") { rs ->
            while (rs.next()) {
                val field = rs.getString("FIELD")
                val type = rs.getString("TYPE").uppercase()
                map[field] = type
            }
        }
        return map
    }

    override fun columns(vararg tables: Table): Map<Table, List<ColumnMetadata>> {
        val result = mutableMapOf<Table, List<ColumnMetadata>>()
        val useSchemaInsteadOfDatabase = currentDialect is MysqlDialect
        val tablesBySchema = tables.groupBy { identifierManager.inProperCase(it.schemaName ?: currentSchema!!) }

        for ((schema, schemaTables) in tablesBySchema.entries) {
            for (table in schemaTables) {
                val catalog = if (!useSchemaInsteadOfDatabase || schema == currentSchema!!) databaseName else schema
                val rs = JdbcResult(
                    metadata.getColumns(catalog, schema, table.nameInDatabaseCaseUnquoted(), "%")
                )
                val columns = rs.extractColumns(tableName = table.nameInDatabaseCaseUnquoted(), schemaName = schema)
                check(columns.isNotEmpty())
                result[table] = columns
                rs.result.close()
            }
        }

        // Oracle JDBC driver doesn't populate REMARKS column by default
        // Query Oracle system catalog to get column comments
        if (currentDialect is OracleDialect) {
            enrichOracleComments(result)
        }

        return result
    }

    @Suppress("NestedBlockDepth")
    private fun enrichOracleComments(result: MutableMap<Table, List<ColumnMetadata>>) {
        if (result.isEmpty()) return

        // Group tables by schema to minimize queries
        val tablesBySchema = result.keys.groupBy { table ->
            table.schemaName?.let { identifierManager.inProperCase(it).uppercase() }
        }

        val jdbcConnection = metadata.connection

        val allComments = mutableMapOf<String, MutableMap<String, String>>()

        for ((schemaName, tablesInSchema) in tablesBySchema) {
            val tableNames = tablesInSchema.map { it.nameInDatabaseCaseUnquoted().uppercase() }

            val placeholders = tableNames.joinToString(",") { "?" }
            val sql = if (schemaName != null) {
                """
                SELECT TABLE_NAME, COLUMN_NAME, COMMENTS
                FROM ALL_COL_COMMENTS
                WHERE TABLE_NAME IN ($placeholders) AND OWNER = ?
                """.trimIndent()
            } else {
                """
                SELECT TABLE_NAME, COLUMN_NAME, COMMENTS
                FROM USER_COL_COMMENTS
                WHERE TABLE_NAME IN ($placeholders)
                """.trimIndent()
            }

            val params = if (schemaName != null) {
                tableNames + schemaName
            } else {
                tableNames
            }

            jdbcConnection.executeSQL(sql, params) { rs ->
                while (rs.next()) {
                    val tableName = rs.getString(1)?.uppercase()
                    val columnName = rs.getString(2)?.uppercase()

                    @Suppress("MagicNumber")
                    val comment = rs.getString(3)

                    if (!tableName.isNullOrBlank() && !columnName.isNullOrBlank() && !comment.isNullOrBlank()) {
                        allComments.getOrPut(tableName) { mutableMapOf() }[columnName] = comment
                    }
                }
                Unit
            }
        }

        for ((table, columns) in result) {
            val tableName = table.nameInDatabaseCaseUnquoted().uppercase()
            val commentsMap = allComments[tableName]

            if (!commentsMap.isNullOrEmpty()) {
                result[table] = columns.map { column ->
                    val oracleComment = commentsMap[column.name.uppercase()]
                    if (oracleComment != null && column.comment == null) {
                        ColumnMetadata(
                            column.name,
                            column.jdbcType,
                            column.sqlType,
                            column.nullable,
                            column.size,
                            column.scale,
                            column.autoIncrement,
                            column.defaultDbValue,
                            oracleComment
                        )
                    } else {
                        column
                    }
                }
            }
        }
    }

    private val existingIndicesCache = HashMap<Table, List<Index>>()

    @Suppress("CyclomaticComplexMethod")
    override fun existingIndices(vararg tables: Table): Map<Table, List<Index>> {
        for (table in tables) {
            val (catalog, tableSchema) = tableCatalogAndSchema(table)

            existingIndicesCache.getOrPut(table) {
                if (currentDialect is RedshiftDialect) {
                    return@getOrPut redshiftExistingIndices(table, tableSchema)
                }

                val transaction = TransactionManager.current()
                val pkNames = metadata.getPrimaryKeys(
                    catalog,
                    tableSchema,
                    table.nameInDatabaseCaseUnquoted()
                ).let { rs ->
                    val names = arrayListOf<String>()
                    while (rs.next()) {
                        rs.getString("PK_NAME")?.let { names += it }
                    }
                    rs.close()
                    names
                }

                val storedIndexTable = if
                    (tableSchema == currentSchema!! && currentDialect is OracleDialect) {
                    table.nameInDatabaseCase()
                } else {
                    table.nameInDatabaseCaseUnquoted()
                }
                val rs = metadata.getIndexInfo(catalog, tableSchema, storedIndexTable, false, false)

                val tmpIndices = hashMapOf<Triple<String, Boolean, Op.TRUE?>, MutableList<String>>()

                while (rs.next()) {
                    rs.getString("INDEX_NAME")?.let { indexName ->
                        // if index is function-based, SQLite & MySQL return null column_name metadata
                        val columnNameMetadata = rs.getString("COLUMN_NAME") ?: when (currentDialect) {
                            is MysqlDialect, is SQLiteDialect -> "\"\""
                            else -> null
                        }
                        columnNameMetadata?.let { columnName ->
                            val column = transaction.db.identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(
                                columnName
                            )
                            val isUnique = !rs.getBoolean("NON_UNIQUE")
                            val isPartial = if (rs.getString("FILTER_CONDITION").isNullOrEmpty()) null else Op.TRUE
                            tmpIndices.getOrPut(Triple(indexName, isUnique, isPartial)) { arrayListOf() }.add(column)
                        }
                    }
                }
                rs.close()
                val tColumns = table.columns.associateBy { transaction.identity(it) }
                tmpIndices.filterNot { it.key.first in pkNames }.mapNotNull { (index, columns) ->
                    val (functionBased, columnBased) = columns.distinct().partition { cn -> tColumns[cn] == null }
                    columnBased.map { cn -> tColumns[cn]!! }.takeIf { c -> c.size + functionBased.size == columns.size }?.let { c ->
                        Index(
                            c,
                            index.second,
                            index.first,
                            filterCondition = index.third,
                            functions = functionBased.map { stringLiteral(it) }.ifEmpty { null },
                            functionsTable = if (functionBased.isNotEmpty()) table else null
                        )
                    }
                }
            }
        }
        return HashMap(existingIndicesCache)
    }

    private fun redshiftExistingIndices(table: Table, tableSchema: String): List<Index> {
        val schemaName = tableSchema.ifEmpty {
            metadata.connection.executeSQL("SELECT current_schema()") { result ->
                check(result.next())
                result.getString(1)
            }.orEmpty()
        }
        val constraints = linkedMapOf<String, MutableList<String>>()
        metadata.connection.executeSQL(
            """
            SELECT tc.constraint_name, kcu.column_name
            FROM information_schema.table_constraints tc
            JOIN information_schema.key_column_usage kcu
              ON tc.constraint_catalog = kcu.constraint_catalog
             AND tc.constraint_schema = kcu.constraint_schema
             AND tc.constraint_name = kcu.constraint_name
            WHERE tc.table_schema = ?
              AND tc.table_name = ?
              AND tc.constraint_type = 'UNIQUE'
            ORDER BY tc.constraint_name, kcu.ordinal_position
            """.trimIndent(),
            listOf(schemaName, table.nameInDatabaseCaseUnquoted())
        ) { result ->
            while (result.next()) {
                constraints.getOrPut(result.getString(1)) { arrayListOf() }.add(result.getString(2))
            }
        }

        val columnsByName = table.columns.associateBy { it.name.lowercase() }
        return constraints.mapNotNull { (constraintName, columnNames) ->
            columnNames.mapNotNull { columnsByName[it.lowercase()] }
                .takeIf { it.size == columnNames.size }
                ?.let { Index(it, unique = true, customName = constraintName) }
        }
    }

    override fun existingCheckConstraints(vararg tables: Table): Map<Table, List<CheckConstraint>> {
        if (!currentDialect.supportsCheckConstraints) {
            return tables.associateWith { emptyList() }
        }

        val result = mutableMapOf<Table, List<CheckConstraint>>()
        tables.forEach { table ->
            val transaction = TransactionManager.current()
            val checkConstraints = mutableListOf<CheckConstraint>()
            val (_, tableSchema) = tableCatalogAndSchema(table)
            metadata.connection.executeSQL(
                getCheckConstraintsQuery(),
                listOf(tableSchema, table.nameInDatabaseCaseUnquoted())
            ) { rs ->
                while (rs.next()) {
                    checkConstraints.add(
                        CheckConstraint(
                            tableName = transaction.identity(table),
                            checkName = rs.getString(1),
                            checkOp = rs.getString(2)
                        )
                    )
                }
            }
            result[table] = checkConstraints
        }
        return result
    }

    /**
     * Returns the query for the check constraints of a table, with 2 parameters to bind, in this order:
     * the schema name patter, and the table name pattern.
     */
    private fun getCheckConstraintsQuery(): String {
        return when (currentDialect) {
            is PostgreSQLDialect -> """
                SELECT cc.conname AS CONSTRAINT_NAME, pg_catalog.pg_get_constraintdef(cc.oid, true) AS CHECK_CLAUSE
                    FROM pg_catalog.pg_class AS ct
                    JOIN pg_catalog.pg_namespace AS n ON (ct.relnamespace = n.oid)
                    JOIN pg_catalog.pg_constraint AS cc ON (ct.oid = cc.conrelid)
                    WHERE cc.contype = 'c' AND cc.conrelid <> 0
                    AND n.nspname LIKE ?
                    AND ct.relname = ?
            """.trimIndent()
            is OracleDialect -> """
                    SELECT ac.CONSTRAINT_NAME, ac.SEARCH_CONDITION AS CHECK_CLAUSE
                    FROM ALL_CONSTRAINTS ac
                    WHERE ac.CONSTRAINT_TYPE = 'C' AND ac.CONSTRAINT_NAME NOT LIKE 'SYS_C%'
                    AND ac.OWNER LIKE ?
                    AND ac.TABLE_NAME = ?
            """.trimIndent()
            else -> """
                    SELECT tc.CONSTRAINT_NAME, cc.CHECK_CLAUSE
                    FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc
                    JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc
                        ON tc.CONSTRAINT_NAME = cc.CONSTRAINT_NAME
                    WHERE tc.CONSTRAINT_TYPE = 'CHECK'
                    AND tc.TABLE_SCHEMA LIKE ?
                    AND tc.TABLE_NAME = ?
            """.trimIndent()
        }
    }

    override fun existingPrimaryKeys(vararg tables: Table): Map<Table, PrimaryKeyMetadata?> {
        val isSqlite = currentDialect is SQLiteDialect
        return tables.associateWith { table ->
            val (catalog, tableSchema) = tableCatalogAndSchema(table)
            metadata.getPrimaryKeys(catalog, tableSchema, table.nameInDatabaseCaseUnquoted()).let { rs ->
                val columnNames = mutableListOf<String>()
                var pkName = ""
                while (rs.next()) {
                    rs.getString("PK_NAME")?.let { pkName = it }
                    columnNames += rs.getString("COLUMN_NAME")
                }
                rs.close()
                // SQLite is the only supported database that does not assign a name to an unnamed primary key constraint.
                // So it is possible for the result set to have rows with primary key columns etc., but empty PK_NAME field
                if (pkName.isEmpty() && (!isSqlite || columnNames.isEmpty())) null else PrimaryKeyMetadata(pkName, columnNames)
            }
        }
    }

    override fun existingSequences(vararg tables: Table): Map<Table, List<Sequence>> {
        if (currentDialect !is PostgreSQLDialect) return emptyMap()

        return tables.associateWith { table ->
            val (_, tableSchema) = tableCatalogAndSchema(table)
            metadata.connection.executeSQL(
                """
                    SELECT seq_details.sequence_name,
                    seq_details.start,
                    seq_details.increment,
                    seq_details.max,
                    seq_details.min,
                    seq_details.cache,
                    seq_details.cycle
                    FROM pg_catalog.pg_namespace tns
                             INNER JOIN pg_catalog.pg_class t ON tns.oid = t.relnamespace AND t.relkind IN ('p', 'r')
                             INNER JOIN pg_catalog.pg_depend d ON t.oid = d.refobjid
                             LEFT OUTER JOIN (
                                SELECT s.relname AS sequence_name,
                                seq.seqstart AS start,
                                seq.seqincrement AS increment,
                                seq.seqmax AS max,
                                seq.seqmin AS min,
                                seq.seqcache AS cache,
                                seq.seqcycle AS cycle,
                                s.oid AS seq_id
                                FROM pg_catalog.pg_sequence seq
                                JOIN pg_catalog.pg_class s ON s.oid = seq.seqrelid AND s.relkind = 'S'
                                JOIN pg_catalog.pg_namespace sns ON s.relnamespace = sns.oid
                                WHERE sns.nspname = ?
                             ) seq_details ON seq_details.seq_id = d.objid
                    WHERE tns.nspname = ? AND t.relname = ?
                """.trimIndent(),
                listOf(tableSchema, tableSchema, table.nameInDatabaseCaseUnquoted())
            ) { rs ->
                val tmpSequences = mutableListOf<Sequence>()
                while (rs.next()) {
                    rs.getString("sequence_name")?.let {
                        tmpSequences.add(
                            Sequence(
                                it,
                                rs.getLong("start"),
                                rs.getLong("increment"),
                                rs.getLong("min"),
                                rs.getLong("max"),
                                rs.getBoolean("cycle"),
                                rs.getLong("cache")
                            )
                        )
                    }
                }
                rs.close()
                tmpSequences
            }.orEmpty()
        }
    }

    private val existingSequenceNameCache = ConcurrentHashMap.newKeySet<String>()

    @Suppress("MagicNumber")
    override fun sequences(): List<String> {
        if (existingSequenceNameCache.isNotEmpty()) return existingSequenceNameCache.toList()

        val dialect = currentDialect
        val fieldName = "SEQUENCE_NAME"
        val sequenceNames = when (dialect) {
            is OracleDialect -> metadata.connection.executeSQL("SELECT $fieldName FROM USER_SEQUENCES") { rs ->
                rs.iterate {
                    val seqName = getString(fieldName)
                    if (identifierManager.isDotPrefixedAndUnquoted(seqName)) "\"$seqName\"" else seqName
                }
            }
            is H2Dialect -> metadata.connection.executeSQL("SELECT $fieldName FROM INFORMATION_SCHEMA.SEQUENCES") { rs ->
                rs.iterate {
                    val seqName = getString(fieldName)
                    if (dialect.h2Mode == H2CompatibilityMode.Oracle && identifierManager.isDotPrefixedAndUnquoted(seqName)) {
                        "\"$seqName\""
                    } else {
                        seqName
                    }
                }
            }
            is SQLServerDialect -> metadata.connection.executeSQL("SELECT name AS $fieldName FROM sys.sequences") { rs ->
                rs.iterate {
                    getString(fieldName)
                }
            }
            else -> metadata.getTables(null, null, null, arrayOf("SEQUENCE")).iterate {
                getString(3)
            }
        } ?: emptyList()

        existingSequenceNameCache.addAll(sequenceNames)

        return sequenceNames
    }

    @Synchronized
    override fun tableConstraints(tables: List<Table>): Map<String, List<ForeignKeyConstraint>> {
        val allTables = SchemaUtils.sortTablesByReferences(tables).associateBy { it.nameInDatabaseCaseUnquoted() }

        val dialect = currentDialect

        return if (dialect is MysqlDialect) {
            // An empty IN () list is invalid SQL, and no tables have no constraints
            if (allTables.isEmpty()) return emptyMap()

            val tableNamePlaceholders = allTables.keys.joinToString(",") { "?" }
            val tableSchema = tables.mapNotNull { it.schemaName }.toSet().singleOrNull() ?: currentSchema.orEmpty()
            val constraintsToLoad = HashMap<String, MutableMap<String, ForeignKeyConstraint>>()
            metadata.connection.executeSQL(
                """
                    SELECT
                      rc.CONSTRAINT_NAME AS FK_NAME,
                      ku.TABLE_NAME AS FKTABLE_NAME,
                      ku.COLUMN_NAME AS FKCOLUMN_NAME,
                      ku.REFERENCED_TABLE_NAME AS PKTABLE_NAME,
                      ku.REFERENCED_COLUMN_NAME AS PKCOLUMN_NAME,
                      rc.UPDATE_RULE,
                      rc.DELETE_RULE
                    FROM INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS rc
                      INNER JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE ku
                        ON ku.TABLE_SCHEMA = rc.CONSTRAINT_SCHEMA AND rc.CONSTRAINT_NAME = ku.CONSTRAINT_NAME
                    WHERE ku.TABLE_SCHEMA = ?
                      AND ku.CONSTRAINT_SCHEMA = ?
                      AND rc.CONSTRAINT_SCHEMA = ?
                      AND ku.TABLE_NAME IN ($tableNamePlaceholders)
                    ORDER BY ku.ORDINAL_POSITION
                """.trimIndent(),
                listOf(tableSchema, tableSchema, tableSchema) + allTables.keys
            ) { rs ->
                while (rs.next()) {
                    rs.extractForeignKeys(allTables, true)?.let { (fromTableName, fk) ->
                        constraintsToLoad.getOrPut(fromTableName) { mutableMapOf() }
                            .merge(fk.fkName, fk, ForeignKeyConstraint::plus)
                    }
                }
            }
            // This ensures MySQL/MariaDB have same behavior as before: a map entry for every table even if no FKs
            allTables.keys.forEach { constraintsToLoad.putIfAbsent(it, mutableMapOf()) }
            constraintsToLoad.mapValues { (_, v) -> v.values.toList() }
        } else {
            allTables.keys.associateWith { table ->
                val (catalog, tableSchema) = tableCatalogAndSchema(allTables[table]!!)
                metadata.getImportedKeys(catalog, identifierManager.inProperCase(tableSchema), table)
                    .iterate { extractForeignKeys(allTables, false) }
                    .filterNotNull()
                    .unzip().second
                    .groupBy { it.fkName }.values
                    .map { it.reduce(ForeignKeyConstraint::plus) }
            }
        }
    }

    private fun ResultSet.extractForeignKeys(
        allTables: Map<String, Table>,
        isMysqlDialect: Boolean
    ): Pair<String, ForeignKeyConstraint>? {
        val fromTableName = getString("FKTABLE_NAME")!!
        if (isMysqlDialect && fromTableName !in allTables.keys) return null
        val fromColumnName = identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(
            getString("FKCOLUMN_NAME")!!
        )
        val fromColumn = allTables[fromTableName]?.columns?.firstOrNull {
            val identifier = if (isMysqlDialect) it.nameInDatabaseCase() else it.name
            identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(identifier) == fromColumnName
        } ?: return null // Do not crash if there are missing fields in Exposed's tables
        val constraintName = getString("FK_NAME")!!
        val targetTableName = getString("PKTABLE_NAME")!!
        val targetColumnName = identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(
            if (isMysqlDialect) {
                getString("PKCOLUMN_NAME")!!
            } else {
                identifierManager.inProperCase(getString("PKCOLUMN_NAME")!!)
            }
        )
        val targetColumn = allTables[targetTableName]?.columns?.firstOrNull {
            identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(it.nameInDatabaseCase()) == targetColumnName
        } ?: return null // Do not crash if there are missing fields in Exposed's tables
        val constraintUpdateRule = getObject("UPDATE_RULE")?.toString()?.let { resolveReferenceOption(it) }
        val constraintDeleteRule = getObject("DELETE_RULE")?.toString()?.let { resolveReferenceOption(it) }
        return fromTableName to ForeignKeyConstraint(
            target = targetColumn,
            from = fromColumn,
            onUpdate = constraintUpdateRule,
            onDelete = constraintDeleteRule,
            name = constraintName
        )
    }

    override fun resolveReferenceOption(refOption: String): ReferenceOption? {
        val dialect = currentDialect

        // MySQL/MariaDB use custom query that returns string-name values
        if (dialect is MysqlDialect) {
            return ReferenceOption.valueOf(refOption.replace(" ", "_"))
        }

        val refOptionInt = refOption.toIntOrNull() ?: return null

        return when (refOptionInt) {
            DatabaseMetaData.importedKeyCascade -> ReferenceOption.CASCADE
            DatabaseMetaData.importedKeyRestrict -> {
                val restrictNotSupported = dialect is OracleDialect ||
                    dialect.h2Mode == H2CompatibilityMode.Oracle ||
                    dialect.h2Mode == H2CompatibilityMode.SQLServer
                if (restrictNotSupported) ReferenceOption.NO_ACTION else ReferenceOption.RESTRICT
            }
            DatabaseMetaData.importedKeySetNull -> ReferenceOption.SET_NULL
            DatabaseMetaData.importedKeyNoAction -> ReferenceOption.NO_ACTION
            DatabaseMetaData.importedKeySetDefault -> ReferenceOption.SET_DEFAULT
            else -> currentDialect.defaultReferenceOption
        }
    }

    /**
     * Returns the name of the database in which a [table] is found, as well as it's schema name.
     *
     * If the table name does not include a schema prefix, the metadata value `currentScheme` is used instead.
     *
     * MySQL/MariaDB are special cases in that a schema definition is treated like a separate database. This means that
     * a connection to 'testDb' with a table defined as 'my_schema.my_table' will only successfully find the table's
     * metadata if 'my_schema' is used as the database name.
     */
    private fun tableCatalogAndSchema(table: Table): Pair<String, String> {
        val tableSchema = identifierManager.inProperCase(table.schemaName ?: currentSchema!!)
        return if (currentDialect is MysqlDialect && tableSchema != currentSchema!!) {
            tableSchema to tableSchema
        } else {
            databaseName to tableSchema
        }
    }

    @Synchronized
    override fun cleanCache() {
        existingIndicesCache.clear()
        existingSequenceNameCache.clear()
    }

    private fun <T> lazyMetadata(body: DatabaseMetaData.() -> T) = lazy { metadata.body() }

    companion object {
        private val identityManagerCache = ConcurrentHashMap<String, JdbcIdentifierManager>()
    }
}

private fun <T> ResultSet.iterate(body: ResultSet.() -> T): List<T> {
    val result = arrayListOf<T>()
    while (next()) {
        result.add(body())
    }
    close()
    return result
}

private fun <T : Any> Connection.executeSQL(
    sqlQuery: String,
    transform: (ResultSet) -> T?
): T? {
    if (sqlQuery.isEmpty()) return null

    val stmt = createStatement()
    val rs = stmt.executeQuery(sqlQuery)
    val result = transform(rs)
    if (!rs.isClosed) rs.close()
    stmt.close()
    return result
}

private fun <T : Any> Connection.executeSQL(
    sqlQuery: String,
    params: List<Any>,
    transform: (ResultSet) -> T?
): T? {
    if (sqlQuery.isEmpty()) return null

    prepareStatement(sqlQuery).use { stmt ->
        params.forEachIndexed { index, param ->
            stmt.setObject(index + 1, param)
        }
        stmt.executeQuery().use { rs ->
            return transform(rs)
        }
    }
}
