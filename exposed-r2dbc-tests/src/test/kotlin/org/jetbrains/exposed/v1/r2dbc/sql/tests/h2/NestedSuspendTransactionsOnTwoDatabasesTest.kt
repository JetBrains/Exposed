package org.jetbrains.exposed.v1.r2dbc.sql.tests.h2

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.tests.TestDB
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

// EXPOSED-1166
class NestedSuspendTransactionsOnTwoDatabasesTest {

    @BeforeEach
    fun before() {
        Assumptions.assumeTrue(TestDB.H2_V2 in TestDB.enabledDialects())
    }

    private fun h2(name: String) = R2dbcDatabase.connect("r2dbc:h2:mem:///$name;DB_CLOSE_DELAY=-1;")

    @OptIn(InternalApi::class)
    @Test
    fun threadLocalStackKeepsOuterTransactionAfterSuspension() = runTest {
        val db1 = h2("nested_two_db_r2dbc_1")
        val db2 = h2("nested_two_db_r2dbc_2")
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
}
