package org.jetbrains.exposed.v1.dao.r2dbc.tests.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.dao.r2dbc.EntityChange
import org.jetbrains.exposed.v1.dao.r2dbc.EntityChangeType
import org.jetbrains.exposed.v1.dao.r2dbc.EntityHook
import org.jetbrains.exposed.v1.dao.r2dbc.IntEntity
import org.jetbrains.exposed.v1.dao.r2dbc.IntEntityClass
import org.jetbrains.exposed.v1.dao.r2dbc.flushCache
import org.jetbrains.exposed.v1.dao.r2dbc.registeredChanges
import org.jetbrains.exposed.v1.dao.r2dbc.toEntity
import org.jetbrains.exposed.v1.dao.r2dbc.withHook
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.SizedCollection
import org.jetbrains.exposed.v1.r2dbc.tests.R2dbcDatabaseTestsBase
import org.jetbrains.exposed.v1.r2dbc.tests.shared.assertEqualCollections
import org.jetbrains.exposed.v1.r2dbc.tests.shared.assertEqualLists
import org.jetbrains.exposed.v1.r2dbc.tests.shared.assertEquals
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test

object EntityHookTestData {
    object Users : IntIdTable() {
        val name = varchar("name", 50).index()
        val age = integer("age")
    }

    object Cities : IntIdTable() {
        val name = varchar("name", 50)
        val country = reference("country", Countries)
    }

    object Countries : IntIdTable() {
        val name = varchar("name", 50)
    }

    object UsersToCities : Table() {
        val user = reference("user", Users, onDelete = ReferenceOption.CASCADE)
        val city = reference("city", Cities, onDelete = ReferenceOption.CASCADE)
    }

    class User(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<User>(Users)

        var name by Users.name
        var age by Users.age
        var cities by City via UsersToCities
    }

    class City(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<City>(Cities)

        var name by Cities.name
        var users by User via UsersToCities
        val country by Country referencedOn Cities.country
    }

    class Country(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Country>(Countries)

        var name by Countries.name
        val cities by City referrersOn Cities.country
    }

    val allTables = arrayOf(Users, Cities, UsersToCities, Countries)
}

class EntityHookTest : R2dbcDatabaseTestsBase() {
    private suspend fun <T> trackChanges(
        statement: suspend R2dbcTransaction.() -> T
    ): Triple<T, Collection<EntityChange>, String> {
        val alreadyChanged = TransactionManager.current().registeredChanges().size
        return suspendTransaction {
            val result = statement()
            flushCache()
            Triple(result, registeredChanges().drop(alreadyChanged), transactionId)
        }
    }

