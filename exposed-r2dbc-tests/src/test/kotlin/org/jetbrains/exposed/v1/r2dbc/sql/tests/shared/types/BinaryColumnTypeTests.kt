package org.jetbrains.exposed.v1.r2dbc.sql.tests.shared.types

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.tests.R2dbcDatabaseTestsBase
import org.jetbrains.exposed.v1.r2dbc.tests.TestDB
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BinaryColumnTypeTests : R2dbcDatabaseTestsBase() {
    private object BinaryRenderingTable : Table("binary_rendering_test") {
        val id = integer("id")
        val data = binary("data")
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun testBinaryValueIsNotRenderedAsRawTextInDisplayedSQL() {
        val forgedValue = "payload\nFAKE_LOG_LINE_MARKER insert into audit values(1)".toByteArray()
        val expectedHex = forgedValue.joinToString(separator = "") { eachByte -> "%02x".format(eachByte) }

        val capture = object : StatementInterceptor {
            val renderedStatements = mutableListOf<String>()

            override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                renderedStatements += context.expandArgs(transaction)
            }
        }

        // binary() without a length is not supported by Oracle, SQL Server, MySQL, and MariaDB,
        // nor by the Oracle and SQL Server H2 compatibility modes, so the test is skipped there.
        withTables(
            excludeSettings = TestDB.ALL_MYSQL_MARIADB + TestDB.ALL_ORACLE_LIKE + TestDB.ALL_SQLSERVER_LIKE,
            BinaryRenderingTable
        ) {
            registerInterceptor(capture)

            BinaryRenderingTable.insert {
                it[id] = 1
                it[data] = forgedValue
            }

            unregisterInterceptor(capture)
        }

        val inserts = capture.renderedStatements.filter { it.contains("binary_rendering_test", ignoreCase = true) }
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
        }
    }
}
