package org.jetbrains.exposed.v1.r2dbc.sql.tests.mysql

import io.r2dbc.spi.ConnectionFactoryOptions
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.javatime.datetime
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.SchemaUtils
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.tests.LogDbInTestName
import org.jetbrains.exposed.v1.r2dbc.tests.TestDB
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.time.toKotlinInstant
import org.jetbrains.exposed.v1.datetime.timestamp as kotlinTimestamp

class MysqlTimestampTimeZoneTests : LogDbInTestName() {
    private val tester = object : Table("tz_tester") {
        val javaTs = timestamp("java_ts")
        val kotlinTs = kotlinTimestamp("kotlin_ts")
        val localDateTime = datetime("local_date_time")
    }

    // EXPOSED-1087
    @Test
    fun testTimestampKeepsEpochWhenJvmAndConnectionTimeZonesDiffer() = runTest {
        Assumptions.assumeTrue(TestDB.MYSQL_V8 in TestDB.enabledDialects())

        // sub-microsecond digits check that the value is rounded to the TIMESTAMP(6) precision like with JDBC
        val input = Instant.parse("2026-09-22T12:00:00.1234567Z")
        val stored = Instant.parse("2026-09-22T12:00:00.123457Z")
        val localInput = LocalDateTime.parse("2026-09-22T12:00:00.1234567")

        val defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        try {
            // the driver (and the MySQL session) use UTC, while the JVM default time zone is Asia/Tokyo
            val db = R2dbcDatabase.connect {
                setUrl(TestDB.MYSQL_V8.connection() + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true")
                connectionFactoryOptions {
                    option(ConnectionFactoryOptions.USER, TestDB.MYSQL_V8.user)
                    option(ConnectionFactoryOptions.PASSWORD, TestDB.MYSQL_V8.pass)
                }
            }

            try {
                suspendTransaction(db) {
                    SchemaUtils.drop(tester)
                    SchemaUtils.create(tester)
                    try {
                        tester.insert {
                            it[javaTs] = input
                            it[kotlinTs] = input.toKotlinInstant()
                            it[localDateTime] = localInput
                        }

                        val values = exec(
                            "SELECT UNIX_TIMESTAMP(${tester.javaTs.name}), UNIX_TIMESTAMP(${tester.kotlinTs.name}), " +
                                "CAST(${tester.localDateTime.name} AS CHAR) FROM ${tester.tableName}"
                        ) { row ->
                            Triple(
                                row.get(0, BigDecimal::class.java)?.toPlainString(),
                                row.get(1, BigDecimal::class.java)?.toPlainString(),
                                row.get(2, String::class.java)
                            )
                        }!!.single()!!

                        // the stored values must represent the same epoch as the inserted Instant
                        assertEquals("${stored.epochSecond}.123457", values.first)
                        assertEquals("${stored.epochSecond}.123457", values.second)
                        // datetime() has no time zone, so its wall-clock value must be stored unchanged
                        assertEquals("2026-09-22 12:00:00.123457", values.third)

                        val result = tester.selectAll().single()
                        assertEquals(stored, result[tester.javaTs])
                        assertEquals(stored.toKotlinInstant(), result[tester.kotlinTs])
                        assertEquals(localInput.withNano(123457000), result[tester.localDateTime])
                    } finally {
                        SchemaUtils.drop(tester)
                    }
                }
            } finally {
                TransactionManager.closeAndUnregister(db)
            }
        } finally {
            TimeZone.setDefault(defaultTimeZone)
        }
    }
}
