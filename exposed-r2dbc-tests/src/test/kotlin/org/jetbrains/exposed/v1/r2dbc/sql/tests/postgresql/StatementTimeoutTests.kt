package org.jetbrains.exposed.v1.r2dbc.sql.tests.postgresql

import io.r2dbc.spi.Closeable
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Option
import io.r2dbc.spi.R2dbcNonTransientResourceException
import io.r2dbc.spi.Result
import io.r2dbc.spi.Statement
import io.r2dbc.spi.Wrapped
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import nl.altindag.log.LogCaptor
import org.jetbrains.exposed.v1.r2dbc.ExposedR2dbcException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.tests.LogDbInTestName
import org.jetbrains.exposed.v1.r2dbc.tests.TestDB
import org.jetbrains.exposed.v1.r2dbc.tests.getInt
import org.jetbrains.exposed.v1.r2dbc.tests.getString
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** r2dbc-postgresql sends the statement timeout as a session `SET`, so these tests check the queries it sends. */
class StatementTimeoutTests : LogDbInTestName() {
    @BeforeEach
    fun assumePostgres() {
        Assumptions.assumeTrue(TestDB.POSTGRESQL in TestDB.enabledDialects())
    }

    @Test
    fun testNoStatementTimeoutIsSentIfNotConfigured() = runTest {
        withSingleConnectionPool { db ->
            val sentQueries = captureSentQueries {
                suspendTransaction(db, readOnly = true) {
                    repeat(3) { exec("SELECT $it") }
                }
            }

            assertTrue(sentQueries.none { it.contains("statement_timeout", ignoreCase = true) })
            assertEquals(listOf("SELECT 0", "SELECT 1", "SELECT 2"), sentQueries.withoutTransactionBoundaries())
        }
    }

    @Test
    fun testStatementTimeoutIsSentOncePerTransaction() = runTest {
        withSingleConnectionPool { db ->
            val sentQueries = captureSentQueries {
                suspendTransaction(db) {
                    queryTimeout = 5
                    repeat(3) { exec("SELECT $it") }
                }
            }

            assertEquals(
                listOf(SWAP_LOCAL, "SELECT 0", "SELECT 1", "SELECT 2"),
                sentQueries.withoutTransactionBoundaries()
            )
        }
    }

    @Test
    fun testConfiguredStatementTimeoutCancelsStatement() = runTest {
        withSingleConnectionPool { db ->
            assertStatementIsCancelled {
                suspendTransaction(db) {
                    queryTimeout = 1
                    exec("SELECT pg_sleep(3)")
                }
            }
        }

        withSingleConnectionPool({ defaultQueryTimeout = 1 }) { db ->
            assertStatementIsCancelled {
                suspendTransaction(db) {
                    exec("SELECT pg_sleep(3)")
                }
            }
        }
    }

