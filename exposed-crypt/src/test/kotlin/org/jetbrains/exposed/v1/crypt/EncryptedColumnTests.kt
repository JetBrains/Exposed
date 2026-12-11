package org.jetbrains.exposed.v1.crypt

import nl.altindag.log.LogCaptor
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.jetbrains.exposed.v1.tests.NOT_APPLICABLE_TO_R2DBC
import org.jetbrains.exposed.v1.tests.TestDB
import org.jetbrains.exposed.v1.tests.shared.assertEquals
import org.jetbrains.exposed.v1.tests.shared.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class EncryptedColumnTests : DatabaseTestsBase() {
    @Tag(NOT_APPLICABLE_TO_R2DBC)
    @Test
    fun testOutputLengthOfEncryption() {
        Assumptions.assumeTrue(TestDB.H2_V2 in TestDB.enabledDialects())

        fun testSize(algorithm: String, encryptor: Encryptor, str: String) =
            assertEquals(
                encryptor.maxColLength(str.toByteArray().size),
                encryptor.encrypt(str).toByteArray().size,
                "Failed to calculate length of $algorithm's output for a ${str.toByteArray().size}-byte input."
            )

        val unalignedStrings = arrayOf("1", "2".repeat(10), "3".repeat(31), "4".repeat(1001), "5".repeat(5391))
        // Lengths that are a multiple of the cipher block size, which padding extends by a full block
        val blockAlignedStrings = arrayOf("", "6".repeat(8), "7".repeat(16), "8".repeat(64))
        val testStrings = unalignedStrings + blockAlignedStrings

        for ((algorithm, encryptor) in allEncryptors()) {
            for (testStr in testStrings) {
                testSize(algorithm, encryptor, testStr)
            }
        }
    }

    @Test
    fun testEncryptedColumnTypeWithAString() {
        val stringTable = object : IntIdTable("StringTable") {
            val name = encryptedVarchar("name", 80, Algorithms.AES_256_PBE_CBC("passwd", "5c0744940b5c369b"))
            val city = encryptedBinary("city", 80, Algorithms.AES_256_PBE_GCM("passwd", "5c0744940b5c369b"))
            val address = encryptedVarchar("address", 100, Algorithms.BLOW_FISH("key"))
            val age = encryptedVarchar("age", 100, Algorithms.TRIPLE_DES("1".repeat(24)))
        }

        withTables(stringTable) {
            val logCaptor = LogCaptor.forName(exposedLogger.name)
            logCaptor.setLogLevelToDebug()

            val insertedStrings = listOf("testName", "testCity", "testAddress", "testAge")
            val (insertedName, insertedCity, insertedAddress, insertedAge) = insertedStrings
            val id1 = stringTable.insertAndGetId {
                it[name] = insertedName
                it[city] = insertedCity.toByteArray()
                it[address] = insertedAddress
                it[age] = insertedAge
            }

            val insertLog = logCaptor.debugLogs.single()
            assertTrue(insertLog.startsWith("INSERT "))
            assertTrue(insertedStrings.none { it in insertLog })

            logCaptor.clearLogs()
            logCaptor.resetLogLevel()
            logCaptor.close()

            assertEquals(1L, stringTable.selectAll().count())

            assertEquals(insertedName, stringTable.selectAll().where { stringTable.id eq id1 }.first()[stringTable.name])
            assertEquals(insertedCity, String(stringTable.selectAll().where { stringTable.id eq id1 }.first()[stringTable.city]))
            assertEquals(insertedAddress, stringTable.selectAll().where { stringTable.id eq id1 }.first()[stringTable.address])
            assertEquals(insertedAge, stringTable.selectAll().where { stringTable.id eq id1 }.first()[stringTable.age])
        }
    }

    @Test
    fun testUpdateEncryptedColumnType() {
        val stringTable = object : IntIdTable("StringTable") {
            val name = encryptedVarchar("name", 100, Algorithms.AES_256_PBE_GCM("passwd", "12345678"))
            val city = encryptedBinary("city", 100, Algorithms.AES_256_PBE_CBC("passwd", "12345678"))
            val address = encryptedVarchar("address", 100, Algorithms.BLOW_FISH("key"))
        }

        withTables(stringTable) {
            val logCaptor = LogCaptor.forName(exposedLogger.name)
            logCaptor.setLogLevelToDebug()

            val insertedStrings = listOf("TestName", "TestCity", "TestAddress")
            val (insertedName, insertedCity, insertedAddress) = insertedStrings
            val id = stringTable.insertAndGetId {
                it[name] = insertedName
                it[city] = insertedCity.toByteArray()
                it[address] = insertedAddress
            }

            val insertLog = logCaptor.debugLogs.single()
            assertTrue(insertLog.startsWith("INSERT "))
            assertTrue(insertedStrings.none { it in insertLog })

            logCaptor.clearLogs()

            val updatedStrings = listOf("TestName2", "TestCity2", "TestAddress2")
            val (updatedName, updatedCity, updatedAddress) = updatedStrings
            stringTable.update({ stringTable.id eq id }) {
                it[name] = updatedName
                it[city] = updatedCity.toByteArray()
                it[address] = updatedAddress
            }

            val updateLog = logCaptor.debugLogs.single()
            assertTrue(updateLog.startsWith("UPDATE "))
            assertTrue(updatedStrings.none { it in updateLog })

            logCaptor.clearLogs()
            logCaptor.resetLogLevel()
            logCaptor.close()

            assertEquals(updatedName, stringTable.selectAll().where { stringTable.id eq id }.single()[stringTable.name])
            assertEquals(updatedCity, String(stringTable.selectAll().where { stringTable.id eq id }.single()[stringTable.city]))
            assertEquals(updatedAddress, stringTable.selectAll().where { stringTable.id eq id }.single()[stringTable.address])
        }
    }

    @Tag(NOT_APPLICABLE_TO_R2DBC)
    @Test
    fun testEncryptedBinaryPreservesInvalidUtf8Bytes() {
        Assumptions.assumeTrue(TestDB.H2_V2 in TestDB.enabledDialects())

        val inputs = listOf(
            byteArrayOf(0x89.toByte(), 0x00),
            byteArrayOf(0x8a.toByte(), 0x00),
            ByteArray(256) { it.toByte() }
        )

        for ((algorithm, encryptor) in allEncryptors()) {
            val transformer = ByteArrayEncryptionTransformer(encryptor)
            for (input in inputs) {
                assertContentEquals(
                    input,
                    transformer.wrap(transformer.unwrap(input)),
                    "$algorithm did not recover the original bytes ${input.joinToString(" ") { "%02x".format(it) }}"
                )
            }
        }
    }

    @Test
    fun testEncryptedBinaryReadsExistingRows() {
        val input = "Zürich – 東京".toByteArray()
        val encryptors = allEncryptors()

        val tableName = "enc_binary_existing"
        val existingTable = object : IntIdTable(tableName) {
            val cipherColumns = encryptors.map { (algorithm, encryptor) ->
                binary(algorithm, encryptor.maxColLength(input.size))
            }
        }
        val encryptedTable = object : IntIdTable(tableName) {
            val cipherColumns = encryptors.map { (algorithm, encryptor) ->
                encryptedBinary(algorithm, encryptor.maxColLength(input.size), encryptor)
            }
        }

        withTables(existingTable) {
            // Stores the value exactly as ByteArrayEncryptionTransformer.unwrap() wrote it before byte-level encryption
            val id = existingTable.insertAndGetId { row ->
                existingTable.cipherColumns.zip(encryptors).forEach { (column, algorithmToEncryptor) ->
                    row[column] = algorithmToEncryptor.second.encrypt(String(input)).toByteArray()
                }
            }

            val result = encryptedTable.selectAll().where { encryptedTable.id eq id }.single()
            encryptedTable.cipherColumns.zip(encryptors).forEach { (column, algorithmToEncryptor) ->
                assertContentEquals(input, result[column], "${algorithmToEncryptor.first} did not read the existing row")
            }
        }
    }

    private fun allEncryptors(): List<Pair<String, Encryptor>> = listOf(
        "AES_256_PBE_GCM" to Algorithms.AES_256_PBE_GCM("passwd", "12345678"),
        "AES_256_PBE_CBC" to Algorithms.AES_256_PBE_CBC("passwd", "12345678"),
        "BLOW_FISH" to Algorithms.BLOW_FISH("sadsad"),
        "TRIPLE_DES" to Algorithms.TRIPLE_DES("1".repeat(24))
    )
}
