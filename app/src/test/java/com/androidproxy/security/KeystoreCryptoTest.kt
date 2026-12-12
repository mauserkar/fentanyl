package com.fentanyl.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class KeystoreCryptoTest {

    @Test
    fun encryptAndDecryptRoundTrip() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val plaintext = "super-secret-ssh-credential-utf8-✓"

        val encrypted = crypto.encryptString(plaintext)
        val decrypted = crypto.decryptString(encrypted)

        assertEquals(plaintext, decrypted)
        assertTrue(encrypted.size >= KeystoreCrypto.IV_LENGTH_BYTES + KeystoreCrypto.GCM_TAG_LENGTH_BYTES)
    }

    @Test
    fun encryptAndDecryptEmptyPayload() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val encrypted = crypto.encrypt(ByteArray(0))
        val decrypted = crypto.decrypt(encrypted)

        assertArrayEquals(ByteArray(0), decrypted)
    }

    @Test
    fun eachEncryptionUsesFreshRandomIv() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val plaintext = "same-plaintext".toByteArray()

        val first = crypto.encrypt(plaintext)
        val second = crypto.encrypt(plaintext)

        val iv1 = first.copyOfRange(0, KeystoreCrypto.IV_LENGTH_BYTES)
        val iv2 = second.copyOfRange(0, KeystoreCrypto.IV_LENGTH_BYTES)

        assertFalse("IVs must be freshly generated per encryption", iv1.contentEquals(iv2))
        assertFalse("Ciphertexts must differ", first.contentEquals(second))
        assertArrayEquals(plaintext, crypto.decrypt(first))
        assertArrayEquals(plaintext, crypto.decrypt(second))
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val encrypted = crypto.encryptString("sensitive-data")
        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()

        try {
            crypto.decryptString(tampered)
            fail("Expected CryptoException for tampered ciphertext")
        } catch (_: CryptoException) {
            // Expected
        }
    }

    @Test
    fun tamperedIvIsRejected() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val encrypted = crypto.encryptString("sensitive-data")
        val tampered = encrypted.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0x01).toByte()

        try {
            crypto.decryptString(tampered)
            fail("Expected CryptoException for tampered IV")
        } catch (_: CryptoException) {
            // Expected
        }
    }

    @Test
    fun truncatedPayloadIsRejected() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        try {
            crypto.decrypt(ByteArray(KeystoreCrypto.IV_LENGTH_BYTES))
            fail("Expected CryptoException for truncated payload")
        } catch (_: CryptoException) {
            // Expected
        }
    }

    @Test
    fun decryptionWithDifferentKeyFails() {
        val cryptoA = KeystoreCrypto(InMemoryCipherProvider())
        val cryptoB = KeystoreCrypto(InMemoryCipherProvider())
        val encrypted = cryptoA.encryptString("secret")

        try {
            cryptoB.decryptString(encrypted)
            fail("Expected CryptoException when decrypting with wrong key")
        } catch (_: CryptoException) {
            // Expected
        }
    }
}
