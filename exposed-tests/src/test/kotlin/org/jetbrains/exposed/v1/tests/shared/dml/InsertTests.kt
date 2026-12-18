package org.jetbrains.exposed.v1.tests.shared.dml

import kotlinx.coroutines.runBlocking
import nl.altindag.log.LogCaptor
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import org.jetbrains.exposed.v1.core.java.UUIDColumnType
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.statements.BatchDataInconsistentException
import org.jetbrains.exposed.v1.core.statements.BatchInsertStatement
import org.jetbrains.exposed.v1.core.statements.MultiRowValuesInsertStatement
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.inProperCase
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.dao.flushCache
import org.jetbrains.exposed.v1.datetime.CurrentTimestamp
import org.jetbrains.exposed.v1.datetime.XCurrentTimestamp
import org.jetbrains.exposed.v1.datetime.timestamp
import org.jetbrains.exposed.v1.datetime.xTimestamp
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.statements.toExecutable
import org.jetbrains.exposed.v1.jdbc.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.NOT_APPLICABLE_TO_R2DBC
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.currentDialectTest
import org.jetbrains.exposed.v1.tests.currentTestDB
import org.jetbrains.exposed.v1.tests.shared.assertEqualLists
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.jetbrains.exposed.v1.tests.shared.assertFailAndRollback
import org.jetbrains.exposed.v1.tests.shared.assertTrue
import org.jetbrains.exposed.v1.tests.shared.entities.EntityTests
import org.jetbrains.exposed.v1.tests.shared.expectException
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import java.sql.SQLException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.uuid.Uuid
import java.util.UUID as JavaUUID

@Suppress("LargeClass")
class InsertTests : DatabaseTestsBase() {
    @Test
    fun testInsertAndGetId01() {
        val idTable = object : IntIdTable("tmp") {
            val name = varchar("foo", 10).uniqueIndex()
        }

        withTables(idTable) {
            idTable.insertAndGetId {
                it[idTable.name] = "1"
            }

            assertEquals(1L, idTable.selectAll().count())

            idTable.insertAndGetId {
                it[idTable.name] = "2"
            }

            assertEquals(2L, idTable.selectAll().count())

            assertFailAndRollback("Unique constraint") {
                idTable.insertAndGetId {
                    it[idTable.name] = "2"
                }
            }
        }
    }

    private val insertIgnoreUnsupportedDB = TestDB.ALL -
        (TestDB.ALL_MYSQL + TestDB.H2_V2_MYSQL + TestDB.SQLITE + TestDB.ALL_POSTGRES_LIKE).toSet()

    @Test
    fun testInsertIgnoreAndGetId01() {
        val idTable = object : IntIdTable("tmp") {
            val name = varchar("foo", 10).uniqueIndex()
        }

        withTables(excludeSettings = insertIgnoreUnsupportedDB, idTable) {
            idTable.insertIgnoreAndGetId {
                it[idTable.name] = "1"
            }

            assertEquals(1L, idTable.selectAll().count())

            idTable.insertIgnoreAndGetId {
                it[idTable.name] = "2"
            }

            assertEquals(2L, idTable.selectAll().count())

            val idNull = idTable.insertIgnoreAndGetId {
                it[idTable.name] = "2"
            }

            assertEquals(null, idNull)

            val shouldNotReturnProvidedIdOnConflict = idTable.insertIgnoreAndGetId {
                it[idTable.id] = EntityID(100, idTable)
                it[idTable.name] = "2"
            }

            assertEquals(null, shouldNotReturnProvidedIdOnConflict)
        }
    }

    @Test
    fun testInsertAndGetIdWhenColumnHasDifferentNameAndGetValueByIdColumn() {
        val testTableWithId = object : IdTable<Int>("testTableWithId") {
            val code = integer("code")
            override val id: Column<EntityID<Int>> = code.entityId()
        }

        withTables(testTableWithId) {
            val id1 = testTableWithId.insertAndGetId {
                it[code] = 1
            }
            assertNotNull(id1)
            assertEquals(1, id1.value)

            val id2 = testTableWithId.insert {
                it[code] = 2
            } get testTableWithId.id
            assertNotNull(id2)
            assertEquals(2, id2.value)
        }
    }

    @Test
    fun testIdAndColumnHaveDifferentNamesAndGetValueByOriginalColumn() {
        val exampleTable = object : IdTable<String>("test_id_and_column_table") {
            val exampleColumn = varchar("example_column", 200)
            override val id = exampleColumn.entityId()
        }

        withTables(exampleTable) {
            val value = "value"
            exampleTable.insert {
                it[exampleColumn] = value
            }

            val resultValues = exampleTable.selectAll().map { it[exampleTable.exampleColumn] }

            assertEquals(value, resultValues.first())
        }
    }

    @Test
    fun testInsertIgnoreAndGetIdWithPredefinedId() {
        val idTable = object : IntIdTable("tmp") {
            val name = varchar("foo", 10).uniqueIndex()
        }

        withTables(excludeSettings = insertIgnoreUnsupportedDB, idTable) {
            val insertedStatement = idTable.insertIgnore {
                it[idTable.id] = EntityID(1, idTable)
                it[idTable.name] = "1"
            }
            assertEquals(1, insertedStatement[idTable.id].value)
            assertEquals(1, insertedStatement.insertedCount)

            val notInsertedStatement = idTable.insertIgnore {
                it[idTable.id] = EntityID(1, idTable)
                it[idTable.name] = "2"
            }

            assertEquals(1, notInsertedStatement[idTable.id].value)
            assertEquals(0, notInsertedStatement.insertedCount)
        }
    }

