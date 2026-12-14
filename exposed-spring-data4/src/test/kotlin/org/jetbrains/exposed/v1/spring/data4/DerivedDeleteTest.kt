package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.FilterType
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/**
 * The transaction and the statements of derived delete methods (`deleteBy…`, `removeBy…`). The tests run without
 * a test transaction, so each repository call gets the transaction that the repository proxy starts.
 *
 * H2 accepts two things that other databases reject, so the tests check what [StatementJournal] records:
 *
 * - PostgreSQL and MySQL reject a `DELETE` in a read-only transaction: the read-only flag of the transaction.
 * - MySQL rejects a `DELETE` with a subquery on the table that it deletes from (error 1093): the SQL.
 *
 * Runs in its own context with nested repositories, so the shared [SpringDataExposedTestConfiguration] doesn't pick them up.
 */
@SpringJUnitConfig(DerivedDeleteTestConfiguration::class)
open class DerivedDeleteTest {

    @Autowired
    lateinit var tm: PlatformTransactionManager

    @Autowired
    lateinit var journal: StatementJournal

    @Autowired
    lateinit var bosses: BossRepository

    @Autowired
    lateinit var employees: EmployeeRepository

    @BeforeEach
    fun createTables() {
        TransactionTemplate(tm).executeWithoutResult { SchemaUtils.create(Offices, Staff) }
        bosses.saveAll(listOf(Boss(name = "Ann"), Boss(name = "Bob"), Boss(name = "Carla")))
        journal.clear()
    }

    @AfterEach
    fun dropTables() = TransactionTemplate(tm).executeWithoutResult { SchemaUtils.drop(Staff, Offices) }

    private fun names(): List<String> = bosses.findAll().map { it.name }.sorted()

    /** Dev and Ops work for Ann, Qa works for Bob. Dev and Qa work in Berlin, Ops works in Paris. */
    private fun seedEmployees() {
        TransactionTemplate(tm).executeWithoutResult {
            val berlin = Offices.insertAndGetId { it[city] = "Berlin" }
            val paris = Offices.insertAndGetId { it[city] = "Paris" }
            employee("Dev", boss("Ann"), berlin)
            employee("Ops", boss("Ann"), paris)
            employee("Qa", boss("Bob"), berlin)
        }
        journal.clear()
    }

    private fun boss(name: String): EntityID<Long> = Staff.selectAll().where { Staff.name eq name }.single()[Staff.id]

    private fun employee(name: String, boss: EntityID<Long>, office: EntityID<Long>) {
        Staff.insert {
            it[Staff.name] = name
            it[Staff.boss] = boss
            it[Staff.office] = office
        }
    }

    // ---- transaction ----

    @Test
    fun testDerivedDeleteWithoutCallerTransactionIsReadWrite() {
        assertEquals(1L, bosses.deleteByName("Ann"))

        assertEquals(listOf(false), journal.deletes.map { it.readOnly })
        assertEquals(listOf("Bob", "Carla"), names())
    }

    @Test
    fun testCollectionDerivedDeleteWithoutCallerTransactionIsReadWrite() {
        assertEquals(listOf("Bob"), bosses.deleteByNameStartingWith("B").map { it.name })

        assertEquals(listOf(false), journal.deletes.map { it.readOnly })
        assertEquals(listOf("Ann", "Carla"), names())
    }

    @Test
    fun testDerivedDeleteJoinsCallerTransaction() {
        TransactionTemplate(tm).executeWithoutResult { status ->
            assertEquals(1L, bosses.deleteByName("Ann"))
            status.setRollbackOnly()
        }

        assertEquals(listOf(false), journal.deletes.map { it.readOnly })
        assertEquals(listOf("Ann", "Bob", "Carla"), names())
    }

    @Test
    fun testDerivedDeleteInReadOnlyCallerTransactionStaysReadOnly() {
        val readOnly = TransactionTemplate(tm).apply { isReadOnly = true }

        val result = runCatching { readOnly.execute { bosses.deleteByName("Ann") } }

        // PostgreSQL and MySQL reject the DELETE. H2 runs it.
        result.onSuccess { assertEquals(listOf(true), journal.deletes.map { it.readOnly }) }
        result.onFailure { assertEquals(listOf("Ann", "Bob", "Carla"), names()) }
    }

    @Test
    fun testTransactionalOnDerivedDeleteMethodApplies() {
        // MANDATORY throws only if the repository proxy starts no transaction of its own for the annotated method
        assertThrows<IllegalTransactionStateException> { bosses.removeByName("Ann") }

        assertEquals(1L, TransactionTemplate(tm).execute { bosses.removeByName("Ann") })
        assertEquals(listOf("Bob", "Carla"), names())
    }

