package org.jetbrains.exposed.v1.spring.transaction

import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.StdOutSqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolder
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.core.transactions.currentTransactionOrNull
import org.jetbrains.exposed.v1.core.transactions.transactionScope
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.currentOrNull
import org.jetbrains.exposed.v1.jdbc.transactions.transactionManager
import org.springframework.jdbc.datasource.ConnectionHandle
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.SmartTransactionObject
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import javax.sql.DataSource

/**
 * Transaction Manager implementation that builds on top of Spring's standard transaction workflow.
 *
 * @param dataSource The data source that produces `Connection` objects.
 * @param databaseConfig The configuration that defines custom properties to be used with connections.
 * If none is specified, the default configuration values will be used.
 * @property showSql Whether transaction queries should be logged. Defaults to `false`.
 * @sample org.jetbrains.exposed.v1.spring.transaction.TestConfig
 */
class SpringTransactionManager(
    private val dataSource: DataSource,
    databaseConfig: DatabaseConfig = DatabaseConfig {},
    private val showSql: Boolean = false,
) : AbstractPlatformTransactionManager() {

    private val database: Database = Database.connect(
        datasource = dataSource, databaseConfig = databaseConfig
    )

    init {
        isNestedTransactionAllowed = databaseConfig.useNestedTransactions
    }

    /**
     * ExposedConnection implements savepoint by itself
     * `useSavepointForNestedTransaction` is use `SavepointManager` for nested transaction
     *
     * So we don't need to use java savepoint for nested transaction
     */
    override fun useSavepointForNestedTransaction() = false

    override fun doGetTransaction(): Any {
        // Get the transaction for this specific database from the stack
        val outer = TransactionManager.currentOrNull()

        return ExposedTransactionObject(
            database = database,
            outerTransaction = outer,
        ).apply {
            // hold on to existing Spring JDBC connection holders
            connectionHolder = TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder
        }
    }

    override fun doSuspend(transaction: Any): Any {
        val trxObject = transaction as ExposedTransactionObject
        val transactionToSuspend = trxObject.getCurrentTransaction() ?: error("No transaction to suspend")

        // unbind Spring JDBC connection reference
        val connectionHolder = TransactionSynchronizationManager.unbindResource(dataSource) as ConnectionHolder

        // The transaction to suspend is found by a database match, so it may not be at the top of the stack
        @OptIn(InternalApi::class)
        val depth = TransactionsHolderProvider.holder.removeTransaction(transactionToSuspend)
        trxObject.connectionHolder = null

        return SuspendedObject(transactionToSuspend, depth, connectionHolder)
    }

    override fun doResume(transaction: Any?, suspendedResources: Any) {
        val suspendedObject = suspendedResources as SuspendedObject

        // In the event that the suspended transaction had not been at the top of the stack,
        // this ensures it always returns to its original position in the stack.
        @OptIn(InternalApi::class)
        TransactionsHolderProvider.holder.storeTransaction(suspendedObject.transaction, suspendedObject.stackDepth)
        TransactionSynchronizationManager.bindResource(dataSource, suspendedObject.connectionHolder)
    }

    private data class SuspendedObject(
        val transaction: JdbcTransaction,
        /** The number of transactions that were stored after [transaction] before it was suspended. 0 means it was top. */
        val stackDepth: Int,
        val connectionHolder: ConnectionHolder,
    )

    override fun isExistingTransaction(transaction: Any): Boolean {
        val trxObject = transaction as ExposedTransactionObject
        return trxObject.getCurrentTransaction() != null
    }

    override fun doBegin(transaction: Any, definition: TransactionDefinition) {
        val trxObject = transaction as ExposedTransactionObject

        // If the current transaction in the stack is null (because it was suspended),
        // or if it belongs to a different database, then we should not use it as outer transaction
        @OptIn(InternalApi::class)
        val currentTransaction = currentTransactionOrNull() as JdbcTransaction?
        val outerTransactionToUse = if (currentTransaction?.db == database) {
            currentTransaction
        } else {
            null
        }

        // exposed transaction
        val newTransaction = trxObject.database.transactionManager.newTransaction(
            isolation = definition.isolationLevel,
            readOnly = definition.isReadOnly,
            outerTransaction = outerTransactionToUse
        ).apply {
            if (definition.timeout != TransactionDefinition.TIMEOUT_DEFAULT) {
                queryTimeout = definition.timeout
            }

            if (showSql) {
                addLogger(StdOutSqlLogger)
            }
        }

        // Spring JDBC transaction
        @Suppress("TooGenericExceptionCaught")
        try {
            if (trxObject.connectionHolder == null) {
                trxObject.connectionHolder = ConnectionHolder(ExposedConnectionHandle(newTransaction))
                trxObject.isNewConnectionHolder = true
            }

            trxObject.connectionHolder?.isSynchronizedWithTransaction = true

            // Bind the connection holder to the thread.
            if (trxObject.isNewConnectionHolder) {
                TransactionSynchronizationManager.bindResource(dataSource, trxObject.connectionHolder!!)
            }
        } catch (ex: Throwable) {
            trxObject.connectionHolder = null
            throw CannotCreateTransactionException("Could not open JDBC Connection for transaction", ex)
        }

        @OptIn(InternalApi::class)
        TransactionsHolderProvider.holder.storeTransaction(newTransaction)
    }

    override fun doCommit(status: DefaultTransactionStatus) {
        val trxObject = status.transaction as ExposedTransactionObject
        trxObject.commit(status.isNewSynchronization)
        // Spring JDBC implicitly committed since they share connection
    }

    override fun doRollback(status: DefaultTransactionStatus) {
        val trxObject = status.transaction as ExposedTransactionObject
        trxObject.rollback()
        // Spring JDBC implicitly rolled back since they share connection
    }

    override fun doCleanupAfterCompletion(transaction: Any) {
        val trxObject = transaction as ExposedTransactionObject

        // Clean up Exposed
        trxObject.cleanUpTransactionIfIsPossible {
            closeStatementsAndConnections(it)
        }
        @OptIn(InternalApi::class)
        TransactionsHolderProvider.holder.removeTransaction()

        // Clean up Spring JDBC
        if (trxObject.isNewConnectionHolder) {
            TransactionSynchronizationManager.unbindResource(dataSource)
            trxObject.connectionHolder?.released()
        }
        trxObject.connectionHolder?.clear()
    }

    private fun closeStatementsAndConnections(transaction: JdbcTransaction) {
        val currentStatement = transaction.currentStatement
        @Suppress("TooGenericExceptionCaught")
        try {
            currentStatement?.let {
                it.closeIfPossible()
                transaction.currentStatement = null
            }
            transaction.closeExecutedStatements()
        } catch (error: Exception) {
            exposedLogger.warn("Statements close failed", error)
        }

        @Suppress("TooGenericExceptionCaught")
        try {
            transaction.close()
        } catch (error: Exception) {
            exposedLogger.warn("Transaction close failed: ${error.message}. Statement: $currentStatement", error)
        }
    }

    override fun doSetRollbackOnly(status: DefaultTransactionStatus) {
        val trxObject = status.transaction as ExposedTransactionObject

        if (status.isDebug) {
            exposedLogger.debug("Exposed transaction [${status.transactionName}] set rollback-only")
        }

        trxObject.setRollbackOnly()
    }

    private data class ExposedTransactionObject(
        val database: Database,
        val outerTransaction: JdbcTransaction?,
    ) : SmartTransactionObject {

        var isNewConnectionHolder: Boolean = false
        var connectionHolder: ConnectionHolder? = null

        fun cleanUpTransactionIfIsPossible(block: (transaction: JdbcTransaction) -> Unit) {
            val currentTransaction = getCurrentTransaction()
            if (currentTransaction != null) {
                block(currentTransaction)
            }
        }

        @OptIn(InternalApi::class)
        @Suppress("TooGenericExceptionCaught")
        fun commit(synchronize: Boolean) {
            try {
                val transaction = getCurrentTransaction() ?: return
                if (synchronize) {
                    transaction.commitReturningAfterCommitFailure()?.let { failure ->
                        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                            override fun afterCommit() {
                                throw failure
                            }
                        })
                    }
                } else {
                    transaction.commit()
                }
            } catch (error: Exception) {
                throw TransactionSystemException(error.message.orEmpty(), error)
            }
        }

        @Suppress("TooGenericExceptionCaught")
        fun rollback() {
            try {
                getCurrentTransaction()?.rollback()
            } catch (error: Exception) {
                throw TransactionSystemException(error.message.orEmpty(), error)
            }
        }

        fun getCurrentTransaction(): JdbcTransaction? {
            // Get the transaction for this specific database from the stack
            return database.transactionManager.currentOrNull()
        }

        fun setRollbackOnly() {
            getCurrentTransaction()?.isRollback = true
        }

        override fun isRollbackOnly(): Boolean = getCurrentTransaction()?.isRollback ?: false

        override fun flush() {
            // Do nothing
        }
    }

    /**
     * This can be inserted into a Spring JDBC [ConnectionHolder], which makes Spring JDBC see the same
     * connection as is currently held and managed by the exposed [Transaction].
     *
     * When installed using [TransactionSynchronizationManager.bindResource], Spring JDBC constructs like
     * JdbcTemplate and JdbcClient will see the same connection as Exposed and partake
     * in the same transaction with the same underlying autocommit-disabled connection.
     */
    private class ExposedConnectionHandle(
        val transaction: JdbcTransaction
    ) : ConnectionHandle {
        override fun getConnection(): Connection {
            return transaction.connection.connection as Connection
        }
    }
}

