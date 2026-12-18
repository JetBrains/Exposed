package org.jetbrains.exposed.v1.tests.shared.types

import org.jetbrains.exposed.v1.core.StdOutSqlLogger
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.literal
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.currentDialectTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BinaryColumnTypeTests : DatabaseTestsBase() {

    private object BinaryTestTable : Table("binary_cast_simple") {
        val id = integer("id")
        val data = binary("data", 4)

        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun testLongerValueDoesNotMatchStoredValue() {
        withTables(excludeSettings = TestDB.ALL - TestDB.ALL_H2_V2, BinaryTestTable) {
            addLogger(StdOutSqlLogger)
            BinaryTestTable.insert {
                it[id] = 1
                it[data] = byteArrayOf(1, 2, 3, 4)
            }

            // A different value that merely starts with the same four bytes.
            val longerValue = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

            val matches = BinaryTestTable.selectAll().where { BinaryTestTable.data eq longerValue }.count()

            assertEquals(
                0L,
                matches,
                "an 8-byte value matched the stored 4-byte row - the comparison argument was " +
                    "truncated to its first 4 bytes by cast(? as VARBINARY(4))"
            )
        }
    }

    private object BinaryRenderingTable : Table("binary_rendering_test") {
        val id = integer("id")
        val data = binary("data")

        override val primaryKey = PrimaryKey(id)
    }

    private object LengthParameterizedBinaryRenderingTable : Table("binary_length_rendering_test") {
        val id = integer("id")
        val data = binary("data", 255)

        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun testBinaryValueIsNotRenderedAsRawTextInDisplayedSQL() {
        // binary() without a length is not supported by Oracle, SQL Server, MySQL, and MariaDB,
        // nor by the Oracle and SQL Server H2 compatibility modes, so the test is skipped there.
        assertBinaryValuesAreRenderedAsHexLiterals(
            BinaryRenderingTable,
            excludeSettings = TestDB.ALL_MYSQL_MARIADB + TestDB.ALL_ORACLE_LIKE + TestDB.ALL_SQLSERVER_LIKE
        ) { value ->
            BinaryRenderingTable.insert {
                it[id] = 1
                it[data] = value
            }
        }
    }

    @Test
    fun testLengthParameterizedBinaryValueIsNotRenderedAsRawTextInDisplayedSQL() {
        // binary(length) is supported by every dialect, so this also covers the rendering on
        // MySQL, MariaDB, Oracle, and SQL Server, where the lengthless form cannot be created.
        assertBinaryValuesAreRenderedAsHexLiterals(LengthParameterizedBinaryRenderingTable) { value ->
            LengthParameterizedBinaryRenderingTable.insert {
                it[id] = 1
                it[data] = value
            }
        }
    }

    // EXPOSED-1181: the hex rendering is shared with bound values and covered by the tests above; unique to
    // the literal path is only the PostgreSQL ::bytea suffix.
    @Test
    fun testBinaryLiteralIsRenderedAsHexLiteralInDisplayedSQL() {
        val capture = object : StatementInterceptor {
            val renderedStatements = mutableListOf<String>()

            override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                renderedStatements += context.expandArgs(transaction)
            }
        }

        var isPostgreSql = false
        withTables(LengthParameterizedBinaryRenderingTable) {
            isPostgreSql = currentDialectTest is PostgreSQLDialect
            registerInterceptor(capture)

            LengthParameterizedBinaryRenderingTable.selectAll()
                .where { LengthParameterizedBinaryRenderingTable.data eq literal(byteArrayOf(1, 2, 3)) }
                .toList()

            unregisterInterceptor(capture)
        }

        val rendered = capture.renderedStatements.single()
        assertTrue(rendered.contains("010203"), "binary literal was not hex-encoded in displayed SQL: $rendered")
        if (isPostgreSql) {
            assertTrue(rendered.contains("::bytea"), "PostgreSQL binary literal lost its ::bytea suffix: $rendered")
        } else {
            assertFalse(rendered.contains("::bytea"), "non-PostgreSQL binary literal gained a ::bytea suffix: $rendered")
        }
    }

    private fun assertBinaryValuesAreRenderedAsHexLiterals(
        table: Table,
        excludeSettings: Set<TestDB> = emptySet(),
        insertBinaryValue: (ByteArray) -> Unit
    ) {
        val forgedValue = "payload\nFAKE_LOG_LINE_MARKER insert into audit values(1)".toByteArray()
        val expectedHex = forgedValue.joinToString(separator = "") { eachByte -> "%02x".format(eachByte) }

        val capture = object : StatementInterceptor {
            val renderedStatements = mutableListOf<String>()

            override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                renderedStatements += context.expandArgs(transaction)
            }
        }

        withTables(excludeSettings = excludeSettings, table) {
            registerInterceptor(capture)

            insertBinaryValue(forgedValue)

            unregisterInterceptor(capture)
        }

        val inserts = capture.renderedStatements.filter { it.contains(table.tableName, ignoreCase = true) }
        assertTrue(inserts.isNotEmpty(), "the insert statement was not captured")

        inserts.forEach { rendered ->
            assertTrue(
                rendered.contains(expectedHex),
                "binary value was not hex-encoded in displayed SQL: $rendered"
            )
            assertFalse(
                rendered.contains("FAKE_LOG_LINE_MARKER"),
                "binary value appeared as raw text in displayed SQL, allowing forged log entries: $rendered"
            )
            assertFalse(
                rendered.contains("::bytea"),
                "bound binary value gained the PostgreSQL literal-only ::bytea suffix: $rendered"
            )
        }
    }
}
