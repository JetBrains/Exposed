package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.spring.data4.event.AfterConvertCallback
import org.jetbrains.exposed.v1.spring.data4.event.BeforeSaveCallback
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.jetbrains.exposed.v1.spring.data4.query.query
import org.jetbrains.exposed.v1.spring.data4.repository.ExposedRepositoryFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.InvalidDataAccessApiUsageException
import org.springframework.data.annotation.Version
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.ScrollPosition
import org.springframework.data.domain.Sort
import org.springframework.data.domain.Window
import org.springframework.data.mapping.callback.EntityCallbacks
import org.springframework.data.support.WindowIterator
import org.springframework.transaction.support.TransactionTemplate

/**
 * Entities and projections with nested objects: to-one references (`buyer: Buyer`), owned to-many rows (`lines`, `notes`)
 * and many-to-many rows (`labels`), how they are loaded, saved, deleted, queried and sorted by.
 */
open class AggregateRepositoryTest : ExposedSpringDataTestBase() {

    @Autowired
    override lateinit var repository: AggregateCustomerRepository

    @Autowired
    lateinit var purchases: PurchaseRepository

    @Autowired
    lateinit var buyers: BuyerRepository

    @Autowired
    lateinit var countries: CountryRepository

    @Autowired
    lateinit var labels: LabelRepository

    @Autowired
    lateinit var staff: StaffRepository

    @BeforeEach
    fun createPurchaseTables() = TransactionTemplate(tm).executeWithoutResult {
        SchemaUtils.create(Countries, Buyers, Labels, Purchases, PurchaseLines, PurchaseNotes, PurchaseLabels)
    }

    @AfterEach
    fun dropPurchaseTables() = TransactionTemplate(tm).executeWithoutResult {
        SchemaUtils.drop(PurchaseLabels, PurchaseNotes, PurchaseLines, Purchases, Labels, Buyers, Countries)
    }

    private val germany = Country(name = "Germany")

    private fun buyer(name: String, country: Country? = null): Buyer = buyers.save(Buyer(name = name, country = country?.let(countries::save)))

    private fun purchase(note: String, buyer: Buyer, vararg lines: PurchaseLine) = Purchase(buyer = buyer, note = note, lines = lines.toList())

    private fun label(purchase: Purchase, name: String) {
        val label = Labels.selectAll().firstOrNull { it[Labels.name] == name }?.get(Labels.id) ?: Labels.insertAndGetId { it[Labels.name] = name }
        PurchaseLabels.insert {
            it[PurchaseLabels.purchase] = purchase.id!!
            it[PurchaseLabels.label] = label
        }
    }

    // ---- to-one: save stores the key, read loads ----

    @Test
    fun testSaveStoresTheKeyOfAReferencedEntityAndLoadsIt() {
        val ann = buyer("Ann", germany)
        val saved = purchases.save(purchase("first", ann))

        assertEquals(ann, saved.buyer)
        assertEquals("Germany", saved.buyer.country?.name)
        assertEquals(saved, purchases.findById(saved.id!!).get())
        assertEquals(1L, buyers.count())
    }

    @Test
    fun testSaveDoesNotWriteAReferencedEntity() {
        val ann = buyer("Ann")
        val statements = captureSql { purchases.save(purchase("first", ann.copy(name = "Anna"))) }

        assertFalse(statements.any { "BUYERS" in it.uppercase() }) { statements.joinToString("\n") }
        assertEquals("Ann", buyers.findById(ann.id!!).get().name)
        assertEquals("Ann", purchases.findAll().single().buyer.name)
    }

    @Test
    fun testSaveWithANewReferencedEntityFails() {
        val exception = assertThrows<InvalidDataAccessApiUsageException> { purchases.save(purchase("first", Buyer(name = "Ann"))) }

        assertEquals(
            "Purchase.buyer holds a Buyer that has no id. Save it with its own repository first: save does not write referenced entities",
            exception.message,
        )
        assertEquals(0L, purchases.count())
        assertEquals(0L, buyers.count())
    }

