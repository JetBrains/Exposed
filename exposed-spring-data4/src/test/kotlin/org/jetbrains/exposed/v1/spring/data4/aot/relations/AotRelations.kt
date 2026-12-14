package org.jetbrains.exposed.v1.spring.data4.aot.relations

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.spring.data4.EnableExposedRepositories
import org.jetbrains.exposed.v1.spring.data4.ExposedCollection
import org.jetbrains.exposed.v1.spring.data4.ExposedCrudRepository
import org.jetbrains.exposed.v1.spring.data4.ExposedRepository
import org.jetbrains.exposed.v1.spring.data4.aot.external.AotAlbumTracks
import org.jetbrains.exposed.v1.spring.data4.aot.external.AotVendors
import org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.FilterType
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import javax.sql.DataSource

/**
 * The context of `AotTableDiscoveryTest`. The base package of its repositories is this package.
 * The tables of the package `org.jetbrains.exposed.v1.spring.data4.aot.external` are outside the base package.
 */
@Configuration
@EnableExposedRepositories(
    basePackageClasses = [AotRelationsConfiguration::class],
    considerNestedRepositories = true,
    includeFilters = [
        ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE,
            classes = [AotRelationsConfiguration.AotInvoiceRepository::class, AotRelationsConfiguration.AotAlbumRepository::class],
        )
    ],
)
open class AotRelationsConfiguration {
    @Bean
    open fun dataSource(): DataSource = EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build()

    @Bean
    open fun transactionManager(dataSource: DataSource): PlatformTransactionManager = SpringTransactionManager(dataSource)

    @ExposedRepository(table = AotInvoices::class)
    interface AotInvoiceRepository : ExposedCrudRepository<AotInvoice, Long> {
        fun findSummaryByNumber(number: String): AotInvoiceSummary?

        fun findViewByNumber(number: String): AotInvoiceView?
    }

    @ExposedRepository(table = AotAlbums::class)
    interface AotAlbumRepository : ExposedCrudRepository<AotAlbum, Long>
}

object AotInvoices : LongIdTable("aot_invoices") {
    val vendor = reference("vendor_id", AotVendors)
    val number = varchar("number", 64)
}

/** Has no repository. [AotInvoice.lines] is inferred from the foreign key to [AotInvoices]. */
object AotInvoiceLines : LongIdTable("aot_invoice_lines") {
    val invoice = reference("invoice_id", AotInvoices, onDelete = ReferenceOption.CASCADE)
    val article = varchar("article", 255)
    val price = decimal("price", 10, 2)
}

/** Its table is its companion object. No relation uses the table. */
class AotArchive(val name: String) {
    companion object : Table("aot_archive") {
        val entry = varchar("entry", 255)
    }
}

/** Has no repository. Its table [AotVendors] is outside the base package. */
data class AotVendor(val id: Long? = null, val name: String)

data class AotInvoiceLine(val id: Long? = null, val article: String, val price: BigDecimal)

data class AotInvoice(
    val id: Long? = null,
    val number: String,
    val vendor: AotVendor,
    val lines: List<AotInvoiceLine> = emptyList(),
)

/** A DTO projection with a nested DTO. */
data class AotInvoiceSummary(val number: String, val vendor: AotVendorName)

data class AotVendorName(val name: String)

/** An interface projection with nested interface projections. */
interface AotInvoiceView {
    val number: String
    val vendor: AotVendorView
    val lines: List<AotLineView>
}

interface AotVendorView {
    val name: String
}

interface AotLineView {
    val article: String
}

object AotAlbums : LongIdTable("aot_albums") {
    val name = varchar("name", 255)
}

data class AotTrack(val title: String)

/** [AotAlbumTracks] is outside the base package, so only the annotation names it. */
data class AotAlbum(
    val id: Long? = null,
    val name: String,
    @ExposedCollection(AotAlbumTracks::class) val tracks: List<AotTrack> = emptyList(),
)
