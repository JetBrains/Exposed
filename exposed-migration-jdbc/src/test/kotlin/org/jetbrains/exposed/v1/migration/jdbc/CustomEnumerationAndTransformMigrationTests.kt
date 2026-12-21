package org.jetbrains.exposed.v1.migration.jdbc

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.columnTransformer
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.shared.assertEqualLists
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.jetbrains.exposed.v1.tests.shared.assertTrue
import org.junit.jupiter.api.Test

/**
 * Regression tests for [EXPOSED-1029](https://youtrack.jetbrains.com/issue/EXPOSED-1029).
 */
class CustomEnumerationAndTransformMigrationTests : DatabaseTestsBase() {
    private enum class Status(val dbValue: String) { Active("active"), Inactive("inactive") }

    @Test
    fun testCustomEnumerationWithUnchangedDefaultDoesNotTriggerMigration() {
        // PostgreSQL reports the default with a type cast that depends on the custom SQL type
        withDb(excludeSettings = TestDB.ALL_POSTGRES) { testDb ->
            val sqlType = when (testDb) {
                in TestDB.ALL_MYSQL_MARIADB -> "ENUM('active','inactive')"
                TestDB.ORACLE, TestDB.H2_V2_ORACLE -> "VARCHAR2(32)"
                else -> "VARCHAR(32)"
            }
            val tester = object : Table("tester_1029_enum") {
                val status = customEnumeration(
                    "status",
                    sqlType,
                    { value -> Status.entries.first { it.dbValue == value } },
                    { it.dbValue }
                ).default(Status.Inactive)
            }

            try {
                SchemaUtils.create(tester)
                assertEqualLists(emptyList(), MigrationUtils.statementsRequiredForDatabaseMigration(tester, withLogs = false))
            } finally {
                SchemaUtils.drop(tester)
            }
        }
    }

    @Test
    fun testTransformedVarcharSizeChangeTriggersMigration() {
        fun tester(length: Int) = object : Table("tester_1029_transform") {
            val status = varchar("status", length)
                .transform(columnTransformer<String, Status>(wrap = { value -> Status.entries.first { it.dbValue == value } }, unwrap = { it.dbValue }))
        }
        val originalTable = tester(8)
        val newTable = tester(16)

        // SQLite doesn't support alter table with add column, so it doesn't generate alter statements
        withTables(excludeSettings = listOf(TestDB.SQLITE), originalTable) {
            assertEqualLists(emptyList(), MigrationUtils.statementsRequiredForDatabaseMigration(originalTable, withLogs = false))

            val statements = MigrationUtils.statementsRequiredForDatabaseMigration(newTable, withLogs = false)
            assertEquals(1, statements.size)
            assertTrue(statements.single().contains("16"))
            statements.forEach { exec(it) }

            assertEqualLists(emptyList(), MigrationUtils.statementsRequiredForDatabaseMigration(newTable, withLogs = false))
        }
    }
}