    @Test
    fun testSaveAllWithASharedVersionedReference() {
        SchemaUtils.create(Warehouses, Parcels)
        val factory = ExposedRepositoryFactory()
        val warehouses = factory.getRepository(WarehouseRepository::class.java)
        val parcels = factory.getRepository(ParcelRepository::class.java)
        val north = warehouses.save(Warehouse(name = "North"))

        val saved = parcels.saveAll(listOf(Parcel(warehouse = north, code = "a"), Parcel(warehouse = north, code = "b")))

        assertEquals(listOf(north, north), saved.map { it.warehouse })
        // the version shows that the warehouse was not written
        assertEquals(north, warehouses.findById(north.id!!).get())
        SchemaUtils.drop(Parcels, Warehouses)
    }

    @Test
    fun testNullableReferenceAndExplicitColumn() {
        val bob = buyer("Bob")
        val withoutRecipient = purchases.save(purchase("self", bob))
        val gift = purchases.save(purchase("gift", bob).copy(recipient = buyer("Carla")))

        assertNull(withoutRecipient.recipient)
        assertEquals("Carla", gift.recipient?.name)
        // stored in Purchases.giftFor, named by @ExposedProperty
        assertEquals(gift.recipient?.id, Purchases.selectAll().single { it[Purchases.note] == "gift" }[Purchases.giftFor]?.value)
    }

    @Test
    fun testReferencedRowsAreLoadedWithOneQueryForAllRows() {
        val ann = buyer("Ann", germany)
        val bob = buyer("Bob")
        purchases.saveAll(listOf(purchase("a", ann), purchase("b", bob), purchase("c", ann)))

        val selects = captureSelects { assertEquals(3, purchases.findAll().size) }
        // purchases, buyers, countries, lines, notes, labels (links)
        assertEquals(6, selects.size) { selects.joinToString("\n") }
    }

    @Test
    fun testEntityIdPropertyIsReadAsEntityId() {
        val ann = buyer("Ann")
        val repository = ExposedRepositoryFactory().getRepository(PurchaseWithKeysRepository::class.java)
        val buyerId = EntityID(ann.id!!, Buyers)

        val saved = repository.save(PurchaseWithKeys(buyer = buyerId, note = "first"))

        assertEquals(buyerId, saved.buyer)
        assertNull(saved.recipient)
        assertEquals(saved, repository.findById(saved.id!!).get())
        assertEquals(listOf(saved), repository.findByNote("first"))
        assertEquals(buyerId, repository.findKeysByNote("first").single().buyer)
    }

    // ---- projections decide what is loaded ----

    @Test
    fun testProjectionWithKeyDoesNotLoadTheReference() {
        val saved = purchases.save(purchase("first", buyer("Ann")))

        val selects = captureSelects { assertEquals(PurchaseSummary("first", saved.buyer.id!!), purchases.findSummaryByNote("first")) }
        assertEquals(1, selects.size) { selects.joinToString("\n") }
    }

    @Test
    fun testDtoAndInterfaceProjectionsWithNestedProjections() {
        purchases.save(purchase("first", buyer("Ann", germany), PurchaseLine(article = "Pen", quantity = 1)))

        assertEquals(PurchaseWithBuyerName("first", BuyerName("Ann")), purchases.findWithBuyerNameByNote("first"))

        val view = checkNotNull(purchases.findViewByNote("first"))
        assertEquals("first", view.note)
        assertEquals("Ann", view.buyer.name)
        assertEquals(listOf("Pen"), view.lines.map { it.article })
    }

    @Test
    fun testExplicitColumnOfPlainProperty() {
        purchases.save(purchase("first", buyer("Ann")))
        assertEquals(PurchaseWithBuyerAlias("first", BuyerAlias("Ann")), purchases.findWithBuyerAliasByNote("first"))
    }

    @Test
    fun testReferenceToTheOwnTableIsReadAsAnotherType() {
        SchemaUtils.create(StaffMembers)
        val boss = staff.save(StaffMember(name = "Boss"))
        val lead = staff.save(StaffMember(name = "Lead", manager = Manager(boss.id, "Boss")))
        val dev = staff.save(StaffMember(name = "Dev", manager = Manager(lead.id, "Lead")))

        // Manager has the key of its own manager, so the types form no cycle and the load ends after one level
        assertEquals(Manager(lead.id, "Lead", boss.id), staff.findById(dev.id!!).get().manager)
        assertEquals(3L, staff.count())
        SchemaUtils.drop(StaffMembers)
    }

