package org.jetbrains.exposed.v1.tests.shared.entities

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.dao.EntityChangeType
import org.jetbrains.exposed.v1.dao.EntityHook
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.dao.toEntity
import org.jetbrains.exposed.v1.datetime.CurrentDateTime
import org.jetbrains.exposed.v1.datetime.datetime
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/* EXPOSED-1096: a write made in an EntityHook "Updated" subscriber is applied after the UPDATE has run,
   so it re-triggers the hook on every following statement and overwrites values set explicitly. */
class AutoFillColumnsOnEntityChangeTest : DatabaseTestsBase() {

    abstract class BaseTable(name: String = "") : IntIdTable(name) {
        val created: Column<LocalDateTime> = datetime("created").defaultExpression(CurrentDateTime)
        val modified: Column<LocalDateTime?> = datetime("updated").nullable()
    }

    abstract class BaseEntity(id: EntityID<Int>, table: BaseTable) : IntEntity(id) {
        val created: LocalDateTime by table.created
        var modified: LocalDateTime? by table.modified
    }

    abstract class BaseEntityClass<out E : BaseEntity>(table: BaseTable) : IntEntityClass<E>(table) {
        init {
            EntityHook.subscribe { change ->
                if (change.changeType == EntityChangeType.Updated) {
                    val now = nowUTC()
                    change.toEntity(this)?.let {
                        if (it.lastUpdateValues[table.modified as Column<Any?>] == null) {
                            it.modified = now
                        }
                    }
                }
            }
        }

        @OptIn(ExperimentalTime::class)
        private fun nowUTC() = Clock.System.now().toLocalDateTime(TimeZone.UTC)
    }

    object Films : BaseTable("autofill_films") {
        val name = varchar("name", 50)
    }

    class Film(id: EntityID<Int>) : BaseEntity(id, Films) {
        companion object : BaseEntityClass<Film>(Films)

        var name by Films.name
    }

    private class UpdateCounter : StatementInterceptor {
        var updates = 0
            private set

        override fun afterExecution(
            transaction: Transaction,
            contexts: List<StatementContext>,
            executedStatement: PreparedStatementApi
        ) {
            if (contexts.firstOrNull()?.statement?.type == StatementType.UPDATE) updates++
        }
    }

    @Test
    fun `auto-filled write from updated subscriber does not re-trigger the hook`() {
        withTables(Films) {
            val film = Film.new { name = "A New Hope" }
            commit()

            val counter = UpdateCounter()
            registerInterceptor(counter)
            film.name = "Star Wars: Episode IV - A New Hope"
            repeat(3) { Films.selectAll().toList() }
            commit()

            assertEquals(2, counter.updates)
        }
    }

    @Test
    fun `explicitly set modified value is kept`() {
        withTables(Films) {
            val film = Film.new { name = "A New Hope" }
            commit()

            film.name = "Star Wars: Episode IV - A New Hope"
            film.modified = LocalDateTime(1977, 5, 25, 0, 0)
            commit()

            assertEquals(LocalDateTime(1977, 5, 25, 0, 0), Films.selectAll().single()[Films.modified])
        }
    }
}
