package org.jetbrains.exposed.v1.spring7.transaction

import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals

class SpringMultiTenantTest {
    object Records : Table("test_records") {
        val owner = varchar("owner", 50)
    }

    @OptIn(InternalApi::class)
    @Test
    fun requiresNewMustNotReadFromPreviousTenant() {
        val holder = TransactionsHolderProvider.holder
        val initialSize = holder.size

        val springManager = SpringTransactionManager(
            DriverManagerDataSource("jdbc:h2:mem:context_spring_a;DB_CLOSE_DELAY=-1", "sa", ""),
            DatabaseConfig { useNestedTransactions = true }
        )
        val dbA = TransactionManager.primaryDatabase!!
        val dbB = Database.connect(
            url = "jdbc:h2:mem:context_spring_b;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver",
            user = "sa",
            password = ""
        )

        val outer = TransactionTemplate(springManager)
        val inner = TransactionTemplate(springManager).apply {
            // always creates a new transaction, suspending the current transaction if one exists
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

        try {
            outer.execute {
                SchemaUtils.create(Records)
                Records.insert { it[owner] = "tenant A" }
            }
            transaction(dbB) {
                SchemaUtils.create(Records)
                Records.insert { it[owner] = "tenant B" }
            }
            assertEquals(dbB, TransactionManager.primaryDatabase)

            val observed = outer.execute { // push to stack [A1]
                runBlocking {
                    suspendTransaction(dbB) { // push to stack [A1, B1]
                        assertEquals("tenant B", Records.selectAll().single()[Records.owner]) // reads from top B1 scope
                        // doSuspend should suspend and pop A1, even if it is not at top -> [B1]
                        inner.execute { } // push to stack [B1, A2], then cleanup pops fom stack [B1]
                        // doResume should push suspended back to stack in its original place [A1, B1]
                        Records.selectAll().single()[Records.owner] // should read from top B1 scope
                    } // cleanup pops from stack [A1]
                }
            } // cleanup pops from stack []
            val nextRequest = runBlocking {
                suspendTransaction { // since stack is empty, this falls back to primaryDatabase == B
                    Records.selectAll().single()[Records.owner]
                }
            }

            assertEquals(listOf("tenant B", "tenant B"), listOf(observed, nextRequest))
        } finally {
            while (holder.size > initialSize) holder.removeTransaction()
            TransactionManager.closeAndUnregister(dbB)
            TransactionManager.closeAndUnregister(dbA)
        }
    }
}
