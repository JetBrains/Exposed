package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.jetbrains.exposed.v1.spring.data4.repository.ExposedRepositoryFactory
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.data.annotation.QueryAnnotation

/**
 * Part types that have no meaning for a flat entity mapped to a single table (collections, geo, document stores),
 * plus invalid property paths, also nested ones (see [DerivedQueryJoinTest] for the valid ones).
 * Repositories using them must fail when the repository is created, not on the first call.
 *
 * Needs no Spring context. The repositories are nested interfaces, so the package scan of
 * [SpringDataExposedTestConfiguration] doesn't pick them up.
 */
class ExposedSpringDataUnsupportedPartTypesTest {

    @ParameterizedTest
    @ValueSource(
        classes = [
            IsEmptyRepository::class,
            IsNotEmptyRepository::class,
            NearRepository::class,
            WithinRepository::class,
            ExistsRepository::class,
        ]
    )
    fun testUnsupportedPartTypeFailsAtCreation(repositoryInterface: Class<*>) {
        val expectedType = repositoryInterface.getAnnotation(ExpectedPartType::class.java).value
        val exception = assertThrows<Exception> { ExposedRepositoryFactory().getRepository(repositoryInterface) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { expectedType in it }) { "Expected a message mentioning $expectedType, got $messages" }
    }

    @Test
    fun testUnknownPropertyFailsAtCreation() {
        assertThrows<Exception> { ExposedRepositoryFactory().getRepository(UnknownPropertyRepository::class.java) }
    }

    @Test
    fun testNestedPathThroughNonReferenceFailsAtCreation() {
        assertFailsMentioning(NestedPathRepository::class.java, "email")
    }

    @Test
    fun testUnknownNestedPropertyFailsAtCreation() {
        assertThrows<Exception> { ExposedRepositoryFactory().getRepository(UnknownNestedPropertyRepository::class.java) }
    }

    @Test
    fun testToManyWithoutRelationFailsAtCreation() {
        assertFailsMentioning(MissingRelationRepository::class.java, "@ExposedCollection")
    }

    @Test
    fun testToManyIsInferredWhenTheChildTableIsRegistered() {
        val factory = ExposedRepositoryFactory(tables = ExposedTableRegistry(listOf(OrderItems)))
        assertNotNull(factory.getRepository(MissingRelationRepository::class.java))
    }

    @Test
    fun testAmbiguousForeignKeyFailsAtCreation() {
        assertFailsMentioning(AmbiguousForeignKeyRepository::class.java, "set the property")
    }

    @Test
    fun testCollectionTableWithoutForeignKeyFailsAtCreation() {
        assertFailsMentioning(NoForeignKeyRepository::class.java, "products")
    }

    @Test
    fun testCollectionWithUnknownPropertyFailsAtCreation() {
        assertFailsMentioning(UnknownCollectionPropertyRepository::class.java, "doesNotExist")
    }

    @Test
    fun testDatabaseColumnNameInExposedCollectionNamesTheProperty() {
        assertFailsMentioning(
            DatabaseNameInCollectionRepository::class.java,
            "OrderComments has no column property 'order_id'. 'order_id' is the database name of the column property 'order', use \"order\"",
        )
    }

    @Test
    fun testDatabaseColumnNameInExposedPropertyNamesTheProperty() {
        assertFailsMentioning(
            DatabaseNameInPropertyRepository::class.java,
            "Orders has no column property 'customer_id'. 'customer_id' is the database name of the column property 'customer', use \"customer\"",
        )
    }

    private fun assertFailsMentioning(repositoryInterface: Class<*>, expected: String) {
        val exception = assertThrows<Exception> { ExposedRepositoryFactory().getRepository(repositoryInterface) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { expected in it }) { "Expected a message mentioning $expected, got $messages" }
    }

