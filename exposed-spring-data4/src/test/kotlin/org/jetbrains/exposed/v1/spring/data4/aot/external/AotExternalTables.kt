package org.jetbrains.exposed.v1.spring.data4.aot.external

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.spring.data4.aot.relations.AotAlbums

/** Outside the base package of `AotRelationsConfiguration`. Only the foreign key `AotInvoices.vendor` references it. */
object AotVendors : LongIdTable("aot_vendors") {
    val name = varchar("name", 255)
}

/** Outside the base package of `AotRelationsConfiguration`. Only `@ExposedCollection` on `AotAlbum.tracks` names it. */
object AotAlbumTracks : Table("aot_album_tracks") {
    val album = reference("album_id", AotAlbums, onDelete = ReferenceOption.CASCADE)
    val title = varchar("title", 255)
}
