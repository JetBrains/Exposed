package org.jetbrains.exposed.v1.spring.data4

import org.h2.engine.Mode
import org.h2.jdbcx.JdbcDataSource
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.full.declaredMemberProperties

/**
 * Base class for the Spring Data tests.
 *
 * All subclasses share [SpringDataExposedTestConfiguration], so Spring caches and reuses a single context.
 * That context registers one repository per test class (every top-level repository interface in this package).
 * The [Customers] table is created before and dropped after every test.
 */
@SpringJUnitConfig(SpringDataExposedTestConfiguration::class)
@Transactional
abstract class ExposedSpringDataTestBase {

    @Autowired
    lateinit var tm: PlatformTransactionManager

    @Autowired
    protected lateinit var dataSource: DataSource

    /** The repository under test, also used by [seed]. */
    protected abstract val repository: ExposedCrudRepository<Customer, Long>

    @BeforeEach
    fun createTables() = TransactionTemplate(tm).executeWithoutResult { SchemaUtils.create(Customers) }

    @AfterEach
    fun dropTables() = TransactionTemplate(tm).executeWithoutResult { SchemaUtils.drop(Customers) }

    protected fun seed(): List<Customer> = repository.saveAll(
        listOf(
            Customer(name = "Ann", email = "ann@x.io", age = 25, active = true, nickname = "annie", createdAt = JAN),
            Customer(name = "Bob", email = "bob@x.io", age = 30, active = false, nickname = null, createdAt = FEB),
            Customer(name = "Carla", email = "carla@example.com", age = 35, active = true, nickname = "car_la", createdAt = MAR),
            Customer(name = "Dan", email = "dan@x.io", age = 40, active = false, nickname = "50%off", createdAt = APR),
        )
    )

    /** Names sorted alphabetically, for results without a defined order. */
    protected fun Iterable<Customer>.names() = map { it.name }.sorted()

    /** Names in result order, for results with a defined order. */
    protected fun Iterable<Customer>.orderedNames() = map { it.name }

    protected fun String.normalizeSql(): String = SQL_TOKENIZER.replace(this) { match ->
        val token = match.value
        if (token.startsWith('"') || token.startsWith('\'')) token else token.uppercase()
    }

    /** Runs [block] and returns the SQL of every SELECT it executed in the current (test) transaction. */
    protected fun captureSelects(block: () -> Unit): List<String> = captureStatements(StatementType.SELECT, block)

    /** Runs [block] and returns the SQL of every DELETE it executed in the current (test) transaction. */
    protected fun captureDeletes(block: () -> Unit): List<String> = captureStatements(StatementType.DELETE, block)

    /** Runs [block] and returns the SQL of every statement it executed in the current (test) transaction. */
    protected fun captureSql(block: () -> Unit): List<String> = captureStatements(null, block)

    private fun captureStatements(type: StatementType?, block: () -> Unit): List<String> {
        val statements = mutableListOf<String>()
        var capturing = true
        TransactionManager.current().addLogger(
            object : SqlLogger {
                override fun log(context: StatementContext, transaction: Transaction) {
                    if (capturing && (type == null || context.statement.type == type)) statements += context.sql(transaction)
                }
            }
        )
        try {
            block()
        } finally {
            capturing = false
        }
        return statements
    }

    /**
     * Runs [block] and returns the statement of every execution in the current (test) transaction.
     * A batch statement appears once per batched row, as the same instance.
     */
    protected fun captureStatements(block: () -> Unit): List<Statement<*>> {
        val statements = mutableListOf<Statement<*>>()
        TransactionManager.current().addLogger(
            object : SqlLogger {
                override fun log(context: StatementContext, transaction: Transaction) {
                    statements += context.statement
                }
            }
        )
        block()
        return statements
    }

    /** The column names in the select list of [sql], lower case and without table prefix or quotes. */
    protected fun selectedColumns(sql: String): Set<String> = sql
        .substringAfter("SELECT ")
        .removePrefix("DISTINCT ")
        .substringBefore(" FROM ")
        .split(',')
        .map { it.trim().substringAfterLast('.').trim('"', '`').lowercase() }
        .toSet()

    companion object {
        val JAN: Instant = Instant.parse("2024-01-01T00:00:00Z")
        val FEB: Instant = Instant.parse("2024-02-01T00:00:00Z")
        val MAR: Instant = Instant.parse("2024-03-01T00:00:00Z")
        val APR: Instant = Instant.parse("2024-04-01T00:00:00Z")
    }
}

private val SQL_TOKENIZER = Regex("\"(?:\"\"|[^\"])*\"|'(?:''|[^'])*'|[^\"']+")

@Configuration
@EnableExposedRepositories
@EnableTransactionManagement
open class SpringDataExposedTestConfiguration {
    @Bean
    open fun dataSource(): DataSource = exposedTestDataSource()

    @Bean
    open fun transactionManager(dataSource: DataSource): PlatformTransactionManager =
        SpringTransactionManager(dataSource)
}

/** Whether a database rejected a statement because of a constraint: an SQL state of class 23 in [exception] or its causes. */
internal fun isIntegrityConstraintViolation(exception: Throwable): Boolean =
    generateSequence(exception) { it.cause }.any { it is SQLException && it.sqlState?.startsWith("23") == true }

internal fun exposedTestDataSource(): DataSource {
    val dialect = System.getProperty("exposed.test.dialects", "H2_V2").uppercase()
    if (dialect == "H2_V2_MYSQL") {
        Mode::class.declaredMemberProperties.firstOrNull { it.name == "convertInsertNullToZero" }?.let { property ->
            @Suppress("UNCHECKED_CAST")
            (property as KMutableProperty1<Mode, Boolean>).set(Mode.getInstance("MySQL"), false)
        }
    }
    val options = when (dialect) {
        "H2_V2_MYSQL" -> listOf("MODE=MySQL")
        "H2_V2_MARIADB" -> listOf("MODE=MariaDB", "DATABASE_TO_LOWER=TRUE")
        "H2_V2_PSQL" -> listOf("MODE=PostgreSQL", "DATABASE_TO_LOWER=TRUE", "DEFAULT_NULL_ORDERING=HIGH")
        "H2_V2_ORACLE" -> listOf("MODE=Oracle", "DATABASE_TO_LOWER=TRUE", "DEFAULT_NULL_ORDERING=HIGH")
        "H2_V2_SQLSERVER" -> listOf("MODE=MSSQLServer")
        else -> emptyList()
    }
    val url = (listOf("DB_CLOSE_DELAY=-1", "DB_CLOSE_ON_EXIT=false") + options).joinToString(
        separator = ";",
        prefix = "jdbc:h2:mem:${UUID.randomUUID().toString().replace("-", "")};",
    )
    return JdbcDataSource().apply {
        setURL(url)
        user = "sa"
        password = ""
    }
}

object Customers : LongIdTable("customers") {
    val name = varchar("name", 255)
    val email = varchar("email", 255).uniqueIndex()
    val age = integer("age")
    val active = bool("active")
    val nickname = varchar("nickname", 255).nullable()
    val createdAt = timestamp("created_at")
}

data class Customer(
    val id: Long? = null,
    val name: String,
    val email: String,
    val age: Int = 0,
    val active: Boolean = true,
    val nickname: String? = null,
    val createdAt: Instant = Instant.parse("2024-01-01T00:00:00Z"),
)