private var JdbcTransaction.isRollback by transactionScope { false }

/** Returns the rollback status of the current [JdbcTransaction]. */
internal fun JdbcTransaction.isMarkedRollback(): Boolean = isRollback

/**
 * Removes the specified [transaction] from the underlying data structure, even if other transactions were stored after
 * it. In the event of the latter, these other transactions are temporarily removed and then stored again in their
 * original order.
 *
 * @return The number of transactions (potentially) stored after the specified [transaction], so 0 if the latter is top.
 * @throws IllegalStateException if a match for the specified [transaction] is not found.
 */
@OptIn(InternalApi::class)
private fun TransactionsHolder.removeTransaction(transaction: Transaction): Int {
    val storedAfter = ArrayDeque<Transaction>()
    try {
        repeat(size) {
            val removed = removeTransaction()
            if (removed.transactionId == transaction.transactionId) return storedAfter.size
            storedAfter.addFirst(removed)
        }
    } finally {
        storedAfter.forEach {
            storeTransaction(it)
        }
    }
    // not reachable by built-in holder and this manager's doSuspend, which guarantees that a match will be found.
    // Only potentially reachable if a custom TransactionsHolder breaks any of its contracts.
    error("Transaction ${transaction.transactionId} to suspend is not stored in the current transactions holder")
}

/**
 * Stores the specified [transaction] in this holder under the specified [depth] of more recently stored transactions.
 * This is meant to reverse a previous call to the `removeTransaction` overload that specifies the transaction.
 */
@OptIn(InternalApi::class)
private fun TransactionsHolder.storeTransaction(transaction: Transaction, depth: Int) {
    val storedAfter = ArrayDeque<Transaction>()
    try {
        repeat(minOf(depth, size)) {
            val removed = removeTransaction()
            storedAfter.addFirst(removed)
        }
        storeTransaction(transaction)
    } finally {
        storedAfter.forEach {
            storeTransaction(it)
        }
    }
}