    @Test
    fun testQueryHelperLoadsNestedObjects() {
        purchases.save(purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1)))
        val loaded = purchases.allWithBuyerName()
        assertEquals(listOf(PurchaseWithBuyerName("first", BuyerName("Ann"))), loaded)
    }

    // ---- owned to-many rows ----

    @Test
    fun testSaveInsertsUpdatesAndDeletesOwnedRowsByKey() {
        val saved = purchases.save(
            purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1), PurchaseLine(article = "Pad", quantity = 2))
        )
        val (pen, pad) = saved.lines
        assertNotNull(pen.id)

        val changed = purchases.save(saved.copy(lines = listOf(pen.copy(quantity = 3), PurchaseLine(article = "Ink", quantity = 1))))

        assertEquals(listOf("Pen" to 3, "Ink" to 1), changed.lines.map { it.article to it.quantity })
        // the kept row is updated, not deleted and inserted again
        assertEquals(pen.id, changed.lines.first().id)
        assertFalse(PurchaseLines.selectAll().any { it[PurchaseLines.id].value == pad.id })
    }

    @Test
    fun testSaveOfAnUnchangedAggregateWritesOnlyTheEntityRow() {
        val saved = purchases.save(
            purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1), PurchaseLine(article = "Pad", quantity = 2))
                .copy(notes = listOf(PurchaseNote("fast")))
        )

        val statements = captureSql { assertEquals(saved, purchases.save(saved)) }

        // one SELECT per collection finds what changed, and nothing did
        val expected = listOf("UPDATE PURCHASES", "SELECT PURCHASE_LINES", "SELECT PURCHASE_NOTES", "SELECT PURCHASE_LABELS")
        assertEquals(expected, statements.map(::statementAndTable)) {
            statements.joinToString("\n")
        }
    }

    @Test
    fun testSaveUpdatesOnlyTheChangedOwnedRows() {
        val saved = purchases.save(
            purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1), PurchaseLine(article = "Pad", quantity = 2))
        )
        val (pen, pad) = saved.lines

        val statements = captureSql { purchases.save(saved.copy(lines = listOf(pen, pad.copy(quantity = 5)))) }

        assertEquals(1, statements.count { statementAndTable(it) == "UPDATE PURCHASE_LINES" }) { statements.joinToString("\n") }
        assertEquals(listOf("Pen" to 1, "Pad" to 5), purchases.findById(saved.id!!).get().lines.map { it.article to it.quantity })
    }

    @Test
    fun testInsertOfANewAggregateDoesNotSelectItsOwnedRows() {
        val ann = buyer("Ann")
        val statements = captureSql {
            purchases.save(purchase("first", ann, PurchaseLine(article = "Pen", quantity = 1)).copy(notes = listOf(PurchaseNote("fast"))))
        }

        assertEquals(listOf("INSERT PURCHASES", "INSERT PURCHASE_LINES", "INSERT PURCHASE_NOTES"), statements.map(::statementAndTable)) {
            statements.joinToString("\n")
        }
    }

    @Test
    fun testSaveInsertsTheNewOwnedRowsOfATableInOneBatch() {
        val saved = purchases.save(purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1)))
        val added = listOf(PurchaseLine(article = "Pad", quantity = 2), PurchaseLine(article = "Ink", quantity = 3))

        lateinit var changed: Purchase
        val statements = captureStatements { changed = purchases.save(saved.copy(lines = saved.lines + added)) }

        // the logger is called once per batched row, so statements are told apart by instance
        val inserts = statements.filter { it.type == StatementType.INSERT }
        assertEquals(2, inserts.size)
        assertEquals(1, inserts.distinct().size) { "Expected one batch insert, got $inserts" }
        // the generated ids are set, in the order of the collection
        assertEquals(listOf("Pen", "Pad", "Ink"), changed.lines.map { it.article })
        assertEquals(changed, purchases.findById(saved.id!!).get())
    }

    /** The kind of the statement [sql] and its table, for example `UPDATE PURCHASES`. */
    private fun statementAndTable(sql: String): String {
        val kind = sql.substringBefore(' ')
        val table = when (kind) {
            "SELECT", "DELETE" -> sql.substringAfter(" FROM ")
            "INSERT" -> sql.substringAfter(" INTO ")
            else -> sql.substringAfter(' ')
        }
        return "$kind ${table.substringBefore(' ').uppercase()}"
    }

    @Test
    fun testSaveReplacesAnOwnedRowThatHasTheSameUniqueValue() {
        SchemaUtils.create(Baskets, BasketItems)
        val baskets = ExposedRepositoryFactory(tables = ExposedTableRegistry(listOf(BasketItems))).getRepository(BasketRepository::class.java)
        val saved = baskets.save(Basket(name = "first", items = listOf(BasketItem(article = "Pen", quantity = 1), BasketItem(article = "Ink", quantity = 1))))
        val (pen, ink) = saved.items

        // the new Pen has no id, so it replaces the stored Pen: the stored row must be deleted before the new one is inserted
        val statements = captureSql { baskets.save(saved.copy(items = listOf(BasketItem(article = "Pen", quantity = 2)))) }

        val stored = BasketItems.selectAll().single()
        assertEquals("Pen" to 2, stored[BasketItems.article] to stored[BasketItems.quantity])
        assertTrue(stored[BasketItems.id].value != pen.id && stored[BasketItems.id].value != ink.id)
        // both orphans are deleted with one statement
        assertEquals(1, statements.count { it.startsWith("DELETE") }) { statements.joinToString("\n") }
        SchemaUtils.drop(BasketItems, Baskets)
    }

    @Test
    fun testSaveMatchesOwnedRowsWithoutKeyByValue() {
        val saved = purchases.save(
            purchase("first", buyer("Ann")).copy(notes = listOf(PurchaseNote("fast"), PurchaseNote("fast"), PurchaseNote("cheap")))
        )
        assertEquals(listOf("fast", "fast", "cheap").sorted(), saved.notes.map { it.text }.sorted())

        val changed = purchases.save(saved.copy(notes = listOf(PurchaseNote("fast"), PurchaseNote("cheap"), PurchaseNote("new"))))

        assertEquals(listOf("cheap", "fast", "new"), changed.notes.map { it.text }.sorted())
        assertEquals(3, PurchaseNotes.selectAll().count())
    }

    @Test
    fun testSaveDeletesOnlyTheSurplusOfIdenticalOwnedRows() {
        SchemaUtils.create(Checklists, ChecklistSteps, StepComments)
        val checklists = ExposedRepositoryFactory(tables = ExposedTableRegistry(listOf(ChecklistSteps))).getRepository(ChecklistRepository::class.java)
        val saved = checklists.save(Checklist(name = "launch", steps = listOf(Step("wait"), Step("wait"), Step("go"))))
        val (firstWait, _, go) = ChecklistSteps.selectAll().orderBy(ChecklistSteps.id).map { it[ChecklistSteps.id] }
        StepComments.insert {
            it[step] = firstWait
            it[text] = "why?"
        }

        checklists.save(saved.copy(steps = listOf(Step("wait"), Step("go"))))

        // Step does not map the id of its row. The kept rows are not deleted and inserted again, so they keep their id and the rows that reference them
        assertEquals(listOf(firstWait, go), ChecklistSteps.selectAll().orderBy(ChecklistSteps.id).map { it[ChecklistSteps.id] })
        assertEquals(1, StepComments.selectAll().count())
        SchemaUtils.drop(StepComments, ChecklistSteps, Checklists)
    }

    @Test
    fun testDeleteDeletesOwnedRows() {
        val first = purchases.save(purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1)).copy(notes = listOf(PurchaseNote("x"))))
        val second = purchases.save(purchase("second", first.buyer, PurchaseLine(article = "Pad", quantity = 1)))
        val third = purchases.save(purchase("third", first.buyer, PurchaseLine(article = "Ink", quantity = 1)))
        label(first, "urgent")

        // only the purchases are deleted by the repository, their owned rows follow through ON DELETE CASCADE
        val deletes = captureDeletes {
            purchases.delete(first)
            assertEquals(listOf("Pad", "Ink"), PurchaseLines.selectAll().map { it[PurchaseLines.article] })
            assertEquals(0, PurchaseNotes.selectAll().count())
            assertEquals(0, PurchaseLabels.selectAll().count())

            purchases.deleteById(second.id!!)
            assertEquals(1L, purchases.deleteByNote(third.note))
            assertEquals(0, PurchaseLines.selectAll().count())
            // referenced entities are not owned
            assertEquals(1L, buyers.count())

            purchases.save(purchase("fourth", first.buyer, PurchaseLine(article = "Pen", quantity = 1)))
            purchases.deleteAll()
            assertEquals(0, PurchaseLines.selectAll().count())
        }
        assertEquals(4, deletes.size) { deletes.toString() }
        assertTrue(deletes.all { "purchases" in it.lowercase() && "purchase_" !in it.lowercase() }) { deletes.toString() }
    }

    @Test
    fun testDeleteOfReferencedRowWithoutOnDeleteRuleFails() {
        // Purchases.buyer declares no onDelete, so the database default (H2: RESTRICT) rejects deleting a referenced buyer
        val saved = purchases.save(purchase("first", buyer("Ann")))
        val exception = assertThrows<Exception> { buyers.deleteById(saved.buyer.id!!) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "Referential integrity constraint violation" in it }) { messages.toString() }
        assertEquals(saved, purchases.findById(saved.id!!).get())
        assertEquals(1L, buyers.count())
    }

    @Test
    fun testCallbacksRunOnlyForTheEntityOfTheRepository() {
        val saved = mutableListOf<Any>()
        val converted = mutableListOf<Any>()
        val callbacks = EntityCallbacks.create(
            object : BeforeSaveCallback<Any> {
                override fun onBeforeSave(entity: Any, table: Table): Any = entity.also { saved += it }
            },
            object : AfterConvertCallback<Any> {
                override fun onAfterConvert(entity: Any, table: Table): Any = entity.also { converted += it }
            },
        )
        val tables = ExposedTableRegistry(listOf(PurchaseLines, PurchaseNotes, PurchaseLabels))
        val repository = ExposedRepositoryFactory(tables = tables, entityCallbacks = callbacks).getRepository(PlainPurchaseRepository::class.java)

        val purchase = repository.save(purchase("first", buyer("Ann"), PurchaseLine(article = "Pen", quantity = 1)))
        repository.findById(purchase.id!!)

        // not for the owned line and not for the referenced buyer
        assertEquals(listOf<Class<*>>(Purchase::class.java), saved.map { it.javaClass })
        assertEquals(listOf<Class<*>>(Purchase::class.java), converted.map { it.javaClass })
    }

    // ---- many-to-many: the rows of the join table are written, the target rows are not ----

    @Test
    fun testSaveWritesTheLinksOfAManyToManyCollection() {
        val (urgent, gift, sale) = labels.saveAll(listOf(Label(name = "urgent"), Label(name = "gift"), Label(name = "sale")))
        val ann = buyer("Ann")
        val first = purchases.save(purchase("first", ann).copy(labels = setOf(urgent, gift)))
        val second = purchases.save(purchase("second", ann).copy(labels = setOf(urgent)))
        assertEquals(setOf(urgent, gift), purchases.findById(first.id!!).get().labels)

        // gift stays, urgent goes, sale comes
        val statements = captureSql { purchases.save(first.copy(labels = setOf(gift.copy(name = "changed"), sale))) }

        assertEquals(setOf(gift, sale), purchases.findById(first.id!!).get().labels)
        assertEquals(setOf(urgent), purchases.findById(second.id!!).get().labels)
        assertEquals(
            listOf("SELECT PURCHASE_LABELS", "DELETE PURCHASE_LABELS", "INSERT PURCHASE_LABELS"),
            statements.map(::statementAndTable).filter { "LABELS" in it },
        ) { statements.joinToString("\n") }
        // the labels themselves are not written
        assertEquals(listOf("urgent", "gift", "sale"), labels.findAll().map { it.name })
    }

    @Test
    fun testSaveOfUnchangedLinksWritesNothing() {
        val urgent = labels.save(Label(name = "urgent"))
        val saved = purchases.save(purchase("first", buyer("Ann")).copy(labels = setOf(urgent)))

        val statements = captureSql { purchases.save(saved) }

        assertEquals(listOf("SELECT PURCHASE_LABELS"), statements.map(::statementAndTable).filter { "LABELS" in it }) { statements.joinToString("\n") }
    }

    @Test
    fun testSaveWithANewElementOfAManyToManyCollectionFails() {
        val ann = buyer("Ann")
        val exception = assertThrows<InvalidDataAccessApiUsageException> {
            purchases.save(purchase("first", ann).copy(labels = setOf(Label(name = "urgent"))))
        }

        assertEquals(
            "Purchase.labels holds a Label that has no id. Save it with its own repository first: save does not write referenced entities",
            exception.message,
        )
        assertEquals(0L, labels.count())
    }

    // ---- derived queries ----

    @Test
    fun testFindByToOneProperties() {
        val ann = buyer("Ann", germany)
        val bob = buyer("Bob")
        val first = purchases.save(purchase("first", ann))
        val second = purchases.save(purchase("second", bob).copy(recipient = ann))

        assertEquals(listOf(first.id), purchases.findByBuyerName("Ann").map { it.id })
        assertEquals(listOf(first.id), purchases.findByBuyerCountryName("Germany").map { it.id })
        assertEquals(listOf(second.id), purchases.findByBuyerId(bob.id!!).map { it.id })
        assertEquals(listOf(second.id), purchases.findByBuyer(bob).map { it.id })
        assertEquals(listOf(second.id), purchases.findByRecipientName("Ann").map { it.id })
    }

    @Test
    fun testReferencedIdIsComparedWithoutSubquery() {
        val bob = buyer("Bob")
        purchases.save(purchase("first", bob))
        val sql = captureSelects { purchases.findByBuyerId(bob.id!!) }.first().uppercase()
        assertFalse("IN (SELECT" in sql) { sql }
    }

    @Test
    fun testAndPartsOnTheSameToManyPathMatchTheSameRow() {
        val ann = buyer("Ann")
        val both = purchases.save(purchase("both", ann, PurchaseLine(article = "Pen", quantity = 2)))
        // has a Pen and a line with quantity 2, but not one line with both
        purchases.save(purchase("split", ann, PurchaseLine(article = "Pen", quantity = 1), PurchaseLine(article = "Pad", quantity = 2)))

        assertEquals(listOf(both.id), purchases.findByLinesArticleAndLinesQuantity("Pen", 2).map { it.id })
        val sql = captureSelects { purchases.findByLinesArticleAndLinesQuantity("Pen", 2) }.first().uppercase()
        assertEquals(1, Regex("IN \\(SELECT").findAll(sql).count()) { sql }

        // Or parts stay separate
        assertEquals(2, purchases.findByLinesArticleOrLinesQuantity("Pen", 2).size)
    }

    // ---- sorting by to-one paths ----

    @Test
    fun testSortByReferencedProperty() {
        val carla = buyer("Carla")
        val ann = buyer("Ann")
        val bob = buyer("Bob")
        purchases.saveAll(listOf(purchase("p1", carla), purchase("p2", ann), purchase("p3", bob)))

        assertEquals(listOf("p2", "p3", "p1"), purchases.findByNoteStartingWithOrderByBuyerNameAsc("p").map { it.note })
        assertEquals(listOf("p1", "p3", "p2"), purchases.findAll(Sort.by(Sort.Order.desc("buyer.name"))).map { it.note })

        val page = purchases.findAll(PageRequest.of(1, 2, Sort.by("buyer.name")))
        assertEquals(listOf("p1"), page.content.map { it.note })
        assertEquals(3L, page.totalElements)
    }

    @Test
    fun testKeysetScrollByReferencedProperty() {
        val names = listOf("Dan", "Ann", "Carla", "Bob")
        names.forEachIndexed { i, name -> purchases.save(purchase("p$i", buyer(name))) }

        val scrolled = WindowIterator.of<Purchase> { purchases.findFirst2ByNoteStartingWith("p", it, Sort.by("buyer.name")) }
            .startingAt(ScrollPosition.keyset())
            .asSequence()
            .map { it.buyer.name }
            .toList()
        assertEquals(names.sorted(), scrolled)
    }

    @Test
    fun testSortByToManyPathIsRejected() {
        purchases.save(purchase("first", buyer("Ann")))
        assertThrows<Exception> { purchases.findAll(Sort.by("lines.article")) }
    }

    @Test
    fun testOrderByToManyPathFailsAtCreation() {
        val factory = ExposedRepositoryFactory(tables = ExposedTableRegistry(listOf(PurchaseLines, PurchaseNotes, PurchaseLabels)))
        val exception = assertThrows<Exception> { factory.getRepository(OrderByToManyRepository::class.java) }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "to-many" in it }) { messages.toString() }
    }

    data class PurchaseWithKeys(
        val id: Long? = null,
        val buyer: EntityID<Long>,
        @ExposedProperty("giftFor") val recipient: EntityID<Long>? = null,
        val note: String,
    )

    data class PurchaseKeys(val buyer: EntityID<Long>)

    @ExposedRepository(table = Purchases::class)
    interface PurchaseWithKeysRepository : ExposedCrudRepository<PurchaseWithKeys, Long> {
        fun findByNote(note: String): List<PurchaseWithKeys>
        fun findKeysByNote(note: String): List<PurchaseKeys>
    }

    @ExposedRepository(table = Purchases::class)
    interface PlainPurchaseRepository : ExposedCrudRepository<Purchase, Long>

    object Checklists : LongIdTable("checklists") {
        val name = varchar("name", 255)
    }

    object ChecklistSteps : LongIdTable("checklist_steps") {
        val checklist = reference("checklist_id", Checklists, onDelete = ReferenceOption.CASCADE)
        val text = varchar("text", 255)
    }

    /** References a step, so the deletion of a step row is visible. */
    object StepComments : LongIdTable("step_comments") {
        val step = reference("step_id", ChecklistSteps, onDelete = ReferenceOption.CASCADE)
        val text = varchar("text", 255)
    }

    /** Has no property for the id of its row, so its rows are matched by their values. */
    data class Step(val text: String)

    data class Checklist(val id: Long? = null, val name: String, val steps: List<Step> = emptyList())

    @ExposedRepository(table = Checklists::class)
    interface ChecklistRepository : ExposedCrudRepository<Checklist, Long>

    object Baskets : LongIdTable("baskets") {
        val name = varchar("name", 255)
    }

    /** An article is in a basket at most once. */
    object BasketItems : LongIdTable("basket_items") {
        val basket = reference("basket_id", Baskets, onDelete = ReferenceOption.CASCADE)
        val article = varchar("article", 255)
        val quantity = integer("quantity")

        init {
            uniqueIndex(basket, article)
        }
    }

    data class BasketItem(val id: Long? = null, val article: String, val quantity: Int)

    data class Basket(val id: Long? = null, val name: String, val items: List<BasketItem> = emptyList())

    @ExposedRepository(table = Baskets::class)
    interface BasketRepository : ExposedCrudRepository<Basket, Long>

    object Warehouses : LongIdTable("warehouses") {
        val name = varchar("name", 255)
        val version = long("version")
    }

    object Parcels : LongIdTable("parcels") {
        val warehouse = reference("warehouse_id", Warehouses)
        val code = varchar("code", 255)
    }

    data class Warehouse(val id: Long? = null, val name: String, @Version val version: Long? = null)

    data class Parcel(val id: Long? = null, val warehouse: Warehouse, val code: String)

    @ExposedRepository(table = Warehouses::class)
    interface WarehouseRepository : ExposedCrudRepository<Warehouse, Long>

    @ExposedRepository(table = Parcels::class)
    interface ParcelRepository : ExposedCrudRepository<Parcel, Long>

    /** Nested, so the package scan of [SpringDataExposedTestConfiguration] doesn't pick it up. */
    @ExposedRepository(table = Purchases::class)
    interface OrderByToManyRepository : ExposedCrudRepository<Purchase, Long> {
        fun findByNoteOrderByLinesArticleAsc(note: String): List<Purchase>
    }
}

