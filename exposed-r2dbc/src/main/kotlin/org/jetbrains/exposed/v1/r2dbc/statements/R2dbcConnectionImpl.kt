package org.jetbrains.exposed.v1.r2dbc.statements

import io.r2dbc.spi.Connection
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.Row
import io.r2dbc.spi.RowMetadata
import io.r2dbc.spi.Statement
import io.r2dbc.spi.TransactionDefinition
import io.r2dbc.spi.ValidationDepth
import io.r2dbc.spi.Wrapped
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitLast
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.reactive.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.ExposedSavepoint
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.r2dbc.mappers.R2dbcTypeMapping
import org.jetbrains.exposed.v1.r2dbc.statements.api.R2dbcDatabaseMetadataImpl
import org.jetbrains.exposed.v1.r2dbc.statements.api.R2dbcExposedConnection
import org.jetbrains.exposed.v1.r2dbc.statements.api.R2dbcExposedDatabaseMetadata
import org.jetbrains.exposed.v1.r2dbc.statements.api.R2dbcSavepoint
import org.jetbrains.exposed.v1.r2dbc.statements.api.getBoolean
import org.jetbrains.exposed.v1.r2dbc.statements.api.getString
import org.jetbrains.exposed.v1.r2dbc.transactions.R2dbcTransactionDefinition
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.vendors.metadata.MetadataProvider
import org.jetbrains.exposed.v1.r2dbc.vendors.metadata.MetadataQuery
import org.jetbrains.exposed.v1.r2dbc.vendors.metadata.OracleMetadata
import org.jetbrains.exposed.v1.r2dbc.vendors.metadata.PostgreSQLMetadata
import org.reactivestreams.Publisher
import java.time.Duration
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * Class representing a wrapped R2DBC database [Connection].
 */
