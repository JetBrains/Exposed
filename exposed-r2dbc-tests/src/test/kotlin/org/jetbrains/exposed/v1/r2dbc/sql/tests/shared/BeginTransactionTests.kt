package org.jetbrains.exposed.v1.r2dbc.sql.tests.shared

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.TransactionDefinition
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.jetbrains.exposed.v1.r2dbc.tests.TestDB
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

/**
 * Tests that exactly one transaction is started on a newly acquired connection.
 *
 * A second, plain `beginTransaction()` after `beginTransaction(definition)` lets drivers that check their transaction
 * state asynchronously (like MariaDB) send a `BEGIN`, which implicitly commits the transaction that was just started
 * and opens a new one without the requested isolation level (EXPOSED-1177).
 */
class BeginTransactionTests {
    init {
        // these tests open H2 connections without extending R2dbcDatabaseTestsBase, so the same default time zone
        // has to be set here, otherwise H2 sessions opened by this class would break time zone sensitive tests
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    private class BeginRecordingConnection(private val connection: Connection) : Connection by connection {
        val begins = CopyOnWriteArrayList<TransactionDefinition?>()

        override fun beginTransaction(): Publisher<Void?> {
            begins.add(null)
            return connection.beginTransaction()
        }

        override fun beginTransaction(definition: TransactionDefinition): Publisher<Void?> {
            begins.add(definition)
            return connection.beginTransaction(definition)
        }
    }

    private class RecordingConnectionFactory(private val testDB: TestDB) : ConnectionFactory {
        val connections = CopyOnWriteArrayList<BeginRecordingConnection>()

        override fun create(): Publisher<out Connection?> = Mono.defer {
            Mono
                .from(ConnectionFactories.get(testDB.connection()).create())
                .map { connection -> BeginRecordingConnection(connection).also { connections.add(it) } }
        }

        override fun getMetadata(): ConnectionFactoryMetadata {
            throw NotImplementedError()
        }
    }

    @Test
    fun testTransactionWithIsolationLevelIsBegunOnlyOnce() = runTest {
        Assumptions.assumeTrue(TestDB.H2_V2 in TestDB.enabledDialects())

        val connectionFactory = RecordingConnectionFactory(TestDB.H2_V2)
        val db = R2dbcDatabase.connect(
            connectionFactory = connectionFactory,
            databaseConfig = R2dbcDatabaseConfig { explicitDialect = H2Dialect() }
        )

        try {
            suspendTransaction(db = db, transactionIsolation = IsolationLevel.READ_COMMITTED) {
                exec("SELECT 1;")
            }

            val connection = connectionFactory.connections.single()
            assertEquals(1, connection.begins.size, "Expected a single beginTransaction() call but got ${connection.begins}")
            assertEquals(
                IsolationLevel.READ_COMMITTED,
                connection.begins.single()?.getAttribute(TransactionDefinition.ISOLATION_LEVEL)
            )
        } finally {
            TransactionManager.closeAndUnregister(db)
        }
    }
}
