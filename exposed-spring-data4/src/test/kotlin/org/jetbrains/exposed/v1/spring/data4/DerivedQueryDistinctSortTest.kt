package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.ScrollPosition
import org.springframework.data.domain.Sort
import org.springframework.data.domain.Window
import org.springframework.transaction.support.TransactionTemplate

/**
 * `Distinct` derived queries with a sort expression that isn't a column of the result:
 * a column of a referenced table, a column outside the projection, or a case-insensitive order.
 * PostgreSQL, MySQL and H2 reject `SELECT DISTINCT` with an `ORDER BY` expression that isn't in the select list.
 */
open class DerivedQueryDistinctSortTest : ExposedSpringDataTestBase() {

    @Autowired
    override lateinit var repository: DistinctSortCustomerRepository

    @Autowired
    lateinit var parcels: ParcelRepository

    @BeforeEach
    fun createParcelTables() = TransactionTemplate(tm).executeWithoutResult { SchemaUtils.create(Parcels) }

    @AfterEach
    fun dropParcelTables() = TransactionTemplate(tm).executeWithoutResult { SchemaUtils.drop(Parcels) }

    private lateinit var boxOfCarla: Parcel
    private lateinit var boxOfAnn: Parcel
    private lateinit var bagOfBob: Parcel
    private lateinit var binOfDan: Parcel

    private fun seedParcels() {
        val (ann, bob, carla, dan) = seed()
        boxOfCarla = parcels.save(Parcel(label = "box", weight = 3, customer = carla))
        boxOfAnn = parcels.save(Parcel(label = "box", weight = 1, customer = ann))
        bagOfBob = parcels.save(Parcel(label = "bag", weight = 2, customer = bob))
        binOfDan = parcels.save(Parcel(label = "bin", weight = 9, customer = dan))
        parcels.save(Parcel(label = "crate", weight = 5, customer = ann))
    }

    private fun Iterable<Parcel>.ids() = map { it.id }

    /** Runs [block] and returns its query: the first SELECT. The SELECTs after it load the customers of the result. */
    private fun queryOf(block: () -> Unit): String = captureSelects(block).first().normalizeSql()

    // ---- entities: the id makes each row unique, so the select list gets the sort expressions ----

    @Test
    fun testDistinctEntitiesSortedByReferencedColumn() {
        seedParcels()
        val sql = queryOf {
            val found = parcels.findDistinctByLabelStartingWithOrderByCustomerNameAsc("b")
            assertEquals(listOf(boxOfAnn, bagOfBob, boxOfCarla, binOfDan).ids(), found.ids())
        }
        assertTrue(sql.startsWith("SELECT DISTINCT ")) { sql }
        assertTrue("SORT_0.NAME" in sql.selectList()) { sql }
    }

    @Test
    fun testDistinctEntitiesSortedByReferencedColumnOfSortParameter() {
        seedParcels()
        val found = parcels.findDistinctByLabelStartingWith("b", Sort.by(Sort.Order.desc("customer.name")))
        assertEquals(listOf(binOfDan, boxOfCarla, bagOfBob, boxOfAnn).ids(), found.ids())
    }

    @Test
    fun testDistinctEntitiesSortedCaseInsensitively() {
        seedParcels()
        val sort = Sort.by(Sort.Order.asc("customer.name").ignoreCase().nullsLast(), Sort.Order.desc("label").ignoreCase())
        val sql = queryOf {
            assertEquals(listOf(boxOfAnn, bagOfBob, boxOfCarla, binOfDan).ids(), parcels.findDistinctByLabelStartingWith("b", sort).ids())
        }
        // PostgreSQL needs LOWER(name) in the select list. MySQL orders NULLs with LOWER(name) IS NULL, so it needs name.
        assertTrue("SORT_0.NAME" in sql.selectList()) { sql }
        assertTrue("LOWER(SORT_0.NAME)" in sql.selectList()) { sql }
        assertTrue("LOWER(PARCELS.LABEL)" in sql.selectList()) { sql }
    }

    @Test
    fun testDistinctPageSortedByReferencedColumn() {
        seedParcels()
        val page = parcels.findDistinctPageByLabelStartingWith("b", PageRequest.of(1, 3, Sort.by("customer.name")))
        assertEquals(listOf(binOfDan).ids(), page.content.ids())
        assertEquals(4L, page.totalElements)
    }

    @Test
    fun testDistinctOffsetScrollSortedByReferencedColumn() {
        seedParcels()
        val sort = Sort.by("customer.name")
        val first = parcels.findDistinctFirst3ByLabelStartingWith("b", ScrollPosition.offset(), sort)
        assertEquals(listOf(boxOfAnn, bagOfBob, boxOfCarla).ids(), first.content.ids())
        assertTrue(first.hasNext())
        val second = parcels.findDistinctFirst3ByLabelStartingWith("b", first.positionAt(first.size() - 1), sort)
        assertEquals(listOf(binOfDan).ids(), second.content.ids())
        assertFalse(second.hasNext())
    }

