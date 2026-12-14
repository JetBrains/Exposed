package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
 * The transaction of derived delete methods (`deleteBy…`, `removeBy…`). The tests run without a test transaction,
 * so each repository call gets the transaction that the repository proxy starts.
 *
 * H2 doesn't enforce a read-only transaction, PostgreSQL and MySQL reject a `DELETE` in it.
 * So the tests check the read-only flag of the transaction of each `DELETE`, recorded by [DeleteJournal].
 *
 * Runs in its own context with nested repositories, so the shared [SpringDataExposedTestConfiguration] doesn't pick them up.
 */
@SpringJUnitConfig(DerivedDeleteTestConfiguration::class)
open class DerivedDeleteTest {

    @Autowired
    lateinit var tm: PlatformTransactionManager

    @Autowired
    lateinit var journal: DeleteJournal

    @Autowired
    lateinit var bosses: BossRepository

    @BeforeEach
    fun createTables() {
        TransactionTemplate(tm).executeWithoutResult { SchemaUtils.create(Staff) }
        bosses.saveAll(listOf(Boss(name = "Ann"), Boss(name = "Bob"), Boss(name = "Carla")))
        journal.clear()
    }

    @AfterEach
    fun dropTables() = TransactionTemplate(tm).executeWithoutResult { SchemaUtils.drop(Staff) }

    private fun names(): List<String> = bosses.findAll().map { it.name }.sorted()

    // ---- transaction ----

    @Test
    fun testDerivedDeleteWithoutCallerTransactionIsReadWrite() {
        assertEquals(1L, bosses.deleteByName("Ann"))

        assertEquals(listOf(false), journal.readOnlyFlags)
        assertEquals(listOf("Bob", "Carla"), names())
    }

    @Test
    fun testCollectionDerivedDeleteWithoutCallerTransactionIsReadWrite() {
        assertEquals(listOf("Bob"), bosses.deleteByNameStartingWith("B").map { it.name })

        assertEquals(listOf(false), journal.readOnlyFlags)
        assertEquals(listOf("Ann", "Carla"), names())
    }

    @Test
    fun testDerivedDeleteJoinsCallerTransaction() {
        TransactionTemplate(tm).executeWithoutResult { status ->
            assertEquals(1L, bosses.deleteByName("Ann"))
            status.setRollbackOnly()
        }

        assertEquals(listOf(false), journal.readOnlyFlags)
        assertEquals(listOf("Ann", "Bob", "Carla"), names())
    }

    @Test
    fun testDerivedDeleteInReadOnlyCallerTransactionStaysReadOnly() {
        val readOnly = TransactionTemplate(tm).apply { isReadOnly = true }

        val result = runCatching { readOnly.execute { bosses.deleteByName("Ann") } }

        // PostgreSQL and MySQL reject the DELETE. H2 runs it.
        result.onSuccess { assertEquals(listOf(true), journal.readOnlyFlags) }
        result.onFailure { assertEquals(listOf("Ann", "Bob", "Carla"), names()) }
    }

    @Test
    fun testTransactionalOnDerivedDeleteMethodApplies() {
        // MANDATORY throws only if the repository proxy starts no transaction of its own for the annotated method
        assertThrows<IllegalTransactionStateException> { bosses.removeByName("Ann") }

        assertEquals(1L, TransactionTemplate(tm).execute { bosses.removeByName("Ann") })
        assertEquals(listOf("Bob", "Carla"), names())
    }

    @ExposedRepository(table = Staff::class)
    interface BossRepository : ExposedCrudRepository<Boss, Long> {
        fun deleteByName(name: String): Long
        fun deleteByNameStartingWith(prefix: String): List<Boss>

        @Transactional(propagation = Propagation.MANDATORY)
        fun removeByName(name: String): Long
    }
}

@Configuration
@EnableTransactionManagement
@EnableExposedRepositories(
    considerNestedRepositories = true,
    includeFilters = [
        ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = [DerivedDeleteTest.BossRepository::class])
    ],
)
open class DerivedDeleteTestConfiguration {
    @Bean
    open fun dataSource(): DataSource = exposedTestDataSource()

    @Bean
    open fun deleteJournal(): DeleteJournal = DeleteJournal()

    @Bean
    open fun transactionManager(dataSource: DataSource, journal: DeleteJournal): PlatformTransactionManager =
        SpringTransactionManager(dataSource, DatabaseConfig { sqlLogger = journal })
}

/** Records the read-only flag of the transaction of every `DELETE` statement. */
open class DeleteJournal : SqlLogger {
    private val recorded = CopyOnWriteArrayList<Boolean>()
    val readOnlyFlags: List<Boolean> get() = recorded.toList()

    override fun log(context: StatementContext, transaction: Transaction) {
        if (context.statement.type == StatementType.DELETE) recorded += transaction.readOnly
    }

    fun clear() = recorded.clear()
}

/** [Boss] and `Employee` map this table: an employee references its boss in the same table. */
object Staff : LongIdTable("staff") {
    val name = varchar("name", 255)
    val boss = optReference("manager_id", Staff)
}

data class Boss(val id: Long? = null, val name: String)
