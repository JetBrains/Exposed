package org.jetbrains.exposed.v1.crypt

/**
 * Base cipher class responsible for the encryption and decryption of data.
 *
 * @sample org.jetbrains.exposed.v1.crypt.Algorithms.AES_256_PBE_GCM
 */
class Encryptor private constructor(
    /** Encrypt a plaintext string to ciphertext. */
    val encryptFn: (String) -> String,
    /** Decrypt ciphertext to a plaintext string. */
    val decryptFn: (String) -> String,
    /** Convert the expected input length into the maximum encoded length to be stored. */
    val maxColLengthFn: (Int) -> Int,
    private val byteCipher: ByteCipher?,
) {
    constructor(
        encryptFn: (String) -> String,
        decryptFn: (String) -> String,
        maxColLengthFn: (Int) -> Int
    ) : this(encryptFn, decryptFn, maxColLengthFn, null)

    /**
     * Creates a base cipher class that works on the plaintext bytes directly. Its string functions are derived from
     * [byteCipher] by encoding and decoding the plaintext as UTF-8.
     */
    internal constructor(
        byteCipher: ByteCipher,
        maxColLengthFn: (Int) -> Int
    ) : this(
        { byteCipher.encrypt(it.toByteArray()) },
        { String(byteCipher.decrypt(it)) },
        maxColLengthFn,
        byteCipher,
    )

    /** Returns an encrypted value using [encryptFn]. */
    fun encrypt(str: String) = encryptFn(str)

    /**
     * Returns the ciphertext of the plaintext [bytes].
     *
     * Without a [ByteCipher], the bytes go through [encryptFn] as a UTF-8 string, which replaces any invalid
     * UTF-8 sequence before encryption.
     */
    internal fun encryptBytes(bytes: ByteArray): String = byteCipher?.encrypt(bytes) ?: encrypt(String(bytes))

    /** Returns a decrypted value using [decryptFn]. */
    fun decrypt(str: String) = decryptFn(str)

    /**
     * Returns the plaintext bytes of the ciphertext [str].
     *
     * Without a [ByteCipher], the plaintext comes back from [decryptFn] as a string and is encoded as UTF-8.
     */
    internal fun decryptBytes(str: String): ByteArray = byteCipher?.decrypt(str) ?: decrypt(str).toByteArray()

    /**
     * Returns the maximum column length needed to store an encrypted value, using the specified [inputByteSize],
     * and determined by [maxColLengthFn].
     */
    fun maxColLength(inputByteSize: Int) = maxColLengthFn(inputByteSize)
}

/**
 * Encryption and decryption of plaintext bytes, with the ciphertext in its stored string encoding,
 * so that no plaintext ever has to be decoded as a string value.
 */
internal class ByteCipher(
    val encrypt: (ByteArray) -> String,
    val decrypt: (String) -> ByteArray,
)