    @Test
    fun testDistinctEntitiesSortedByOwnColumnKeepSelectList() {
        seedParcels()
        val sql = queryOf {
            assertEquals(listOf(boxOfAnn, bagOfBob, boxOfCarla, binOfDan).ids(), parcels.findDistinctByLabelStartingWithOrderByWeightAsc("b").ids())
        }
        assertTrue(sql.startsWith("SELECT DISTINCT ")) { sql }
        assertEquals(setOf("id", "label", "weight", "customer_id"), selectedColumns(sql))
    }

    // ---- projections without the id: the result has each projected value one time ----

    @Test
    fun testDistinctProjectionSortedByReferencedColumn() {
        seedParcels()
        // box: Ann and Carla, bag: Bob, bin: Dan
        val sql = queryOf {
            assertEquals(listOf("box", "bag", "bin"), parcels.findDistinctLabelByLabelStartingWithOrderByCustomerNameAsc("b").map { it.label })
        }
        assertEquals(setOf("label"), selectedColumns(sql))
        assertTrue(" GROUP BY " in sql) { sql }
        assertEquals(listOf("bin", "box", "bag"), parcels.findDistinctLabelByLabelStartingWithOrderByCustomerNameDesc("b").map { it.label })
    }

    @Test
    fun testDistinctProjectionSortedByColumnOutsideTheProjection() {
        seedParcels()
        // box: 1 and 3, bag: 2, bin: 9
        assertEquals(listOf("box", "bag", "bin"), parcels.findDistinctLabelByLabelStartingWithOrderByWeightAsc("b").map { it.label })
        assertEquals(listOf("bin", "box", "bag"), parcels.findDistinctLabelByLabelStartingWith("b", Sort.by(Sort.Order.desc("weight"))).map { it.label })
    }

    @Test
    fun testDistinctProjectionPageSortedByReferencedColumn() {
        seedParcels()
        val page = parcels.findDistinctLabelPageByLabelStartingWith("b", PageRequest.of(0, 2, Sort.by("customer.name")))
        assertEquals(listOf("box", "bag"), page.content.map { it.label })
        assertEquals(3L, page.totalElements)
    }

    @Test
    fun testDistinctProjectionSortedByItsColumnKeepsDistinct() {
        seedParcels()
        val sql = queryOf {
            assertEquals(listOf("bag", "bin", "box"), parcels.findDistinctLabelByLabelStartingWithOrderByLabelAsc("b").map { it.label })
        }
        assertTrue(sql.startsWith("SELECT DISTINCT ")) { sql }
        assertEquals(setOf("label"), selectedColumns(sql))
        assertFalse("GROUP BY" in sql) { sql }
    }

    /** The select list of a normalized statement, without quotes. */
    private fun String.selectList(): String = substringBefore(" FROM ").replace("\"", "").replace("`", "").uppercase()
}

@ExposedRepository(table = Customers::class)
interface DistinctSortCustomerRepository : ExposedCrudRepository<Customer, Long>

@ExposedRepository(table = Parcels::class)
interface ParcelRepository : ExposedCrudRepository<Parcel, Long> {
    fun findDistinctByLabelStartingWithOrderByCustomerNameAsc(prefix: String): List<Parcel>
    fun findDistinctByLabelStartingWithOrderByWeightAsc(prefix: String): List<Parcel>
    fun findDistinctByLabelStartingWith(prefix: String, sort: Sort): List<Parcel>
    fun findDistinctPageByLabelStartingWith(prefix: String, pageable: Pageable): Page<Parcel>
    fun findDistinctFirst3ByLabelStartingWith(prefix: String, position: ScrollPosition, sort: Sort): Window<Parcel>
    fun findDistinctLabelByLabelStartingWithOrderByCustomerNameAsc(prefix: String): List<ParcelLabel>
    fun findDistinctLabelByLabelStartingWithOrderByCustomerNameDesc(prefix: String): List<ParcelLabel>
    fun findDistinctLabelByLabelStartingWithOrderByWeightAsc(prefix: String): List<ParcelLabel>
    fun findDistinctLabelByLabelStartingWithOrderByLabelAsc(prefix: String): List<ParcelLabel>
    fun findDistinctLabelByLabelStartingWith(prefix: String, sort: Sort): List<ParcelLabel>
    fun findDistinctLabelPageByLabelStartingWith(prefix: String, pageable: Pageable): Page<ParcelLabel>
}

object Parcels : LongIdTable("parcels") {
    val customer = reference("customer_id", Customers)
    val label = varchar("label", 255)
    val weight = integer("weight")
}

data class Parcel(val id: Long? = null, val label: String, val weight: Int, val customer: Customer)

data class ParcelLabel(val label: String)
