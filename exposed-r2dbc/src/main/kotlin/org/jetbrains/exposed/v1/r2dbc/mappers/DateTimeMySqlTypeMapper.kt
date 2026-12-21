package org.jetbrains.exposed.v1.r2dbc.mappers

import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.datetime.InstantColumnType
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit

class DateTimeMySqlTypeMapper : TypeMapper {
    @Suppress("MagicNumber")
    override val priority = 0.25

    override val dialects = listOf(MysqlDialect::class)

    override fun setValue(
        statement: Statement,
        dialect: DatabaseDialect,
        typeMapping: R2dbcTypeMapping,
        columnType: IColumnType<*>,
        value: Any?,
        index: Int
    ): Boolean {
        if (columnType !is IDateColumnType) return false
        if (value == null) return false

        if (value is java.sql.Timestamp && dialect is MysqlDialect) {
            // A timestamp() column holds an instant, so bind it as one: the driver then converts it using its
            // connection time zone, like JDBC does and like the value is read back in getValue().
            // The driver truncates to microseconds, so round first, like MySQL does with the string value.
            if (columnType is InstantColumnType<*> && dialect !is MariaDBDialect) {
                statement.bind(index - 1, value.toInstant().plusNanos(HALF_MICRO_IN_NANOS).truncatedTo(ChronoUnit.MICROS))
                return true
            }
            // this conversion is required to retain MySQL precision
            statement.bind(index - 1, value.toString())
            return true
        }

        return false
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> getValue(
        row: Row,
        type: Class<T>?,
        index: Int,
        dialect: DatabaseDialect,
        columnType: IColumnType<*>
    ): ValueContainer<T?> {
        if (dialect is MariaDBDialect) {
            return sharedNoValueContainer()
        }

        return when (type) {
            // It is tricky, probably the reason for MySql special case is not here but in `KotlinInstantColumnType`
            // The problem is that the line `rs.getObject(index, java.sql.Timestamp::class.java)` in method `valueFromDB()` inside
            // the column type changes the time according to the time zone, and reverts it back in `valueFromDB`
            // But for R2DBC it does not happen. This line changes that behaviour to match it to JDBC behaviour.
            Timestamp::class.java -> PresentValueContainer(
                row.get(index - 1, Instant::class.java)?.let { Timestamp.from(it) as T }
            )

            else -> sharedNoValueContainer()
        }
    }

    private companion object {
        private const val HALF_MICRO_IN_NANOS = 500L
    }
}
