package com.fentanyl.security

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.openssl.jcajce.JcePEMEncryptorBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.StringWriter
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class SshKeyManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var keyManager: SshKeyManager

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        keyManager = SshKeyManager(vault)
    }

    @Test
    fun generateEd25519KeyPairAndReload() {
        val stored = keyManager.generateKeyPair("phone-ed25519", KeyAlgorithm.ED25519)

        assertEquals(KeyAlgorithm.ED25519, stored.algorithm)
        assertTrue(stored.publicKeyOpenSsh.startsWith("ssh-ed25519 "))
        assertTrue(stored.publicKeyOpenSsh.endsWith(" phone-ed25519"))
        assertTrue(stored.fingerprint.startsWith("SHA256:"))

        val reloadedPair = keyManager.loadKeyPair(stored)
        assertEquals(stored.fingerprint, SshKeyManager.computeFingerprint(reloadedPair.public))
        assertEquals(1, keyManager.listPrivateKeys().size)
    }

    @Test
    fun generateRsaKeyPairAndReload() {
        val stored = keyManager.generateKeyPair("phone-rsa", KeyAlgorithm.RSA)

        assertEquals(KeyAlgorithm.RSA, stored.algorithm)
        assertTrue(stored.publicKeyOpenSsh.startsWith("ssh-rsa "))
        assertTrue(stored.fingerprint.startsWith("SHA256:"))

        val reloadedPair = keyManager.loadKeyPair(stored)
        assertEquals(stored.fingerprint, SshKeyManager.computeFingerprint(reloadedPair.public))
    }

    @Test
    fun importUnencryptedAndEncryptedPrivateKeys() {
        val edPair = SshKeyManager.generateEd25519KeyPair()
        val edPem = SshKeyManager.encodeEd25519OpenSshPrivateKey(edPair, "imported-ed")
        val importedEd = keyManager.importPrivateKey("imported-ed", edPem)
        assertEquals(KeyAlgorithm.ED25519, importedEd.algorithm)
        assertEquals(SshKeyManager.computeFingerprint(edPair.public), importedEd.fingerprint)

        // Generate an encrypted RSA PEM key
        val rsaPair = SshKeyManager.generateRsaKeyPair()
        val passphrase = "strong-key-passphrase"
        val encryptor = JcePEMEncryptorBuilder("AES-128-CBC")
            .setProvider(BouncyCastleProvider.PROVIDER_NAME)
            .build(passphrase.toCharArray())
        val sw = StringWriter()
        JcaPEMWriter(sw).use { writer ->
            writer.writeObject(rsaPair.private, encryptor)
        }
        val encryptedRsaPem = sw.toString()

        // Wrong passphrase must fail and leave stored keys untouched
        val countBefore = keyManager.listPrivateKeys().size
        try {
            keyManager.importPrivateKey("bad-pass", encryptedRsaPem, "wrong-passphrase")
            fail("Expected KeyValidationException for wrong passphrase")
        } catch (_: KeyValidationException) {
            // Expected
        }
        assertEquals(countBefore, keyManager.listPrivateKeys().size)

        // Correct passphrase must succeed
        val importedRsa = keyManager.importPrivateKey("encrypted-rsa", encryptedRsaPem, passphrase)
        assertEquals(KeyAlgorithm.RSA, importedRsa.algorithm)
        assertEquals(SshKeyManager.computeFingerprint(rsaPair.public), importedRsa.fingerprint)
        assertNotNull(keyManager.loadKeyPairById(importedRsa.id))
    }

    @Test
    fun importValidAuthorizedPublicKeysAndResolve() {
        val edPair = SshKeyManager.generateEd25519KeyPair()
        val edPub = SshKeyManager.formatOpenSshPublicKey(edPair.public, "alice@workstation")
        val authorizedEd = keyManager.importAuthorizedPublicKey(edPub)
        assertEquals("alice@workstation", authorizedEd.label)
        assertEquals(KeyAlgorithm.ED25519, authorizedEd.algorithm)

        val rsaPair = SshKeyManager.generateRsaKeyPair()
        val rsaPub = SshKeyManager.formatOpenSshPublicKey(rsaPair.public)
        val authorizedRsa = keyManager.importAuthorizedPublicKey(rsaPub, label = "bob-rsa")
        assertEquals("bob-rsa", authorizedRsa.label)
        assertEquals(KeyAlgorithm.RSA, authorizedRsa.algorithm)

        val resolved = keyManager.resolveAuthorizedPublicKeys()
        assertEquals(2, resolved.size)
    }

    @Test
    fun rejectMalformedAndUnsupportedKeysWithoutModifyingVault() {
        try {
            keyManager.importPrivateKey("garbage", "not-a-private-key")
            fail("Expected KeyValidationException")
        } catch (_: KeyValidationException) {
            // Expected
        }

        // Unsupported ECDSA private key must be rejected
        val ecGen = KeyPairGenerator.getInstance("EC")
        ecGen.initialize(ECGenParameterSpec("secp256r1"))
        val ecPem = SshKeyManager.encodePkcs8Pem(ecGen.generateKeyPair().private.encoded)
        try {
            keyManager.importPrivateKey("ec-key", ecPem)
            fail("Expected KeyValidationException for unsupported EC key")
        } catch (_: KeyValidationException) {
            // Expected
        }

        // Malformed and unsupported public keys must be rejected
        for (badPub in listOf(
            "",
            "ssh-ed25519",
            "ssh-ed25519 NOT_VALID_BASE64!!!",
            "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTY=",
            "ssh-ed25519 AAAA\nssh-ed25519 BBBB"
        )) {
            try {
                keyManager.importAuthorizedPublicKey(badPub)
                fail("Expected KeyValidationException for '$badPub'")
            } catch (_: KeyValidationException) {
                // Expected
            }
        }

        assertTrue(keyManager.listPrivateKeys().isEmpty())
        assertTrue(keyManager.listAuthorizedPublicKeys().isEmpty())
    }

    @Test
    fun deleteManagedKeys() {
        val priv = keyManager.generateKeyPair("temp-key", KeyAlgorithm.ED25519)
        val pub = keyManager.importAuthorizedPublicKey(priv.publicKeyOpenSsh)

        assertTrue(keyManager.deletePrivateKey(priv.id))
        assertFalse(keyManager.deletePrivateKey(priv.id))
        assertTrue(keyManager.listPrivateKeys().isEmpty())

        assertTrue(keyManager.deleteAuthorizedPublicKey(pub.id))
        assertFalse(keyManager.deleteAuthorizedPublicKey(pub.id))
        assertTrue(keyManager.listAuthorizedPublicKeys().isEmpty())
    }

    @Test
    fun rejectWeak1024BitRsaPrivateAndPublicKeys() {
        val weakRsaPair = SshKeyManager.generateRsaKeyPair(1024)
        val weakRsaPem = SshKeyManager.encodePkcs8Pem(weakRsaPair.private.encoded)
        val weakRsaPub = SshKeyManager.formatOpenSshPublicKey(weakRsaPair.public, "weak-rsa")

        try {
            keyManager.importPrivateKey("weak-rsa", weakRsaPem)
            fail("Expected KeyValidationException for 1024-bit RSA private key")
        } catch (_: KeyValidationException) {
            // Expected
        }

        try {
            keyManager.importAuthorizedPublicKey(weakRsaPub)
            fail("Expected KeyValidationException for 1024-bit RSA public key")
        } catch (_: KeyValidationException) {
            // Expected
        }

        assertTrue(keyManager.listPrivateKeys().isEmpty())
        assertTrue(keyManager.listAuthorizedPublicKeys().isEmpty())
    }
}
