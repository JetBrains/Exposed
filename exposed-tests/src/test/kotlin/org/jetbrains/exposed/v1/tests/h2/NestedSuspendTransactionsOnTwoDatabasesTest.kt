package org.jetbrains.exposed.v1.tests.h2

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.tests.NOT_APPLICABLE_TO_R2DBC
import org.jetbrains.exposed.v1.tests.TestDB
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

// EXPOSED-1166
class NestedSuspendTransactionsOnTwoDatabasesTest {

    object Items : LongIdTable("nested_two_db_items") {
        val name = varchar("name", 50)
    }

    @BeforeEach
    fun before() {
        Assumptions.assumeTrue(TestDB.H2_V2 in TestDB.enabledDialects())
    }

    private fun h2(name: String) = Database.connect("jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1", "org.h2.Driver")

    @OptIn(InternalApi::class)
    @Test
    fun threadLocalStackKeepsOuterTransactionAfterSuspension() = runTest {
        val db1 = h2("nested_two_db_stack_1")
        val db2 = h2("nested_two_db_stack_2")
        try {
            suspendTransaction(db1) {
                val outerId = transactionId
                suspendTransaction(db2) {
                    delay(10)
                    val outerOnStack = TransactionsHolderProvider.holder.getTransactionOrNull(db1)
                    assertEquals(
                        outerId,
                        outerOnStack?.transactionId,
                        "the outer transaction must stay visible on the thread-local stack after a suspension"
                    )
                }
            }
        } finally {
            TransactionManager.closeAndUnregister(db1)
            TransactionManager.closeAndUnregister(db2)
        }
    }

    @Tag(NOT_APPLICABLE_TO_R2DBC)
    @Test
    fun blockingTransactionJoinsOuterTransactionAfterSuspension() = runTest {
        val db1 = h2("nested_two_db_join_1")
        val db2 = h2("nested_two_db_join_2")
        try {
            suspendTransaction(db1) {
                val outerId = transactionId
                suspendTransaction(db2) {
                    val before = transaction(db1) { transactionId }
                    delay(10)
                    val after = transaction(db1) { transactionId }
                    assertEquals(outerId, before, "before the suspension, transaction(db1) joins the outer transaction")
                    assertEquals(outerId, after, "after the suspension, transaction(db1) should still join the outer transaction")
                }
            }
        } finally {
            TransactionManager.closeAndUnregister(db1)
            TransactionManager.closeAndUnregister(db2)
        }
    }

    @Tag(NOT_APPLICABLE_TO_R2DBC)
    @Test
    fun writeAfterSuspensionIsRolledBackWithOuterTransaction() {
        val db1 = h2("nested_two_db_rollback_1")
        val db2 = h2("nested_two_db_rollback_2")
        try {
            transaction(db1) { SchemaUtils.create(Items) }
            runCatching {
                runTest {
                    suspendTransaction(db1) {
                        suspendTransaction(db2) {
                            delay(10)
                            transaction(db1) { Items.insert { it[name] = "after delay" } }
                        }
                        error("roll back the outer transaction on db1")
                    }
                }
            }
            val rows = transaction(db1) { Items.selectAll().count() }
            assertEquals(0L, rows, "the insert should be rolled back together with the outer transaction on db1")
        } finally {
            transaction(db1) { SchemaUtils.drop(Items) }
            TransactionManager.closeAndUnregister(db1)
            TransactionManager.closeAndUnregister(db2)
        }
    }
}