    @Test
    fun testBatchInsert01() {
        withCitiesAndUsers { cities, users, _ ->
            val cityNames = listOf("Paris", "Moscow", "Helsinki")
            val allCitiesID = cities.batchInsert(cityNames) { name ->
                this[cities.name] = name
            }
            assertEquals(cityNames.size, allCitiesID.size)

            val userNamesWithCityIds = allCitiesID.mapIndexed { index, id ->
                "UserFrom${cityNames[index]}" to id[cities.id] as Number
            }

            val generatedIds = users.batchInsert(userNamesWithCityIds) { (userName, cityId) ->
                this[users.id] = userName.substringAfter("UserFrom")
                this[users.name] = userName
                this[users.cityId] = cityId.toInt()
            }

            assertEquals(userNamesWithCityIds.size, generatedIds.size)
            assertEquals(
                userNamesWithCityIds.size.toLong(),
                users.selectAll().where { users.name inList userNamesWithCityIds.map { it.first } }.count()
            )
        }
    }

    @Test
    fun testBatchInsertKeepsGeneratedKeysPairedWithInputRows() {
        val tester = object : Table("generated_key_order") {
            val id = long("id").autoIncrement()
            val label = varchar("label", 50)
            override val primaryKey = PrimaryKey(id)
        }

        withTables(tester) {
            for (size in listOf(0, 1, 2, 17, 128)) {
                tester.deleteAll()
                val labels = List(size) { "row-$size-$it" }
                val inserted = tester.batchInsert(labels) { label ->
                    this[tester.label] = label
                }
                val storedIds = tester.selectAll().associate { it[tester.label] to it[tester.id] }
                assertEqualLists(inserted.map { it[tester.label] }, labels)
                assertEqualLists(inserted.map { it[tester.id] }, labels.map(storedIds::getValue))
            }
        }
    }

    @Test
    fun testBatchInsertUsingMultiRowValues() {
        fun String.trimOracleSyntax(): String = if (currentTestDB in TestDB.ALL_ORACLE_LIKE) substringBefore(") DATA(\"name\")") else this

        withCitiesAndUsers { cities, users, _ ->
            val logCaptor = LogCaptor.forName(exposedLogger.name)
            logCaptor.setLogLevelToDebug()

            // Oracle driver tries to append RETURNING if keys must be generated, which is not compatible with any table value constructor syntax;
            val canReturnKeys = currentDialectTest !is OracleDialect

            val cityNames = listOf("Paris", "Moscow", "Helsinki")
            val allCities = cities.batchInsert(
                cityNames,
                useMultiRowValues = true,
                shouldReturnGeneratedValues = canReturnKeys,
            ) { name ->
                this[cities.name] = name
            }

            assertEquals(cityNames.size, allCities.size)
            // SQL Server wraps a batch insert that returns generated keys in other statements
            val insertLogs = logCaptor.debugLogs.mapNotNull { log -> log.split("; ").firstOrNull { it.startsWith("INSERT ", ignoreCase = true) } }
            assertEquals(1, insertLogs.size, "Expected a single collapsed multi-row INSERT, got: $insertLogs")
            assertEquals(
                cityNames.joinToString { "('$it')" },
                insertLogs.single().substringAfter("VALUES").trim().trimOracleSyntax()
            )

            logCaptor.clearLogs()
            logCaptor.resetLogLevel()
            logCaptor.close()

            // now make sure the generated keys were returned properly even with the new syntax
            if (canReturnKeys) {
                val userNamesWithCityIds = allCities.mapIndexed { index, id ->
                    "UserFrom${cityNames[index]}" to id[cities.id] as Number
                }

                val generatedIds = users.batchInsert(
                    userNamesWithCityIds,
                    useMultiRowValues = true,
                ) { (userName, cityId) ->
                    this[users.id] = userName.substringAfter("UserFrom")
                    this[users.name] = userName
                    this[users.cityId] = cityId.toInt()
                }

                assertEquals(userNamesWithCityIds.size, generatedIds.size)
                assertEquals(
                    userNamesWithCityIds.size.toLong(),
                    users.selectAll().where { users.name inList userNamesWithCityIds.map { it.first } }.count()
                )
            }
        }
    }