@ExposedRepository(table = Customers::class)
interface AggregateCustomerRepository : ExposedCrudRepository<Customer, Long>

@ExposedRepository(table = Buyers::class)
interface BuyerRepository : ExposedCrudRepository<Buyer, Long>

@ExposedRepository(table = Countries::class)
interface CountryRepository : ExposedCrudRepository<Country, Long>

@ExposedRepository(table = Labels::class)
interface LabelRepository : ExposedCrudRepository<Label, Long>

@ExposedRepository(table = StaffMembers::class)
interface StaffRepository : ExposedCrudRepository<StaffMember, Long>

object StaffMembers : LongIdTable("staff_members") {
    val name = varchar("name", 255)
    val manager = optReference("manager_id", StaffMembers)
}

data class StaffMember(val id: Long? = null, val name: String, val manager: Manager? = null)

data class Manager(val id: Long? = null, val name: String, val manager: Long? = null)

@ExposedRepository(table = Purchases::class)
interface PurchaseRepository : ExposedCrudRepository<Purchase, Long> {
    fun findByBuyerName(name: String): List<Purchase>
    fun findByBuyerCountryName(name: String): List<Purchase>
    fun findByBuyerId(id: Long): List<Purchase>
    fun findByBuyer(buyer: Buyer): List<Purchase>
    fun findByRecipientName(name: String): List<Purchase>
    fun findByLinesArticleAndLinesQuantity(article: String, quantity: Int): List<Purchase>
    fun findByLinesArticleOrLinesQuantity(article: String, quantity: Int): List<Purchase>
    fun findByLabelsName(name: String): List<Purchase>
    fun findByNoteStartingWithOrderByBuyerNameAsc(prefix: String): List<Purchase>
    fun findFirst2ByNoteStartingWith(prefix: String, position: ScrollPosition, sort: Sort): Window<Purchase>
    fun findSummaryByNote(note: String): PurchaseSummary?
    fun findWithBuyerNameByNote(note: String): PurchaseWithBuyerName?
    fun findViewByNote(note: String): PurchaseView?
    fun findWithBuyerAliasByNote(note: String): PurchaseWithBuyerAlias?
    fun deleteByNote(note: String): Long

