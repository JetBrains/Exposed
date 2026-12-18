package org.jetbrains.exposed.v1.tests.shared.types

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.exceptions.UnsupportedByDialectException
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.shared.assertEqualLists
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.jetbrains.exposed.v1.tests.shared.assertTrue
import org.jetbrains.exposed.v1.tests.shared.expectException
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ArrayLiteralColumnTypeTests : DatabaseTestsBase() {
    private val arrayLiteralUnsupportedDb = TestDB.ALL - TestDB.POSTGRESQL

    enum class Mood(val label: String) { HAPPY("happy"), SAD("sad"), WEIRD("weird, \"quoted\" {label}") }

    data class Member(val id: Long, val role: String?)

    /** A user-defined composite `(id, role)`, which no driver has a codec for. */
    class MemberColumnType : ColumnType<Member>() {
        override fun sqlType(): String = "array_literal_member"

        override fun notNullValueToDB(value: Member): Any =
            "(${value.id},${value.role?.let { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" } ?: ""})"

        override fun valueFromDB(value: Any): Member {
            val fields = parseComposite(value.toString())
            return Member(fields[0]!!.toLong(), fields[1])
        }
    }

    object ArrayLiteralTable : IntIdTable("array_literal_table") {
        val moods = arrayLiteral<Mood?>(
            "moods",
            CustomEnumerationColumnType("moods", "array_literal_mood", { value -> Mood.entries.single { it.label == value.toString() } }, { it.label })
        )
        val members = arrayLiteral("members", MemberColumnType()).nullable()
        val strings = arrayLiteral<String?>("strings", TextColumnType()).default(emptyList())
        val longs = arrayLiteral("longs", LongColumnType()).nullable()
    }

    private fun JdbcTransaction.withArrayLiteralTable(statement: () -> Unit) {
        try {
            exec("DROP TABLE IF EXISTS ${ArrayLiteralTable.nameInDatabaseCase()}")
            exec("DROP TYPE IF EXISTS array_literal_mood")
            exec("DROP TYPE IF EXISTS array_literal_member")
            exec("CREATE TYPE array_literal_mood AS ENUM ('happy', 'sad', 'weird, \"quoted\" {label}')")
            exec("CREATE TYPE array_literal_member AS (id BIGINT, role TEXT)")
            SchemaUtils.create(ArrayLiteralTable)
            statement()
        } finally {
            SchemaUtils.drop(ArrayLiteralTable)
            exec("DROP TYPE IF EXISTS array_literal_mood")
            exec("DROP TYPE IF EXISTS array_literal_member")
        }
    }

    /** Asserts that [block] fails because of a multidimensional value, rather than because the delegate could not convert an element. */
    private inline fun assertMultidimensionalValueRejected(message: String? = null, block: () -> Unit) {
        val exception = assertFailsWith<IllegalStateException>(message, block)
        kotlin.test.assertTrue(exception.message.orEmpty().startsWith("Multidimensional array values are not supported"), exception.message)
    }

    private val trickyStrings = listOf("plain", "", "NULL", "null", null, "with,comma", "with \"quotes\"", "back\\slash", " padded ", "{braces}", "it's")

    private val sampleMembers = listOf(
        Member(1, "outer"),
        Member(2, null),
        Member(3, ""),
        Member(4, "with,comma (and) \"quotes\" back\\slash"),
    )

    @Test
    fun testInsertAndSelect() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                val id = ArrayLiteralTable.insertAndGetId {
                    it[moods] = listOf(Mood.HAPPY, null, Mood.WEIRD)
                    it[strings] = trickyStrings
                    it[longs] = listOf(Long.MIN_VALUE, 0L, Long.MAX_VALUE)
                }

                val row = ArrayLiteralTable.selectAll().where { ArrayLiteralTable.id eq id }.single()
                assertEqualLists(listOf(Mood.HAPPY, null, Mood.WEIRD), row[ArrayLiteralTable.moods])
                assertEqualLists(trickyStrings, row[ArrayLiteralTable.strings])
                assertEqualLists(listOf(Long.MIN_VALUE, 0L, Long.MAX_VALUE), row[ArrayLiteralTable.longs]!!)

                // check what the database itself stored, independently of the column type's own decoding
                val stored = exec(
                    "SELECT moods[2] IS NULL, moods[3]::text, strings[5] IS NULL, strings[3], cardinality(strings) " +
                        "FROM ${ArrayLiteralTable.nameInDatabaseCase()}"
                ) { rs ->
                    rs.next()
                    listOf(rs.getBoolean(1), rs.getString(2), rs.getBoolean(3), rs.getString(4), rs.getInt(5))
                }
                assertEqualLists(listOf(true, Mood.WEIRD.label, true, "NULL", trickyStrings.size), stored!!)
            }
        }
    }

    @Test
    fun testEmptyAndNullArrays() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                ArrayLiteralTable.insert {
                    it[moods] = emptyList()
                    it[members] = null
                    it[longs] = null
                }

                val row = ArrayLiteralTable.selectAll().single()
                assertTrue(row[ArrayLiteralTable.moods].isEmpty())
                assertNull(row[ArrayLiteralTable.members])
                assertTrue(row[ArrayLiteralTable.strings].isEmpty())
                assertNull(row[ArrayLiteralTable.longs])
            }
        }
    }

    @Test
    fun testUpdateAndWhere() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                ArrayLiteralTable.insert {
                    it[moods] = listOf(Mood.SAD)
                }

                ArrayLiteralTable.update({ ArrayLiteralTable.moods eq listOf(Mood.SAD) }) {
                    it[strings] = trickyStrings
                }

                val row = ArrayLiteralTable.selectAll().where { ArrayLiteralTable.strings eq trickyStrings }.single()
                assertEqualLists(trickyStrings, row[ArrayLiteralTable.strings])
            }
        }
    }

    @Test
    fun testCompositeElements() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                ArrayLiteralTable.insert {
                    it[moods] = emptyList()
                    it[ArrayLiteralTable.members] = listOf(Member(0, "initial"))
                }

                ArrayLiteralTable.update({ ArrayLiteralTable.members eq listOf(Member(0, "initial")) }) {
                    it[ArrayLiteralTable.members] = sampleMembers
                }

                val row = ArrayLiteralTable.selectAll().where { ArrayLiteralTable.members eq sampleMembers }.single()
                assertEqualLists(sampleMembers, row[ArrayLiteralTable.members]!!)

                val stored = exec(
                    "SELECT (members[2]).role IS NULL, (members[3]).role, (members[4]).role FROM ${ArrayLiteralTable.nameInDatabaseCase()}"
                ) { rs ->
                    rs.next()
                    listOf(rs.getBoolean(1), rs.getString(2), rs.getString(3))
                }
                assertEqualLists(listOf(true, sampleMembers[2].role, sampleMembers[3].role), stored!!)
            }
        }
    }

    @Test
    fun testLiteralExpression() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                ArrayLiteralTable.insert {
                    it[moods] = listOf(Mood.HAPPY)
                    it[strings] = trickyStrings
                }

                val literal = LiteralOp(ArrayLiteralTable.strings.columnType, trickyStrings)
                assertEquals(1L, ArrayLiteralTable.selectAll().where { ArrayLiteralTable.strings eq literal }.count())
            }
        }
    }

    data class Box(val x1: Double, val y1: Double, val x2: Double, val y2: Double)

    /**
     * The built-in `box` type, whose array delimiter is a semicolon. Its corner coordinates are extracted from any
     * representation, as drivers decode `box[]` arrays themselves.
     */
    class BoxColumnType : ColumnType<Box>() {
        override fun sqlType(): String = "BOX"

        override fun notNullValueToDB(value: Box): Any = "(${value.x1},${value.y1}),(${value.x2},${value.y2})"

        override fun valueFromDB(value: Any): Box {
            val (x1, y1, x2, y2) = Regex("-?\\d+(\\.\\d+)?").findAll(value.toString()).map { it.value.toDouble() }.toList()
            return Box(x1, y1, x2, y2)
        }
    }

    object BoxArrayTable : Table("array_literal_box_table") {
        val boxes = arrayLiteral<Box?>("boxes", BoxColumnType(), delimiter = ';')
    }

    // PostgreSQL stores a box with its upper right corner first, so these are already in its canonical form
    private val sampleBoxes = listOf(Box(1.0, 1.0, 0.0, 0.0), null, Box(3.5, 3.0, -2.0, 2.0))

    @Test
    fun testNonCommaDelimiter() {
        withTables(excludeSettings = arrayLiteralUnsupportedDb, BoxArrayTable) {
            BoxArrayTable.insert {
                it[boxes] = sampleBoxes
            }

            assertEqualLists(sampleBoxes, BoxArrayTable.selectAll().single()[BoxArrayTable.boxes])

            val stored = exec("SELECT boxes::text FROM ${BoxArrayTable.nameInDatabaseCase()}") { rs ->
                rs.next()
                rs.getString(1)
            }
            assertEquals("{(1,1),(0,0);NULL;(3.5,3),(-2,2)}", stored)

            BoxArrayTable.deleteAll()
            exec("INSERT INTO ${BoxArrayTable.nameInDatabaseCase()} (boxes) VALUES ('{{(1,1),(0,0)}}')")
            assertMultidimensionalValueRejected {
                BoxArrayTable.selectAll().single()[BoxArrayTable.boxes]
            }
        }
    }

    data class Polygon(val coordinates: List<Double>)

    /** The built-in `polygon` type. Its coordinates are extracted from any representation, as drivers decode `polygon[]` arrays themselves. */
    class PolygonColumnType : ColumnType<Polygon>() {
        override fun sqlType(): String = "POLYGON"

        override fun notNullValueToDB(value: Polygon): Any =
            value.coordinates.chunked(2).joinToString(",", "(", ")") { (x, y) -> "($x,$y)" }

        override fun valueFromDB(value: Any): Polygon =
            Polygon(Regex("-?\\d+(\\.\\d+)?").findAll(value.toString()).map { it.value.toDouble() }.toList())
    }

    object PolygonArrayTable : Table("array_literal_polygon_table") {
        val polygons = arrayLiteral<Polygon?>("polygons", PolygonColumnType())
    }

    @Test
    fun testGeometricElements() {
        val polygons = listOf(Polygon(listOf(0.0, 0.0, 1.0, 1.0, 1.0, 0.0)), null, Polygon(listOf(-1.5, 2.0, 3.0, 4.0, 5.0, -6.0)))
        withTables(excludeSettings = arrayLiteralUnsupportedDb, PolygonArrayTable) {
            PolygonArrayTable.insert {
                it[PolygonArrayTable.polygons] = polygons
            }

            assertEqualLists(polygons, PolygonArrayTable.selectAll().single()[PolygonArrayTable.polygons])

            PolygonArrayTable.deleteAll()
            exec("""INSERT INTO ${PolygonArrayTable.nameInDatabaseCase()} (polygons) VALUES ('{{"((0,0),(1,1),(1,0))"}}')""")
            assertMultidimensionalValueRejected {
                PolygonArrayTable.selectAll().single()[PolygonArrayTable.polygons]
            }
        }
    }

    object BinaryArrayTable : Table("array_literal_binary_table") {
        val blobs = arrayLiteral<ByteArray?>("blobs", BinaryColumnType(16))
    }

    // pgjdbc decodes each bytea element into a byte[], so a nested dimension of bytea elements is a byte[][]
    @Test
    fun testBinaryElements() {
        val blobs = listOf(byteArrayOf(1, 2), null, byteArrayOf(), byteArrayOf(-1))
        withTables(excludeSettings = arrayLiteralUnsupportedDb, BinaryArrayTable) {
            BinaryArrayTable.insert {
                it[BinaryArrayTable.blobs] = blobs
            }

            val stored = BinaryArrayTable.selectAll().single()[BinaryArrayTable.blobs]
            assertEqualLists(blobs.map { it?.toList() }, stored.map { it?.toList() })

            BinaryArrayTable.deleteAll()
            exec("""INSERT INTO ${BinaryArrayTable.nameInDatabaseCase()} (blobs) VALUES ('{{"\\x0102"},{"\\x03"}}')""")
            assertMultidimensionalValueRejected {
                BinaryArrayTable.selectAll().single()[BinaryArrayTable.blobs]
            }
        }
    }

    // drivers may keep resources allocated until an array is freed, so it must be freed whether it is converted or rejected
    @Test
    fun testJdbcArrayIsFreed() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            listOf(arrayOf("a", "b") to false, arrayOf(arrayOf("a"), arrayOf("b")) to true).forEach { (elements, isNested) ->
                var freed = false
                val array = proxy<java.sql.Array> { method ->
                    when (method) {
                        "getArray" -> elements
                        "free" -> null.also { freed = true }
                        else -> null
                    }
                }
                val row = proxy<RowApi> { method -> if (method == "getObject") array else null }

                val result = runCatching { ArrayLiteralTable.strings.columnType.readObject(row, 1) }
                if (isNested) {
                    assertTrue(result.exceptionOrNull()?.message.orEmpty().startsWith("Multidimensional array values are not supported"))
                } else {
                    assertEqualLists(listOf("a", "b"), result.getOrThrow() as List<*>)
                }
                assertTrue(freed)
            }
        }
    }

    private inline fun <reified T> proxy(crossinline handler: (method: String) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> T::class.java.simpleName
                "hashCode" -> 0
                "equals" -> false
                else -> handler(method.name)
            }
        } as T

    @Test
    fun testNullFirstElement() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                ArrayLiteralTable.insert {
                    it[moods] = listOf(null, Mood.SAD)
                    it[strings] = listOf(null, "a")
                }

                val row = ArrayLiteralTable.selectAll().single()
                assertEqualLists(listOf(null, Mood.SAD), row[ArrayLiteralTable.moods])
                assertEqualLists(listOf(null, "a"), row[ArrayLiteralTable.strings])
            }
        }
    }

    // PostgreSQL does not enforce the declared number of dimensions, so a one-dimensional column can store a matrix
    @Test
    fun testMultidimensionalValueIsRejected() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            withArrayLiteralTable {
                // includes values whose inner dimension has a single element, or only NULL elements
                listOf("{{a,b},{c,d}}", "{{a},{b}}", "{{NULL},{NULL}}", "{{NULL,a}}").forEach { literal ->
                    ArrayLiteralTable.deleteAll()
                    exec("INSERT INTO ${ArrayLiteralTable.nameInDatabaseCase()} (moods, strings) VALUES ('{}', '$literal')")

                    assertMultidimensionalValueRejected(literal) {
                        ArrayLiteralTable.selectAll().single()[ArrayLiteralTable.strings]
                    }
                }
            }
        }
    }

    @Test
    fun testNestedDecodedArrayIsRejected() {
        withDb(excludeSettings = arrayLiteralUnsupportedDb) {
            val nested = arrayOf(arrayOf("a", "b"), arrayOf("c", "d"))
            assertMultidimensionalValueRejected {
                ArrayLiteralTable.strings.columnType.valueFromDB(nested)
            }
        }
    }

    @Test
    fun testInvalidDelimiter() {
        listOf('"', '\\', '{', '}', ' ').forEach { delimiter ->
            assertFailsWith<IllegalArgumentException> {
                ArrayLiteralColumnType(LongColumnType(), delimiter)
            }
        }
    }

    @Test
    fun testUnsupportedDialect() {
        withDb(db = arrayLiteralUnsupportedDb) {
            expectException<UnsupportedByDialectException> {
                ArrayLiteralTable.longs.columnType.sqlType()
            }
        }
    }
}

/** Splits a composite literal `(a,"b",)` into its fields, where an unquoted empty field is a SQL `NULL`. */
internal fun parseComposite(literal: String): List<String?> {
    val body = literal.trim().removePrefix("(").removeSuffix(")")
    val fields = ArrayList<String?>()
    val current = StringBuilder()
    var inQuotes = false
    var wasQuoted = false
    var i = 0
    while (i < body.length) {
        when (val c = body[i]) {
            '\\' -> current.append(body[++i])
            '"' if inQuotes && i + 1 < body.length && body[i + 1] == '"' -> current.append(body[++i])
            '"' -> {
                inQuotes = !inQuotes
                wasQuoted = true
            }
            ',' if !inQuotes -> {
                fields.add(if (wasQuoted || current.isNotEmpty()) current.toString() else null)
                current.setLength(0)
                wasQuoted = false
            }
            else -> current.append(c)
        }
        i++
    }
    fields.add(if (wasQuoted || current.isNotEmpty()) current.toString() else null)
    return fields
}
