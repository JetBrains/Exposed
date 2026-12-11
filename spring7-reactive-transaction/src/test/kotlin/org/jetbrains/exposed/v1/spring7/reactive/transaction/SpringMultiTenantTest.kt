package org.jetbrains.exposed.v1.spring7.reactive.transaction

import io.r2dbc.spi.ConnectionFactories
import kotlinx.coroutines.flow.single
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.jetbrains.exposed.v1.r2dbc.SchemaUtils
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.springframework.transaction.support.DefaultTransactionDefinition

class SpringMultiTenantTest {
    object Records : Table("test_records") {
        val owner = varchar("owner", 50)
    }

    @OptIn(InternalApi::class)
    @Test
    suspend fun requiresNewMustNotReadFromPreviousTenant() {
        val holder = TransactionsHolderProvider.holder
        val initialSize = holder.size

        val springManager = SpringReactiveTransactionManager(
            ConnectionFactories.get("r2dbc:h2:mem:///context_spring_a;DB_CLOSE_DELAY=-1"),
            R2dbcDatabaseConfig {
                useNestedTransactions = true
                explicitDialect = H2Dialect()
            }
        )
        val dbA = TransactionManager.primaryDatabase!!
        val dbB = R2dbcDatabase.connect(
            url = "r2dbc:h2:mem:///context_spring_b;DB_CLOSE_DELAY=-1",
            driver = "h2",
            user = "sa",
            password = ""
        )

        val outer = TransactionalOperator.create(springManager)
        val inner = TransactionalOperator.create(
            springManager,
            // always creates a new transaction, suspending the current transaction if one exists
            DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
        )

        try {
            withExposedReactiveContext {
                outer.executeAndAwait {
                    SchemaUtils.create(Records)
                    Records.insert { it[owner] = "tenant A" }
                }
            }
            suspendTransaction(dbB) {
                SchemaUtils.create(Records)
                Records.insert { it[owner] = "tenant B" }
            }
            assertEquals(dbB, TransactionManager.primaryDatabase)

            val observed = withExposedReactiveContext {
                outer.executeAndAwait {
                    suspendTransaction(dbB) {
                        assertEquals("tenant B", Records.selectAll().single()[Records.owner])
                        // SpringReactiveTransaction manager does not touch the stack during suspend-resume workflow,
                        // since it defers entirely to Spring's synchhronization manager
                        inner.executeAndAwait { }
                        Records.selectAll().single()[Records.owner]
                    }
                }
            }
            val nextRequest = suspendTransaction {
                Records.selectAll().single()[Records.owner]
            }

            assertEquals(listOf("tenant B", "tenant B"), listOf(observed, nextRequest))
        } finally {
            while (holder.size > initialSize) holder.removeTransaction()
            TransactionManager.closeAndUnregister(dbB)
            TransactionManager.closeAndUnregister(dbA)
        }
    }
}
