package com.fentanyl.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Abstraction over AES-GCM cipher initialization so production code uses Android Keystore
 * while JVM unit tests can inject an in-memory AES-256 key.
 */
interface CipherProvider {
    fun createEncryptCipher(): Cipher
    fun createDecryptCipher(iv: ByteArray): Cipher
}

class AndroidKeystoreCipherProvider(
    private val keyAlias: String = KeystoreCrypto.KEY_ALIAS
) : CipherProvider {

    @Synchronized
    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KeystoreCrypto.KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun createEncryptCipher(): Cipher {
        val cipher = Cipher.getInstance(KeystoreCrypto.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        return cipher
    }

    override fun createDecryptCipher(iv: ByteArray): Cipher {
        val cipher = Cipher.getInstance(KeystoreCrypto.TRANSFORMATION)
        val spec = GCMParameterSpec(KeystoreCrypto.GCM_TAG_LENGTH_BITS, iv)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), spec)
        return cipher
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

/**
 * Pure-JVM AES-256-GCM cipher provider backed by an in-memory key for unit tests.
 */
class InMemoryCipherProvider(
    private val secretKey: SecretKey = generateRandomKey(),
    private val secureRandom: SecureRandom = SecureRandom()
) : CipherProvider {

    override fun createEncryptCipher(): Cipher {
        val iv = ByteArray(KeystoreCrypto.IV_LENGTH_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance(KeystoreCrypto.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(KeystoreCrypto.GCM_TAG_LENGTH_BITS, iv))
        return cipher
    }

    override fun createDecryptCipher(iv: ByteArray): Cipher {
        val cipher = Cipher.getInstance(KeystoreCrypto.TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(KeystoreCrypto.GCM_TAG_LENGTH_BITS, iv))
        return cipher
    }

    companion object {
        fun generateRandomKey(): SecretKey {
            val bytes = ByteArray(KeystoreCrypto.KEY_SIZE_BITS / 8)
            SecureRandom().nextBytes(bytes)
            return SecretKeySpec(bytes, "AES")
        }
    }
}

/**
 * Encrypts and decrypts payloads using AES-256-GCM with a fresh 12-byte IV
 * prepended to every ciphertext (`IV || ciphertext || GCM tag`).
 */
class KeystoreCrypto(
    private val cipherProvider: CipherProvider = AndroidKeystoreCipherProvider()
) {

    fun encrypt(plaintext: ByteArray): ByteArray {
        return try {
            val cipher = cipherProvider.createEncryptCipher()
            val iv = cipher.iv
            if (iv == null || iv.size != IV_LENGTH_BYTES) {
                throw CryptoException("Expected $IV_LENGTH_BYTES-byte IV, got ${iv?.size ?: 0}")
            }
            val ciphertext = cipher.doFinal(plaintext)
            ByteArray(IV_LENGTH_BYTES + ciphertext.size).apply {
                System.arraycopy(iv, 0, this, 0, IV_LENGTH_BYTES)
                System.arraycopy(ciphertext, 0, this, IV_LENGTH_BYTES, ciphertext.size)
            }
        } catch (e: CryptoException) {
            throw e
        } catch (e: GeneralSecurityException) {
            throw CryptoException("Encryption failed", e)
        }
    }

    fun decrypt(payload: ByteArray): ByteArray {
        val minSize = IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES
        if (payload.size < minSize) {
            throw CryptoException("Ciphertext payload is too short (${payload.size} bytes)")
        }
        val iv = payload.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = payload.copyOfRange(IV_LENGTH_BYTES, payload.size)
        return try {
            val cipher = cipherProvider.createDecryptCipher(iv)
            cipher.doFinal(ciphertext)
        } catch (e: GeneralSecurityException) {
            throw CryptoException("Decryption failed or ciphertext was tampered with", e)
        }
    }

    fun encryptString(plaintext: String): ByteArray = encrypt(plaintext.toByteArray(Charsets.UTF_8))

    fun decryptString(payload: ByteArray): String = decrypt(payload).toString(Charsets.UTF_8)

    companion object {
        const val KEY_ALIAS = "android_proxy_master_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SIZE_BITS = 256
        const val IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
        const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8
    }
}