    @Tag(NOT_APPLICABLE_TO_R2DBC)
    @Test
    fun testMultiRowValuesInsertRejectsBatchExceedingParameterLimit() {
        // DMLTestsData.Cities has 2 columns, so the 65535 bind-parameter limit
        // is exceeded once more than 32767 rows are batched (for all db except SQLite).
        // SQLite would be exceeded once more than 16383 rows are batched.
        // validateLastBatch() requires a transaction in context, but the statement is never executed.
        withTables(excludeSettings = listOf(TestDB.SQLSERVER), DMLTestsData.Cities) { testDb ->
            val limit = if (testDb == TestDB.SQLITE) 16383 else 32767
            val statement = MultiRowValuesInsertStatement(DMLTestsData.Cities)

            repeat(limit) {
                statement[DMLTestsData.Cities.name] = "City$it"
                statement.addBatch()
            }
            assertDoesNotThrow("Batch at the parameter limit should not throw") {
                statement[DMLTestsData.Cities.name] = "City32767"
                statement.addBatch()
            }

            assertFailsWith<BatchDataInconsistentException>("Batch exceeding the parameter limit should throw") {
                statement[DMLTestsData.Cities.name] = "OneRowTooMany"
                statement.addBatch()
            }
        }
    }

    @Test
    fun testBatchInsertWithoutGeneratedValues() {
        withCitiesAndUsers { cities, _, _ ->
            val cityNames = listOf("Paris", "Moscow", "Helsinki")
            val allCities = cities.batchInsert(
                cityNames,
                shouldReturnGeneratedValues = false,
            ) { name ->
                this[cities.name] = name
            }

            assertEquals(cityNames.size, allCities.size)
            // Stored InsertStatement (batched results) will only hold client-side provided row results
            assertEqualLists(allCities.map { it[cities.name] }, cityNames)
            val exception1 = assertFailsWith<IllegalStateException> {
                allCities.map { it[cities.id] }
            }
            assertContains(exception1.message.orEmpty(), "not in record set")

            val moreCityNames = listOf("Berlin", "Amsterdam")
            val moreCities = cities.batchInsert(
                moreCityNames,
                useMultiRowValues = true,
                shouldReturnGeneratedValues = false,
            ) { name ->
                this[cities.name] = name
            }

            assertEquals(moreCityNames.size, moreCities.size)
            // Stored InsertStatement (multi-row values result) will only hold client-side provided row results
            assertEqualLists(moreCities.map { it[cities.name] }, moreCityNames)
            val exception2 = assertFailsWith<IllegalStateException> {
                moreCities.map { it[cities.id] }
            }
            assertContains(exception2.message.orEmpty(), "not in record set")
        }
    }

    @Test
    fun testBatchInsertWithSequence() {
        val cities = DMLTestsData.Cities
        withTables(cities) {
            val names = List(25) { JavaUUID.randomUUID().toString() }.asSequence()
            cities.batchInsert(names) { name -> this[cities.name] = name }

            val batchesSize = cities.selectAll().count()

            assertEquals(25, batchesSize)
        }
    }

    @Test
    fun batchInsertingUsingEmptySequenceShouldWork() {
        val cities = DMLTestsData.Cities
        withTables(cities) {
            val names = emptySequence<String>()
            cities.batchInsert(names, useMultiRowValues = true) { name -> this[cities.name] = name }

            val batchesSize = cities.selectAll().count()

            assertEquals(0, batchesSize)
        }
    }

    @Test
    fun batchInsertWithIgnoreDoesNotReturnSkippedRows() {
        val tester = object : UUIDTable("batch_ignore_tester") {
            val name = varchar("name", 32)
        }

        withTables(excludeSettings = insertIgnoreUnsupportedDB, tester) {
            val existingId = JavaUUID.randomUUID()
            tester.insert {
                it[tester.id] = existingId
                it[tester.name] = "original"
            }

            val inserted = tester.batchInsert(listOf(existingId), ignore = true) { conflictingId ->
                this[tester.id] = conflictingId
                this[tester.name] = "conflicting"
            }

            assertEqualLists(tester.selectAll().map { it[tester.name] }, listOf("original"))
            assertEqualLists(inserted.map { it[tester.name] }, emptyList())
        }
    }

    @Test
    fun batchInsertWithIgnorePairsGeneratedValuesWithTheRowsTheyBelongTo() {
        val tester = object : IntIdTable("partial_ignore_tester") {
            val name = varchar("name", 32).uniqueIndex()
        }

        // pgjdbc-ng takes the first generated-keys row of every batch entry unconditionally, in
        // PGPreparedStatement.finishRequest, so an entry the database skipped has no row to take and the driver throws
        // out of executeBatch() before any of this reaches Exposed
        val skippedEntryBreaksGeneratedKeys = setOf(TestDB.POSTGRESQLNG)

        withTables(excludeSettings = insertIgnoreUnsupportedDB + skippedEntryBreaksGeneratedKeys, tester) {
            tester.insert { it[tester.name] = "skipped" }

            val inserted = tester.batchInsert(listOf("skipped", "added"), ignore = true) { name ->
                this[tester.name] = name
            }

            val addedId = tester.selectAll().where { tester.name eq "added" }.single()[tester.id]
            assertEqualLists(inserted.map { it[tester.name] }, listOf("added"))
            assertEquals(addedId, inserted.single()[tester.id])
        }
    }

    @Test
    fun testRemoveOnlyBatch() {
        val statement = BatchInsertStatement(DMLTestsData.Cities)

        statement[DMLTestsData.Cities.name] = "Test"
        statement.addBatch()
        assertDoesNotThrow("Removing the only batch should not restore values from empty data") {
            statement.removeLastBatch()
        }
    }

