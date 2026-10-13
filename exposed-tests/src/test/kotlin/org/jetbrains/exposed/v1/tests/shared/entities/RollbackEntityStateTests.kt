package org.jetbrains.exposed.v1.tests.shared.entities

import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.dao.flushCache
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.shared.expectException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class RollbackEntityStateTests : DatabaseTestsBase() {

    object Items : IntIdTable("rollback_state_items") {
        val name = varchar("name", 255)
        val note = varchar("note", 255)
    }

    class Item(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Item>(Items)

        var name by Items.name
        var note by Items.note
    }

    object Codes : IntIdTable("rollback_state_codes") {
        val code = varchar("code", 50).uniqueIndex()
    }

    private class Boom : RuntimeException("boom")

    private fun <T> newTransaction(statement: JdbcTransaction.() -> T) =
        inTopLevelTransaction(null, statement = statement)

    private fun newItem(name: String = "original", note: String = "note0") = newTransaction {
        maxAttempts = 1
        Item.new {
            this.name = name
            this.note = note
        }
    }

    @Test
    fun testEntityReadInRolledBackTransactionStaysReadable() {
        withTables(Items) {
            val id = newItem().id

            var handle: Item? = null
            runCatching {
                newTransaction {
                    maxAttempts = 1
                    handle = assertNotNull(Item.findById(id))
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                assertEquals("original", assertNotNull(handle).name)
            }
        }
    }

    @Test
    fun testReadCarriedOverEntity() {
        withTables(Items) {
            val item = newItem()

            newTransaction {
                maxAttempts = 1
                assertEquals("original", item.name)
            }

            newTransaction {
                maxAttempts = 1
                transaction {
                    assertEquals("original", item.name)
                }
            }
        }
    }

    @Test
    fun testRefreshRestoresEntityAfterRollback() {
        withTables(Items) {
            val item = newItem()

            runCatching {
                newTransaction {
                    maxAttempts = 1
                    item.name = "changed"
                    flushCache()
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                item.refresh()
                assertEquals("original", item.name)
            }
        }
    }

    @Test
    fun testEntityModifiedInRolledBackTransactionIsRestored() {
        withTables(Items) {
            val item = newItem()

            runCatching {
                newTransaction {
                    maxAttempts = 1
                    item.name = "changed"
                    flushCache()
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                assertNotNull(Item.findById(item.id))
                assertEquals("original", item.name)
            }

            newTransaction {
                maxAttempts = 1
                assertEquals("original", Items.selectAll().single()[Items.name])
            }
        }
    }

    /**
     * An uncommitted flush must not survive the rollback as if it had been committed.
     */
    @Test
    fun testUncommittedValuesAreNotCarriedOverAfterRollback() {
        withTables(Items) {
            val item = newItem()

            runCatching {
                newTransaction {
                    maxAttempts = 1
                    item.name = "changed"
                    flushCache()
                    assertEquals("changed", item.name)
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                assertEquals("original", item.name)
            }
        }
    }

    @Test
    fun testEntityInsertedInRolledBackTransactionIsInvalidated() {
        withTables(Items) {
            var created: Item? = null
            runCatching {
                newTransaction {
                    maxAttempts = 1
                    created = Item.new {
                        name = "ghost"
                        note = "note0"
                    }
                    // R2DBC's `newSuspend` inserts the row at once; flush to match it.
                    flushCache()
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                assertEquals(0L, Items.selectAll().count())
                expectException<IllegalStateException> { assertNotNull(created).name }
            }
        }
    }

    @Test
    fun testEntityReusedAcrossBuiltInRetry() {
        withTables(Items, Codes) {
            val item = newTransaction {
                maxAttempts = 1
                Codes.insert { it[code] = "taken" }
                Item.new {
                    name = "original"
                    note = "note0"
                }
            }

            var attempt = 0
            newTransaction {
                maxAttempts = 3
                minRetryDelay = 1
                maxRetryDelay = 1
                attempt++
                assertEquals("original", item.name)
                // Attempt 1 collides on the unique index, forcing a rollback and a retry.
                Codes.insert { it[code] = if (attempt == 1) "taken" else "free" }
            }

            assertEquals(2, attempt)
        }
    }

    @Test
    fun testNestedRollbackKeepsOuterPendingWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            runCatching {
                transaction {
                    item.note = "note2"
                    flushCache()
                    throw Boom()
                }
            }

            assertEquals("name1", item.name)
            flushCache()
            val row = Items.selectAll().single()
            assertEquals("name1", row[Items.name])
            assertEquals("note0", row[Items.note])
        }
    }

    @Test
    fun testNestedRollbackAfterFlushKeepsOuterFlushedWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"
            flushCache()

            runCatching {
                transaction {
                    item.note = "note2"
                    flushCache()
                    throw Boom()
                }
            }

            assertEquals("name1", item.name)
            assertEquals("note0", item.note)

            val row = Items.selectAll().single()
            assertEquals("name1", row[Items.name])
            assertEquals("note0", row[Items.note])
        }
    }

    @Test
    fun testNestedCommitHandsWritesToOuterTransaction() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            transaction {
                item.name = "name1"
            }

            assertEquals("name1", item.name)
            assertEquals("name1", Items.selectAll().single()[Items.name])
        }
    }

    @Test
    fun testNestedTransactionSeesOuterPendingWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            transaction {
                assertEquals("name1", item.name)
            }
        }
    }

    @Test
    fun testNestedCommitThenOuterRollbackDiscardsWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = newItem()

            runCatching {
                newTransaction {
                    maxAttempts = 1
                    transaction {
                        item.name = "changed"
                    }
                    assertEquals("changed", item.name)
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                assertEquals("original", item.name)
                assertEquals("original", Items.selectAll().single()[Items.name])
            }
        }
    }

    @Test
    fun testRereadingOwnFlushedWriteDoesNotCommitIt() {
        withTables(Items) {
            val item = newItem()

            runCatching {
                newTransaction {
                    maxAttempts = 1
                    item.name = "changed"
                    flushCache()
                    // Re-reads the row into the very instance this transaction has attached.
                    assertEquals("changed", Item.all().toList().single().name)
                    throw Boom()
                }
            }

            newTransaction {
                maxAttempts = 1
                assertEquals("original", item.name)
            }
        }
    }
}
