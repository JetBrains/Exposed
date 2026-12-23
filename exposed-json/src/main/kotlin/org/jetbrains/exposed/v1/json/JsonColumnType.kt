package org.jetbrains.exposed.v1.json

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.JsonColumnMarker
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import java.sql.Clob

/**
 * Column for storing JSON data, either in non-binary text format or the vendor's default JSON type format.
 *
 * @sample json
 */
open class JsonColumnType<T : Any>(
    /** Encode an object of type [T] to a JSON String. */
    val serialize: (T) -> String,
    /** Decode a JSON String to an object of type [T]. */
    val deserialize: (String) -> T
) : ColumnType<T>(), JsonColumnMarker {
    override val usesBinaryFormat: Boolean = false

    override val needsBinaryFormatCast: Boolean = false

    override fun sqlType(): String = currentDialect.dataTypeProvider.jsonType()

    @Suppress("UNCHECKED_CAST")
    override fun valueFromDB(value: Any): T {
        return when (value) {
            is String -> deserialize(value)
            is ByteArray -> deserialize(value.decodeToString())
            else -> value as? T ?: error("Unexpected value $value of type ${value::class.qualifiedName}")
        }
    }

    override fun parameterMarker(value: T?): String = when (currentDialect) {
        is H2Dialect if value != null -> "? FORMAT JSON"
        is PostgreSQLDialect -> {
            val castType = if (usesBinaryFormat) "jsonb" else "json"
            "?::$castType"
        }
        else -> {
            super.parameterMarker(value)
        }
    }

    override fun notNullValueToDB(value: T): Any = serialize(value)

    override fun valueToString(value: T?): String = when (value) {
        is Iterable<*> -> nonNullValueToString(value)
        else -> super.valueToString(value)
    }

    override fun nonNullValueToString(value: T): String {
        val serialized = notNullValueToDB(value).toString().escapeSingleQuotes()
        return when (currentDialect) {
            is H2Dialect -> "JSON '$serialized'"
            else -> "'$serialized'"
        }
    }

    override fun setParameter(stmt: PreparedStatementApi, index: Int, value: Any?) {
        val parameterValue = when (currentDialect) {
            is H2Dialect -> (value as? String)?.encodeToByteArray()
            else -> value
        }
        super.setParameter(stmt, index, parameterValue)
    }

    override fun readObject(rs: RowApi, index: Int): Any? {
        if (currentDialect is PostgreSQLDialect) return rs.getString(index)

        return when (val value = super.readObject(rs, index)) {
            is Clob -> value.readText()
            else -> value
        }
    }
}

/** Reads this large object completely, releasing the reader it was streamed through. */
private fun Clob.readText(): String = characterStream.use { it.readText() }

// a backslash also escapes a character in a string literal on MySQL and MariaDB, so it must be doubled there too
private fun String.escapeSingleQuotes(): String = when (currentDialect) {
    is MysqlDialect -> replace("'", "''").replace("\\", "\\\\")
    else -> replace("'", "''")
}

/**
 * Creates a column, with the specified [name], for storing JSON data.
 *
 * **Note**: This column stores JSON either in non-binary text format or,
 * if the vendor only supports 1 format, the default JSON type format.
 * If JSON must be stored in binary format, and the vendor supports this, please use `jsonb()` instead.
 *
 * @param name Name of the column
 * @param serialize Function that encodes an object of type [T] to a JSON String
 * @param deserialize Function that decodes a JSON string to an object of type [T]
 */
fun <T : Any> Table.json(
    name: String,
    serialize: (T) -> String,
    deserialize: (String) -> T
): Column<T> =
    registerColumn(name, JsonColumnType(serialize, deserialize))

/**
 * Creates a column, with the specified [name], for storing JSON data.
 *
 * **Note**: This column stores JSON either in non-binary text format or,
 * if the vendor only supports 1 format, the default JSON type format.
 * If JSON must be stored in binary format, and the vendor supports this, please use `jsonb()` instead.
 *
 * @param name Name of the column
 * @param jsonConfig Configured instance of the `Json` class
 * @param kSerializer Serializer responsible for the representation of a serial form of type [T].
 * Defaults to a generic serializer for type [T]
 * @sample org.jetbrains.exposed.v1.json.JsonColumnTests.testLoggerWithJsonCollections
 */
inline fun <reified T : Any> Table.json(
    name: String,
    jsonConfig: Json,
    kSerializer: KSerializer<T> = serializer<T>()
): Column<T> =
    json(name, { jsonConfig.encodeToString(kSerializer, it) }, { jsonConfig.decodeFromString(kSerializer, it) })