    @Test
    fun testGeneratedKey01() {
        withTables(DMLTestsData.Cities) {
            val id = DMLTestsData.Cities.insert {
                it[DMLTestsData.Cities.name] = "FooCity"
            } get DMLTestsData.Cities.id
            assertEquals(DMLTestsData.Cities.selectAll().last()[DMLTestsData.Cities.id], id)
        }
    }

    object LongIdTable : Table() {
        val id = long("id").autoIncrement()
        val name = text("name")

        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun testGeneratedKey02() {
        withTables(LongIdTable) {
            val id = LongIdTable.insert {
                it[LongIdTable.name] = "Foo"
            } get LongIdTable.id
            assertEquals(LongIdTable.selectAll().last()[LongIdTable.id], id)
        }
    }

    object IntIdTestTable : IntIdTable() {
        val name = text("name")
    }

    @Test
    fun testGeneratedKey03() {
        withTables(IntIdTestTable) {
            val id = IntIdTestTable.insertAndGetId {
                it[IntIdTestTable.name] = "Foo"
            }
            assertEquals(IntIdTestTable.selectAll().last()[IntIdTestTable.id], id)
        }
    }

    @Test
    fun testInsertWithPredefinedId() {
        val stringTable = object : IdTable<String>("stringTable") {
            override val id = varchar("id", 15).entityId()
            val name = varchar("name", 10)
        }
        withTables(stringTable) {
            val entityID = EntityID("id1", stringTable)
            val id1 = stringTable.insertAndGetId {
                it[id] = entityID
                it[name] = "foo"
            }

            stringTable.insertAndGetId {
                it[id] = EntityID("testId", stringTable)
                it[name] = "bar"
            }

            assertEquals(id1, entityID)
            val row1 = stringTable.selectAll().where { stringTable.id eq entityID }.singleOrNull()
            assertEquals(row1?.get(stringTable.id), entityID)

            val row2 = stringTable.selectAll().where { stringTable.id like "id%" }.singleOrNull()
            assertEquals(row2?.get(stringTable.id), entityID)
        }
    }

    @Test
    fun testInsertWithForeignId() {
        val idTable = object : IntIdTable("idTable") {}
        val standardTable = object : Table("standardTable") {
            val externalId = reference("externalId", idTable.id)
        }
        withTables(idTable, standardTable) {
            val id1 = idTable.insertAndGetId {}

            standardTable.insert {
                it[externalId] = id1.value
            }

            val allRecords = standardTable.selectAll().map { it[standardTable.externalId] }
            assertTrue(allRecords == listOf(id1))
        }
    }

    @Test
    fun testInsertWithExpression() {
        val tbl = object : IntIdTable("testInsert") {
            val nullableInt = integer("nullableIntCol").nullable()
            val string = varchar("stringCol", 20)
        }

        fun expression(value: String) = stringLiteral(value).trim().substring(2, 4)

        fun verify(value: String) {
            val row = tbl.selectAll().where { tbl.string eq value }.single()
            assertEquals(row[tbl.string], value)
        }

        withTables(tbl) {
            tbl.insert {
                it[string] = expression(" _exp1_ ")
            }

            verify("exp1")

            tbl.insert {
                it[string] = expression(" _exp2_ ")
                it[nullableInt] = 5
            }

            verify("exp2")

            tbl.insert {
                it[string] = expression(" _exp3_ ")
                it[nullableInt] = null
            }

            verify("exp3")
        }
    }

    @Test
    fun testInsertWithColumnExpression() {
        val tbl1 = object : IntIdTable("testInsert1") {
            val string1 = varchar("stringCol", 20)
        }
        val tbl2 = object : IntIdTable("testInsert2") {
            val string2 = varchar("stringCol", 20).nullable()
        }

        fun verify(value: String) {
            val row = tbl2.selectAll().where { tbl2.string2 eq value }.single()
            assertEquals(row[tbl2.string2], value)
        }

        withTables(tbl1, tbl2) {
            val id = tbl1.insertAndGetId {
                it[string1] = " _exp1_ "
            }

            val expr1 = tbl1.string1.trim().substring(2, 4)
            tbl2.insert {
                it[string2] = wrapAsExpression(tbl1.select(expr1).where { tbl1.id eq id })
            }

            verify("exp1")
        }
    }

    private object OrderedDataTable : IntIdTable() {
        val name = text("name")
        val order = integer("order")
    }

    class OrderedData(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<OrderedData>(OrderedDataTable)

        var name by OrderedDataTable.name
        var order by OrderedDataTable.order
    }

    private object TriggeredProducts : IntIdTable("triggered_products") {
        val name = varchar("name", 50)
    }

    private object TriggeredProductAlerts : IntIdTable("triggered_product_alerts") {
        val name = varchar("name", 50)
    }

    class TriggeredProduct(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<TriggeredProduct>(TriggeredProducts)

        var name by TriggeredProducts.name
    }

