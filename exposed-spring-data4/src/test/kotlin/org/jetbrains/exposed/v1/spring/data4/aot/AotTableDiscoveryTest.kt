package org.jetbrains.exposed.v1.spring.data4.aot

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.spring.data4.aot.external.AotAlbumTracks
import org.jetbrains.exposed.v1.spring.data4.aot.external.AotVendors
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotAlbum
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotAlbums
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotArchive
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotInvoice
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotInvoiceLine
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotInvoiceLines
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotInvoiceSummary
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotInvoices
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotLineView
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotRelationsConfiguration
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotTrack
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotVendor
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotVendorName
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotVendorView
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.aop.SpringProxy
import org.springframework.aot.generate.GeneratedFiles
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates
import org.springframework.aot.test.generate.TestGenerationContext
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.annotation.AnnotationConfigUtils
import org.springframework.context.aot.ApplicationContextAotGenerator
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.DecoratingProxy
import org.springframework.core.SpringProperties
import org.springframework.core.test.tools.TestCompiler
import org.springframework.data.projection.TargetAware
import org.springframework.data.repository.findByIdOrNull
import org.springframework.javapoet.ClassName
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.InputStream
import java.math.BigDecimal
import java.net.URL
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertNotNull

/**
 * A native image has no `.class` resources, so a context that Spring AOT generates can't scan the class path for table objects.
 *
 * This test processes [AotRelationsConfiguration] ahead of time and checks the two things a native image needs:
 *
 * - The runtime hints for the table objects of the relations and for the nested types of entities and projections,
 *   also for the ones without a repository.
 * - A generated context that gets its table objects from the generated code. The context starts with a class loader
 *   that finds no `.class` files and no directories ([ClassResourceBlindClassLoader]).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AotTableDiscoveryTest {
    private lateinit var generationContext: TestGenerationContext
    private lateinit var initializerClassName: ClassName
    private lateinit var runtimeHints: RuntimeHints
    private var generatedSources: Map<String, String> = emptyMap()

    private var startedContext: GenericApplicationContext? = null
    private lateinit var classLoader: ClassResourceBlindClassLoader

    @BeforeAll
    fun processAheadOfTime() {
        generationContext = TestGenerationContext()
        initializerClassName = GenericApplicationContext().use { aotContext ->
            AnnotationConfigUtils.registerAnnotationConfigProcessors(aotContext)
            aotContext.registerBeanDefinition("aotRelationsConfiguration", RootBeanDefinition(AotRelationsConfiguration::class.java))
            ApplicationContextAotGenerator().processAheadOfTime(aotContext, generationContext)
        }
        generationContext.writeGeneratedContent()
        runtimeHints = generationContext.runtimeHints
        generatedSources = generationContext.generatedFiles.getGeneratedFiles(GeneratedFiles.Kind.SOURCE)
            .mapValues { (_, source) -> source.inputStream.use { String(it.readAllBytes()) } }
    }

    @AfterAll
    fun closeGeneratedContext() {
        startedContext?.close()
    }

    /** The context that the generated initializer creates, started once with a [ClassResourceBlindClassLoader]. */
    private fun generatedContext(): GenericApplicationContext = startedContext ?: run {
        val previousAotEnabled = SpringProperties.getProperty(AOT_ENABLED)
        SpringProperties.setProperty(AOT_ENABLED, "true")
        try {
            lateinit var context: GenericApplicationContext
            TestCompiler.forSystem().with(generationContext).compile { compiled ->
                @Suppress("UNCHECKED_CAST")
                val initializer = compiled.getInstance(ApplicationContextInitializer::class.java, initializerClassName.reflectionName())
                    as ApplicationContextInitializer<GenericApplicationContext>
                classLoader = ClassResourceBlindClassLoader(compiled.classLoader)
                context = GenericApplicationContext()
                context.classLoader = classLoader
                initializer.initialize(context)
                context.refresh()
            }
            context.also { startedContext = it }
        } finally {
            SpringProperties.setProperty(AOT_ENABLED, previousAotEnabled)
        }
    }

    private fun <T> inTransaction(block: () -> T): T =
        TransactionTemplate(generatedContext().getBean(PlatformTransactionManager::class.java)).execute { block() }

    // ---- runtime hints ----

    @Test
    fun testTableObjectsOfRelationsGetRuntimeHints() {
        val tables = mapOf(
            "a scanned table without a repository" to AotInvoiceLines,
            "a table that only @ExposedCollection names" to AotAlbumTracks,
            "a table that only a foreign key references" to AotVendors,
        )
        tables.forEach { (description, table) ->
            // the `INSTANCE` field, the column properties and their getters
            assertHasMemberHints(table.javaClass, "${table.javaClass.simpleName}, $description")
        }
        // the inherited column properties, for example `id`
        assertHasMemberHints(AotVendors::class.java.superclass, "the superclass of AotVendors")
    }

    @Test
    fun testCompanionTableObjectGetsRuntimeHints() {
        assertTrue(
            RuntimeHintsPredicates.reflection().onFieldAccess(AotArchive::class.java, "Companion").test(runtimeHints),
            "hint of the field that holds the companion object"
        )
        assertHasMemberHints(AotArchive.Companion::class.java, "the companion object")
    }

    @Test
    fun testNestedTypesGetRuntimeHints() {
        val nested = mapOf(
            "the element of an inferred collection" to AotInvoiceLine::class.java,
            "the element of a declared collection" to AotTrack::class.java,
            "a referenced type" to AotVendor::class.java,
        )
        nested.forEach { (description, type) -> assertHasMemberHints(type, "${type.simpleName}, $description") }
        // kotlin-reflect resolves the types of the member signatures by name
        assertTrue(RuntimeHintsPredicates.reflection().onType(BigDecimal::class.java).test(runtimeHints), "hint of the type of AotInvoiceLine.price")
    }

    @Test
    fun testNestedProjectionsGetRuntimeHints() {
        assertHasMemberHints(AotVendorName::class.java, "AotVendorName, a DTO in a DTO projection")
        val nested = mapOf(
            "a referenced interface in an interface projection" to AotVendorView::class.java,
            "the element of a collection in an interface projection" to AotLineView::class.java,
        )
        nested.forEach { (description, type) ->
            assertTrue(RuntimeHintsPredicates.reflection().onType(type).withMemberCategory(MemberCategory.INVOKE_DECLARED_METHODS).test(runtimeHints)) {
                "method hint of ${type.simpleName}, $description"
            }
            val proxy = RuntimeHintsPredicates.proxies().forInterfaces(type, TargetAware::class.java, SpringProxy::class.java, DecoratingProxy::class.java)
            assertTrue(proxy.test(runtimeHints)) { "proxy hint of ${type.simpleName}, $description" }
        }
    }

    /** Asserts the hints for the constructors, methods and fields that [type] declares. They include the public ones. */
    private fun assertHasMemberHints(type: Class<*>, description: String) {
        listOf(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_METHODS, MemberCategory.ACCESS_DECLARED_FIELDS).forEach { category ->
            assertTrue(RuntimeHintsPredicates.reflection().onType(type).withMemberCategory(category).test(runtimeHints)) {
                "$category hint of $description"
            }
        }
    }

    // ---- the generated context ----

    @Test
    fun testGeneratedCodeListsTheTableObjectsOfTheBasePackages() {
        val generatedCode = generatedSources.values.joinToString("\n")
        listOf(AotInvoices, AotInvoiceLines, AotAlbums, AotArchive.Companion).forEach { table: Table ->
            assertTrue("\"${table.javaClass.name}\"" in generatedCode) { "${table.javaClass.name} in the generated code" }
        }
        assertFalse("\"${AotVendors.javaClass.name}\"" in generatedCode, "a table outside the base packages in the generated code")
    }

    @Test
    fun testGeneratedContextDoesNotScanTheClassPath() {
        val registry = generatedContext().getBean(ExposedTableRegistry::class.java)

        val expected = listOf(AotInvoices, AotInvoiceLines, AotAlbums, AotArchive.Companion)
        assertEquals(expected.map { it.javaClass.name }.sorted(), registry.tables.map { it.javaClass.name }.sorted())
        expected.forEach { table: Table -> assertTrue(registry.tables.any { it === table }) { "${table.javaClass.name} in $registry" } }
        assertEquals(emptyList<String>(), classLoader.hiddenLookups.filter { it.startsWith(BASE_PACKAGE_PATH) }, "class path lookups in the base package")
    }

    @Test
    fun testInferredCollectionAndReferenceInTheGeneratedContext() {
        val invoices = generatedContext().getBean(AotRelationsConfiguration.AotInvoiceRepository::class.java)
        inTransaction { SchemaUtils.create(AotVendors, AotInvoices, AotInvoiceLines) }
        try {
            val vendor = inTransaction { AotVendor(AotVendors.insertAndGetId { it[AotVendors.name] = "Acme" }.value, "Acme") }
            val lines = listOf(AotInvoiceLine(article = "Ink", price = BigDecimal("7.25")), AotInvoiceLine(article = "Pen", price = BigDecimal("1.50")))

            val saved = inTransaction { invoices.save(AotInvoice(number = "I-1", vendor = vendor, lines = lines)) }

            val found = assertNotNull(inTransaction { invoices.findByIdOrNull(saved.id!!) })
            assertEquals(vendor, found.vendor)
            assertEquals(listOf("Ink" to BigDecimal("7.25"), "Pen" to BigDecimal("1.50")), found.lines.map { it.article to it.price }.sortedBy { it.first })

            assertEquals(AotInvoiceSummary("I-1", AotVendorName("Acme")), inTransaction { invoices.findSummaryByNumber("I-1") })
            val view = assertNotNull(inTransaction { invoices.findViewByNumber("I-1") })
            assertEquals("Acme", view.vendor.name)
            assertEquals(listOf("Ink", "Pen"), view.lines.map { it.article }.sorted())
        } finally {
            inTransaction { SchemaUtils.drop(AotInvoiceLines, AotInvoices, AotVendors) }
        }
    }

    @Test
    fun testDeclaredCollectionInTheGeneratedContext() {
        val albums = generatedContext().getBean(AotRelationsConfiguration.AotAlbumRepository::class.java)
        inTransaction { SchemaUtils.create(AotAlbums, AotAlbumTracks) }
        try {
            val saved = inTransaction { albums.save(AotAlbum(name = "Focus", tracks = listOf(AotTrack("Intro"), AotTrack("Outro")))) }

            val found = assertNotNull(inTransaction { albums.findByIdOrNull(saved.id!!) })
            assertEquals(listOf("Intro", "Outro"), found.tracks.map { it.title }.sorted())
        } finally {
            inTransaction { SchemaUtils.drop(AotAlbumTracks, AotAlbums) }
        }
    }

    private companion object {
        const val AOT_ENABLED = "spring.aot.enabled"
        val BASE_PACKAGE_PATH = AotRelationsConfiguration::class.java.packageName.replace('.', '/')
    }
}

/**
 * Finds no `.class` files and no directories, like the class path of a native image. Classes still load through the parent.
 * [hiddenLookups] are the names of the resources that it hid.
 */
private class ClassResourceBlindClassLoader(parent: ClassLoader) : ClassLoader(parent) {
    val hiddenLookups = CopyOnWriteArrayList<String>()

    private fun isHidden(name: String): Boolean = (name.endsWith(".class") || name.endsWith("/")).also { if (it) hiddenLookups += name }

    override fun getResource(name: String): URL? = if (isHidden(name)) null else super.getResource(name)

    override fun getResources(name: String): Enumeration<URL> = if (isHidden(name)) Collections.emptyEnumeration() else super.getResources(name)

    override fun getResourceAsStream(name: String): InputStream? = if (isHidden(name)) null else super.getResourceAsStream(name)
}