    fun allWithBuyerName(): List<PurchaseWithBuyerName> = query { Purchases.selectAll().toList() }
}

object Countries : LongIdTable("countries") {
    val name = varchar("name", 255)
}

object Buyers : LongIdTable("buyers") {
    val name = varchar("name", 255)
    val country = optReference("country_id", Countries)
}

object Labels : LongIdTable("labels") {
    val name = varchar("name", 255)
}

object Purchases : LongIdTable("purchases") {
    val buyer = reference("buyer_id", Buyers)
    val giftFor = optReference("gift_for_id", Buyers)
    val note = varchar("note", 255)
}

/** Owned rows with a primary key, matched by it. */
object PurchaseLines : LongIdTable("purchase_lines") {
    val purchase = reference("purchase_id", Purchases, onDelete = ReferenceOption.CASCADE)
    val article = varchar("article", 255)
    val quantity = integer("quantity")
}

/** Owned rows without a primary key, matched by their values. */
object PurchaseNotes : Table("purchase_notes") {
    val purchase = reference("purchase_id", Purchases, onDelete = ReferenceOption.CASCADE)
    val text = varchar("text", 255)
}

/** A join table, [Purchase.labels] is many-to-many. */
object PurchaseLabels : Table("purchase_labels") {
    val purchase = reference("purchase_id", Purchases, onDelete = ReferenceOption.CASCADE)
    val label = reference("label_id", Labels)
    override val primaryKey = PrimaryKey(purchase, label)
}

data class Country(val id: Long? = null, val name: String)

data class Buyer(val id: Long? = null, val name: String, val country: Country? = null)

data class Label(val id: Long? = null, val name: String)

data class PurchaseLine(val id: Long? = null, val article: String, val quantity: Int)

data class PurchaseNote(val text: String)

data class Purchase(
    val id: Long? = null,
    val buyer: Buyer,
    @ExposedProperty("giftFor") val recipient: Buyer? = null,
    val note: String,
    val lines: List<PurchaseLine> = emptyList(),
    val notes: List<PurchaseNote> = emptyList(),
    val labels: Set<Label> = emptySet(),
)

/** Has the key of the buyer, so the buyer isn't loaded. */
data class PurchaseSummary(val note: String, val buyer: Long)

data class BuyerName(val name: String)

data class PurchaseWithBuyerName(val note: String, val buyer: BuyerName)

data class BuyerAlias(@ExposedProperty("name") val displayName: String)

data class PurchaseWithBuyerAlias(val note: String, @ExposedProperty("buyer") val purchaser: BuyerAlias)

interface BuyerView {
    val name: String
}

interface LineView {
    val article: String
}

interface PurchaseView {
    val note: String
    val buyer: BuyerView
    val lines: List<LineView>
}