    // ---- subquery on the table that the method deletes from ----

    @Test
    fun testDerivedDeleteByReferenceToTheSameTableHasNoSubquery() {
        seedEmployees()

        assertEquals(2L, employees.deleteByBossName("Ann"))
        assertEquals(0L, employees.deleteByBossName("Carla"))

        assertTrue(journal.deletes.none { "SELECT" in it.sql.uppercase() }) { journal.deletes.toString() }
        assertEquals(listOf("Ann", "Bob", "Carla", "Qa"), names())
    }

    @Test
    fun testCollectionDerivedDeleteByReferenceToTheSameTableHasNoSubquery() {
        seedEmployees()

        assertEquals(listOf("Dev", "Ops"), employees.deleteByBossNameStartingWith("A").map { it.name }.sorted())

        assertTrue(journal.deletes.none { "SELECT" in it.sql.uppercase() }) { journal.deletes.toString() }
        assertEquals(listOf("Ann", "Bob", "Carla", "Qa"), names())
    }

    @Test
    fun testDerivedDeleteByReferenceToTheSameTableDeletesInChunks() {
        TransactionTemplate(tm).executeWithoutResult {
            val ann = boss("Ann")
            Staff.batchInsert(1..1001) { number ->
                this[Staff.name] = "Dev $number"
                this[Staff.boss] = ann
            }
        }
        journal.clear()

        assertEquals(1001L, employees.deleteByBossName("Ann"))

        assertEquals(2, journal.deletes.size)
        assertEquals(listOf("Ann", "Bob", "Carla"), names())
    }

    @Test
    fun testDerivedDeleteByReferenceToAnotherTableIsOneStatement() {
        seedEmployees()

        assertEquals(2L, employees.deleteByOfficeCity("Berlin"))

        assertEquals(emptyList<StatementJournal.Entry>(), journal.selects)
        assertTrue("IN (SELECT" in journal.deletes.single().sql.uppercase()) { journal.deletes.toString() }
        assertEquals(listOf("Ann", "Bob", "Carla", "Ops"), names())
    }

    @ExposedRepository(table = Staff::class)
    interface BossRepository : ExposedCrudRepository<Boss, Long> {
        fun deleteByName(name: String): Long
        fun deleteByNameStartingWith(prefix: String): List<Boss>

        @Transactional(propagation = Propagation.MANDATORY)
        fun removeByName(name: String): Long
    }

    @ExposedRepository(table = Staff::class)
    interface EmployeeRepository : ExposedCrudRepository<Employee, Long> {
        fun deleteByBossName(name: String): Long
        fun deleteByBossNameStartingWith(prefix: String): List<Employee>
        fun deleteByOfficeCity(city: String): Long
    }
}

@Configuration
@EnableTransactionManagement
@EnableExposedRepositories(
    considerNestedRepositories = true,
    includeFilters = [
        ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE,
            classes = [DerivedDeleteTest.BossRepository::class, DerivedDeleteTest.EmployeeRepository::class],
        )
    ],
)
open class DerivedDeleteTestConfiguration {
    @Bean
    open fun dataSource(): DataSource = exposedTestDataSource()

    @Bean
    open fun statementJournal(): StatementJournal = StatementJournal()

    @Bean
    open fun transactionManager(dataSource: DataSource, journal: StatementJournal): PlatformTransactionManager =
        SpringTransactionManager(dataSource, DatabaseConfig { sqlLogger = journal })
}

/** Records the SQL of every statement and the read-only flag of its transaction. */
open class StatementJournal : SqlLogger {
    data class Entry(val type: StatementType, val sql: String, val readOnly: Boolean)

    private val recorded = CopyOnWriteArrayList<Entry>()
    val deletes: List<Entry> get() = recorded.filter { it.type == StatementType.DELETE }
    val selects: List<Entry> get() = recorded.filter { it.type == StatementType.SELECT }

    override fun log(context: StatementContext, transaction: Transaction) {
        recorded += Entry(context.statement.type, context.sql(transaction), transaction.readOnly)
    }

    fun clear() = recorded.clear()
}

object Offices : LongIdTable("offices") {
    val city = varchar("city", 255)
}

/** [Boss] and [Employee] map this table: an employee references its boss in the same table. */
object Staff : LongIdTable("staff") {
    val name = varchar("name", 255)
    val boss = optReference("manager_id", Staff)
    val office = optReference("office_id", Offices)
}

data class Boss(val id: Long? = null, val name: String)

data class Office(val id: Long? = null, val city: String)

data class Employee(val id: Long? = null, val name: String, val boss: Boss? = null, val office: Office? = null)
