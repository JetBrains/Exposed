package org.jetbrains.exposed.v1.crypt

import org.jetbrains.exposed.v1.core.BinaryColumnType
import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.ColumnWithTransform

/**
 * Binary column for storing encrypted binary strings of a specific [length], using the provided [encryptor].
 *
 * @sample org.jetbrains.exposed.v1.crypt.encryptedBinary
 */
class EncryptedBinaryColumnType(
    private val encryptor: Encryptor,
    length: Int
) : ColumnWithTransform<ByteArray, ByteArray>(BinaryColumnType(length), ByteArrayEncryptionTransformer(encryptor))

/**
 * Column transformer that encrypts binary values before they are stored, and decrypts them when they are read,
 * using the provided [encryptor]. The encrypted value is stored as the bytes of its Base64-encoded ciphertext.
 *
 * A built-in [encryptor] from [Algorithms] encrypts the plaintext bytes exactly as given. This means that any byte
 * array, including one that is not valid UTF-8 text, will be recovered unchanged.
 *
 * However, a custom [encryptor] created directly from its constructor only encrypts strings, so the plaintext bytes are
 * first decoded as UTF-8. In this case, any byte sequence that is not valid UTF-8 is replaced with the Unicode replacement
 * character (U+FFFD) before encryption, and the original bytes cannot be recovered.
 */
class ByteArrayEncryptionTransformer(private val encryptor: Encryptor) : ColumnTransformer<ByteArray, ByteArray> {
    override fun unwrap(value: ByteArray): ByteArray = encryptor.encryptBytes(value).toByteArray()

    override fun wrap(value: ByteArray): ByteArray = encryptor.decryptBytes(String(value))
}
