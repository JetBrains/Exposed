package org.jetbrains.exposed.v1.r2dbc.vendors.metadata

/**
 * An SQL metadata query whose values are sent as bound parameters, rather than being written into the SQL text.
 *
 * Each value in [args] has a [PARAMETER_PLACEHOLDER] at its position in [sql], in the same order. These placeholders are
 * replaced by the markers of the driver only when the query is executed, so the SQL never has to be parsed to find them.
 */
internal class MetadataQuery(
    val sql: String,
    val args: List<String> = emptyList()
) {
    companion object {
        /** Stands for a bound parameter in [sql], as a character that no SQL text of a metadata query contains. */
        const val PARAMETER_PLACEHOLDER = '\u0000'

        /** A query for metadata that the database does not provide, which is never executed. */
        val EMPTY = MetadataQuery("")
    }
}

/**
 * Builder scope for a [MetadataQuery], which records each value passed to [bind] in the order that it is written.
 */
internal class MetadataQueryBuilder {
    /** The SQL text built so far, for appending helpers that write to a [StringBuilder]. */
    val sql = StringBuilder()

    private val args = mutableListOf<String>()

    /** Appends the SQL [text], which must not contain any value that is not a constant of the query itself. */
    fun append(text: String) {
        sql.append(text)
    }

    /** Appends the SQL and the bound values of the [query], keeping its values in the order of its placeholders. */
    fun append(query: MetadataQuery) {
        sql.append(query.sql)
        args.addAll(query.args)
    }

    /** Records [value] as the next bound parameter and returns the placeholder to write at its position. */
    fun bind(value: String): String {
        args.add(value)
        return MetadataQuery.PARAMETER_PLACEHOLDER.toString()
    }

    fun build(): MetadataQuery = MetadataQuery(sql.toString(), args.toList())
}

/** Builds a [MetadataQuery], using [MetadataQueryBuilder.bind] for every value that is not a constant of the query. */
internal inline fun buildMetadataQuery(
    body: MetadataQueryBuilder.() -> Unit
): MetadataQuery {
    return MetadataQueryBuilder().apply(body).build()
}
