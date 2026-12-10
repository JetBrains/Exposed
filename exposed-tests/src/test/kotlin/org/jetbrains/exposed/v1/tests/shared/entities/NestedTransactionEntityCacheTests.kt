package org.jetbrains.exposed.v1.tests.shared.entities

import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.dao.flushCache
import org.jetbrains.exposed.v1.dao.java.UUIDEntity
import org.jetbrains.exposed.v1.dao.java.UUIDEntityClass
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.MISSING_R2DBC_TEST
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

class NestedTransactionEntityCacheTests : DatabaseTestsBase() {

    object Items : IntIdTable("nested_cache_items") {
        val name = varchar("name", 255)
        val note = varchar("note", 255)
    }

    class Item(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Item>(Items)

        var name by Items.name
        var note by Items.note
    }

    object Owners : IntIdTable("nested_cache_owners") {
        val name = varchar("name", 255)
    }

    object Pets : IntIdTable("nested_cache_pets") {
        val owner = reference("owner", Owners)
        val name = varchar("name", 255)
    }

    object Tagged : UUIDTable("nested_cache_tagged") {
        val name = varchar("name", 255)
        val note = varchar("note", 255)
    }

    class Owner(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Owner>(Owners)

        var name by Owners.name
        val pets by Pet referrersOn Pets.owner
    }

    class Pet(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Pet>(Pets)

        var owner by Owner referencedOn Pets.owner
        var name by Pets.name
    }

    class Tag(id: EntityID<UUID>) : UUIDEntity(id) {
        companion object : UUIDEntityClass<Tag>(Tagged)

        var name by Tagged.name
        var note by Tagged.note
    }

    private fun <T> newTransaction(statement: JdbcTransaction.() -> T) =
        inTopLevelTransaction(null, statement = statement)

    private fun newItem(name: String = "name0", note: String = "note0") = newTransaction {
        maxAttempts = 1
        Item.new {
            this.name = name
            this.note = note
        }
    }

    @Test
    fun testNestedTransactionSharesParentEntityInstance() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val outer = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            transaction {
                assertSame(outer, assertNotNull(Item.findById(outer.id)))
            }
        }
    }

    @Test
    fun testWriteThroughNestedLookupReachesParentInstance() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val outer = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            transaction {
                assertNotNull(Item.findById(outer.id)).name = "name1"
                flushCache()
            }

            assertEquals("name1", Items.selectAll().single()[Items.name])
            assertEquals("name1", outer.name)
        }
    }

    @Test
    fun testNestedDslQuerySeesOuterPendingWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            transaction {
                assertEquals("name1", Items.selectAll().single()[Items.name])
            }
        }
    }

    @Test
    fun testNestedQuerySeesOuterPendingInsert() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            Item.new {
                name = "name0"
                note = "note0"
            }
            // Deliberately no flush: the insert is still queued.

            transaction {
                assertEquals("name0", Items.selectAll().single()[Items.name])
            }
        }
    }

    @Test
    fun testNestedRollbackKeepsOuterWriteItForcedOut() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            runCatching {
                transaction {
                    assertEquals("name1", Items.selectAll().single()[Items.name])
                    throw Boom()
                }
            }

            assertEquals("name1", item.name)
            assertEquals("name1", Items.selectAll().single()[Items.name])
        }
    }

    @Test
    fun testNestedRollbackKeepsOuterInsertItForcedOut() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }

            runCatching {
                transaction {
                    assertEquals("name0", Items.selectAll().single()[Items.name])
                    throw Boom()
                }
            }

            assertEquals("name0", item.name)
            flushCache()
            assertEquals(listOf("name0"), Items.selectAll().map { it[Items.name] })
            assertEquals("name0", assertNotNull(Item.findById(item.id)).name)
        }
    }

    @Test
    @org.junit.jupiter.api.Tag(MISSING_R2DBC_TEST)
    fun testNestedCommitKeepsWriteToExplicitIdInsertItForcedOut() {
        withTables(Tagged, configure = { useNestedTransactions = true }) {
            val tag = Tag.new {
                name = "name0"
                note = "note0"
            }
            // No flush: the insert is still queued, with the id the client already knows.

            transaction {
                tag.note = "note2"
                assertEquals("note2", Tagged.selectAll().single()[Tagged.note])
            }

            assertEquals("note2", tag.note)
            assertEquals("note2", Tagged.selectAll().single()[Tagged.note])
        }
    }

    @Test
    @org.junit.jupiter.api.Tag(MISSING_R2DBC_TEST)
    fun testNestedRollbackKeepsExplicitIdInsertItForcedOut() {
        withTables(Tagged, configure = { useNestedTransactions = true }) {
            val tag = Tag.new {
                name = "name0"
                note = "note0"
            }

            runCatching {
                transaction {
                    tag.note = "note2"
                    assertEquals("note2", Tagged.selectAll().single()[Tagged.note])
                    throw Boom()
                }
            }

            assertEquals("note0", tag.note)
            assertEquals("note0", Tagged.selectAll().single()[Tagged.note])
        }
    }

    @Test
    fun testRollbackKeepsOuterWriteForcedOutByCommittedInnerTransaction() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            runCatching {
                transaction {
                    transaction {
                        assertEquals("name1", Items.selectAll().single()[Items.name])
                    }
                    throw Boom()
                }
            }

            assertEquals("name1", item.name)
            assertEquals("name1", Items.selectAll().single()[Items.name])
        }
    }

    @Test
    fun testNestedInsertInvalidatesOuterReferrers() {
        withTables(Owners, Pets, configure = { useNestedTransactions = true }) {
            val theOwner = Owner.new { name = "owner" }
            Pet.new {
                owner = theOwner
                name = "pet1"
            }
            flushCache()

            // Caches the referrer list in the enclosing scope.
            assertEquals(listOf("pet1"), theOwner.pets.map { it.name })

            transaction {
                Pet.new {
                    owner = theOwner
                    name = "pet2"
                }
                flushCache()
            }

            assertEquals(listOf("pet1", "pet2"), theOwner.pets.map { it.name })
        }
    }

    @Test
    fun testNestedReadDoesNotShadowOuterPendingWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = newItem()

            newTransaction {
                maxAttempts = 1
                item.name = "name1"

                transaction {
                    assertEquals("name1", item.name)

                    Item.all().toList().single()

                    assertEquals("name1", item.name)
                }
            }
        }
    }

    @Test
    fun testNestedCommitSupersedesOuterPendingWrite() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            transaction {
                item.name = "name2"
            }

            assertEquals("name2", item.name)

            flushCache()
            assertEquals("name2", Items.selectAll().single()[Items.name])
        }
    }

    @Test
    fun testNestedCommitSupersedesPendingWriteInEveryOuterScope() {
        withTables(Items, configure = { useNestedTransactions = true }) {
            val item = Item.new {
                name = "name0"
                note = "note0"
            }
            flushCache()

            item.name = "name1"

            transaction {
                transaction {
                    item.name = "name2"
                    flushCache()
                }

                assertEquals("name2", Items.selectAll().single()[Items.name])
            }

            assertEquals("name2", item.name)

            flushCache()
            assertEquals("name2", Items.selectAll().single()[Items.name])
        }
    }

    private class Boom : RuntimeException("boom")
}