    /* #1012 batch inserts that return generated keys fail on SQL Server tables with enabled triggers */
    @Test
    fun testBatchInsertIntoSQLServerTableWithTrigger() {
        withTables(excludeSettings = TestDB.ALL - TestDB.SQLSERVER, TriggeredProducts, TriggeredProductAlerts) {
            exec(
                """
                    CREATE TRIGGER triggered_products_alert ON ${TriggeredProducts.nameInDatabaseCase()}
                    AFTER INSERT AS
                    INSERT INTO ${TriggeredProductAlerts.nameInDatabaseCase()} (${TriggeredProductAlerts.name.name})
                    SELECT i.${TriggeredProducts.name.name} FROM inserted i
                """.trimIndent()
            )

            val names = listOf("a", "b", "c")
            val inserted = TriggeredProducts.batchInsert(names) { name ->
                this[TriggeredProducts.name] = name
            }
            val storedIds = TriggeredProducts.selectAll().associate { it[TriggeredProducts.name] to it[TriggeredProducts.id] }
            assertEqualLists(names.map(storedIds::getValue), inserted.map { it[TriggeredProducts.id] })

            // DAO inserts are flushed with a batch insert that needs the generated ids
            val entities = listOf("d", "e").map { TriggeredProduct.new { name = it } }
            flushCache()
            assertEqualLists(listOf("d", "e"), entities.map { TriggeredProduct[it.id].name })

            assertEquals(5L, TriggeredProductAlerts.selectAll().count())
        }
    }

    // https://github.com/JetBrains/Exposed/issues/192
    @Test
    fun testInsertWithColumnNamedWithKeyword() {
        withTables(OrderedDataTable) {
            val foo = OrderedData.new {
                name = "foo"
                order = 20
            }
            val bar = OrderedData.new {
                name = "bar"
                order = 10
            }

            assertEqualLists(listOf(bar, foo), OrderedData.all().orderBy(OrderedDataTable.order to SortOrder.ASC).toList())
        }
    }

