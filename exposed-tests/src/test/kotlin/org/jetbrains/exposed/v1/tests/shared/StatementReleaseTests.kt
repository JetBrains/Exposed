package org.jetbrains.exposed.v1.tests.shared

import nl.altindag.log.LogCaptor
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.statements.BlockingExecutable
import org.jetbrains.exposed.v1.jdbc.statements.api.JdbcPreparedStatementApi
import org.jetbrains.exposed.v1.jdbc.statements.jdbc.JdbcPreparedStatementImpl
import org.jetbrains.exposed.v1.jdbc.statements.jdbc.JdbcResult
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.junit.jupiter.api.Test
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies that a JDBC statement is closed as soon as nothing can read from it anymore, instead of being kept
 * until the transaction ends (GitHub #2407).
 */
class StatementReleaseTests : DatabaseTestsBase() {
    object Items : Table("statement_release_items") {
        val id = integer("id")
        val name = varchar("name", 50)

        override val primaryKey = PrimaryKey(id)
    }

    /** Records the JDBC statement behind every execution, so that its state can be checked afterwards. */
    private class StatementCapture : StatementInterceptor {
        val statements = mutableListOf<PreparedStatement>()

        val last: PreparedStatement
            get() = statements.last()

        override fun afterExecution(transaction: Transaction, contexts: List<StatementContext>, executedStatement: PreparedStatementApi) {
            (executedStatement as? JdbcPreparedStatementImpl)?.let { statements += it.statement }
        }
    }

    private fun JdbcTransaction.captureStatements(): StatementCapture = StatementCapture().also { registerInterceptor(it) }

    @Test
    fun testStatementsWithoutResultSetAreClosedAfterExecution() {
        withTables(Items) {
            val capture = captureStatements()

            Items.insert {
                it[id] = 1
                it[name] = "one"
            }
            assertTrue(capture.last.isClosed, "insert")

            Items.update({ Items.id eq 1 }) { it[name] = "uno" }
            assertTrue(capture.last.isClosed, "update")

            Items.batchInsert(2..4) {
                this[Items.id] = it
                this[Items.name] = "n$it"
            }
            assertTrue(capture.last.isClosed, "batch insert")

            Items.deleteWhere { Items.id eq 1 }
            assertTrue(capture.last.isClosed, "delete")

            val count = exec("SELECT COUNT(*) FROM ${Items.nameInDatabaseCase()}") { rs ->
                rs.next()
                rs.getLong(1)
            }
            assertEquals(3, count)
            assertTrue(capture.last.isClosed, "exec with transform")
        }
    }

    @Test
    fun testQueryStatementIsClosedOnceItsResultIsConsumed() {
        withTables(Items) {
            Items.batchInsert(1..5) {
                this[Items.id] = it
                this[Items.name] = "n$it"
            }
            val capture = captureStatements()

            assertEquals(5, Items.selectAll().toList().size)
            assertTrue(capture.last.isClosed, "fully iterated")

            assertEquals(5, Items.selectAll().count())
            assertTrue(capture.last.isClosed, "count")

            assertFalse(Items.selectAll().empty())
            assertTrue(capture.last.isClosed, "empty")

            assertTrue(Items.selectAll().where { Items.id eq 99 }.empty())
            assertTrue(capture.last.isClosed, "empty result")
        }
    }

    @Test
    fun testPartiallyConsumedQueryStaysOpenUntilExhaustedOrReleased() {
        withTables(Items) {
            Items.batchInsert(1..5) {
                this[Items.id] = it
                this[Items.name] = "n$it"
            }
            val capture = captureStatements()

            val exhausted = Items.selectAll().iterator()
            val exhaustedStatement = capture.last
            exhausted.next()
            if (db.supportsMultipleResultSets) {
                assertFalse(exhaustedStatement.isClosed, "one row read")
            }
            while (exhausted.hasNext()) exhausted.next()
            assertTrue(exhaustedStatement.isClosed, "exhausted")

            val abandoned = Items.selectAll().iterator()
            val abandonedStatement = capture.last
            abandoned.next()
            closeExecutedStatements()
            assertTrue(abandonedStatement.isClosed, "abandoned then released by the transaction")
        }
    }

    @Test
    fun testFailedStatementIsClosed() {
        withTables(Items) {
            Items.insert {
                it[id] = 1
                it[name] = "one"
            }

            assertFailAndRollback("duplicate primary key") {
                Items.insert {
                    it[id] = 1
                    it[name] = "again"
                }
            }

            val failed = (currentStatement as JdbcPreparedStatementImpl).statement
            assertTrue(failed.isClosed, "failed statement")
        }
    }

    @Test
    fun testStatementsDoNotAccumulateInLongTransaction() {
        withTables(Items) {
            val capture = captureStatements()

            repeat(200) { i ->
                Items.insert {
                    it[id] = i
                    it[name] = "n$i"
                }
                assertEquals(1, Items.selectAll().where { Items.id eq i }.count())
                Items.update({ Items.id eq i }) { it[name] = "m$i" }
            }

            assertEquals(600, capture.statements.size)
            assertTrue(capture.statements.all { it.isClosed }, "every statement released before the transaction ended")
        }
    }

    @Test
    fun testExecQueryAndJdbcResultCloseDoNotAccumulateOrTriggerThreshold() {
        val logCaptor = LogCaptor.forName(exposedLogger.name)
        try {
            withTables(Items, configure = { logTooMuchResultSetsThreshold = 1 }) {
                Items.batchInsert(1..3) {
                    this[Items.id] = it
                    this[Items.name] = "n$it"
                }
                val capture = captureStatements()

                repeat(5) {
                    val count = execQuery(Items.selectAll()) { rs ->
                        var rows = 0
                        while (rs.next()) rows++
                        rows
                    }
                    assertEquals(3, count)
                    assertTrue(capture.last.isClosed, "execQuery with body")
                }

                repeat(5) {
                    val count = exec(Items.selectAll())?.use { result ->
                        val jdbcResult = result as JdbcResult
                        var rows = 0
                        while (jdbcResult.next()) rows++
                        rows
                    }
                    assertEquals(3, count)
                    assertTrue(capture.last.isClosed, "exec(query).use")
                }

                assertTrue(
                    logCaptor.errorLogs.none { it.contains("exceeds 1 threshold") },
                    "closed results must not trigger logTooMuchResultSetsThreshold"
                )

                val escaped = execQuery(Items.selectAll()) { it }
                assertNotNull(escaped)
                val escapedStatement = capture.last
                if (db.supportsMultipleResultSets) {
                    assertFalse(escaped.isClosed, "returned ResultSet stays open")
                    assertFalse(escapedStatement.isClosed, "statement behind returned ResultSet stays open")
                }
                closeExecutedStatements()
                assertTrue(escapedStatement.isClosed, "returned ResultSet statement released on closeExecutedStatements")
            }
        } finally {
            logCaptor.clearLogs()
            logCaptor.close()
        }
    }

    @Test
    fun testStatementReleasedWhenAfterExecutionInterceptorThrows() {
        withTables(Items) {
            Items.insert {
                it[id] = 1
                it[name] = "one"
            }
            val capture = captureStatements()
            val failingInterceptor = object : StatementInterceptor {
                override fun afterExecution(
                    transaction: Transaction,
                    contexts: List<StatementContext>,
                    executedStatement: PreparedStatementApi
                ) {
                    error("interceptor failure")
                }
            }
            registerInterceptor(failingInterceptor)
            try {
                val selectError = assertFailsWith<IllegalStateException> {
                    Items.selectAll().toList()
                }
                assertEquals("interceptor failure", selectError.message)
                assertTrue(capture.last.isClosed, "query statement closed when afterExecution throws")

                val updateError = assertFailsWith<IllegalStateException> {
                    Items.update({ Items.id eq 1 }) { it[name] = "two" }
                }
                assertEquals("interceptor failure", updateError.message)
                assertTrue(capture.last.isClosed, "update statement closed when afterExecution throws")
            } finally {
                unregisterInterceptor(failingInterceptor)
            }
        }
    }

    @Test
    fun testFailedCloseKeepsStatementRegisteredForTransactionCleanup() {
        withTables(Items) {
            Items.insert {
                it[id] = 1
                it[name] = "one"
            }

            var closeAttempts = 0
            lateinit var underlying: PreparedStatement
            val query = object : Query(Items, null) {
                override fun prepared(transaction: JdbcTransaction, sql: String): JdbcPreparedStatementApi {
                    val delegate = super.prepared(transaction, sql)
                    underlying = (delegate as JdbcPreparedStatementImpl).statement
                    return object : JdbcPreparedStatementApi by delegate {
                        override fun closeIfPossible() {
                            closeAttempts++
                            if (closeAttempts == 1) throw SQLException("transient close failure")
                            delegate.closeIfPossible()
                        }
                    }
                }
            }

            assertFailsWith<SQLException> {
                query.toList()
            }
            assertEquals(1, closeAttempts)
            assertFalse(underlying.isClosed, "statement stays open after failed close")

            closeExecutedStatements()
            assertEquals(2, closeAttempts, "transaction cleanup retries closing the statement")
            assertTrue(underlying.isClosed, "statement closed on transaction cleanup retry")
        }
    }

    @Test
    fun testCustomBlockingExecutableReturningRawResultSetStaysOpenUntilReleased() {
        withTables(Items) {
            Items.insert {
                it[id] = 1
                it[name] = "one"
            }
            val capture = captureStatements()

            val customExecutable = object :
                Statement<ResultSet>(StatementType.SELECT, listOf(Items)),
                BlockingExecutable<ResultSet, Statement<ResultSet>> {
                override val statement: Statement<ResultSet>
                    get() = this

                override fun JdbcPreparedStatementApi.executeInternal(transaction: JdbcTransaction): ResultSet =
                    executeQuery().result

                override fun prepareSQL(transaction: Transaction, prepared: Boolean): String =
                    "SELECT ${transaction.identity(Items.name)} FROM ${transaction.identity(Items)}"

                override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = emptyList()
            }

            val rs = exec(customExecutable)
            assertNotNull(rs)
            val customStatement = capture.last
            if (db.supportsMultipleResultSets) {
                assertFalse(rs.isClosed, "raw ResultSet returned by custom BlockingExecutable stays open")
                assertFalse(customStatement.isClosed, "statement behind custom BlockingExecutable stays open")
            }
            assertTrue(rs.next())
            assertEquals("one", rs.getString(1))

            closeExecutedStatements()
            assertTrue(customStatement.isClosed, "custom BlockingExecutable statement closed on transaction cleanup")
        }
    }

    @Test
    fun testStatementClosedWhenAfterStatementPreparedThrows() {
        withTables(Items) {
            var prepared: PreparedStatement? = null
            val failingInterceptor = object : StatementInterceptor {
                override fun afterStatementPrepared(transaction: Transaction, preparedStatement: PreparedStatementApi) {
                    prepared = (preparedStatement as JdbcPreparedStatementImpl).statement
                    error("prepare hook failure")
                }
            }
            registerInterceptor(failingInterceptor)
            try {
                val error = assertFailsWith<IllegalStateException> {
                    Items.selectAll().toList()
                }
                assertEquals("prepare hook failure", error.message)
                assertNotNull(prepared)
                assertTrue(prepared.isClosed, "statement closed when afterStatementPrepared throws")
            } finally {
                unregisterInterceptor(failingInterceptor)
            }
        }
    }
}
