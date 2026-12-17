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
    private val transaction: Transaction
) : ThreadContextElement<Transaction?>, AbstractCoroutineContextElement(TransactionContextElement) {

    companion object Key : CoroutineContext.Key<TransactionContextElement>

    /** Every transaction registered in this coroutine context, outermost first. */
    private fun CoroutineContext.registeredTransactions(): List<Transaction> {
        val chain = mutableListOf<Transaction>()
        fold(chain) { acc, element ->
            (element as? TransactionContextHolder)?.transaction?.let { acc.add(it) }
            acc
        }
        if (chain.none { it.transactionId == transaction.transactionId }) chain.add(transaction)
        return chain
    }

    /** Whether [candidate] is already where the stack needs it: enclosing transactions anywhere, this element's own on top. */
    private fun alreadyInPlace(candidate: Transaction, storedIds: List<String>): Boolean {
        if (candidate.transactionId == transaction.transactionId) {
            return TransactionsHolderProvider.holder.getTransactionOrNull()?.transactionId == candidate.transactionId
        }
        return candidate.transactionId in storedIds
    }

    /**
     * The elements of nested suspend transactions replace each other in the coroutine context, so
     * this element stores back all transactions the stack lost on suspension, its own on top where
     * statements resolve the current transaction. See EXPOSED-1166.
     *
     * @param context The coroutine context.
     * @return The outermost transaction stored onto the stack, or null if none was missing.
     */
    override fun updateThreadContext(context: CoroutineContext): Transaction? {
        val storedIds = TransactionsHolderProvider.holder.getTransactionsAsIds()
        var outermostStored: Transaction? = null
        for (candidate in context.registeredTransactions()) {
            if (alreadyInPlace(candidate, storedIds)) continue
            TransactionsHolderProvider.holder.storeTransaction(candidate)
            if (outermostStored == null) outermostStored = candidate
        }
        return outermostStored
    }

    /**
     * Pops the stack down to and including [oldState], the outermost transaction stored by
     * [updateThreadContext], checking the top before each pop.
     *
     * @param context The coroutine context.
     * @param oldState The outermost transaction stored onto the stack by [updateThreadContext].
     */
    override fun restoreThreadContext(context: CoroutineContext, oldState: Transaction?) {
        if (oldState == null) return

        val chainIds = context.registeredTransactions().mapTo(mutableSetOf()) { it.transactionId }
        while (true) {
            // Can be empty if withThreadLocalTransaction already popped the transaction
            val currentTransaction = TransactionsHolderProvider.holder.getTransactionOrNull()
            if (currentTransaction == null) {
                exposedLogger.warn(
                    "restoreThreadContext called for transaction ${oldState.transactionId} but stack is already empty. " +
                        "This is likely because withThreadLocalTransaction already popped the transaction. Skipping restore."
                )
                return
            }

            // Check if the top of the stack was actually stored by updateThreadContext before popping
            if (currentTransaction.transactionId !in chainIds) {
                exposedLogger.warn(
                    "restoreThreadContext called for transaction ${oldState.transactionId} but top of stack is ${currentTransaction.transactionId}. " +
                        "Skipping restore to avoid corrupting the stack."
                )
                return
            }

            TransactionsHolderProvider.holder.removeTransaction()
            if (currentTransaction.transactionId == oldState.transactionId) return
        }
    }
}