    @Test
    fun testInsertEmojis() {
        val table = object : Table("tmp") {
            val emoji = varchar("emoji", 16)
        }
        val emojis = "\uD83D\uDC68\uD83C\uDFFF\u200D\uD83D\uDC69\uD83C\uDFFF\u200D\uD83D\uDC67\uD83C\uDFFF\u200D\uD83D\uDC66\uD83C\uDFFF"

        withTables(excludeSettings = TestDB.ALL_H2_V2 + TestDB.SQLSERVER, table) { testDb ->
            if (testDb == TestDB.MYSQL_V5) {
                exec("ALTER TABLE ${table.nameInDatabaseCase()} DEFAULT CHARSET utf8mb4, MODIFY emoji VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
            }
            table.insert {
                it[table.emoji] = emojis
            }

            assertEquals(1L, table.selectAll().count())
        }
    }

    @Test
    fun testInsertEmojisWithInvalidLength() {
        val table = object : Table("tmp") {
            val emoji = varchar("emoji", 10)
        }
        val emojis = "\uD83D\uDC68\uD83C\uDFFF\u200D\uD83D\uDC69\uD83C\uDFFF\u200D\uD83D\uDC67\uD83C\uDFFF\u200D\uD83D\uDC66\uD83C\uDFFF"

        withTables(listOf(TestDB.SQLITE, TestDB.H2_V2, TestDB.H2_V2_MYSQL, TestDB.POSTGRESQL, TestDB.POSTGRESQLNG, TestDB.H2_V2_PSQL), table) {
            expectException<IllegalArgumentException> {
                table.insert {
                    it[table.emoji] = emojis
                }
            }
        }
    }

    @Test
    fun testThatColumnLengthCheckedOnInsert() {
        val stringTable = object : IntIdTable("StringTable") {
            val name = varchar("name", 10)
        }

        withTables(stringTable) {
            val veryLongString = "1".repeat(255)
            expectException<IllegalArgumentException> {
                stringTable.insert {
                    it[name] = veryLongString
                }
            }
        }
    }

    @Test
    fun testSubqueryInAnInsertOrUpdateStatement() {
        val tab1 = object : Table("tab1") {
            val id = varchar("id", 10)
        }
        val tab2 = object : Table("tab2") {
            val id = varchar("id", 10)
        }

        withTables(tab1, tab2) {
            // Initial data
            tab2.insert { it[id] = "foo" }
            tab2.insert { it[id] = "bar" }

            // Use sub query in an insert
            tab1.insert { it[id] = tab2.select(tab2.id).where { tab2.id eq "foo" } }

            // Check inserted data
            val insertedId = tab1.select(tab1.id).single()[tab1.id]
            assertEquals("foo", insertedId)

            // Use sub query in an update
            tab1.update({ tab1.id eq "foo" }) { it[id] = tab2.select(tab2.id).where { tab2.id eq "bar" } }

            // Check updated data
            val updatedId = tab1.select(tab1.id).single()[tab1.id]
            assertEquals("bar", updatedId)
        }
    }

    @Test
    fun testGeneratedKey04() {
        val charIdTable = object : IdTable<String>("charId") {
            override val id = varchar("id", 50)
                .clientDefault { JavaUUID.randomUUID().toString() }
                .entityId()
            val foo = integer("foo")

            override val primaryKey: PrimaryKey = PrimaryKey(id)
        }
        withTables(charIdTable) {
            val id = charIdTable.insertAndGetId {
                it[charIdTable.foo] = 5
            }
            assertNotNull(id.value)
        }
    }

    @Tag(NOT_APPLICABLE_TO_R2DBC)
    @Test
    fun testRollbackOnConstraintExceptionWithNormalTransactions() {
        val testTable = object : IntIdTable("TestRollback") {
            val foo = integer("foo").check { it greater 0 }
        }
        val dbToTest = TestDB.enabledDialects() - setOfNotNull(
            TestDB.SQLITE,
            TestDB.MYSQL_V5.takeIf { System.getProperty("exposed.test.mysql8.port") == null }
        )
        Assumptions.assumeTrue(dbToTest.isNotEmpty())
        dbToTest.forEach { db ->
            try {
                try {
                    withDb(db) {
                        SchemaUtils.create(testTable)
                        testTable.insert { it[foo] = 1 }
                        testTable.insert { it[foo] = 0 }
                    }
                    fail("Should fail on constraint > 0 with $db")
                } catch (_: SQLException) {
                    // expected
                }
                withDb(db) {
                    assertTrue(testTable.selectAll().empty())
                }
            } finally {
                withDb(db) {
                    SchemaUtils.drop(testTable)
                }
            }
        }
    }

    @Test
    fun testRollbackOnConstraintExceptionWithSuspendTransactions() {
        val testTable = object : IntIdTable("TestRollback") {
            val foo = integer("foo").check { it greater 0 }
        }
        val dbToTest = TestDB.enabledDialects() - setOfNotNull(
            TestDB.SQLITE,
            TestDB.MYSQL_V5.takeIf { System.getProperty("exposed.test.mysql8.port") == null }
        )
        Assumptions.assumeTrue(dbToTest.isNotEmpty())
        dbToTest.forEach { db ->
            try {
                try {
                    withDb(db) {
                        SchemaUtils.create(testTable)
                    }
                    runBlocking {
                        newSuspendedTransaction(db = db.db) {
                            testTable.insert { it[foo] = 1 }
                            testTable.insert { it[foo] = 0 }
                        }
                    }
                    fail("Should fail on constraint > 0")
                } catch (_: SQLException) {
                    // expected
                }

                withDb(db) {
                    assertTrue(testTable.selectAll().empty())
                }
            } finally {
                withDb(db) {
                    SchemaUtils.drop(testTable)
                }
            }
        }
    }

    @Test
    fun testOptReferenceAllowsNullValues() {
        withTables(EntityTests.Posts) {
            val id1 = EntityTests.Posts.insertAndGetId {
                it[board] = null
                it[category] = null
            }

            val inserted1 = EntityTests.Posts.selectAll().where { EntityTests.Posts.id eq id1 }.single()
            assertNull(inserted1[EntityTests.Posts.board])
            assertNull(inserted1[EntityTests.Posts.category])

            val boardId = EntityTests.Boards.insertAndGetId {
                it[name] = Uuid.random().toString()
            }
            val categoryId = EntityTests.Categories.insert {
                it[title] = "Category"
            }[EntityTests.Categories.uniqueId]

            val id2 = EntityTests.Posts.insertAndGetId {
                it[board] = Op.nullOp()
                it[category] = categoryId
                it[board] = boardId.value
            }

            EntityTests.Posts.deleteWhere { EntityTests.Posts.id eq id2 }

            val nullableCategoryID: Uuid? = categoryId
            val nullableBoardId: Int? = boardId.value
            EntityTests.Posts.insertAndGetId {
                it[board] = Op.nullOp()
                it[category] = nullableCategoryID
                it[board] = nullableBoardId
            }
        }
    }

    class BatchInsertOnConflictDoNothing(
        table: Table,
    ) : BatchInsertStatement(table) {
        override fun prepareSQL(transaction: Transaction, prepared: Boolean) = buildString {
            val insertStatement = super.prepareSQL(transaction, prepared)
            when (val db = currentTestDB) {
                in TestDB.ALL_MYSQL_LIKE -> {
                    append("INSERT IGNORE ")
                    append(insertStatement.substringAfter("INSERT "))
                }
                else -> {
                    append(insertStatement)
                    val identifier = if (db == TestDB.H2_V2_PSQL) "" else "(id) "
                    append(" ON CONFLICT ${identifier}DO NOTHING")
                }
            }
        }
    }

    @Test
    fun testBatchInsertNumberOfInsertedRows() {
        val tab = object : Table("tab") {
            val id = varchar("id", 10).uniqueIndex()
        }

        withTables(excludeSettings = insertIgnoreUnsupportedDB, tab) {
            tab.insert { it[id] = "foo" }

            val executable = BatchInsertOnConflictDoNothing(tab).toExecutable()
            val numInserted = executable.run {
                statement.addBatch()
                statement[tab.id] = "foo"

                statement.addBatch()
                statement[tab.id] = "bar"

                execute(this@withTables)
            }

            assertEquals(1, numInserted)
        }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testInsertIntoNullableGeneratedColumn() {
        withDb { testDb ->
            val generatedTable = object : IntIdTable("generated_table") {
                val amount = integer("amount").nullable()
                val computedAmount = integer("computed_amount").nullable().databaseGenerated().apply {
                    if (testDb == TestDB.ORACLE || testDb in TestDB.ALL_H2_V2) {
                        withDefinition("GENERATED ALWAYS AS (AMOUNT + 1)")
                    } else {
                        withDefinition("GENERATED ALWAYS AS (AMOUNT + 1) STORED")
                    }
                }
            }

            try {
                val computedName = generatedTable.computedAmount.name.inProperCase()
                val computedType = generatedTable.computedAmount.columnType.sqlType()
                val computation = "${generatedTable.amount.name.inProperCase()} + 1"

                val createStatement = """CREATE TABLE ${addIfNotExistsIfSupported()}${generatedTable.tableName.inProperCase()} (
                        ${generatedTable.id.descriptionDdl()},
                        ${generatedTable.amount.descriptionDdl()},
                """.trimIndent()

                when (testDb) {
                    // MariaDB does not support GENERATED ALWAYS AS with any null constraint definition
                    TestDB.MARIADB -> {
                        exec("${createStatement.trimIndent()} $computedName $computedType GENERATED ALWAYS AS ($computation) STORED)")
                    }
                    // SQL SERVER only supports the AS variant if column_type is not defined
                    TestDB.SQLSERVER -> {
                        exec("${createStatement.trimIndent()} $computedName AS ($computation))")
                    }
                    else -> SchemaUtils.create(generatedTable)
                }

                assertFailAndRollback("Generated columns are auto-derived and read-only") {
                    generatedTable.insert {
                        it[amount] = 99
                        it[computedAmount] = 100
                    }
                }

                generatedTable.insert {
                    it[amount] = 99
                }

                val result1 = generatedTable.selectAll().single()
                assertEquals(result1[generatedTable.amount]?.plus(1), result1[generatedTable.computedAmount])

                generatedTable.insert {
                    it[amount] = null
                }

                val result2 = generatedTable.selectAll().where { generatedTable.amount.isNull() }.single()
                assertNull(result2[generatedTable.amount])
                assertNull(result2[generatedTable.computedAmount])
            } finally {
                SchemaUtils.drop(generatedTable)
            }
        }
    }

    @Test
    fun testNoAutoIncrementAppliedToCustomStringPrimaryKey() {
        val tester = object : IdTable<String>("test_no_auto_increment_table") {
            val customId = varchar("custom_id", 128)
            override val primaryKey: PrimaryKey = PrimaryKey(customId)
            override val id: Column<EntityID<String>> = customId.entityId()
        }

        withTables(tester) {
            val result1 = tester.batchInsert(listOf("custom-id-value")) { username ->
                this[tester.customId] = username
            }.single()
            assertEquals("custom-id-value", result1[tester.id].value)
            assertEquals("custom-id-value", result1[tester.customId])
        }
    }

    @Test
    fun testXInsertReturnsValuesFromDefaultExpression() {
        val tester = object : Table() {
            val xDefaultDate = xTimestamp(name = "default_date").defaultExpression(XCurrentTimestamp)
        }

        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_POSTGRES, tester) {
            val entry = tester.insert {}

            assertNotNull(entry[tester.xDefaultDate])
        }
    }

    @Test
    fun testInsertReturnsValuesFromDefaultExpression() {
        val tester = object : Table() {
            val defaultDate = timestamp(name = "default_date").defaultExpression(CurrentTimestamp)
        }

        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_POSTGRES, tester) {
            val entry = tester.insert {}

            assertNotNull(entry[tester.defaultDate])
        }
    }

