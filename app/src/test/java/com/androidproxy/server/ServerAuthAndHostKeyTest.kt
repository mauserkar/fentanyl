package com.fentanyl.server

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerAuthAndHostKeyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var crypto: KeystoreCrypto
    private lateinit var vault: EncryptedVault
    private lateinit var keyManager: SshKeyManager
    private lateinit var configRepository: ServerConfigRepository

    @Before
    fun setUp() {
        crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        keyManager = SshKeyManager(vault)
        configRepository = ServerConfigRepository.inDirectory(tempFolder.root, vault)
    }

    @Test
    fun hostKeyPersistsEncryptedAndFingerprintRemainsStableAcrossReloads() {
        val hostKeyFile = File(tempFolder.root, ServerHostKeyProvider.HOST_KEY_FILENAME)
        val provider1 = ServerHostKeyProvider(hostKeyFile, crypto)
        val fp1 = provider1.getFingerprint()
        val pub1 = provider1.getPublicKeyOpenSsh()

        assertTrue(hostKeyFile.exists())
        assertTrue(fp1.startsWith("SHA256:"))
        assertTrue(pub1.startsWith("ssh-ed25519 "))

        // Verify the host key is encrypted at rest and not stored as plaintext PEM
        val rawContent = hostKeyFile.readBytes().toString(Charsets.UTF_8)
        assertFalse("Host key file must not contain plaintext PEM header", rawContent.contains("BEGIN OPENSSH PRIVATE KEY"))
        assertFalse("Host key file must not contain plaintext PEM header", rawContent.contains("BEGIN PRIVATE KEY"))

        // Fresh provider instance pointing to the same file with the same crypto key
        val provider2 = ServerHostKeyProvider(hostKeyFile, crypto)
        assertEquals(fp1, provider2.getFingerprint())
        assertEquals(pub1, provider2.getPublicKeyOpenSsh())
    }

    @Test
    fun passwordAuthenticatorValidatesCredentialsAndToggle() {
        val auth = ServerPasswordAuthenticator(configRepository)
        configRepository.updateUsername("android")

        // No password configured yet -> reject
        assertFalse(auth.authenticate("android", "", null))
        assertFalse(auth.authenticate("android", "anything", null))

        configRepository.setPassword("correct-horse-battery")
        assertTrue(auth.authenticate("android", "correct-horse-battery", null))
        assertFalse(auth.authenticate("android", "wrong-password", null))
        assertFalse(auth.authenticate("otheruser", "correct-horse-battery", null))
        assertFalse(auth.authenticate(null, "correct-horse-battery", null))
        assertFalse(auth.authenticate("android", null, null))

        // Disabled toggle -> reject even valid credentials
        configRepository.setPasswordAuthEnabled(false)
        assertFalse(auth.authenticate("android", "correct-horse-battery", null))
    }

    @Test
    fun publicKeyAuthenticatorMatchesEd25519AndRsaAuthorizedKeys() {
        val auth = ServerPublicKeyAuthenticator(configRepository, keyManager)
        configRepository.updateUsername("android")

        val edPair = SshKeyManager.generateEd25519KeyPair()
        val rsaPair = SshKeyManager.generateRsaKeyPair()
        val unauthorizedPair = SshKeyManager.generateEd25519KeyPair()

        keyManager.importAuthorizedPublicKey(SshKeyManager.formatOpenSshPublicKey(edPair.public, "ed"))
        keyManager.importAuthorizedPublicKey(SshKeyManager.formatOpenSshPublicKey(rsaPair.public, "rsa"))

        assertTrue(auth.authenticate("android", edPair.public, null))
        assertTrue(auth.authenticate("android", rsaPair.public, null))
        assertFalse(auth.authenticate("android", unauthorizedPair.public, null))
        assertFalse(auth.authenticate("wronguser", edPair.public, null))
        assertFalse(auth.authenticate("android", null, null))

        configRepository.setPublicKeyAuthEnabled(false)
        assertFalse(auth.authenticate("android", edPair.public, null))
    }
}
