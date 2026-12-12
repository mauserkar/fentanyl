package com.fentanyl.security

import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.EdDSASecurityProvider
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.util.security.SecurityUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.UUID

class KeyValidationException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

object CryptoProviders {
    @Synchronized
    fun ensureRegistered() {
        val existingBc = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (existingBc != null && existingBc.javaClass != BouncyCastleProvider::class.java) {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(BouncyCastleProvider())
        } else if (existingBc == null) {
            Security.addProvider(BouncyCastleProvider())
        }
        if (Security.getProvider(EdDSASecurityProvider.PROVIDER_NAME) == null) {
            Security.addProvider(EdDSASecurityProvider())
        }
    }
}

/**
 * Generates, imports, validates, formats, lists, and deletes SSH client key pairs
 * and server authorized public keys backed by [EncryptedVault].
 */
class SshKeyManager(
    private val vault: EncryptedVault
) {
    init {
        CryptoProviders.ensureRegistered()
    }

    fun generateKeyPair(name: String, algorithm: KeyAlgorithm): StoredPrivateKey {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            throw KeyValidationException("Key name must not be blank")
        }

        val (keyPair, privateKeyPem) = when (algorithm) {
            KeyAlgorithm.ED25519 -> {
                val kp = generateEd25519KeyPair()
                kp to encodeEd25519OpenSshPrivateKey(kp, trimmedName)
            }
            KeyAlgorithm.RSA -> {
                val kp = generateRsaKeyPair()
                kp to encodePkcs8Pem(kp.private.encoded)
            }
        }

        val publicKeyOpenSsh = formatOpenSshPublicKey(keyPair.public, trimmedName)
        val fingerprint = computeFingerprint(keyPair.public)

        val stored = StoredPrivateKey(
            id = UUID.randomUUID().toString(),
            name = trimmedName,
            algorithm = algorithm,
            privateKeyPem = privateKeyPem,
            publicKeyOpenSsh = publicKeyOpenSsh,
            fingerprint = fingerprint,
            passphrase = null
        )
        vault.savePrivateKey(stored)
        return stored
    }

    fun importPrivateKey(
        name: String,
        privateKeyPem: String,
        passphrase: String? = null
    ): StoredPrivateKey {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            throw KeyValidationException("Key name must not be blank")
        }
        val trimmedPem = privateKeyPem.trim()
        if (trimmedPem.isEmpty()) {
            throw KeyValidationException("Private key content must not be blank")
        }

        val keyPair = parsePrivateKey(trimmedPem, passphrase, trimmedName)
        val algorithm = detectSupportedAlgorithm(keyPair.public)
            ?: throw KeyValidationException(
                "Unsupported key algorithm; only Ed25519 and RSA keys are supported"
            )
        validateKeyStrength(keyPair.public)

        val publicKeyOpenSsh = formatOpenSshPublicKey(keyPair.public, trimmedName)
        val fingerprint = computeFingerprint(keyPair.public)

        val stored = StoredPrivateKey(
            id = UUID.randomUUID().toString(),
            name = trimmedName,
            algorithm = algorithm,
            privateKeyPem = trimmedPem,
            publicKeyOpenSsh = publicKeyOpenSsh,
            fingerprint = fingerprint,
            passphrase = passphrase
        )
        vault.savePrivateKey(stored)
        return stored
    }

    fun importAuthorizedPublicKey(
        openSshPublicKey: String,
        label: String? = null
    ): AuthorizedPublicKey {
        val trimmed = openSshPublicKey.trim()
        if (trimmed.isEmpty() || trimmed.contains('\n') || trimmed.contains('\r')) {
            throw KeyValidationException("Authorized public key must be a single non-empty OpenSSH line")
        }

        val publicKey = parseOpenSshPublicKey(trimmed)
        val algorithm = detectSupportedAlgorithm(publicKey)
            ?: throw KeyValidationException(
                "Unsupported public key algorithm; only ssh-ed25519 and ssh-rsa are supported"
            )

        val tokens = trimmed.split(WHITESPACE_REGEX, limit = 3)
        val parsedComment = tokens.getOrNull(2)?.trim().orEmpty()
        val effectiveLabel = label?.trim()?.takeIf { it.isNotEmpty() }
            ?: parsedComment.takeIf { it.isNotEmpty() }
            ?: algorithm.sshKeyType

        val normalizedOpenSsh = formatOpenSshPublicKey(publicKey, effectiveLabel)
        val fingerprint = computeFingerprint(publicKey)

        val stored = AuthorizedPublicKey(
            id = UUID.randomUUID().toString(),
            label = effectiveLabel,
            algorithm = algorithm,
            publicKeyOpenSsh = normalizedOpenSsh,
            fingerprint = fingerprint
        )
        vault.saveAuthorizedPublicKey(stored)
        return stored
    }

    fun listPrivateKeys(): List<StoredPrivateKey> = vault.listPrivateKeys()

    fun getPrivateKey(id: String): StoredPrivateKey? = vault.getPrivateKey(id)

    fun deletePrivateKey(id: String): Boolean = vault.deletePrivateKey(id)

    fun listAuthorizedPublicKeys(): List<AuthorizedPublicKey> = vault.listAuthorizedPublicKeys()

    fun deleteAuthorizedPublicKey(id: String): Boolean = vault.deleteAuthorizedPublicKey(id)

    fun loadKeyPair(storedKey: StoredPrivateKey): KeyPair =
        parsePrivateKey(storedKey.privateKeyPem, storedKey.passphrase, storedKey.name)

    fun loadKeyPairById(id: String): KeyPair? =
        vault.getPrivateKey(id)?.let { loadKeyPair(it) }

    fun resolveAuthorizedPublicKeys(): List<PublicKey> =
        vault.listAuthorizedPublicKeys().mapNotNull { entry ->
            try {
                parseOpenSshPublicKey(entry.publicKeyOpenSsh)
            } catch (_: KeyValidationException) {
                null
            }
        }

    companion object {
        const val RSA_KEY_SIZE_BITS = 2048
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun generateEd25519KeyPair(): KeyPair {
            CryptoProviders.ensureRegistered()
            val generator = net.i2p.crypto.eddsa.KeyPairGenerator()
            val spec = EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519)
            generator.initialize(spec, SecureRandom())
            return generator.generateKeyPair()
        }

        fun generateRsaKeyPair(keySizeBits: Int = RSA_KEY_SIZE_BITS): KeyPair {
            CryptoProviders.ensureRegistered()
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(keySizeBits, SecureRandom())
            return generator.generateKeyPair()
        }

        fun formatOpenSshPublicKey(publicKey: PublicKey, comment: String? = null): String {
            CryptoProviders.ensureRegistered()
            val sb = StringBuilder()
            PublicKeyEntry.appendPublicKeyEntry(sb, publicKey)
            val trimmedComment = comment?.trim()
            if (!trimmedComment.isNullOrEmpty()) {
                sb.append(' ').append(trimmedComment)
            }
            return sb.toString()
        }

        fun computeFingerprint(publicKey: PublicKey): String {
            CryptoProviders.ensureRegistered()
            val formatted = PublicKeyEntry.toString(publicKey)
            val parts = formatted.trim().split(WHITESPACE_REGEX)
            if (parts.size < 2) {
                throw KeyValidationException("Unable to encode public key blob for fingerprint")
            }
            val keyBlob = Base64.getDecoder().decode(parts[1])
            val digest = MessageDigest.getInstance("SHA-256").digest(keyBlob)
            val encoded = Base64.getEncoder().withoutPadding().encodeToString(digest)
            return "SHA256:$encoded"
        }

        fun parseOpenSshPublicKey(openSshPublicKey: String): PublicKey {
            CryptoProviders.ensureRegistered()
            val trimmed = openSshPublicKey.trim()
            val tokens = trimmed.split(WHITESPACE_REGEX, limit = 3)
            if (tokens.size < 2) {
                throw KeyValidationException("Malformed OpenSSH public key")
            }
            if (KeyAlgorithm.fromSshKeyType(tokens[0]) == null) {
                throw KeyValidationException(
                    "Unsupported OpenSSH key type '${tokens[0]}'; expected ssh-ed25519 or ssh-rsa"
                )
            }
            return try {
                val entry = PublicKeyEntry.parsePublicKeyEntry(trimmed)
                    ?: throw KeyValidationException("Malformed OpenSSH public key entry")
                val resolved = entry.resolvePublicKey(null, emptyMap(), PublicKeyEntryResolver.FAILING)
                    ?: throw KeyValidationException("Unable to resolve OpenSSH public key")
                if (detectSupportedAlgorithm(resolved) == null) {
                    throw KeyValidationException("Unsupported public key algorithm")
                }
                validateKeyStrength(resolved)
                resolved
            } catch (e: KeyValidationException) {
                throw e
            } catch (e: Exception) {
                throw KeyValidationException("Invalid OpenSSH public key: ${e.message}", e)
            }
        }

        fun parsePrivateKey(
            privateKeyPem: String,
            passphrase: String? = null,
            resourceName: String = "imported-key"
        ): KeyPair {
            CryptoProviders.ensureRegistered()
            val passwordProvider = if (passphrase != null) {
                FilePasswordProvider { _, _, _ -> passphrase }
            } else {
                FilePasswordProvider.EMPTY
            }
            return try {
                val identities = SecurityUtils.loadKeyPairIdentities(
                    null,
                    NamedResource.ofName(resourceName),
                    ByteArrayInputStream(privateKeyPem.toByteArray(Charsets.UTF_8)),
                    passwordProvider
                )
                val keyPair = identities?.firstOrNull()
                    ?: throw KeyValidationException("No valid SSH private key found in input")
                if (keyPair.public == null || keyPair.private == null) {
                    throw KeyValidationException("Incomplete key pair")
                }
                keyPair
            } catch (e: KeyValidationException) {
                throw e
            } catch (e: Exception) {
                throw KeyValidationException("Failed to parse private key: ${e.message}", e)
            }
        }

        fun detectSupportedAlgorithm(publicKey: PublicKey): KeyAlgorithm? {
            val keyType = KeyUtils.getKeyType(publicKey) ?: return null
            return KeyAlgorithm.fromSshKeyType(keyType)
        }

        private fun validateKeyStrength(publicKey: PublicKey) {
            if (publicKey is RSAPublicKey && publicKey.modulus.bitLength() < RSA_KEY_SIZE_BITS) {
                throw KeyValidationException(
                    "RSA key size ${publicKey.modulus.bitLength()} bits is below minimum $RSA_KEY_SIZE_BITS bits"
                )
            }
        }

        fun encodeEd25519OpenSshPrivateKey(keyPair: KeyPair, comment: String = ""): String {
            val edPublic = keyPair.public as? EdDSAPublicKey
                ?: throw KeyValidationException("Expected EdDSAPublicKey")
            val edPrivate = keyPair.private as? EdDSAPrivateKey
                ?: throw KeyValidationException("Expected EdDSAPrivateKey")

            val pubBytes = edPublic.abyte
            val seedBytes = edPrivate.seed
            val priv64 = ByteArray(seedBytes.size + pubBytes.size).apply {
                System.arraycopy(seedBytes, 0, this, 0, seedBytes.size)
                System.arraycopy(pubBytes, 0, this, seedBytes.size, pubBytes.size)
            }

            val keyTypeBytes = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
            val pubBlob = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeSshBytes(keyTypeBytes)
                    writeSshBytes(pubBytes)
                }
            }.toByteArray()

            val checkInt = SecureRandom().nextInt()
            val privBlockStream = ByteArrayOutputStream()
            DataOutputStream(privBlockStream).apply {
                writeInt(checkInt)
                writeInt(checkInt)
                writeSshBytes(keyTypeBytes)
                writeSshBytes(pubBytes)
                writeSshBytes(priv64)
                writeSshBytes(comment.toByteArray(Charsets.UTF_8))
            }
            var pad = 1
            while (privBlockStream.size() % 8 != 0) {
                privBlockStream.write(pad++)
            }
            val privBlock = privBlockStream.toByteArray()

            val full = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    write("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
                    writeSshBytes("none".toByteArray(Charsets.US_ASCII))
                    writeSshBytes("none".toByteArray(Charsets.US_ASCII))
                    writeSshBytes(ByteArray(0))
                    writeInt(1)
                    writeSshBytes(pubBlob)
                    writeSshBytes(privBlock)
                }
            }.toByteArray()

            val body = Base64.getMimeEncoder(70, "\n".toByteArray(Charsets.US_ASCII))
                .encodeToString(full)
            return "-----BEGIN OPENSSH PRIVATE KEY-----\n$body\n-----END OPENSSH PRIVATE KEY-----\n"
        }

        fun encodePkcs8Pem(encodedPrivateKey: ByteArray): String {
            val body = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
                .encodeToString(encodedPrivateKey)
            return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"
        }

        private fun DataOutputStream.writeSshBytes(bytes: ByteArray) {
            writeInt(bytes.size)
            write(bytes)
        }
    }
}
