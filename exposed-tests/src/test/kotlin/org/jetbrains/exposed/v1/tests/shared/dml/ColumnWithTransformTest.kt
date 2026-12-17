package org.jetbrains.exposed.v1.tests.shared.dml

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.ColumnWithTransform
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.dao.entityCache
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.shared.assertEqualLists
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ColumnWithTransformTest : DatabaseTestsBase() {

    data class TransformDataHolder(val value: Int)

    class DataHolderTransformer : ColumnTransformer<Int, TransformDataHolder> {
        override fun unwrap(value: TransformDataHolder): Int = value.value
        override fun wrap(value: Int): TransformDataHolder = TransformDataHolder(value)
    }

    class DataHolderNullableTransformer : ColumnTransformer<Int?, TransformDataHolder?> {
        override fun unwrap(value: TransformDataHolder?): Int? = value?.value
        override fun wrap(value: Int?): TransformDataHolder? = value?.let { TransformDataHolder(it) }
    }

    class DataHolderNullTransformer : ColumnTransformer<Int, TransformDataHolder?> {
        override fun unwrap(value: TransformDataHolder?): Int = value?.value ?: 0
        override fun wrap(value: Int): TransformDataHolder? = if (value == 0) null else TransformDataHolder(value)
    }

    class DataHolderNullColumnTransformer : ColumnTransformer<Int?, TransformDataHolder> {
        override fun unwrap(value: TransformDataHolder): Int? = if (value.value == -1) null else value.value
        override fun wrap(value: Int?): TransformDataHolder {
            return if (value == null) {
                TransformDataHolder(-1)
            } else {
                TransformDataHolder(value)
            }
        }
    }

    @Test
    fun testRecursiveUnwrap() {
        val tester1 = object : IntIdTable() {
            val value = integer("value")
                .transform(DataHolderTransformer())
                .nullable()
        }

        val columnType1 = tester1.value.columnType as? ColumnWithTransform<Int, TransformDataHolder>
        assertNotNull(columnType1)
        assertEquals(1, columnType1.unwrapRecursive(TransformDataHolder(1)))
        assertNull(columnType1.unwrapRecursive(null))

        // Transform null into non-nullable value
        val tester2 = object : IntIdTable() {
            val value = integer("value")
                .nullTransform(DataHolderNullTransformer())
        }

        val columnType2 = tester2.value.columnType as? ColumnWithTransform<Int, TransformDataHolder?>
        assertNotNull(columnType2)
        assertEquals(1, columnType2.unwrapRecursive(TransformDataHolder(1)))
        assertEquals(0, columnType2.unwrapRecursive(null))

        val tester3 = object : IntIdTable() {
            val value = integer("value")
                .transform(DataHolderTransformer())
                .nullable()
                .transform(wrap = { it?.value ?: 0 }, unwrap = { TransformDataHolder(it ?: 0) })
        }

        val columnType3 = tester3.value.columnType as? ColumnWithTransform<TransformDataHolder?, Int?>
        assertNotNull(columnType3)
        assertEquals(1, columnType3.unwrapRecursive(1))
        assertEquals(0, columnType3.unwrapRecursive(null))
    }

    @Test
    fun testSimpleTransforms() {
        val tester = object : IntIdTable() {
            val v1 = integer("v1")
                .transform(wrap = { TransformDataHolder(it) }, unwrap = { it.value })
            val v2 = integer("v2")
                .nullable()
                .transform(wrap = { it?.let { TransformDataHolder(it) } }, unwrap = { it?.value })
            val v3 = integer("v3")
                .transform(wrap = { TransformDataHolder(it) }, unwrap = { it.value })
                .nullable()
        }

        withTables(tester) {
            val id1 = tester.insertAndGetId {
                it[v1] = TransformDataHolder(1)
                it[v2] = TransformDataHolder(2)
                it[v3] = TransformDataHolder(3)
            }
            val entry1 = tester.selectAll().where { tester.id eq id1 }.first()
            assertEquals(1, entry1[tester.v1].value)
            assertEquals(2, entry1[tester.v2]?.value)
            assertEquals(3, entry1[tester.v3]?.value)

            val id2 = tester.insertAndGetId {
                it[v1] = TransformDataHolder(1)
                it[v2] = null
                it[v3] = null
            }
            val entry2 = tester.selectAll().where { tester.id eq id2 }.first()
            assertEquals(1, entry2[tester.v1].value)
            assertEquals(null, entry2[tester.v2])
            assertEquals(null, entry2[tester.v3])
        }
    }

    @Test
    fun testNestedTransforms() {
        val tester = object : IntIdTable() {
            val v1 = integer("v1")
                .transform(DataHolderTransformer())
                .transform(wrap = { it.value.toString() }, unwrap = { TransformDataHolder(it.toInt()) })

            val v2 = integer("v2")
                .transform(DataHolderTransformer())
                .transform(wrap = { it.value.toString() }, unwrap = { TransformDataHolder(it.toInt()) })
                .nullable()

            val v3 = integer("v3")
                .transform(DataHolderTransformer())
                .nullable()
                .transform(wrap = { it?.value.toString() }, unwrap = { it?.let { it1 -> TransformDataHolder(it1.toInt()) } })

            val v4 = integer("v4")
                .nullable()
                .transform(DataHolderNullableTransformer())
                .transform(wrap = { it?.value.toString() }, unwrap = { it?.let { it1 -> TransformDataHolder(it1.toInt()) } })
        }

        withTables(tester) {
            val id1 = tester.insertAndGetId {
                it[v1] = "1"
                it[v2] = "2"
                it[v3] = "3"
                it[v4] = "4"
            }
            val entry1 = tester.selectAll().where { tester.id eq id1 }.first()
            assertEquals("1", entry1[tester.v1])
            assertEquals("2", entry1[tester.v2])
            assertEquals("3", entry1[tester.v3])
            assertEquals("4", entry1[tester.v4])

            val id2 = tester.insertAndGetId {
                it[v1] = "1"
                it[v2] = null
                it[v3] = null
                it[v4] = null
            }
            val entry2 = tester.selectAll().where { tester.id eq id2 }.first()
            assertEquals("1", entry2[tester.v1])
            assertEquals(null, entry2[tester.v2])
            assertEquals(null, entry2[tester.v3])
            assertEquals(null, entry2[tester.v4])
        }
    }

    @Test
    fun testReadTransformedValuesFromInsertStatement() {
        val tester = object : IntIdTable() {
            val v1 = integer("v1").transform(DataHolderTransformer())
            val v2 = integer("v2").nullTransform(DataHolderNullTransformer())
        }

        withTables(tester) {
            val statement = tester.insert {
                it[v1] = TransformDataHolder(1)
                it[tester.v2] = null
            }

            assertEquals(1, statement[tester.v1].value)
            assertEquals(null, statement[tester.v2])
        }
    }

    object TransformTable : IntIdTable("transform_table") {
        val simple = integer("simple")
            .default(1)
            .transform(DataHolderTransformer())
        val chained = varchar("chained", length = 128)
            .transform(wrap = { it.toInt() }, unwrap = { it.toString() })
            .transform(DataHolderTransformer())
            .default(TransformDataHolder(2))
    }

    class TransformEntity(id: EntityID<Int>) : IntEntity(id) {
        var simple by TransformTable.simple
        var chained by TransformTable.chained

        companion object : IntEntityClass<TransformEntity>(TransformTable)
    }

    @Test
    fun testTransformedValuesWithDAO() {
        withTables(TransformTable) {
            val entity = TransformEntity.new {
                this.simple = TransformDataHolder(120)
                this.chained = TransformDataHolder(240)
            }

            val row = TransformTable.selectAll().first()
            assertEquals(TransformDataHolder(120), row[TransformTable.simple])
            assertEquals(TransformDataHolder(240), row[TransformTable.chained])

            assertEquals(TransformDataHolder(120), entity.simple)
            assertEquals(TransformDataHolder(240), entity.chained)
        }
    }

    @Test
    fun testEntityWithDefaultValue() {
        withTables(TransformTable) {
            val entity = TransformEntity.new {}

            assertEquals(TransformDataHolder(1), entity.simple)
            assertEquals(TransformDataHolder(2), entity.chained)

            val entry = TransformTable.selectAll().first()

            assertEquals(1, entry[TransformTable.simple].value)
            assertEquals(2, entry[TransformTable.chained].value)
        }
    }

    private data class CustomId(val id: Uuid)

    @Test
    fun testTransformIdColumn() {
        val tester = object : IdTable<CustomId>() {
            override val id: Column<EntityID<CustomId>> = uuid("id")
                .transform(wrap = { CustomId(it) }, unwrap = { it.id })
                .entityId()

            override val primaryKey: PrimaryKey = PrimaryKey(id)
        }

        val referenceTester = object : IntIdTable() {
            val reference = reference("reference", tester)
        }

        withTables(tester, referenceTester) {
            tester.insert {
                it[id] = CustomId(Uuid.parseHexDash("00000000-0000-0000-0000-000000000000"))
            }
            val transformedId = tester.selectAll().single()[tester.id]

            referenceTester.insert {
                it[reference] = transformedId
            }
            val referenceId = referenceTester.selectAll().single()[referenceTester.reference]
            assertEquals(referenceId, transformedId)
        }
    }

    @Test
    fun testNullToNonNullTransform() {
        val tester = object : IntIdTable("tester") {
            val value = integer("value")
                .nullable()
                .transform(wrap = { if (it == -1) null else it }, unwrap = { it ?: -1 })
        }

        val rawTester = object : IntIdTable("tester") {
            val value = integer("value").nullable()
        }

        withTables(tester) {
            tester.insert {
                it[value] = null
            }
            assertEquals(null, tester.selectAll().single()[tester.value])
            assertEquals(-1, rawTester.selectAll().single()[rawTester.value])
        }
    }

    @Test
    fun testNullToNonNullRecursiveTransform() {
        val tester = object : IntIdTable("tester") {
            val value = integer("value")
                .nullable()
                .transform(wrap = { if (it == -1) null else it }, unwrap = { it ?: -1 })
                .transform(DataHolderNullableTransformer())
        }

        val rawTester = object : IntIdTable("tester") {
            val value = long("value").nullable()
        }

        withTables(tester) {
            val id1 = tester.insertAndGetId {
                it[value] = TransformDataHolder(100)
            }
            assertEquals(100, tester.selectAll().where { tester.id eq id1 }.single()[tester.value]?.value)
            assertEquals(100, rawTester.selectAll().where { rawTester.id eq id1 }.single()[rawTester.value])

            val id2 = tester.insertAndGetId {
                it[value] = null
            }
            assertEquals(null, tester.selectAll().where { tester.id eq id2 }.single()[tester.value]?.value)
            assertEquals(-1, rawTester.selectAll().where { rawTester.id eq id2 }.single()[rawTester.value])
        }
    }

    @Test
    fun testNullTransform() {
        val tester = object : IntIdTable("tester") {
            val value = integer("value")
                .nullTransform(DataHolderNullTransformer())
        }

        val rawTester = object : IntIdTable("tester") {
            val value = integer("value")
        }

        withTables(tester) {
            val result = tester.insert {
                it[value] = null
            }
            assertEquals(null, result[tester.value])
            assertEquals(null, tester.selectAll().single()[tester.value])
            assertEquals(0, rawTester.selectAll().single()[rawTester.value])
        }
    }

    @Test
    fun testDefaults() {
        val tester = object : IntIdTable() {
            val value = integer("value")
                .transform(DataHolderTransformer())
                .default(TransformDataHolder(1))
        }

        withTables(tester) {
            val entry = tester.insert {}
            assertEquals(1, entry[tester.value].value)
            assertEquals(1, tester.selectAll().first()[tester.value].value)
        }
    }

    @Test
    fun testTransformBatchInsert() {
        val tester = object : IntIdTable("transform-test-batch-insert") {
            val v1 = integer("v1")
                .transform(wrap = { TransformDataHolder(it) }, unwrap = { it.value })
        }

        withTables(tester) {
            tester.batchInsert(listOf(1, 2, 3)) {
                this[tester.v1] = TransformDataHolder(it)
            }

            assertEqualLists(listOf(1, 2, 3), tester.selectAll().orderBy(tester.v1).map { it[tester.v1].value })
        }
    }

    @Test
    fun testUpdate() {
        val tester = object : IntIdTable("transform-test-update") {
            val v1 = integer("v1")
                .transform(wrap = { TransformDataHolder(it) }, unwrap = { it.value })
        }

        withTables(tester) {
            val id = tester.insertAndGetId {
                it[v1] = TransformDataHolder(1)
            }

            tester.update(where = { tester.id eq id }) {
                it[tester.v1] = TransformDataHolder(2)
            }

            assertEquals(2, tester.selectAll().first()[tester.v1].value)
        }
    }

    @Test
    fun testWrapRowWithAliases() {
        withTables(TransformTable) {
            TransformEntity.new {
                simple = TransformDataHolder(10)
            }
            entityCache.clear()

            val tableAlias = TransformTable.alias("table_alias")
            val e2 = tableAlias.selectAll().map { TransformEntity.wrapRow(it, tableAlias) }.first()
            assertEquals(10, e2.simple.value)
            entityCache.clear()

            val queryAlias = TransformTable.selectAll().alias("query_alias")
            val e3 = queryAlias.selectAll().map { TransformEntity.wrapRow(it, queryAlias) }.first()
            assertEquals(10, e3.simple.value)
        }
    }

    @Test
    fun testReadObjectPassedToDelegate() {
        data class DateHolder(val value: String)

        // Prefix is added only on reading the value from the table via `readObject` method
        // `eagerLoading` is set to true to get String (instead of CLOB) inside `readObject` immediately
        class TextWithPrefixColumnType(val prefix: String) : TextColumnType(eagerLoading = true) {
            override fun readObject(rs: RowApi, index: Int): Any {
                return "${prefix}${super.readObject(rs, index)}"
            }
        }

        fun Table.textWithPrefix(name: String, prefix: String): Column<String> =
            registerColumn(name, TextWithPrefixColumnType(prefix))

        val transformer = object : ColumnTransformer<String, DateHolder> {
            override fun wrap(value: String): DateHolder = DateHolder(value)
            override fun unwrap(value: DateHolder): String = value.value
        }

        val tester = object : Table("tester") {
            val dateTime = textWithPrefix("text_with_prefix", prefix = "###").transform(transformer)
        }

        val testValue = "test_value"

        withTables(tester) {
            val holder = DateHolder(testValue)

            tester.insert {
                it[dateTime] = holder
            }

            val result = tester.selectAll().single()[tester.dateTime]
            assertEquals("###$testValue", result.value)
        }
    }

    @Test
    fun testNullColumnTransformBasic() {
        val tester = object : IntIdTable("tester") {
            val value = integer("value")
                .nullable()
                .nonNullTransform(DataHolderNullColumnTransformer())
        }

        val rawTester = object : IntIdTable("tester") {
            val value = integer("value").nullable()
        }

        withTables(tester) {
            val id1 = tester.insertAndGetId {
                it[tester.value] = TransformDataHolder(-1)
            }

            assertEquals(TransformDataHolder(-1), tester.selectAll().where { tester.id eq id1 }.single()[tester.value])
            assertNull(rawTester.selectAll().where { rawTester.id eq id1 }.single()[rawTester.value])

            val id2 = tester.insertAndGetId {
                it[tester.value] = TransformDataHolder(42)
            }
            assertEquals(TransformDataHolder(42), tester.selectAll().where { tester.id eq id2 }.single()[tester.value])
            assertEquals(42, rawTester.selectAll().where { rawTester.id eq id2 }.single()[rawTester.value])
        }
    }

    @Test
    fun testNullColumnTransformWithLambda() {
        val tester = object : IntIdTable("tester") {
            val value = integer("value")
                .nullable()
                .nonNullTransform(
                    wrap = { if (it == null) TransformDataHolder(-1) else TransformDataHolder(it) },
                    unwrap = { if (it.value == -1) null else it.value }
                )
        }

        val rawTester = object : IntIdTable("tester") {
            val value = integer("value").nullable()
        }

        withTables(tester) {
            val id1 = tester.insertAndGetId {
                it[tester.value] = TransformDataHolder(100)
            }
            assertEquals(100, tester.selectAll().where { tester.id eq id1 }.single()[tester.value].value)
            assertEquals(100, rawTester.selectAll().where { rawTester.id eq id1 }.single()[rawTester.value])

            val id2 = tester.insertAndGetId {
                it[tester.value] = TransformDataHolder(-1)
            }
            assertEquals(TransformDataHolder(-1), tester.selectAll().where { tester.id eq id2 }.single()[tester.value])
            assertNull(rawTester.selectAll().where { rawTester.id eq id2 }.single()[rawTester.value])
        }
    }

    @Test
    fun testNullColumnTransformTextColumn() {
        val tester = object : IntIdTable("tester") {
            val description = text("description")
                .nullable()
                .nonNullTransform(
                    wrap = { it?.trim() ?: "" },
                    unwrap = { it.ifEmpty { null } }
                )
        }

        val rawTester = object : IntIdTable("tester") {
            val description = text("description").nullable()
        }

        withTables(tester) {
            val id1 = tester.insertAndGetId {
                it[tester.description] = "  hello  "
            }
            assertEquals("hello", tester.selectAll().where { tester.id eq id1 }.single()[tester.description])
            assertEquals("  hello  ", rawTester.selectAll().where { rawTester.id eq id1 }.single()[rawTester.description])

            val id2 = tester.insertAndGetId {
                it[tester.description] = ""
            }
            assertEquals("", tester.selectAll().where { tester.id eq id2 }.single()[tester.description])
            assertNull(rawTester.selectAll().where { rawTester.id eq id2 }.single()[rawTester.description])
        }
    }

    @Test
    fun testNullColumnTransformWithUpdate() {
        val tester = object : IntIdTable("tester") {
            val value = integer("value")
                .nullable()
                .nonNullTransform(DataHolderNullColumnTransformer())
        }

        withTables(tester) {
            val id = tester.insertAndGetId {
                it[tester.value] = TransformDataHolder(1)
            }

            tester.update(where = { tester.id eq id }) {
                it[tester.value] = TransformDataHolder(-1)
            }

            assertEquals(TransformDataHolder(-1), tester.selectAll().first()[tester.value])
        }
    }

    data class StringHolder(val value: String)

    @Test
    fun testTransformedVarcharValueIsQuotedInExpandedBatchInsert() {
        val tester = object : Table("transform_literal_batch") {
            val id = integer("id")
            val name = varchar("name", 50).transform(wrap = { StringHolder(it) }, unwrap = { it.value })

            override val primaryKey = PrimaryKey(id)
        }

        withExpandedSql(
            tester,
            statement = {
                tester.batchInsert(listOf("O'Brien")) { value ->
                    this[tester.id] = 1
                    this[tester.name] = StringHolder(value)
                }
                assertEquals(StringHolder("O'Brien"), tester.selectAll().single()[tester.name])
            },
            check = { assertTrue(it.contains("'O''Brien'"), "transformed value was not rendered as a string literal: $it") }
        )
    }

    @Test
    fun testTransformedVarcharValueIsQuotedInExpandedUpsert() {
        val tester = object : Table("transform_literal_upsert") {
            val id = integer("id")
            val name = varchar("name", 50)
                .transform(wrap = { StringHolder(it) }, unwrap = { it.value })
                .transform(wrap = { it.value }, unwrap = { StringHolder(it) })

            override val primaryKey = PrimaryKey(id)
        }

        withExpandedSql(
            tester,
            statement = {
                tester.upsert {
                    it[tester.id] = 1
                    it[tester.name] = "abc"
                }
                assertEquals("abc", tester.selectAll().single()[tester.name])
            },
            check = { assertTrue(it.contains("'abc'"), "nested transformed value was not rendered as a string literal: $it") }
        )
    }

    @Test
    fun testTransformedArrayValueIsRenderedAsArrayLiteral() {
        val tester = object : Table("transform_literal_array") {
            val id = integer("id")
            val numbers = array<Int>("numbers").transform(wrap = { it.toSet() }, unwrap = { it.toList() })

            override val primaryKey = PrimaryKey(id)
        }
        val arrayTypeUnsupportedDb = TestDB.ALL - (TestDB.ALL_POSTGRES + TestDB.H2_V2 + TestDB.H2_V2_PSQL).toSet()

        withExpandedSql(
            tester,
            excludeSettings = arrayTypeUnsupportedDb,
            statement = {
                tester.batchInsert(listOf(setOf(1, 2, 3))) { value ->
                    this[tester.id] = 1
                    this[tester.numbers] = value
                }
                assertEquals(setOf(1, 2, 3), tester.selectAll().single()[tester.numbers])
            },
            check = {
                assertTrue(it.contains("[1,2,3]"), "transformed array was not rendered as an array literal: $it")
                assertFalse(it.contains("[Ljava"), "transformed array was rendered with Array.toString(): $it")
            }
        )
    }

    private fun withExpandedSql(
        table: Table,
        excludeSettings: Collection<TestDB> = emptyList(),
        statement: JdbcTransaction.() -> Unit,
        check: (String) -> Unit
    ) {
        val capture = object : StatementInterceptor {
            val renderedStatements = mutableListOf<String>()

            override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                renderedStatements += context.expandArgs(transaction)
            }
        }

        withTables(excludeSettings = excludeSettings, table) {
            capture.renderedStatements.clear()
            registerInterceptor(capture)
            statement()
            unregisterInterceptor(capture)

            val writes = capture.renderedStatements.filter {
                it.contains(table.tableName, ignoreCase = true) && !it.startsWith("SELECT", ignoreCase = true)
            }
            assertTrue(writes.isNotEmpty(), "the write statement was not captured")
            writes.forEach(check)
        }
    }
}