@Suppress("UnusedPrivateMember", "SpreadOperator")
class R2dbcConnectionImpl(
    override val connection: Publisher<out Connection>,
    private val vendorDialect: String,
    private val typeMapping: R2dbcTypeMapping
) : R2dbcExposedConnection<Publisher<out Connection>> {
    private val metadataProvider: MetadataProvider = MetadataProvider.getProvider(vendorDialect)

    override suspend fun getCatalog(): String = withConnection {
        getCurrentCatalog(metadataProvider)
            ?: executeSQL(metadataProvider.getUsername()) { row, _ ->
                row.getString("USER_NAME")
            }?.singleOrNull()
            ?: ""
    }

    override suspend fun setCatalog(value: String) {
        withConnection { executeSQL(metadataProvider.setCatalog(value)) }
    }

    override suspend fun getSchema(): String = withConnection {
        getCurrentSchema(metadataProvider) ?: ""
    }

    override suspend fun getAutoCommit(): Boolean = withConnection { isAutoCommit }

    override suspend fun setAutoCommit(value: Boolean) {
        withConnection {
            val wasAutoCommit = isAutoCommit
            if (wasAutoCommit && !value && sessionStatementTimeoutChanged) {
                // inside the transaction about to start, timeouts are transaction-local, so the session one is
                // restored now: restoring it inside the transaction would be undone if that rolled back
                restoreSessionStatementTimeout(this)
            }
            setAutoCommit(value).awaitFirstOrNull()
            // on PostgreSQL this ends or starts a transaction, and with it any transaction-local timeout
            if (isAutoCommit != wasAutoCommit) endLocalStatementTimeout()
        }
    }

    override suspend fun getReadOnly(): Boolean = withConnection {
        executeSQL(metadataProvider.getReadOnlyMode()) { row, _ ->
            row.getBoolean("READ_ONLY")
        }?.singleOrNull() == true
    }

    override suspend fun setReadOnly(value: Boolean) {
        withConnection { executeSQL(metadataProvider.setReadOnlyMode(value)) }
    }

    override suspend fun getTransactionIsolation(): IsolationLevel = withConnection { transactionIsolationLevel }

    override suspend fun setTransactionIsolation(value: IsolationLevel) {
        withConnection { setTransactionIsolationLevel(value).awaitFirstOrNull() }
    }

    private var transactionDefinition: TransactionDefinition? = null

    override fun setTransactionDefinition(definition: TransactionDefinition?) {
        transactionDefinition = definition
    }

    override suspend fun commit() {
        withConnection {
            // this has side effect of enabling auto-commit ON, which may cause unexpected rollback behavior
            commitTransaction().awaitFirstOrNull()
            // but attempting to revert or clean active tx state using beginTransaction() leads to another commit/abort
        }
        // PostgreSQL drops a transaction-local timeout at commit
        endLocalStatementTimeout()
    }

    override suspend fun rollback() {
        withConnection { rollbackTransaction().awaitFirstOrNull() }
        // PostgreSQL reverts settings changed in a rolled back transaction
        endLocalStatementTimeout()
    }

    override suspend fun isClosed(): Boolean = localConnectionLock.withLock { localConnection }?.run {
        !validate(ValidationDepth.LOCAL).awaitSingle() || !validate(ValidationDepth.REMOTE).awaitSingle()
    } ?: true

    override suspend fun close() {
        localConnectionLock.withLock {
            localConnection.also {
                localConnection = null
                transactionDefinition = null
            }
        }?.let {
            // a transaction-local timeout ends with the transaction; only a session-level one has to be undone
            val restored = !sessionStatementTimeoutChanged || tryRestoreSessionStatementTimeout(it)
            appliedStatementTimeout = null
            statementTimeoutKnown = true
            priorLocalStatementTimeout = null
            savepointStatementTimeouts.clear()
            sessionStatementTimeoutChanged = false
            priorSessionStatementTimeout = null
            if (restored) releaseConnection(it) else discardConnection(it)
        }
    }

    /** The timeout Exposed last set, so that it is only sent when it changes. */
    private var appliedStatementTimeout: Duration? = null

    /** `false` once a rollback may have undone [appliedStatementTimeout] (PostgreSQL settings are transactional). */
    private var statementTimeoutKnown: Boolean = true

    /** PostgreSQL, inside a transaction: the timeout before Exposed first changed it in this transaction. */
    private var priorLocalStatementTimeout: PriorStatementTimeout? = null

    /** `null` [value]: Exposed changed the timeout but never learnt what it was before, e.g. the reply was lost. */
    private class PriorStatementTimeout(val value: String?)

    /** Whether Exposed changed the timeout of the whole session, which must be undone before the connection is released. */
    private var sessionStatementTimeoutChanged: Boolean = false

    /** PostgreSQL only: the session's timeout before Exposed first changed it. */
    private var priorSessionStatementTimeout: String? = null

    /**
     * PostgreSQL: [priorLocalStatementTimeout] as it was when each open savepoint was created, oldest first,
     * so that rolling back to a savepoint also rolls back what Exposed recorded after it.
     */
    private val savepointStatementTimeouts = ArrayList<Pair<String, PriorStatementTimeout?>>()

    private fun endLocalStatementTimeout() {
        statementTimeoutKnown = false
        priorLocalStatementTimeout = null
        savepointStatementTimeouts.clear()
    }

    /**
     * Whether [applyStatementTimeout] is used instead of setting the timeout before every statement.
     * Only on PostgreSQL, where a timeout left unset doesn't override one configured on the server.
     */
    internal val managesStatementTimeout: Boolean get() = metadataProvider is PostgreSQLMetadata

    /**
     * PostgreSQL only, see [managesStatementTimeout]: [timeout] is only sent when it changes. `null` leaves an
     * untouched connection alone, or restores what Exposed changed.
     *
     * Inside a transaction the timeout is set transaction-locally, so commit, rollback and savepoint rollback all
     * undo it, and nothing can leak through a pool. In autocommit mode (after `commit()`) it is set for the session
     * and restored on [close].
     */
    internal suspend fun applyStatementTimeout(timeout: Int?) {
        check(managesStatementTimeout) { "Statement timeouts are only managed on PostgreSQL" }
        val duration = timeout?.let { Duration.ofSeconds(it.toLong()) }
        withConnection {
            if (!isAutoCommit) {
                applyLocalPostgresStatementTimeout(duration)
            } else {
                applySessionStatementTimeout(duration)
            }
        }
    }

    private suspend fun Connection.applyLocalPostgresStatementTimeout(duration: Duration?) {
        if (statementTimeoutKnown && duration == appliedStatementTimeout) return
        // if interrupted, the next statement sends it again
        statementTimeoutKnown = false
        val prior = priorLocalStatementTimeout
        when {
            // never changed in this transaction, so it is still as it was
            duration == null && prior == null -> return
            // throws, so that the statement doesn't run under the timeout that was meant to be cleared
            duration == null -> {
                setPostgresStatementTimeout(
                    checkNotNull(prior!!.value) { "Previous statement timeout is unknown" },
                    local = true
                )
                // back to as it was, so the next change captures afresh, including any SET LOCAL made in between
                priorLocalStatementTimeout = null
            }
            prior == null -> {
                // recorded up front: the change can take effect even if its reply never arrives,
                // and capturing again after that would save Exposed's own timeout as the one to restore
                priorLocalStatementTimeout = PriorStatementTimeout(null)
                // captures whatever applies now, even a SET LOCAL; restoring it is also transaction-local, so it can't leak
                priorLocalStatementTimeout = PriorStatementTimeout(swapPostgresStatementTimeout(duration, local = true))
            }
            else -> setPostgresStatementTimeout(duration.toMillis().toString(), local = true)
        }
        appliedStatementTimeout = duration
        statementTimeoutKnown = true
    }

    private suspend fun Connection.applySessionStatementTimeout(duration: Duration?) {
        if (duration == null) {
            // throws, so that the statement doesn't run under the timeout that was meant to be cleared
            if (sessionStatementTimeoutChanged) restoreSessionStatementTimeout(this)
            return
        }
        if (statementTimeoutKnown && duration == appliedStatementTimeout) return
        val firstChange = !sessionStatementTimeoutChanged
        // recorded up front: the change can take effect on the server even if its reply never arrives
        sessionStatementTimeoutChanged = true
        statementTimeoutKnown = false
        // outside a transaction, so this is the session value, which no rollback can change
        val prior = swapPostgresStatementTimeout(duration, local = false)
        if (firstChange) priorSessionStatementTimeout = prior
        appliedStatementTimeout = duration
        statementTimeoutKnown = true
    }

    private suspend fun restoreSessionStatementTimeout(connection: Connection) {
        withContext(NonCancellable) {
            // unknown if the change was interrupted before its reply, so the connection can't be restored
            val prior = checkNotNull(priorSessionStatementTimeout) { "Previous statement timeout is unknown" }
            connection.setPostgresStatementTimeout(prior, local = false)
            sessionStatementTimeoutChanged = false
            priorSessionStatementTimeout = null
            appliedStatementTimeout = null
            statementTimeoutKnown = true
        }
    }

    /** Returns `false` if the restore failed, in which case the connection may still carry Exposed's timeout. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun tryRestoreSessionStatementTimeout(connection: Connection): Boolean = try {
        restoreSessionStatementTimeout(connection)
        true
    } catch (cause: Exception) {
        exposedLogger.warn("Failed to reset statement timeout: ${cause.message}", cause)
        false
    }

    /** Sets the timeout and returns the previous one in a single round trip. */
    private suspend fun Connection.swapPostgresStatementTimeout(duration: Duration, local: Boolean): String =
        // OFFSET 0 keeps the subquery from being flattened, so the old value is read before the new one is set
        createStatement(
            "SELECT prior, set_config('statement_timeout', $1, $local) " +
                "FROM (SELECT current_setting('statement_timeout') AS prior OFFSET 0) s"
        )
            .bind(0, duration.toMillis().toString())
            .execute()
            .awaitSingle()
            .map { row, _ -> row.get(0, String::class.java)!! }
            .awaitSingle()

    private suspend fun Connection.setPostgresStatementTimeout(value: String, local: Boolean) {
        // bound, so a value read back from the server is never parsed as SQL
        createStatement("SELECT set_config('statement_timeout', $1, $local)")
            .bind(0, value)
            .execute()
            .awaitSingle()
            .map { row, _ -> row.get(0, String::class.java) }
            .awaitFirstOrNull()
    }

    /**
     * Makes sure a connection whose statement timeout couldn't be restored isn't handed out again: each fallback
     * is tried until the connection is closed, so the pool fails its release-time validation and evicts it.
     *
     * 1. Close the physical connection, reached through [Wrapped].
     * 2. End the session on the server, which works through any wrapper.
     * 3. `RESET statement_timeout`, which at least removes Exposed's timeout.
     *
     * If all of them fail, the connection is still released: keeping it would leak a pool slot on every failure.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun discardConnection(connection: Connection) {
        withContext(NonCancellable) {
            // each returns whether it could be attempted at all
            val fallbacks = listOf<suspend () -> Boolean>(
                {
                    val physical = connection.innermostConnection()
                    if (physical !== connection) physical.close().awaitFirstOrNull()
                    physical !== connection
                },
                {
                    connection.executeConsumingResults("SELECT pg_terminate_backend(pg_backend_pid())")
                    true
                }
            )
            for (fallback in fallbacks) {
                val attempted = try {
                    fallback()
                } catch (cause: Exception) {
                    // ending the session on the server also fails the statement doing it
                    exposedLogger.debug("Failed to discard connection: ${cause.message}", cause)
                    true
                }
                if (attempted && connection.awaitClosed()) return@withContext
            }
            val reset = try {
                connection.executeConsumingResults("RESET statement_timeout")
                true
            } catch (cause: Exception) {
                exposedLogger.debug("Failed to reset statement timeout: ${cause.message}", cause)
                false
            }
            exposedLogger.error(
                if (reset) {
                    "Couldn't discard a connection whose statement timeout couldn't be restored; it was reset to " +
                        "the role/database default instead, and goes back to its pool"
                } else {
                    "Couldn't discard a connection whose statement timeout couldn't be restored; it goes back to " +
                        "its pool with a statement timeout set by Exposed"
                }
            )
        }
        releaseConnection(connection)
    }

    /** Unlike [executeSQL], reads every result to the end, so that an error a driver reports through one is thrown. */
    private suspend fun Connection.executeConsumingResults(sql: String) {
        createStatement(sql).execute().collect { result -> result.rowsUpdated.awaitFirstOrNull() }
    }

    /** The server may close the socket just after its reply, so this waits until the driver has seen it. */
    private suspend fun Connection.awaitClosed(): Boolean {
        repeat(MAX_CLOSE_CHECKS) {
            if (!validate(ValidationDepth.LOCAL).awaitSingle()) return true
            delay(CLOSE_CHECK_INTERVAL)
        }
        return false
    }

    /** Unwraps every layer, e.g. an instrumentation wrapper around a pooled connection around the physical one. */
    private fun Connection.innermostConnection(): Connection {
        var current = this
        repeat(MAX_CONNECTION_WRAPPERS) {
            val next = (current as? Wrapped<*>)?.unwrap() as? Connection
            if (next == null || next === current) return current
            current = next
        }
        return current
    }

    override suspend fun prepareStatement(
        sql: String,
        returnKeys: Boolean
    ): R2dbcPreparedStatementImpl = withConnection {
        val preparedSql = r2dbcPreparedSql(sql)
        val r2dbcStatement: Statement = if (returnKeys) {
            createStatement(preparedSql).returnGeneratedValues()
        } else {
            createStatement(preparedSql)
        }
        R2dbcPreparedStatementImpl(r2dbcStatement, this, returnKeys, currentDialect, typeMapping)
    }

    override suspend fun prepareStatement(
        sql: String,
        columns: Array<String>
    ): R2dbcPreparedStatementImpl = withConnection {
        val preparedSql = r2dbcPreparedSql(sql)
        val r2dbcStatement = createStatement(preparedSql).returnGeneratedValues(*columns)
        R2dbcPreparedStatementImpl(r2dbcStatement, this, true, currentDialect, typeMapping)
    }

    private fun r2dbcPreparedSql(sql: String): String {
        val dialect = currentDialect
        val standardParametersSupported = dialect is MysqlDialect || dialect is OracleDialect
        if (standardParametersSupported) return sql

        if (sql.count { it == '?' } == 0) return sql

        return buildString {
            val quoteStack = Stack<Char>()
            var lastPos = 0
            var paramCount = 0

            var i = -1
            while (++i < sql.length) {
                when (val char = sql[i]) {
                    '?' if quoteStack.isEmpty() -> {
                        if (sql.getOrNull(i + 1) == '?') {
                            i++
                            append(sql.substring(lastPos, i))
                            lastPos = i + 1
                            continue
                        }
                        append("${sql.substring(lastPos, i)}${r2dbcParameterMarker(++paramCount)}")
                        lastPos = i + 1
                    }
                    '\'', '\"' -> {
                        when {
                            quoteStack.isEmpty() -> quoteStack.push(char)
                            quoteStack.peek() == char -> quoteStack.pop()
                            else -> quoteStack.push(char)
                        }
                    }
                }
            }

            if (lastPos < sql.length) {
                append(sql.substring(lastPos))
            }
        }
    }

    override suspend fun executeInBatch(sqls: List<String>) {
        val types = sqls.map { stmt ->
            StatementType.entries.find {
                stmt.startsWith(it.name, true)
            } ?: StatementType.OTHER
        }
        check(types.none { it == StatementType.SELECT }) {
            "SELECT statements are unsupported in batch execution"
        }

        withConnection {
            val batch = createBatch()
            sqls.forEach { sql -> batch.add(sql) }
            batch.execute().collect { }
        }
    }

    override suspend fun setSavepoint(name: String): ExposedSavepoint = withConnection {
        createSavepoint(name).awaitFirstOrNull()
        savepointStatementTimeouts.add(name to priorLocalStatementTimeout)
        R2dbcSavepoint(name)
    }

    override suspend fun releaseSavepoint(savepoint: ExposedSavepoint) {
        withConnection {
            releaseSavepoint(savepoint.name).awaitFirstOrNull()
        }
        // releasing a savepoint also releases the ones created after it
        val index = savepointStatementTimeouts.indexOfLast { it.first == savepoint.name }
        if (index >= 0) savepointStatementTimeouts.subList(index, savepointStatementTimeouts.size).clear()
    }

    override suspend fun rollback(savepoint: ExposedSavepoint) {
        withConnection {
            rollbackTransactionToSavepoint(savepoint.name).awaitFirstOrNull()
        }
        // PostgreSQL reverts settings changed after the savepoint, and destroys the savepoints created after it
        statementTimeoutKnown = false
        val index = savepointStatementTimeouts.indexOfLast { it.first == savepoint.name }
        if (index >= 0) {
            priorLocalStatementTimeout = savepointStatementTimeouts[index].second
            savepointStatementTimeouts.subList(index + 1, savepointStatementTimeouts.size).clear()
        }
    }

    private var metadataImpl: R2dbcDatabaseMetadataImpl? = null

    override suspend fun <T> metadata(body: suspend R2dbcExposedDatabaseMetadata.() -> T): T = withConnection {
        if (metadataImpl == null) {
            metadataImpl = R2dbcDatabaseMetadataImpl(getCatalog(), this, vendorDialect)
        }
        metadataImpl!!.body()
    }

    private val localConnectionLock = Mutex()
    private var localConnection: Connection? = null

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> withConnection(body: suspend Connection.() -> T): T {
        val acquiredConnection = localConnectionLock.withLock {
            localConnection ?: withContext(NonCancellable) { connection.awaitLast() }.also { cx ->
                try {
                    // beginTransaction() starts an explicit transaction with autoCommit mode off
                    transactionDefinition
                        ?.let { originalDefinition ->
                            when (val definition = originalDefinition as? R2dbcTransactionDefinition) {
                                is R2dbcTransactionDefinition if metadataProvider is OracleMetadata && definition.readOnly != null -> {
                                    // Oracle does not allow both isolation level + mutability to be set implicitly together;
                                    // instead it requires a specific order, with transaction isolation always set first.
                                    cx.beginTransaction(definition.toOracleDefinition()).awaitFirstOrNull()
                                    cx.executeSQL(metadataProvider.setReadOnlyMode(definition.readOnly))
                                }
                                else -> cx.beginTransaction(originalDefinition).awaitFirstOrNull()
                            }
                        }
                        ?: cx.beginTransaction().awaitFirstOrNull()

                    localConnection = cx
                    transactionDefinition = null
                } catch (cause: Throwable) {
                    releaseConnection(cx)
                    throw cause
                }
            }
        }
        return acquiredConnection.body()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun releaseConnection(connection: Connection) {
        withContext(NonCancellable) {
            try {
                connection.close().awaitFirstOrNull()
            } catch (cause: Exception) {
                exposedLogger.warn("Failed to release connection: ${cause.message}", cause)
            }
        }
    }
}

private const val MAX_CONNECTION_WRAPPERS = 16
private const val MAX_CLOSE_CHECKS = 50
private val CLOSE_CHECK_INTERVAL = 10.milliseconds

@Suppress("MagicNumber")
internal val isolationLevelMapping: Map<IsolationLevel, Int> by lazy {
    mapOf(
        IsolationLevel.READ_UNCOMMITTED to 1,
        IsolationLevel.READ_COMMITTED to 2,
        IsolationLevel.REPEATABLE_READ to 4,
        IsolationLevel.SERIALIZABLE to 8
    )
}

internal fun IsolationLevel.asInt(): Int = isolationLevelMapping.getOrElse(this) {
    error("Unsupported IsolationLevel as Int: ${this.asSql()}")
}

internal fun Int.asIsolationLevel(): IsolationLevel = isolationLevelMapping.entries
    .firstOrNull { it.value == this }?.key
    ?: error("Unsupported Int as IsolationLevel: $this")

internal suspend fun Connection.executeSQL(sqlQuery: String) {
    if (sqlQuery.isEmpty()) return

    createStatement(sqlQuery).execute().awaitFirstOrNull()
}

/** Returns the marker of the bound parameter at the 1-based [position], as expected by the current dialect's driver. */
private fun r2dbcParameterMarker(position: Int): String = when (currentDialect) {
    is MysqlDialect, is OracleDialect -> "?"
    is SQLServerDialect -> "@P$position"
    else -> $$"$$$position"
}

/** Creates a statement for the [query], with its values bound as parameters rather than written directly into the SQL. */
internal fun Connection.createStatement(query: MetadataQuery): Statement {
    var position = 0
    val sql = buildString {
        for (char in query.sql) {
            if (char == MetadataQuery.PARAMETER_PLACEHOLDER) {
                append(r2dbcParameterMarker(++position))
            } else {
                append(char)
            }
        }
    }
    check(position == query.args.size) {
        "Metadata query has $position parameter markers for ${query.args.size} values"
    }

    val statement = createStatement(sql)
    query.args.forEachIndexed { index, value -> statement.bind(index, value) }
    return statement
}

/**
 * Executes the [query], with its values bound as parameters.
 * Returns the result of [transform] for each row, or `null` if the [query] is empty.
 */
@OptIn(InternalApi::class)
internal suspend fun <T> Connection.executeSQL(
    query: MetadataQuery,
    transform: (Row, RowMetadata) -> T
): List<T>? {
    if (query.sql.isEmpty()) return null

    val currentTransaction = TransactionManager.current()

    return flow {
        createStatement(query)
            .execute()
            .collect { row ->
                row.map { row, metadata ->
                    // The current block is run in another thread outside of coroutine,
                    // so that thread should also get the correct transaction into the thread local variables
                    withThreadLocalTransaction(currentTransaction) {
                        transform(row, metadata)
                    }
                }.collect { emit(it) }
            }
    }.toList()
}

/**
 * Executes the [sqlQuery] as a string value directly.
 * Returns the result of [transform] for each row, or `null` if the [sqlQuery] is empty.
 */
@OptIn(InternalApi::class)
internal suspend fun <T> Connection.executeSQL(
    sqlQuery: String,
    transform: (Row, RowMetadata) -> T
): List<T>? {
    if (sqlQuery.isEmpty()) return null

    val currentTransaction = TransactionManager.current()

    return flow {
        createStatement(sqlQuery)
            .execute()
            .collect { row ->
                row.map { row, metadata ->
                    // The current block is run in another thread outside of coroutine,
                    // so that thread should also get the correct transaction into the thread local variables
                    withThreadLocalTransaction(currentTransaction) {
                        transform(row, metadata)
                    }
                }.collect { emit(it) }
            }
    }.toList()
}

internal suspend fun Connection.getCurrentCatalog(
    provider: MetadataProvider
): String? = executeSQL(provider.getCatalog()) { row, _ -> row.getString("TABLE_CAT") }?.singleOrNull()

internal suspend fun Connection.getCurrentSchema(
    provider: MetadataProvider
): String? = executeSQL(provider.getSchema()) { row, _ -> row.getString("TABLE_SCHEM") }?.singleOrNull()