    @Test
    fun testConnectionIsKeptAndTimeoutRestoredAfterCancelledStatement() = runTest {
        withSingleConnectionPool { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            assertStatementIsCancelled {
                suspendTransaction(db) {
                    queryTimeout = 1
                    exec("SELECT pg_sleep(3)")
                }
            }

            suspendTransaction(db) {
                // the aborted transaction is rolled back before the restore, so the connection isn't evicted
                assertEquals(pid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testStatementTimeoutDoesNotLeakToNextTransactionOnPooledConnection() = runTest {
        withSingleConnectionPool { db ->
            val (initialPid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                queryTimeout = 1
                assertEquals(initialPid, backendPid())
                assertEquals("1s", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(initialPid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
                // cancelled if the previous transaction's timeout leaked
                exec("SELECT pg_sleep(2)")
            }
        }
    }

    @Test
    fun testSessionStatementTimeoutSurvivesTransactionWithoutTimeout() = runTest {
        withSingleConnectionPool { db ->
            val pid = suspendTransaction(db) {
                exec("SELECT set_config('statement_timeout', '5s', false)")
                backendPid()
            }

            suspendTransaction(db) {
                repeat(3) { exec("SELECT $it") }
                assertEquals(pid, backendPid())
                assertEquals("5s", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals("5s", statementTimeout())
                exec("RESET statement_timeout")
            }
        }
    }

    @Test
    fun testDefaultStatementTimeoutIsRestoredAfterTransactionWithTimeout() = runTest {
        // a connection-level timeout is a session default, like a role or database one
        withSingleConnectionPool({
            connectionFactoryOptions { option(ConnectionFactoryOptions.STATEMENT_TIMEOUT, Duration.ofSeconds(7)) }
        }) { db ->
            suspendTransaction(db) {
                assertEquals("7s", statementTimeout())
            }

            suspendTransaction(db) {
                queryTimeout = 1
                assertEquals("1s", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals("7s", statementTimeout())
            }

            suspendTransaction(db) {
                queryTimeout = 0
                assertEquals("0", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals("7s", statementTimeout())
            }
        }
    }

    @Test
    fun testSessionStatementTimeoutIsRestoredAfterTransactionWithTimeout() = runTest {
        withSingleConnectionPool { db ->
            val pid = suspendTransaction(db) {
                // like a pool's init SQL, a session-level timeout that is not the role/database default
                exec("SELECT set_config('statement_timeout', '5s', false)")
                backendPid()
            }

            suspendTransaction(db) {
                queryTimeout = 1
                assertEquals(pid, backendPid())
                assertEquals("1s", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals("5s", statementTimeout())
            }

            suspendTransaction(db) {
                queryTimeout = 0
                assertEquals("0", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals("5s", statementTimeout())
                exec("RESET statement_timeout")
            }
        }
    }

    @Test
    fun testTransactionLocalTimeoutIsNotRestoredForTheSession() = runTest {
        withSingleConnectionPool { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                exec("SET LOCAL statement_timeout = '5s'")
                queryTimeout = 1
                assertEquals("1s", statementTimeout())
                queryTimeout = null
                assertEquals("5s", statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                // the SET LOCAL ended with its transaction, and Exposed did not turn it into a session value
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testTimeoutSetBetweenOverridesIsRestored() = runTest {
        withSingleConnectionPool { db ->
            suspendTransaction(db) {
                val initialTimeout = statementTimeout()
                queryTimeout = 1
                assertEquals("1s", statementTimeout())
                queryTimeout = null
                assertEquals(initialTimeout, statementTimeout())

                exec("SET LOCAL statement_timeout = '5s'")
                queryTimeout = 2
                assertEquals("2s", statementTimeout())
                queryTimeout = null
                // the value saved before the first override is stale by now
                assertEquals("5s", statementTimeout())
            }
        }
    }

    @Test
    fun testTimeoutRestoreUndoneBySavepointRollbackDoesNotLeak() = runTest {
        withSingleConnectionPool({ useNestedTransactions = true }) { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                queryTimeout = 1
                assertEquals("1s", statementTimeout())

                runCatching {
                    suspendTransaction(db) {
                        // no timeout here, so the outer one is undone...
                        assertEquals(initialTimeout, statementTimeout())
                        error("roll back the nested transaction")
                    }
                }
                // ...but the savepoint rollback brings it back
                queryTimeout = null
                assertEquals(initialTimeout, statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testSavepointRollbackRestoresSavedLocalTimeout() = runTest {
        withSingleConnectionPool({ useNestedTransactions = true }) { db ->
            suspendTransaction(db) {
                exec("SET LOCAL statement_timeout = '5s'")

                runCatching {
                    suspendTransaction(db) {
                        exec("SET LOCAL statement_timeout = '7s'")
                        // Exposed saves 7s as the value to restore
                        queryTimeout = 1
                        assertEquals("1s", statementTimeout())
                        error("roll back the nested transaction")
                    }
                }

                // the savepoint rollback brought back 5s, which Exposed must not overwrite with the saved 7s
                assertEquals("5s", statementTimeout())
            }
        }
    }

    @Test
    fun testConnectionIsDiscardedIfSessionTimeoutReplyIsLost() = runTest {
        withWrappedPool({ it.losingStatementTimeoutReply() }) { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                exec("SELECT 1")
                commit()
                queryTimeout = 1
                // the timeout is set on the server, but the previous value never reaches Exposed
                assertFailsWith<ExposedR2dbcException> { exec("SELECT 1") }
            }

            suspendTransaction(db) {
                // the connection with the 1s timeout and no known value to restore was evicted
                assertNotEquals(pid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testTimeoutIsReappliedAfterAutoCommitIsEnabled() = runTest {
        withSingleConnectionPool { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                queryTimeout = 1
                exec("SELECT 1")
                // as done around database creation; ends the transaction, and with it the transaction-local timeout
                connection().setAutoCommit(true)
                assertStatementIsCancelled { exec("SELECT pg_sleep(3)") }
                connection().setAutoCommit(false)
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testTimeoutCanBeClearedAfterNoOpAutoCommitChange() = runTest {
        withSingleConnectionPool { db ->
            val initialTimeout = suspendTransaction(db) { statementTimeout() }

            suspendTransaction(db) {
                queryTimeout = 1
                exec("SELECT 1")
                // already in a transaction, so this changes nothing, and the saved value is still needed
                connection().setAutoCommit(false)
                queryTimeout = null
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testSessionTimeoutIsRestoredWhenTransactionStarts() = runTest {
        withSingleConnectionPool { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                exec("SELECT 1")
                commit()
                queryTimeout = 1
                assertEquals("1s", statementTimeout())
                connection().setAutoCommit(false)
                queryTimeout = null
                assertEquals(initialTimeout, statementTimeout())
                // the restore happened before the transaction, so rolling it back doesn't undo it
                rollback()
                assertEquals(initialTimeout, statementTimeout())
            }

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
            }
        }
    }

    @Test
    fun testClearingTimeoutFailsIfLocalReplyWasLost() = runTest {
        withWrappedPool({ it.losingStatementTimeoutReply(SWAP_LOCAL) }) { db ->
            suspendTransaction(db) {
                queryTimeout = 1
                // the timeout is set on the server, but the previous value never reaches Exposed
                assertFailsWith<ExposedR2dbcException> { exec("SELECT 1") }
                queryTimeout = null
                // fails instead of running under the 1s timeout it was meant to clear
                assertFailsWith<IllegalStateException> { exec("SELECT pg_sleep(2)") }
                // setting a timeout again works, without saving the 1s as the value to restore
                queryTimeout = 3
                assertEquals("3s", statementTimeout())
            }
        }
    }

    @Test
    fun testSessionTimeoutSetAfterCommitIsRestored() = runTest {
        withSingleConnectionPool { db ->
            val pid = suspendTransaction(db) {
                exec("SELECT set_config('statement_timeout', '5s', false)")
                backendPid()
            }

            val sentQueries = captureSentQueries {
                suspendTransaction(db) {
                    exec("SELECT 1")
                    commit()
                    // statements after commit() run in autocommit mode, where a transaction-local timeout does nothing
                    queryTimeout = 1
                    assertStatementIsCancelled { exec("SELECT pg_sleep(3)") }
                }
            }
            assertEquals(listOf(SWAP_SESSION, SET_SESSION), sentQueries.filter { it.contains("set_config('statement_timeout'") })

            suspendTransaction(db) {
                assertEquals(pid, backendPid())
                assertEquals("5s", statementTimeout())
                exec("RESET statement_timeout")
            }
        }
    }

    @Test
    fun testConnectionIsDiscardedIfStatementTimeoutCannotBeRestored() = runTest {
        withFailingRestorePool { db ->
            val pid = suspendTransaction(db) { backendPid() }

            suspendTransaction(db) {
                exec("SELECT 1")
                commit()
                queryTimeout = 1
                assertEquals(pid, backendPid())
                assertEquals("1s", statementTimeout())
            }

            suspendTransaction(db) {
                // the connection still carrying the 1s timeout was evicted instead of returned to the pool
                assertNotEquals(pid, backendPid())
                exec("SELECT pg_sleep(2)")
            }
        }
    }

    @Test
    fun testConnectionIsDiscardedThroughWrapperWithoutUnwrap() = runTest {
        withWrappedPool({ it.failingStatementTimeoutRestore(implementWrapped = false) }) { db ->
            val pid = suspendTransaction(db) { backendPid() }

            suspendTransaction(db) {
                exec("SELECT 1")
                commit()
                queryTimeout = 1
                assertEquals("1s", statementTimeout())
            }

            suspendTransaction(db) {
                // the wrapper can't be unwrapped, so the session was ended on the server instead
                assertNotEquals(pid, backendPid())
                exec("SELECT pg_sleep(2)")
            }
        }
    }

    @Test
    fun testTimeoutIsResetIfConnectionCannotBeDiscarded() = runTest {
        withWrappedPool({ it.failingStatementTimeoutRestore(implementWrapped = false, rejectTermination = true) }) { db ->
            val (pid, initialTimeout) = suspendTransaction(db) { backendPid() to statementTimeout() }

            suspendTransaction(db) {
                exec("SELECT 1")
                commit()
                queryTimeout = 1
                assertEquals("1s", statementTimeout())
            }

            suspendTransaction(db) {
                // neither unwrapping nor ending the session worked, so it went back to the pool after a RESET
                assertEquals(pid, backendPid())
                assertEquals(initialTimeout, statementTimeout())
                exec("SELECT pg_sleep(2)")
            }
        }
    }

    @Test
    fun testResetFailureReportedThroughResultIsDetected() = runTest {
        val wrap = { cx: Connection ->
            cx.failingStatementTimeoutRestore(implementWrapped = false, rejectTermination = true, failResetInResult = true)
        }
        withWrappedPool(wrap) { db ->
            val logCaptor = LogCaptor.forName("Exposed")
            try {
                suspendTransaction(db) {
                    exec("SELECT 1")
                    commit()
                    queryTimeout = 1
                    exec("SELECT 1")
                }

                // not reported as reset to the default, since the RESET's result carried an error
                assertTrue(logCaptor.errorLogs.any { it.endsWith("with a statement timeout set by Exposed") }, "${logCaptor.errorLogs}")
            } finally {
                logCaptor.close()
            }
        }
    }

    @Test
    fun testFailedStatementTimeoutRestoreFailsTheStatement() = runTest {
        withFailingRestorePool { db ->
            suspendTransaction(db) {
                exec("SELECT 1")
                commit()
                queryTimeout = 1
                exec("SELECT 1")
                queryTimeout = null
                // must not run under the 1s timeout it was meant to clear
                assertFailsWith<ExposedR2dbcException> { exec("SELECT pg_sleep(2)") }
            }
        }
    }

    /**
     * A single connection pool whose connections are wrapped, like by an instrumentation library, so that
     * restoring the session statement timeout fails. The wrapper unwraps to the pooled connection, not the physical one.
     */
    private suspend fun withFailingRestorePool(body: suspend (R2dbcDatabase) -> Unit) =
        withWrappedPool({ it.failingStatementTimeoutRestore(rejectTermination = true) }, body)

    private suspend fun withWrappedPool(wrap: (Connection) -> Connection, body: suspend (R2dbcDatabase) -> Unit) {
        val pool = ConnectionFactories.get(singleConnectionPoolUrl())
        val wrappedPool = object : ConnectionFactory by pool {
            override fun create(): Publisher<out Connection> = Mono.from(pool.create()).map(wrap)
        }
        val db = R2dbcDatabase.connect(
            wrappedPool,
            R2dbcDatabaseConfig.Builder().apply {
                defaultMaxAttempts = 1
                setUrl(singleConnectionPoolUrl())
            }
        )
        try {
            body(db)
        } finally {
            TransactionManager.closeAndUnregister(db)
            Mono.from((pool as Closeable).close()).block()
        }
    }

    /** The timeout swap runs on the server, but its reply is replaced by an error. */
    private fun Connection.losingStatementTimeoutReply(swapSql: String = SWAP_SESSION): Connection {
        val target = this
        return wrapConnection { method, args ->
            if (method.name == "createStatement" && args[0] == swapSql) {
                val statement = target.createStatement(swapSql)
                Proxy.newProxyInstance(Statement::class.java.classLoader, arrayOf(Statement::class.java)) { proxy, m, a ->
                    when (m.name) {
                        "execute" -> Mono.from(statement.execute())
                            .flatMap { result -> Mono.from(result.map { row, _ -> row.get(0) }) }
                            .then(Mono.error<Result>(R2dbcNonTransientResourceException("Simulated lost reply")))
                        else -> m.invoke(statement, *(a ?: emptyArray())).let { if (it === statement) proxy else it }
                    }
                }
            } else {
                null
            }
        }
    }

    private fun failingResultStatement(): Statement {
        val failingResult = Proxy.newProxyInstance(Result::class.java.classLoader, arrayOf(Result::class.java)) { _, _, _ ->
            Mono.error<Any>(R2dbcNonTransientResourceException("Simulated failure reported through the result"))
        } as Result
        return Proxy.newProxyInstance(Statement::class.java.classLoader, arrayOf(Statement::class.java)) { proxy, method, _ ->
            if (method.name == "execute") Mono.just(failingResult) else proxy
        } as Statement
    }

    /** Wraps a pooled connection like an instrumentation library would: [intercept] returns `null` to delegate. */
    private fun Connection.wrapConnection(
        implementWrapped: Boolean = true,
        intercept: (Method, Array<Any?>) -> Any?
    ): Connection {
        val target = this
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            if (implementWrapped) arrayOf(Connection::class.java, Wrapped::class.java) else arrayOf(Connection::class.java)
        ) { _, method, args ->
            when {
                method.name == "unwrap" && method.parameterCount == 0 -> target
                else -> intercept(method, args ?: emptyArray()) ?: try {
                    method.invoke(target, *(args ?: emptyArray()))
                } catch (cause: InvocationTargetException) {
                    throw cause.targetException
                }
            }
        } as Connection
    }

    private fun Connection.failingStatementTimeoutRestore(
        implementWrapped: Boolean = true,
        rejectTermination: Boolean = false,
        failResetInResult: Boolean = false
    ): Connection = wrapConnection(implementWrapped) { method, args ->
        when {
            // the statement is accepted, and the error is only reported through its result
            failResetInResult && method.name == "createStatement" && args[0] == "RESET statement_timeout" ->
                failingResultStatement()
            method.name == "createStatement" && args[0] == SET_SESSION ->
                throw R2dbcNonTransientResourceException("Simulated restore failure")
            // like a revoked EXECUTE on pg_terminate_backend, or a wrapper rejecting the command
            rejectTermination && method.name == "createStatement" && (args[0] as String).contains("pg_terminate_backend") ->
                throw R2dbcNonTransientResourceException("Simulated termination failure")
            else -> null
        }
    }

    private fun singleConnectionPoolUrl(): String =
        TestDB.POSTGRESQL.connection.invoke().replace("r2dbc:", "r2dbc:pool:") +
            (if ("?" in TestDB.POSTGRESQL.connection.invoke()) "&" else "?") + "initialSize=1&maxSize=1"

    @Test
    fun testStatementTimeoutChangedWithinTransaction() = runTest {
        withSingleConnectionPool { db ->
            val initialTimeout = suspendTransaction(db) { statementTimeout() }

            val sentQueries = captureSentQueries {
                suspendTransaction(db) {
                    queryTimeout = 1
                    assertEquals("1s", statementTimeout())
                    queryTimeout = 2
                    assertEquals("2s", statementTimeout())
                    queryTimeout = null
                    assertEquals(initialTimeout, statementTimeout())
                    assertEquals(initialTimeout, statementTimeout())
                }
            }

            assertEquals(
                listOf(SWAP_LOCAL, SET_LOCAL, SET_LOCAL),
                sentQueries.filter { it.contains("statement_timeout", ignoreCase = true) && !it.startsWith("SELECT current_setting") }
            )
        }
    }

    @Test
    fun testStatementTimeoutIsReappliedAfterRollback() = runTest {
        withSingleConnectionPool { db ->
            assertStatementIsCancelled {
                suspendTransaction(db) {
                    queryTimeout = 1
                    exec("SELECT 1")
                    // PostgreSQL reverts the timeout set in the rolled back transaction
                    rollback()
                    exec("SELECT pg_sleep(3)")
                }
            }
        }
    }

    private suspend fun withSingleConnectionPool(
        config: R2dbcDatabaseConfig.Builder.() -> Unit = {},
        body: suspend (R2dbcDatabase) -> Unit
    ) {
        val db = R2dbcDatabase.connect {
            defaultMaxAttempts = 1
            setUrl(TestDB.POSTGRESQL.connection.invoke().replace("r2dbc:", "r2dbc:pool:"))
            connectionFactoryOptions {
                option(Option.valueOf("initialSize"), 1)
                option(Option.valueOf("maxSize"), 1)
            }
            config()
        }
        try {
            // keep pool and dialect warm-up queries out of the captured ones
            suspendTransaction(db) { exec("SELECT 1") }
            body(db)
        } finally {
            TransactionManager.closeAndUnregister(db)
        }
    }

    private suspend fun captureSentQueries(body: suspend () -> Unit): List<String> {
        val logCaptor = LogCaptor.forName("io.r2dbc.postgresql.QUERY")
        try {
            logCaptor.setLogLevelToDebug()
            body()
            return logCaptor.debugLogs.mapNotNull { message ->
                message.substringAfter("Executing query: ", "").takeIf { it.isNotEmpty() }
            }
        } finally {
            logCaptor.close()
        }
    }

    private fun List<String>.withoutTransactionBoundaries(): List<String> = filterNot {
        it.startsWith("BEGIN") || it.startsWith("COMMIT") || it.startsWith("ROLLBACK")
    }

    private suspend fun assertStatementIsCancelled(body: suspend () -> Unit) {
        try {
            body()
            Assertions.fail("Should have thrown a cancelled statement exception")
        } catch (cause: ExposedR2dbcException) {
            assertTrue(cause.cause is R2dbcNonTransientResourceException)
        }
    }

    private companion object {
        const val SWAP_LOCAL = "SELECT prior, set_config('statement_timeout', \$1, true) " +
            "FROM (SELECT current_setting('statement_timeout') AS prior OFFSET 0) s"
        const val SWAP_SESSION = "SELECT prior, set_config('statement_timeout', \$1, false) " +
            "FROM (SELECT current_setting('statement_timeout') AS prior OFFSET 0) s"
        const val SET_LOCAL = "SELECT set_config('statement_timeout', \$1, true)"
        const val SET_SESSION = "SELECT set_config('statement_timeout', \$1, false)"
    }

    private suspend fun R2dbcTransaction.backendPid(): Int = exec("SELECT pg_backend_pid()") { it.getInt(1) }!!.single()!!

    private suspend fun R2dbcTransaction.statementTimeout(): String =
        exec("SELECT current_setting('statement_timeout')") { it.getString(1) }!!.single()!!
}
