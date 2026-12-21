package org.jetbrains.exposed.v1.core.transactions.suspend

import kotlinx.coroutines.ThreadContextElement
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A coroutine context element that manages thread-local transaction state for coroutines.
 *
 * This element ensures that when a coroutine is suspended and resumed on a different thread,
 * the transaction is properly restored to the thread-local stack.
 *
 * @property transaction The transaction to be managed in the coroutine context.
 * @suppress
 */
@InternalApi
class TransactionContextElement(
    override val transaction: Transaction,
    key: CoroutineContext.Key<TransactionContextHolder>
) : ThreadContextElement<Transaction?>,
    TransactionContextHolder,
    AbstractCoroutineContextElement(key) {

    /**
     * Updates the thread context when the coroutine is resumed on a thread.
     * Pushes the transaction onto the current transactions data holder and returns it,
     * or returns null when the transaction is already on top of the stack.
     *
     * @param context The coroutine context.
     * @return The transaction stored onto the stack, or null if it was already on top.
     */
    override fun updateThreadContext(context: CoroutineContext): Transaction? {
        val previousTransaction = TransactionsHolderProvider.holder.getTransactionOrNull()
        if (previousTransaction?.transactionId == transaction.transactionId) return null

        TransactionsHolderProvider.holder.storeTransaction(transaction)
        return transaction
    }

    /**
     * Restores the thread context when the coroutine is suspended or completed.
     * Pops the transaction from the thread-local stack and validates it matches the expected transaction.
     *
     * @param context The coroutine context.
     * @param oldState The transaction that was added to the stack and was returned by [updateThreadContext].
     */
    override fun restoreThreadContext(context: CoroutineContext, oldState: Transaction?) {
        if (oldState == null) return

        // Check if stack is empty - this can happen if withThreadLocalTransaction already popped it
        val currentTransaction = TransactionsHolderProvider.holder.getTransactionOrNull()
        if (currentTransaction == null) {
            exposedLogger.warn(
                "restoreThreadContext called for transaction ${transaction.transactionId} but stack is already empty. " +
                    "This is likely because withThreadLocalTransaction already popped the transaction. Skipping restore."
            )
            return
        }

        // Check if the top of the stack is actually our transaction before popping
        if (currentTransaction.transactionId != transaction.transactionId) {
            exposedLogger.warn(
                "restoreThreadContext called for transaction ${transaction.transactionId} but top of stack is ${currentTransaction.transactionId}. " +
                    "Skipping restore to avoid corrupting the stack."
            )
            return
        }

        // Safe to pop
        val poppedTransaction = TransactionsHolderProvider.holder.removeTransaction()
        if (poppedTransaction.transactionId != transaction.transactionId) {
            exposedLogger.warn(
                "The current thread local stack of transactions had a transaction ${poppedTransaction.transactionId} on the top. " +
                    "But it differs from the transaction ${transaction.transactionId} in the coroutine context. " +
                    "Normally it should not happen because the coroutine adds its transaction into the thread " +
                    "local stack on the start and removes it on the end of execution"
            )
            exposedLogger.warn("Popped transaction ${poppedTransaction.transactionId} doesn't match expected ${transaction.transactionId}")
        }
    }
}
