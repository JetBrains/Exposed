package org.jetbrains.exposed.v1.r2dbc.sql.tests.shared

import io.r2dbc.h2.H2ConnectionConfiguration
import io.r2dbc.h2.H2ConnectionFactory
import io.r2dbc.h2.H2ConnectionOption
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Option
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.core.StdOutSqlLogger
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.r2dbc.ExposedR2dbcException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.jetbrains.exposed.v1.r2dbc.SchemaUtils
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.name
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.tests.R2dbcDatabaseTestsBase
import org.jetbrains.exposed.v1.r2dbc.tests.TestDB
import org.jetbrains.exposed.v1.r2dbc.tests.currentDialectMetadataTest
import org.jetbrains.exposed.v1.r2dbc.tests.shared.assertEquals
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.sql.Types
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ConnectionTests : R2dbcDatabaseTestsBase() {

    object People : LongIdTable() {
        val firstName = varchar("firstname", 80).nullable()
        val lastName = varchar("lastname", 42).default("Doe")
        val age = integer("age").default(18)
    }

    @Test
    fun testGettingColumnMetadata() {
        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_H2_V2, People) {
            val columnMetadata = connection().metadata {
                requireNotNull(columns(People)[People])
            }.toSet()

            val h2Dialect = (db.dialect as H2Dialect)
            val idType = "BIGINT"
            val firstNameType = if (h2Dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) "VARCHAR2(80)" else "VARCHAR(80)"
            val lastNameType = if (h2Dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) "VARCHAR2(42)" else "VARCHAR(42)"
            val ageType = if (h2Dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) "INTEGER" else "INT"

            val expected = setOf(
                ColumnMetadata(People.id.nameInDatabaseCase(), Types.BIGINT, idType, false, 64, null, h2Dialect.h2Mode != H2Dialect.H2CompatibilityMode.Oracle, null),
                ColumnMetadata(People.firstName.nameInDatabaseCase(), Types.VARCHAR, firstNameType, true, 80, null, false, null),
                ColumnMetadata(People.lastName.nameInDatabaseCase(), Types.VARCHAR, lastNameType, false, 42, null, false, "Doe"),
                ColumnMetadata(People.age.nameInDatabaseCase(), Types.INTEGER, ageType, false, 32, null, false, "18"),
            )

            assertEquals(expected, columnMetadata)
        }
    }

    @Test
    fun testDatabaseNameParsedFromConnectionUrl() {
        // MSSQL connection url with a named database requires that the database already exists in the server,
        // so TestDB.SQLSERVER uses a url that omits this to connect to the default (master) database.
        // All H2 modes omitted for simplicity because they follow the same pattern as TestDB.H2_V2 but with different names.
        val excludedDb = TestDB.ALL_H2_V2 - TestDB.H2_V2 + TestDB.SQLSERVER

        withDb(excludeSettings = excludedDb) { testDb ->
            val expectedName = when (testDb) {
                TestDB.ORACLE -> "FREEPDB1"
                in TestDB.ALL_POSTGRES -> "postgres"
                TestDB.H2_V2 -> "regular"
                else -> "testdb"
            }
            val actualName = this.db.name
            assertEquals(expectedName, actualName)

            // this executes SQL strings from each R2DBC dialect's QueryProvider implementation
            val resultName = currentDialectMetadataTest.getDatabase()
            assertTrue(actualName.equals(resultName, ignoreCase = true))
        }
    }

    @Test
    fun testTableConstraintsWithFKColumnsThatNeedQuoting() {
        val parent = object : LongIdTable("parent") {
            val scale = integer("scale").uniqueIndex()
        }
        val child = object : LongIdTable("child") {
            val scale = reference("scale", parent.scale)
        }

        withTables(child, parent) { testDb ->
            val constraints = connection().metadata {
                tableConstraints(listOf(child))
            }
            // tableConstraints() returns entries for all tables involved in the FK (parent + child)
            assertEquals(2, constraints.keys.size)

            // EXPOSED-711 https://youtrack.jetbrains.com/issue/EXPOSED-711/Oracle-tableConstraints-columnContraints-dont-return-foreign-keys
            // but only child entry has a non-empty list of FKs
            if (testDb != TestDB.ORACLE) {
                assertEquals(
                    1,
                    constraints.values.count { fks ->
                        fks.any { it.fkName == child.scale.foreignKey?.fkName }
                    }
                )
            }
        }
    }

    @Test
    fun testQuoteInTableNameDoesNotAlterPrimaryKeyMetadataQuery() {
        val tester = object : Table("tester_probe") {
            val amount = integer("amount")
            override val primaryKey = PrimaryKey(amount)
        }

        withTables(tester) {
            val missing = Table("missing' OR 1=1 -- ")
            val result = connection().metadata {
                existingPrimaryKeys(missing)[missing]
            }
            assertNull(result, "A table name with a quote must not return another table's primary key: $result")
        }
    }

    @Test
    fun testQuoteInTableNameDoesNotAlterCheckConstraintMetadataQuery() {
        val tester = object : Table("tester_probe") {
            val amount = integer("amount").check { it greater 0 }
        }

        // CHECK constraints not added to MySQL until 8.0.16
        withTables(excludeSettings = listOf(TestDB.MYSQL_V5), tester) {
            val missing = Table("missing' OR 1=1 -- ")
            val result = connection().metadata {
                existingCheckConstraints(missing)[missing].orEmpty()
            }
            assertTrue(result.isEmpty(), "A table name with a quote must not return another table's checks: $result")
        }
    }

    @Test
    fun testQuoteInTableNameDoesNotAlterSequenceMetadataQuery() {
        val tester = object : IntIdTable("tester_probe") {
            val amount = integer("amount")
        }

        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_POSTGRES, tester) {
            val missing = Table("missing' OR 1=1 -- ")
            val result = connection().metadata {
                existingSequences(missing)[missing].orEmpty()
            }
            assertTrue(result.isEmpty(), "A table name with a quote must not return another table's sequences: $result")
        }
    }

    @Test
    fun testQuoteInTableNameDoesNotAlterForeignKeyMetadataQuery() {
        val parent = object : LongIdTable("parent") {
            val scale = integer("scale").uniqueIndex()
        }
        val child = object : LongIdTable("child") {
            val scale = reference("scale", parent.scale)
        }

        // MySQL 5 fails early by rejecting a table name ending with a space in INFORMATION_SCHEMA queries
        withTables(excludeSettings = listOf(TestDB.MYSQL_V5), child, parent) {
            val missing = Table("missing' OR 1=1 -- ")
            val result = connection().metadata {
                tableConstraints(listOf(missing))
            }
            val foreignKeys = result.values.flatten()
            assertTrue(
                foreignKeys.isEmpty(),
                "A table name with a quote must not return another table's foreign keys: $foreignKeys"
            )
        }
    }

    @Test
    fun testQuoteInTableNameDoesNotBreakColumnMetadataQuery() {
        val tester = object : Table("tester'probe") {
            val amount = integer("amount")
        }

        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_H2_V2, tester) {
            val result = connection().metadata {
                columns(tester)[tester].orEmpty()
            }
            assertEquals(tester.amount.nameInDatabaseCase(), result.single().name)
        }
    }

    private val dbSingleParam by lazy {
        R2dbcDatabase.connect("r2dbc:h2:mem:///test;USER=exposed_user;DB_CLOSE_DELAY=-1;MODE=MySQL;")
    }

    private val dbMultipleParam by lazy {
        R2dbcDatabase.connect(
            url = "r2dbc:h2:mem:///test;DB_CLOSE_DELAY=-1;MODE=MySQL;",
            driver = "h2",
            user = "exposed_user"
        )
    }

    private val dbSetUrl by lazy {
        R2dbcDatabase.connect {
            setUrl("r2dbc:h2:mem:///test;USER=exposed_user;DB_CLOSE_DELAY=-1;MODE=MySQL;")
        }
    }

    private val dbSetUrlWithOptions by lazy {
        R2dbcDatabase.connect {
            setUrl("r2dbc:h2:mem:///test;DB_CLOSE_DELAY=-1;")
            connectionFactoryOptions {
                option(ConnectionFactoryOptions.USER, "exposed_user")
                option(Option.valueOf("MODE"), "MySQL")
            }
        }
    }

    private val dbOnlyOptions by lazy {
        R2dbcDatabase.connect {
            connectionFactoryOptions {
                option(ConnectionFactoryOptions.DRIVER, "h2")
                option(ConnectionFactoryOptions.PROTOCOL, "mem")
                option(ConnectionFactoryOptions.DATABASE, "test")
                option(ConnectionFactoryOptions.USER, "exposed_user")
                option(Option.valueOf("DB_CLOSE_DELAY"), "-1")
                option(Option.valueOf("MODE"), "MySQL")
            }
        }
    }

    private val dbConnectionFactory by lazy {
        val options = H2ConnectionConfiguration.builder()
            .inMemory("test")
            .username("exposed_user")
            .property(H2ConnectionOption.DB_CLOSE_DELAY, "-1")
            .property(H2ConnectionOption.MODE, "MySQL")
            .build()
        R2dbcDatabase.connect(
            connectionFactory = H2ConnectionFactory(options),
            databaseConfig = R2dbcDatabaseConfig {
                explicitDialect = H2Dialect()
            }
        )
    }

    @Test
    fun testConnectWithUrlStringParameter() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2_MYSQL in TestDB.enabledDialects())

        testConnectMethod(dbSingleParam)
    }

    @Test
    fun testConnectWithUrlStringAndOtherParameters() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2_MYSQL in TestDB.enabledDialects())

        testConnectMethod(dbMultipleParam)
    }

    @Test
    fun testConnectWithUrlStringConfiguration() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2_MYSQL in TestDB.enabledDialects())

        testConnectMethod(dbSetUrl)
    }

    @Test
    fun testConnectWithUrlStringAndOptionsConfiguration() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2_MYSQL in TestDB.enabledDialects())

        testConnectMethod(dbSetUrlWithOptions)
    }

    @Test
    fun testConnectWithOptionsConfiguration() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2_MYSQL in TestDB.enabledDialects())

        testConnectMethod(dbOnlyOptions)
    }

    @Test
    fun testConnectWithConnectionFactory() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2_MYSQL in TestDB.enabledDialects())

        testConnectMethod(dbConnectionFactory)
    }

    private suspend fun testConnectMethod(db: R2dbcDatabase) {
        suspendTransaction(db) {
            val user = exec("SELECT CURRENT_USER;") {
                it.get(0) as? String
            }?.singleOrNull()
            assertNotNull(user)
            assertEquals("EXPOSED_USER", user)

            val mode = exec("SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'MODE';") {
                it.get(0) as? String
            }?.singleOrNull()
            assertNotNull(mode)
            assertEquals("MySQL", mode)
        }
    }

    @Disabled
    @Test
    fun testParallelAccessToTheDatabase() {
        val tester = object : IntIdTable("tester") {
            val name = varchar("name", 32)
        }

        withConnection(dialect) { database, _ ->
            suspendTransaction(db = database) {
                SchemaUtils.create(tester)

                tester.insert {
                    it[name] = "test 1"
                }
                tester.insert {
                    it[name] = "test 2"
                }
            }

            // Create a test that simulates the WebFlux scenario with concurrent coroutines
            // and potential thread switching that can cause "No transaction in context" errors
            repeat(10) { iteration ->
                coroutineScope {
                    // Launch multiple concurrent coroutines like WebFlux would do
                    repeat(10) { coroutineIndex ->
                        launch {
                            // Force thread switching by using different dispatchers
                            withContext(Dispatchers.IO) {
                                delay((Math.random() * 10).milliseconds)
                                yield() // Force coroutine suspension/resumption
                            }

                            // Switch back to default dispatcher - this often causes thread switching
                            withContext(Dispatchers.Default) {
                                // This is where the "No transaction in context" error occurs
                                // when the transaction context is lost due to thread switching
                                suspendTransaction(db = database) {
                                    // Force some work within the transaction
                                    yield()

                                    tester.selectAll().where { tester.name eq "test_$iteration" }.singleOrNull()

                                    // Force another yield within transaction
                                    yield()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun testAddingLoggerDoesNotCauseNoTransactionInContext() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2 in TestDB.enabledDialects())
        TestDB.H2_V2.connect()

        val tester = object : Table("tester") {
            val amount = integer("amount")
        }

        try {
            suspendTransaction {
                // the logger is left in to test that it does not throw 'no transaction in context'
                addLogger(StdOutSqlLogger)
                tester.selectAll().toList()
            }
        } catch (cause: ExposedR2dbcException) {
            assertContains(cause.message, "Table \"TESTER\" not found")
        }
    }

    /**
     * Test for EXPOSED-982: Connection leak when coroutine is cancelled during suspendTransaction.
     * Verifies that connections are properly cleaned up even when coroutines are cancelled.
     */
    @Test
    fun testNoConnectionLeakOnCancellation() = runTest {
        Assumptions.assumeTrue(TestDB.POSTGRESQL in TestDB.enabledDialects())
        val initialCount = getIdleInTransactionCount()

        suspendTransaction(dialect.db) {
            SchemaUtils.create(People)
        }

        repeat(30) { i ->
            val job = launch {
                suspendTransaction(dialect.db) {
                    People.insert {
                        it[People.firstName] = "test-$i"
                    }
                    delay(5000.milliseconds) // Cancellation happens here
                }
            }
            delay(100.milliseconds)
            job.cancelAndJoin()

            val finalCount = getIdleInTransactionCount()
            val leaked = finalCount - initialCount
            assertEquals(0, leaked, "Connection was leaked due to transaction cancellation")
        }

        suspendTransaction(dialect.db) {
            SchemaUtils.drop(People)
        }
    }

    private suspend fun getIdleInTransactionCount(): Int {
        if (dialect.db == null) {
            dialect.db = dialect.connect()
        }

        return suspendTransaction(dialect.db!!) {
            maxAttempts = 1
            exec(
                """
              SELECT COUNT(*) as count
              FROM pg_stat_activity
              WHERE state = 'idle in transaction'
              AND datname = current_database()
              AND pid != pg_backend_pid()
                """.trimIndent()
            ) { row ->
                row.get(0, Int::class.java)
            }?.first() ?: 0
        }
    }
}