    @Test
    fun testQueryAnnotatedMethodFailsAtCreation() {
        val exception = assertThrows<Exception> { ExposedRepositoryFactory().getRepository(QueryAnnotatedRepository::class.java) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "Query-annotated methods are not supported" in it }) { "Expected a query annotation error, got $messages" }
    }

    @Test
    fun testNonObjectTableFailsAtCreationWithClearError() {
        val exception = assertThrows<Exception> { ExposedRepositoryFactory().getRepository(NonObjectTableRepository::class.java) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "NonObjectTable must be an object" in it }) { "Expected an object-table error, got $messages" }
    }

    @Test
    fun testCompositeIdTableFailsAtCreationWithClearError() {
        val exception = assertThrows<Exception> { ExposedRepositoryFactory().getRepository(CompositeTableRepository::class.java) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "CompositeIdTable is not supported" in it }) { "Expected a composite-id error, got $messages" }
    }

    @Retention(AnnotationRetention.RUNTIME)
    annotation class ExpectedPartType(val value: String)

    @Target(AnnotationTarget.FUNCTION)
    @Retention(AnnotationRetention.RUNTIME)
    @QueryAnnotation
    annotation class UnsupportedQuery

    @ExpectedPartType("IS_EMPTY")
    @ExposedRepository(table = Customers::class)
    interface IsEmptyRepository : ExposedCrudRepository<Customer, Long> {
        fun findByNicknameIsEmpty(): List<Customer>
    }

    @ExpectedPartType("IS_NOT_EMPTY")
    @ExposedRepository(table = Customers::class)
    interface IsNotEmptyRepository : ExposedCrudRepository<Customer, Long> {
        fun findByNicknameIsNotEmpty(): List<Customer>
    }

    @ExpectedPartType("NEAR")
    @ExposedRepository(table = Customers::class)
    interface NearRepository : ExposedCrudRepository<Customer, Long> {
        fun findByAgeNear(age: Int): List<Customer>
    }

    @ExpectedPartType("WITHIN")
    @ExposedRepository(table = Customers::class)
    interface WithinRepository : ExposedCrudRepository<Customer, Long> {
        fun findByAgeWithin(age: Int): List<Customer>
    }

    @ExpectedPartType("EXISTS")
    @ExposedRepository(table = Customers::class)
    interface ExistsRepository : ExposedCrudRepository<Customer, Long> {
        fun findByNicknameExists(): List<Customer>
    }

    @ExposedRepository(table = Customers::class)
    interface UnknownPropertyRepository : ExposedCrudRepository<Customer, Long> {
        fun findByEmial(email: String): Customer?
    }

    @ExposedRepository(table = Customers::class)
    interface NestedPathRepository : ExposedCrudRepository<Customer, Long> {
        fun findByEmailBytes(bytes: ByteArray): List<Customer>
    }

    @ExposedRepository(table = Customers::class)
    interface QueryAnnotatedRepository : ExposedCrudRepository<Customer, Long> {
        @UnsupportedQuery
        fun findByName(name: String): Customer?
    }

    @ExposedRepository(table = NonObjectTable::class)
    interface NonObjectTableRepository : ExposedCrudRepository<Customer, Long>

    class NonObjectTable(name: String) : LongIdTable(name)

    object CompositeTable : CompositeIdTable("composite")

    data class CompositeItem(val id: CompositeID?, val name: String)

    @ExposedRepository(table = CompositeTable::class)
    interface CompositeTableRepository : ExposedCrudRepository<CompositeItem, CompositeID>

    @ExposedRepository(table = Orders::class)
    interface UnknownNestedPropertyRepository : ExposedCrudRepository<Order, Long> {
        fun findByItemsNmae(name: String): List<Order>
    }

    data class UnannotatedOrder(val id: Long? = null, val customer: Long, val note: String, val items: List<OrderItem> = emptyList())

    @ExposedRepository(table = Orders::class)
    interface MissingRelationRepository : ExposedCrudRepository<UnannotatedOrder, Long> {
        fun findByItemsName(name: String): List<UnannotatedOrder>
    }

    data class AmbiguousOrder(
        val id: Long? = null,
        val customer: Long,
        val note: String,
        @ExposedCollection(OrderComments::class) val comments: List<OrderComment> = emptyList(),
    )

    @ExposedRepository(table = Orders::class)
    interface AmbiguousForeignKeyRepository : ExposedCrudRepository<AmbiguousOrder, Long> {
        fun findByCommentsText(text: String): List<AmbiguousOrder>
    }

    data class NoForeignKeyOrder(
        val id: Long? = null,
        val customer: Long,
        val note: String,
        @ExposedCollection(Products::class) val products: List<Product> = emptyList(),
    )

    @ExposedRepository(table = Orders::class)
    interface NoForeignKeyRepository : ExposedCrudRepository<NoForeignKeyOrder, Long> {
        fun findByProductsName(name: String): List<NoForeignKeyOrder>
    }

    data class UnknownColumnOrder(
        val id: Long? = null,
        val customer: Long,
        val note: String,
        @ExposedCollection(OrderComments::class, property = "doesNotExist")
        val comments: List<OrderComment> = emptyList(),
    )

    @ExposedRepository(table = Orders::class)
    interface UnknownCollectionPropertyRepository : ExposedCrudRepository<UnknownColumnOrder, Long> {
        fun findByCommentsText(text: String): List<UnknownColumnOrder>
    }

    data class DatabaseNameInCollectionOrder(
        val id: Long? = null,
        val customer: Long,
        val note: String,
        @ExposedCollection(OrderComments::class, property = "order_id")
        val comments: List<OrderComment> = emptyList(),
    )

    @ExposedRepository(table = Orders::class)
    interface DatabaseNameInCollectionRepository : ExposedCrudRepository<DatabaseNameInCollectionOrder, Long>

    data class DatabaseNameInPropertyOrder(
        val id: Long? = null,
        @ExposedProperty("customer_id") val buyer: Long,
        val note: String,
    )

    @ExposedRepository(table = Orders::class)
    interface DatabaseNameInPropertyRepository : ExposedCrudRepository<DatabaseNameInPropertyOrder, Long>
}
