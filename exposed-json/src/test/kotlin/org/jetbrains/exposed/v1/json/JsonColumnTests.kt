package org.jetbrains.exposed.v1.json

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ArraySerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.exceptions.UnsupportedByDialectException
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.currentDialectTest
import org.jetbrains.exposed.v1.tests.shared.assertEqualCollections
import org.jetbrains.exposed.v1.tests.shared.assertEqualLists
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.jetbrains.exposed.v1.tests.shared.assertTrue
import org.jetbrains.exposed.v1.tests.shared.expectException
import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class JsonColumnTests : DatabaseTestsBase() {
    @Test
    fun testInsertAndSelect() {
        withJsonTable { tester, _, _, _ ->
            val newData = DataHolder(User("Pro", "Alpha"), 999, true, "A")
            val newId = tester.insertAndGetId {
                it[jsonColumn] = newData
            }

            val newResult = tester.selectAll().where { tester.id eq newId }.singleOrNull()
            assertEquals(newData, newResult?.get(JsonTestsData.JsonTable.jsonColumn))
        }
    }

    @Test
    fun testUpdate() {
        withJsonTable { tester, _, data1, _ ->
            assertEquals(data1, tester.selectAll().single()[JsonTestsData.JsonTable.jsonColumn])

            val updatedData = data1.copy(active = false)
            tester.update {
                it[jsonColumn] = updatedData
            }

            assertEquals(updatedData, tester.selectAll().single()[JsonTestsData.JsonTable.jsonColumn])
        }
    }

    @Test
    fun testSelectWithSliceExtract() {
        withJsonTable(exclude = TestDB.ALL_H2_V2) { tester, user1, data1, _ ->
            val pathPrefix = if (currentDialectTest is PostgreSQLDialect) "" else "."
            // SQLServer & Oracle return null if extracted JSON is not scalar
            val requiresScalar = currentDialectTest is SQLServerDialect || currentDialectTest is OracleDialect
            val isActive = JsonTestsData.JsonTable.jsonColumn.extract<Boolean>("${pathPrefix}active", toScalar = requiresScalar)
            val result1 = tester.select(isActive).singleOrNull()
            assertEquals(data1.active, result1?.get(isActive))

            val storedUser = JsonTestsData.JsonTable.jsonColumn.extract<User>("${pathPrefix}user", toScalar = false)
            val result2 = tester.select(storedUser).singleOrNull()
            assertEquals(user1, result2?.get(storedUser))

            val path = if (currentDialectTest is PostgreSQLDialect) arrayOf("user", "name") else arrayOf(".user.name")
            val username = JsonTestsData.JsonTable.jsonColumn.extract<String>(*path)
            val result3 = tester.select(username).singleOrNull()
            assertEquals(user1.name, result3?.get(username))
        }
    }

    /* EXPOSED-1093 */
    @Test
    fun testGroupByExtract() {
        withJsonTable(exclude = TestDB.ALL_H2_V2) { tester, user1, data1, _ ->
            repeat(2) {
                tester.insert { it[jsonColumn] = data1.copy(user = User("Pro", null)) }
            }

            // a bound argument becomes a separate parameter in every clause that renders the expression, which the
            // database does not match to the select list, so the expression is computed once in a subquery
            val path = if (currentDialectTest is PostgreSQLDialect) arrayOf("user", "name") else arrayOf(".user.name")
            val username = tester.jsonColumn.extract<String>(*path).alias("username")
            val extracted = tester.select(username, tester.id).alias("extracted")
            val count = extracted[tester.id].count()

            val result = extracted.select(extracted[username], count)
                .groupBy(extracted[username])
                .orderBy(extracted[username])
                .toList()

            assertEqualLists(result.map { it[extracted[username]] to it[count] }, listOf(user1.name to 1L, "Pro" to 2L))
        }
    }

    @Test
    fun testSelectWhereWithExtract() {
        withJsonTable(exclude = TestDB.ALL_H2_V2) { tester, _, data1, _ ->
            val newId = tester.insertAndGetId {
                it[jsonColumn] = data1.copy(logins = 1000)
            }

            // Postgres requires type casting to compare json field as integer value in DB
            val logins = if (currentDialectTest is PostgreSQLDialect) {
                JsonTestsData.JsonTable.jsonColumn.extract<Int>("logins").castTo(IntegerColumnType())
            } else {
                JsonTestsData.JsonTable.jsonColumn.extract<Int>(".logins")
            }
            val tooManyLogins = logins greaterEq 1000

            val result = tester.select(tester.id).where { tooManyLogins }.singleOrNull()
            assertEquals(newId, result?.get(tester.id))
        }
    }

    @Test
    fun testWithNonSerializableClass() {
        data class Fake(val number: Int)

        withDb {
            expectException<SerializationException> {
                // Throws with message: Serializer for class 'Fake' is not found.
                // Please ensure that class is marked as '@Serializable' and that the serialization compiler plugin is applied.
                val tester = object : Table("tester") {
                    val jCol = json<Fake>("j_col", Json)
                }
            }
        }
    }

    @Test
    fun testDAOFunctionsWithJsonColumn() {
        val dataTable = JsonTestsData.JsonTable
        val dataEntity = JsonTestsData.JsonEntity

        withTables(dataTable) { testDb ->
            val dataA = DataHolder(User("Admin", "Alpha"), 10, true, null)
            val newUser = dataEntity.new {
                jsonColumn = dataA
            }

            assertEquals(dataA, dataEntity.findById(newUser.id)?.jsonColumn)

            val updatedUser = dataA.copy(user = User("Lead", "Beta"))
            dataTable.update {
                it[jsonColumn] = updatedUser
            }

            assertEquals(updatedUser, dataEntity.all().single().jsonColumn)

            if (testDb !in TestDB.ALL_H2_V2) {
                dataEntity.new { jsonColumn = dataA }
                val path = if (currentDialectTest is PostgreSQLDialect) {
                    arrayOf("user", "team")
                } else {
                    arrayOf(".user.team")
                }
                val userTeam = JsonTestsData.JsonTable.jsonColumn.extract<String>(*path)
                val userInTeamB = dataEntity.find { userTeam like "B%" }.single()

                assertEquals(updatedUser, userInTeamB.jsonColumn)
            }
        }
    }

    private val jsonContainsNotSupported = TestDB.entries -
        (TestDB.ALL_POSTGRES + TestDB.ALL_MYSQL_MARIADB)

    @Test
    fun testJsonContains() {
        withJsonTable(exclude = jsonContainsNotSupported) { tester, user1, data1, testDb ->
            val alphaTeamUser = user1.copy(team = "Alpha")
            val newId = tester.insertAndGetId {
                it[jsonColumn] = data1.copy(user = alphaTeamUser)
            }

            val userIsInactive = JsonTestsData.JsonTable.jsonColumn.contains("{\"active\":false}")
            val result = tester.selectAll().where { userIsInactive }.toList()
            assertEquals(0, result.size)

            val alphaTeamUserAsJson = "{\"user\":${Json.encodeToString(alphaTeamUser)}}"
            var userIsInAlphaTeam = JsonTestsData.JsonTable.jsonColumn.contains(stringLiteral(alphaTeamUserAsJson))
            assertEquals(1, tester.selectAll().where { userIsInAlphaTeam }.count())

            // test target contains candidate at specified path
            if (testDb in TestDB.ALL_MYSQL_LIKE) {
                userIsInAlphaTeam = JsonTestsData.JsonTable.jsonColumn.contains("\"Alpha\"", ".user.team")
                val alphaTeamUsers = tester.select(tester.id).where { userIsInAlphaTeam }
                assertEquals(newId, alphaTeamUsers.single()[tester.id])
            }
        }
    }

    @Test
    fun testJsonExists() {
        withJsonTable(exclude = TestDB.ALL_H2_V2 + TestDB.SQLSERVER) { tester, _, data1, testDb ->
            val maximumLogins = 1000
            val teamA = "A"
            val newId = tester.insertAndGetId {
                it[jsonColumn] = data1.copy(user = data1.user.copy(team = teamA), logins = maximumLogins)
            }

            val optional = if (testDb in TestDB.ALL_MYSQL_LIKE) "one" else null

            // test data at path root '$' exists by providing no path arguments
            val hasAnyData = JsonTestsData.JsonTable.jsonColumn.exists(optional = optional)
            assertEquals(2, tester.selectAll().where { hasAnyData }.count())

            val hasFakeKey = JsonTestsData.JsonTable.jsonColumn.exists(".fakeKey", optional = optional)
            assertEquals(0, tester.selectAll().where { hasFakeKey }.count())

            val hasLogins = JsonTestsData.JsonTable.jsonColumn.exists(".logins", optional = optional)
            assertEquals(2, tester.selectAll().where { hasLogins }.count())

            // test data at path exists with filter condition & optional arguments
            val testDialect = currentDialectTest
            if (testDialect is OracleDialect || testDialect is PostgreSQLDialect) {
                val filterPath = if (testDialect is OracleDialect) {
                    "?(@.logins == $maximumLogins)"
                } else {
                    ".logins ? (@ == $maximumLogins)"
                }
                val hasMaxLogins = JsonTestsData.JsonTable.jsonColumn.exists(filterPath)
                val usersWithMaxLogin = tester.select(tester.id).where { hasMaxLogins }
                assertEquals(newId, usersWithMaxLogin.single()[tester.id])

                val (jsonPath, optionalArg) = if (testDialect is OracleDialect) {
                    $$"?(@.user.team == $team)" to "PASSING '$teamA' AS \"team\""
                } else {
                    $$".user.team ? (@ == $team)" to "{\"team\":\"$teamA\"}"
                }
                val isOnTeamA = JsonTestsData.JsonTable.jsonColumn.exists(jsonPath, optional = optionalArg)
                val usersOnTeamA = tester.select(tester.id).where { isOnTeamA }
                assertEquals(newId, usersOnTeamA.single()[tester.id])
            }
        }
    }

    @Test
    fun testJsonExtractWithArrays() {
        withJsonArrays(exclude = TestDB.ALL_H2_V2) { tester, singleId, _, testDb ->
            val path1 = if (currentDialectTest is PostgreSQLDialect) {
                arrayOf("users", "0", "team")
            } else {
                arrayOf(".users[0].team")
            }
            val firstIsOnTeamA = JsonTestsData.JsonArrays.groups.extract<String>(*path1) eq "Team A"
            assertEquals(singleId, tester.selectAll().where { firstIsOnTeamA }.single()[tester.id])

            // older MySQL and MariaDB versions require non-scalar extracted value from JSON Array
            val toScalar = testDb != TestDB.MYSQL_V5
            val path2 = if (currentDialectTest is PostgreSQLDialect) "0" else "[0]"
            val firstNumber = JsonTestsData.JsonArrays.numbers.extract<Int>(path2, toScalar = toScalar)
            assertEqualCollections(listOf(100, 3), tester.select(firstNumber).map { it[firstNumber] })
        }
    }

    @Test
    fun testJsonContainsWithArrays() {
        withJsonArrays(exclude = jsonContainsNotSupported) { tester, _, tripleId, testDb ->
            val hasSmallNumbers = JsonTestsData.JsonArrays.numbers.contains("[3, 5]")
            assertEquals(tripleId, tester.selectAll().where { hasSmallNumbers }.single()[tester.id])

            if (testDb in TestDB.ALL_MYSQL_LIKE) {
                val hasUserNameB = JsonTestsData.JsonArrays.groups.contains("\"B\"", ".users[0].name")
                assertEquals(tripleId, tester.selectAll().where { hasUserNameB }.single()[tester.id])
            }
        }
    }

    @Test
    fun testJsonExistsWithArrays() {
        withJsonArrays(exclude = TestDB.ALL_H2_V2 + TestDB.SQLSERVER) { tester, _, tripleId, testDb ->
            val optional = if (testDb in TestDB.ALL_MYSQL_LIKE) "one" else null

            val hasMultipleUsers = JsonTestsData.JsonArrays.groups.exists(".users[1]", optional = optional)
            assertEquals(tripleId, tester.selectAll().where { hasMultipleUsers }.single()[tester.id])

            val hasAtLeast3Numbers = JsonTestsData.JsonArrays.numbers.exists("[2]", optional = optional)
            assertEquals(tripleId, tester.selectAll().where { hasAtLeast3Numbers }.single()[tester.id])
        }
    }

    @Test
    fun testJsonContainsWithIterables() {
        val iterables = object : IntIdTable("iterables") {
            val userList = json<List<User>>("user_list", Json.Default)
            val userSet = json<Set<User>>("user_set", Json.Default)
            val userArray = json<Array<User>>("user_array", Json.Default)
            val stringList = json<List<String>>("string_list", Json.Default)
        }

        fun selectIdWhere(condition: () -> Op<Boolean>): List<EntityID<Int>> {
            val query = iterables.select(iterables.id).where(condition())
            return query.map { it[iterables.id] }
        }

        withTables(excludeSettings = jsonContainsNotSupported, iterables) {
            val user1 = User("A", "Team A")
            val user2 = User("B", "Team B")
            val stringsWithApostrophes = listOf("They're", "O'", "Connor's")
            val id1 = iterables.insertAndGetId {
                it[userList] = listOf(user1, user2)
                it[userSet] = setOf(user1)
                it[userArray] = arrayOf(user1, user2)
                it[stringList] = listOf("Kotlin", "Java")
            }
            val id2 = iterables.insertAndGetId {
                it[userList] = listOf(user2)
                it[userSet] = setOf(user2)
                it[userArray] = arrayOf(user1, user2)
                it[stringList] = stringsWithApostrophes
            }

            assertEqualLists(listOf(id1), selectIdWhere { iterables.userList.contains(listOf(user1)) })
            assertEqualLists(listOf(id2), selectIdWhere { iterables.userSet.contains(setOf(user2)) })
            assertEqualLists(listOf(id1, id2), selectIdWhere { iterables.userArray.contains(arrayOf(user1, user2)) })
            assertEqualLists(listOf(id2), selectIdWhere { iterables.stringList.contains(stringsWithApostrophes) })
        }
    }

    @Test
    fun testJsonWithDefaults() {
        val defaultUser = User("UNKNOWN", "UNASSIGNED")
        val defaultTester = object : Table("default_tester") {
            val user1 = json<User>("user_1", Json.Default).default(defaultUser)
            val user2 = json<User>("user_2", Json.Default).clientDefault { defaultUser }
        }

        withDb { testDb ->
            if (testDb == TestDB.MYSQL_V5) {
                expectException<UnsupportedByDialectException> {
                    SchemaUtils.createMissingTablesAndColumns(defaultTester)
                }
            } else {
                SchemaUtils.createMissingTablesAndColumns(defaultTester)
                assertTrue(defaultTester.exists())
                // ensure defaults match returned metadata defaults
                val alters = SchemaUtils.statementsRequiredToActualizeScheme(defaultTester)
                assertTrue(alters.isEmpty())

                defaultTester.insert {}

                defaultTester.selectAll().single().also {
                    assertEquals(defaultUser.name, it[defaultTester.user1].name)
                    assertEquals(defaultUser.team, it[defaultTester.user1].team)

                    assertEquals(defaultUser.name, it[defaultTester.user2].name)
                    assertEquals(defaultUser.team, it[defaultTester.user2].team)
                }

                SchemaUtils.drop(defaultTester)
            }
        }
    }

    @Test
    fun testJsonDefaultWithSingleQuote() {
        val defaultUser = User("O'Brien", "Alpha\\Beta")
        val defaultTester = object : Table("default_quote_tester") {
            val user1 = json<User>("user_1", Json.Default).default(defaultUser)
        }

        withDb { testDb ->
            if (testDb != TestDB.MYSQL_V5) {
                SchemaUtils.create(defaultTester)
                try {
                    defaultTester.insert {}
                    val row = defaultTester.selectAll().single()
                    assertEquals(defaultUser, row[defaultTester.user1])
                } finally {
                    SchemaUtils.drop(defaultTester)
                }
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun testLoggerWithJsonCollections() {
        val iterables = object : Table("iterables_tester") {
            val userList = json("user_list", Json.Default, ListSerializer(User.serializer()))
            val intList = json<List<Int>>("int_list", Json.Default)
            val userArray = json("user_array", Json.Default, ArraySerializer(User.serializer()))
            val intArray = json<IntArray>("int_array", Json.Default)
        }

        withTables(iterables) {
            // the logger is left in to test that it does not throw ClassCastException on insertion of iterables
            addLogger(StdOutSqlLogger)

            val user1 = User("A", "Team A")
            val user2 = User("B", "Team B")
            val integerList = listOf(1, 2, 3)
            val integerArray = intArrayOf(1, 2, 3)
            iterables.insert {
                it[userList] = listOf(user1, user2)
                it[intList] = integerList
                it[userArray] = arrayOf(user1, user2)
                it[intArray] = integerArray
            }

            val result = iterables.selectAll().single()
            assertEqualCollections(listOf(user1, user2), result[iterables.userList])
            assertEqualCollections(integerList, result[iterables.intList])
            assertContentEquals(arrayOf(user1, user2), result[iterables.userArray])
            assertContentEquals(integerArray, result[iterables.intArray])
        }
    }

    @Test
    fun testJsonWithNullableColumn() {
        val tester = object : IntIdTable("nullable_tester") {
            val user = json<User>("user", Json.Default).nullable()
        }

        withTables(tester) { testDb ->
            val nullId = tester.insertAndGetId {
                it[user] = null
            }
            val nonNullId = tester.insertAndGetId {
                it[user] = User("A", "Team A")
            }

            val result1 = tester.select(tester.user).where { tester.id eq nullId }.single()
            assertNull(result1[tester.user])

            val result2 = tester.select(tester.user).where { tester.id eq nonNullId }.single()
            assertNotNull(result2[tester.user])

            val batchData = listOf(null, User("B", "Team B"))
            val batchSql = mutableListOf<String>()
            tester.batchInsert(batchData) { user ->
                this[tester.user] = user

                batchSql += this.prepareSQL(this@withTables, prepared = true)
            }
            assertEquals(batchData.size, batchSql.size)
            val expectedMarker = when (testDb) {
                in TestDB.ALL_POSTGRES -> "?::json"
                else -> "?"
            }
            assertTrue(batchSql.all { it.contains(expectedMarker, ignoreCase = true) })
        }
    }

    @Test
    fun testJsonWithUpsert() {
        withJsonTable { tester, _, _, _ ->
            val newData = DataHolder(User("Pro", "Alpha"), 999, true, "A")
            val newId = tester.insertAndGetId {
                it[jsonColumn] = newData
            }

            val newData2 = newData.copy(active = false)
            tester.upsert {
                it[tester.id] = newId
                it[jsonColumn] = newData2
            }

            val newResult = tester.selectAll().where { tester.id eq newId }.singleOrNull()
            assertEquals(newData2, newResult?.get(JsonTestsData.JsonTable.jsonColumn))
        }
    }

    @Test
    fun testJsonWithTransformer() {
        val tester = object : Table("tester") {
            val numbers: Column<DoubleArray> = json<IntArray>("numbers", Json.Default).transform(
                wrap = { DoubleArray(it.size) { i -> 1.0 * it[i] } },
                unwrap = { IntArray(it.size) { i -> it[i].toInt() } }
            )
        }

        withTables(tester) {
            val data = doubleArrayOf(1.0, 2.0, 3.0)
            tester.insert {
                it[numbers] = data
            }

            assertContentEquals(data, tester.selectAll().single()[tester.numbers])
        }
    }

    @Test
    fun testJsonAsDefault() {
        val defaultUser = User("name", "team")
        val tester = object : IntIdTable("testJsonAsDefault") {
            val value = json<User>("value", Json.Default)
                .default(defaultUser)
        }

        val testerDatabaseGenerated = object : IntIdTable("testJsonAsDefault") {
            val value = json<User>("value", Json.Default)
                .databaseGenerated()
        }

        // MySQL versions prior to 8.0.13 do not accept default values on JSON columns
        withTables(excludeSettings = listOf(TestDB.MYSQL_V5), tester) {
            testerDatabaseGenerated.insert { }

            val value = testerDatabaseGenerated.selectAll().single()[tester.value]
            assertEquals(defaultUser, value)
        }
    }

    @Test
    fun testJsonCast() {
        val tester = object : IntIdTable("cast_tester") {
            val info = varchar("info", 32)
        }

        // MariaDB does not allow casting to JSON: https://mariadb.com/docs/server/reference/sql-functions/string-functions/cast
        withTables(excludeSettings = setOf(TestDB.MARIADB), tester) { testDb ->
            val newUser = User("Pro", "Alpha")
            val newInfo = Json.encodeToString(newUser)
            tester.insert {
                it[tester.info] = newInfo
            }

            // If <User> type wasn't specified, the type would be JsonColumnType<String>, which means the input string
            // would be treated as a JSON of a single string instead, which is not very useful.
            // So this allows users to cast supported types, like columns storing valid JSON strings, to JSON of any format.
            val infoAsJson = tester.info.castToJson<User>()
            val result = tester.select(tester.info, infoAsJson).single()

            assertEquals(newInfo, result[tester.info])
            assertEquals(newUser, result[infoAsJson])
        }
    }

    private val textIsNotClob = TestDB.ALL - TestDB.ALL_ORACLE_LIKE

    @Test
    fun testJsonStoredAsClob() {
        val textTester = object : IntIdTable("json_large_text_tester") {
            val payload = text("payload")
        }
        val jsonTester = object : IntIdTable("json_large_text_tester") {
            val payload = json<User>("payload", Json.Default)
        }

        val newUser = User("Pro", "Alpha")
        var writtenAsText: EntityID<Int>? = null
        var writtenAsJson: EntityID<Int>? = null

        withTables(excludeSettings = textIsNotClob, textTester) {
            val columnDdl = textTester.payload.descriptionDdl()
            kotlin.test.assertTrue(
                columnDdl.contains("CLOB"),
                "The column must be created as a CLOB for this test to exercise anything, but was: $columnDdl"
            )

            inTopLevelTransaction {
                maxAttempts = 1
                val textId = textTester.insertAndGetId { it[payload] = Json.encodeToString(newUser) }
                val jsonId = jsonTester.insertAndGetId { it[payload] = newUser }
                writtenAsText = textId
                writtenAsJson = jsonId

                for (id in listOf(textId, jsonId)) {
                    val row = jsonTester.selectAll().where { jsonTester.id eq id }.single()
                    assertEquals(newUser, row[jsonTester.payload])
                }
            }

            inTopLevelTransaction {
                maxAttempts = 1
                for (id in listOf(assertNotNull(writtenAsText), assertNotNull(writtenAsJson))) {
                    val row = jsonTester.selectAll().where { jsonTester.id eq id }.single()
                    assertEquals(newUser, row[jsonTester.payload])
                }
            }
        }
    }
}