    @Test
    fun testDatabaseGeneratedUUIDasPrimaryKey() {
        val randomPGUuid = object : CustomFunction<Uuid>("gen_random_uuid", UuidColumnType()) {}
        val randomPGJavaUUID = object : CustomFunction<JavaUUID>("gen_random_uuid", UUIDColumnType()) {}

        val tester = object : IdTable<JavaUUID>("testTestTest") {
            override val id = javaUUID("id").defaultExpression(randomPGJavaUUID).entityId()
            val secondaryId = uuid("secondary_id").defaultExpression(randomPGUuid)
            override val primaryKey = PrimaryKey(id)
        }

        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_POSTGRES, tester) {
            val result = tester.insert {}
            assertNotNull(result[tester.id])
            assertNotNull(result[tester.secondaryId])
        }
    }

    @Test
    fun testDefaultValuesAndNullableColumnsNotInBatchInsertArguments() {
        val tester = object : IntIdTable("test_batch_insert_defaults") {
            val number = integer("number")
            val default = varchar("default", 128).default("default")
            val defaultExpression = varchar("defaultExpression", 128).defaultExpression(stringLiteral("defaultExpression"))
            val nullable = varchar("nullable", 128).nullable()
            val nullableDefaultNull = varchar("nullableDefaultNull", 128).nullable().default(null)
            val nullableDefaultNotNull = varchar("nullableDefaultNotNull", 128).nullable().default("nullableDefaultNotNull")
            val databaseGenerated = integer("databaseGenerated").withDefinition("DEFAULT 1").databaseGenerated()
        }

        val testerWithFakeDefaults = object : IntIdTable("test_batch_insert_defaults") {
            val number = integer("number")
            val default = varchar("default", 128).default("default-fake")
            val defaultExpression = varchar("defaultExpression", 128).defaultExpression(stringLiteral("defaultExpression-fake"))
            val nullable = varchar("nullable", 128).nullable().default("null-fake")
            val nullableDefaultNull = varchar("nullableDefaultNull", 128).nullable().default("null-fake")
            val nullableDefaultNotNull = varchar("nullableDefaultNotNull", 128).nullable().default("nullableDefaultNotNull-fake")
            val databaseGenerated = integer("databaseGenerated").default(-1)
        }

        withTables(tester) {
            testerWithFakeDefaults.batchInsert(listOf(1, 2, 3)) {
                this[testerWithFakeDefaults.number] = 10
            }

            testerWithFakeDefaults.selectAll().forEach {
                assertEquals("default", it[testerWithFakeDefaults.default])
                assertEquals("defaultExpression", it[testerWithFakeDefaults.defaultExpression])
                assertEquals(null, it[testerWithFakeDefaults.nullable])
                assertEquals(null, it[testerWithFakeDefaults.nullableDefaultNull])
                assertEquals("nullableDefaultNotNull", it[testerWithFakeDefaults.nullableDefaultNotNull])
                assertEquals(1, it[testerWithFakeDefaults.databaseGenerated])
            }
        }
    }