    @Test
    fun testCreated01() {
        withTables(*EntityHookTestData.allTables) {
            val (_, events, txId) = trackChanges {
                val ru = EntityHookTestData.Country.newSuspend {
                    name = "RU"
                }
                val x = EntityHookTestData.City.newSuspend {
                    name = "St. Petersburg"
                    country.set(ru)
                }
            }

            assertEquals(2, events.count())
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.City)?.name }, "St. Petersburg")
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.Country)?.name }, "RU")
            events.forEach {
                assertEquals(txId, it.transactionId)
            }
        }
    }

    @Test
    fun testDeleted01() {
        withTables(*EntityHookTestData.allTables) {
            val spbId = suspendTransaction {
                val ru = EntityHookTestData.Country.newSuspend {
                    name = "RU"
                }
                val x = EntityHookTestData.City.newSuspend {
                    name = "St. Petersburg"
                    country.set(ru)
                }

                x.id
            }

            val (_, events, txId) = trackChanges {
                val spb = EntityHookTestData.City.findById(spbId)!!
                spb.delete()
            }

            assertEquals(1, events.count())
            assertEquals(EntityChangeType.Removed, events.single().changeType)
            assertEquals(spbId, events.single().entityId)
            assertEquals(txId, events.single().transactionId)
        }
    }

    @Test
    fun testModifiedSimple01() {
        withTables(*EntityHookTestData.allTables) {
            val (_, events1, _) = trackChanges {
                val ru = EntityHookTestData.Country.newSuspend {
                    name = "RU"
                }
                EntityHookTestData.City.newSuspend {
                    name = "St. Petersburg"
                    country.set(ru)
                }
            }

            assertEquals(2, events1.count())

            val (_, events2, txId) = trackChanges {
                val de = EntityHookTestData.Country.newSuspend {
                    name = "DE"
                }
                val x = EntityHookTestData.City.all().single()
                x.name = "Munich"
                x.country.set(de)
            }
            // One may expect change for RU but we do not send it due to performance reasons
            assertEquals(2, events2.count())
            assertEqualCollections(events2.mapNotNull { it.toEntity(EntityHookTestData.City)?.name }, "Munich")
            assertEqualCollections(events2.mapNotNull { it.toEntity(EntityHookTestData.Country)?.name }, "DE")
            events2.forEach {
                assertEquals(txId, it.transactionId)
            }
        }
    }

    @Test
    fun testModifiedInnerTable01() {
        withTables(*EntityHookTestData.allTables) {
            suspendTransaction {
                val ru = EntityHookTestData.Country.newSuspend {
                    name = "RU"
                }
                val de = EntityHookTestData.Country.newSuspend {
                    name = "DE"
                }
                EntityHookTestData.City.newSuspend {
                    name = "St. Petersburg"
                    country.set(ru)
                }
                EntityHookTestData.City.newSuspend {
                    name = "Munich"
                    country.set(de)
                }
                EntityHookTestData.User.newSuspend {
                    name = "John"
                    age = 30
                }
            }

            val (_, events, txId) = trackChanges {
                val spb = EntityHookTestData.City.find { EntityHookTestData.Cities.name eq "St. Petersburg" }.single()
                val john = EntityHookTestData.User.all().single()
                john.cities = SizedCollection(listOf(spb))
            }

            assertEquals(2, events.count())
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.City)?.name }, "St. Petersburg")
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.User)?.name }, "John")
            events.forEach {
                assertEquals(txId, it.transactionId)
            }
        }
    }

    @Test
    fun testModifiedInnerTable02() {
        withTables(*EntityHookTestData.allTables) {
            suspendTransaction {
                val ru = EntityHookTestData.Country.newSuspend {
                    name = "RU"
                }
                val de = EntityHookTestData.Country.newSuspend {
                    name = "DE"
                }
                val spb = EntityHookTestData.City.newSuspend {
                    name = "St. Petersburg"
                    country.set(ru)
                }
                val muc = EntityHookTestData.City.newSuspend {
                    name = "Munich"
                    country.set(de)
                }
                val john = EntityHookTestData.User.newSuspend {
                    name = "John"
                    age = 30
                }

                john.cities = SizedCollection(listOf(muc))
                flushCache()
            }

            val (_, events, txId) = trackChanges {
                val spb = EntityHookTestData.City.find { EntityHookTestData.Cities.name eq "St. Petersburg" }.single()
                val john = EntityHookTestData.User.all().single()
                john.cities = SizedCollection(listOf(spb))
            }

            assertEquals(3, events.count())
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.City)?.name }, "St. Petersburg", "Munich")
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.User)?.name }, "John")
            events.forEach {
                assertEquals(txId, it.transactionId)
            }
        }
    }

    @Test
    fun testModifiedInnerTable03() {
        withTables(*EntityHookTestData.allTables) {
            suspendTransaction {
                val ru = EntityHookTestData.Country.newSuspend {
                    name = "RU"
                }
                val de = EntityHookTestData.Country.newSuspend {
                    name = "DE"
                }
                val spb = EntityHookTestData.City.newSuspend {
                    name = "St. Petersburg"
                    country.set(ru)
                }
                val muc = EntityHookTestData.City.newSuspend {
                    name = "Munich"
                    country.set(de)
                }
                val john = EntityHookTestData.User.newSuspend {
                    name = "John"
                    age = 30
                }

                john.cities = SizedCollection(listOf(spb))
                flushCache()
            }

            val (_, events, txId) = trackChanges {
                val john = EntityHookTestData.User.all().single()
                john.cities = SizedCollection(emptyList())
            }

            assertEquals(2, events.count())
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.City)?.name }, "St. Petersburg")
            assertEqualCollections(events.mapNotNull { it.toEntity(EntityHookTestData.User)?.name }, "John")
            events.forEach {
                assertEquals(txId, it.transactionId)
            }
        }
    }

    @Test
    fun `single entity flush should trigger events`() {
        withTables(EntityHookTestData.User.table) {
            val (user, events, _) = trackChanges {
                EntityHookTestData.User.newSuspend {
                    name = "John"
                    age = 30
                }
            }

            assertEquals(1, events.size)
            val createEvent = events.single()
            assertEquals(user.id, createEvent.entityId)
            assertEquals(EntityChangeType.Created, createEvent.changeType)

            val (_, events2, _) = trackChanges {
                user.name = "Carl"
                user.flush()
            }

            assertEquals("Carl", user.name)
            assertEquals(1, events2.size)
            val updateEvent = events2.single()
            assertEquals(user.id, updateEvent.entityId)
            assertEquals(EntityChangeType.Updated, updateEvent.changeType)
        }
    }

    @Test
    fun testCallingFlushNotifiesEntityHookSubscribers() {
        withTables(EntityHookTestData.User.table) {
            var hookCalls = 0
            val user = EntityHookTestData.User.newSuspend {
                name = "1@test.local"
                age = 30
            }
            user.flush()

            EntityHook.subscribe {
                hookCalls++
            }

            user.name = "2@test.local"
            assertEquals(0, hookCalls)

            user.flush()
            assertEquals(1, hookCalls)

            user.name = "3@test.local"
            assertEquals(1, hookCalls)

            commit()
            assertEquals(2, hookCalls)
        }
    }

    @Test
    fun testWithHook() {
        withTables(EntityHookTestData.User.table) {
            var hookCalls = 0

            withHook({ hookCalls++ }) {
                val user = EntityHookTestData.User.newSuspend {
                    name = "name 1"
                    age = 25
                }
                user.flush()

                user.name = "name 2"
            }

            assertEquals(2, hookCalls)

            // Change value outside the 'withHook'
            val user = EntityHookTestData.User.all().first()
            user.name = "name 3"
            user.flush()

            assertEquals(2, hookCalls)
        }
    }

    @Test
    fun testWithHookIsNotAlertedAboutChangesFromOtherCoroutines() {
        withTables(EntityHookTestData.User.table) {
            commit()
            val database = db
            val changedNames = CopyOnWriteArrayList<String?>()

            withHook({ changedNames += it.toEntity(EntityHookTestData.User)?.name }) {
                // an unrelated coroutine, not started by the withHook block
                CoroutineScope(Dispatchers.Default).async {
                    suspendTransaction(database) {
                        EntityHookTestData.User.newSuspend {
                            name = "other"
                            age = 1
                        }
                    }
                }.await()

                EntityHookTestData.User.newSuspend {
                    name = "own"
                    age = 2
                }
            }

            assertEqualLists(changedNames, "own")
        }
    }

    @Test
    fun testFailingWithHookDoesNotFailTransactionsOfOtherCoroutines() {
        withTables(EntityHookTestData.User.table) {
            commit()
            val database = db

            val otherResult = withHook({ error("hook failed") }) {
                CoroutineScope(Dispatchers.Default).async {
                    runCatching {
                        suspendTransaction(database) {
                            EntityHookTestData.User.newSuspend {
                                name = "other"
                                age = 1
                            }
                        }
                        Unit
                    }
                }.await()
            }

            // rethrows the exception if the hook failed the other coroutine's transaction
            otherResult.getOrThrow()
            assertEqualLists(EntityHookTestData.User.all().map { it.name }.toList(), "other")
        }
    }
}