    /* EXPOSED-1088 */
    @Test
    fun testBatchInsertAppliesColumnDefaultsToRowsThatLeaveThemUnset() {
        val tester = object : Table("test_batch_insert_mixed_defaults") {
            val name = varchar("name", 32)
            val score = integer("score").default(7)
            val note = varchar("note", 32).nullable().default(null)
        }

        withTables(tester) {
            tester.batchInsert(listOf("a", "b", "c")) { rowName ->
                this[tester.name] = rowName
                when (rowName) {
                    "a" -> this[tester.score] = 5
                    "c" -> this[tester.note] = "x"
                }
            }

            val stored = tester.selectAll().orderBy(tester.name).map {
                Triple(it[tester.name], it[tester.score], it[tester.note])
            }
            assertEqualLists(
                stored,
                listOf(
                    Triple("a", 5, null),
                    Triple("b", 7, null),
                    Triple("c", 7, "x")
                )
            )
        }
    }

    /* EXPOSED-1088 */
    @Test
    fun testBatchInsertUsingMultiRowValuesAppliesDatabaseDefaultToRowsThatLeaveItUnset() {
        val tester = object : Table("test_batch_insert_database_default") {
            val name = varchar("name", 32)
            val note = varchar("note", 32).defaultExpression(stringLiteral("fromDb")).nullable()
        }

        withTables(tester) {
            val inserted = tester.batchInsert(listOf("a", "b"), useMultiRowValues = true) { rowName ->
                this[tester.name] = rowName
                if (rowName == "a") this[tester.note] = "setByRow"
            }

            val stored = tester.selectAll().orderBy(tester.name).map { it[tester.name] to it[tester.note] }
            assertEqualLists(stored, listOf("a" to "setByRow", "b" to "fromDb"))

            val returnedNotes = assertDoesNotThrow { inserted.map { it[tester.note] } }
            assertEquals("setByRow", returnedNotes.first())
            // It's not null for Postgres and null for other
            assertContains(listOf(null, "fromDb"), returnedNotes.last())
        }
    }

    /* EXPOSED-1088 */
    @Test
    fun testBatchInsertFailsWhenOnlySomeRowsSetAColumnWithADatabaseEvaluatedDefault() {
        val defaultExpressionTester = object : Table("test_batch_insert_database_default") {
            val name = varchar("name", 32)
            val note = varchar("note", 32).defaultExpression(stringLiteral("fromDb")).nullable()
        }
        val databaseGeneratedTester = object : Table("test_batch_insert_database_generated") {
            val name = varchar("name", 32)
            val generated = integer("generated").withDefinition("DEFAULT 1").databaseGenerated()
        }

        withTables(defaultExpressionTester, databaseGeneratedTester) {
            expectException<BatchDataInconsistentException> {
                defaultExpressionTester.batchInsert(listOf("a", "b")) { rowName ->
                    this[defaultExpressionTester.name] = rowName
                    if (rowName == "a") this[defaultExpressionTester.note] = "setByRow"
                }
            }

            expectException<BatchDataInconsistentException> {
                databaseGeneratedTester.batchInsert(listOf("a", "b"), useMultiRowValues = true) { rowName ->
                    this[databaseGeneratedTester.name] = rowName
                    if (rowName == "a") this[databaseGeneratedTester.generated] = 5
                }
            }
        }
    }

    @Test
    fun testInsertOfDefaultValuesOnly() {
        val defaultAmount = 101
        val defaultLabel = "none"
        val defaultsOnlyTable = object : Table("defaults_only") {
            val amount = integer("amount").default(defaultAmount)
            val label = varchar("label", 32).default(defaultLabel)
            val active = bool("active").nullable()
        }

        withTables(defaultsOnlyTable) {
            defaultsOnlyTable.insert { }

            val defaultsOnlyInserted = (defaultsOnlyTable.amount eq defaultAmount) and
                (defaultsOnlyTable.label like defaultLabel) and
                defaultsOnlyTable.active.isNull()
            assertEquals(1, defaultsOnlyTable.selectAll().where { defaultsOnlyInserted }.count())
        }
    }
}
