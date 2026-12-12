package com.fentanyl.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EncryptedVaultTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun persistsAndReloadsSecretsEncryptedOnDisk() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val vaultFile = File(tempFolder.root, EncryptedVault.VAULT_FILENAME)
        val vault = EncryptedVault(vaultFile, crypto)

        val secretServerPassword = "ServerSecretPassword!987"
        val secretProfilePassword = "ClientProfilePassword!456"
        val secretPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nTOP_SECRET_KEY_BODY\n-----END OPENSSH PRIVATE KEY-----"
        val secretPassphrase = "MyKeyPassphrase!123"

        vault.setServerPassword(secretServerPassword)
        vault.setProfilePassword("profile-1", secretProfilePassword)
        vault.savePrivateKey(
            StoredPrivateKey(
                id = "key-1",
                name = "work-laptop",
                algorithm = KeyAlgorithm.ED25519,
                privateKeyPem = secretPem,
                publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest work-laptop",
                fingerprint = "SHA256:TestFingerprint",
                passphrase = secretPassphrase
            )
        )
        vault.saveAuthorizedPublicKey(
            AuthorizedPublicKey(
                id = "auth-1",
                label = "alice@host",
                algorithm = KeyAlgorithm.ED25519,
                publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAlice alice@host",
                fingerprint = "SHA256:AliceFingerprint"
            )
        )

        // Verify on-disk file does not contain plaintext secrets
        assertTrue(vaultFile.exists())
        val rawOnDisk = vaultFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(rawOnDisk.contains(secretServerPassword))
        assertFalse(rawOnDisk.contains(secretProfilePassword))
        assertFalse(rawOnDisk.contains("TOP_SECRET_KEY_BODY"))
        assertFalse(rawOnDisk.contains(secretPassphrase))

        // Reload with a fresh EncryptedVault instance using the same crypto key
        val reloaded = EncryptedVault(vaultFile, crypto)
        assertEquals(secretServerPassword, reloaded.getServerPassword())
        assertEquals(secretProfilePassword, reloaded.getProfilePassword("profile-1"))
        val reloadedKey = reloaded.getPrivateKey("key-1")
        assertEquals(secretPem, reloadedKey?.privateKeyPem)
        assertEquals(secretPassphrase, reloadedKey?.passphrase)
        assertEquals(1, reloaded.listAuthorizedPublicKeys().size)
        assertEquals("alice@host", reloaded.listAuthorizedPublicKeys().first().label)
    }

    @Test
    fun credentialModelsRedactSecretsInToString() {
        val privateKey = StoredPrivateKey(
            id = "k1",
            name = "personal",
            algorithm = KeyAlgorithm.RSA,
            privateKeyPem = "SECRET_PRIVATE_KEY_MATERIAL",
            publicKeyOpenSsh = "ssh-rsa AAAA",
            fingerprint = "SHA256:abc",
            passphrase = "SECRET_PASSPHRASE"
        )
        val serverCred = ServerPasswordCredential("SECRET_SERVER_PW")
        val profileCred = ProfilePasswordCredential("p1", "SECRET_PROFILE_PW")

        assertFalse(privateKey.toString().contains("SECRET_PRIVATE_KEY_MATERIAL"))
        assertFalse(privateKey.toString().contains("SECRET_PASSPHRASE"))
        assertTrue(privateKey.toString().contains("<REDACTED>"))

        assertFalse(serverCred.toString().contains("SECRET_SERVER_PW"))
        assertTrue(serverCred.toString().contains("<REDACTED>"))

        assertFalse(profileCred.toString().contains("SECRET_PROFILE_PW"))
        assertTrue(profileCred.toString().contains("<REDACTED>"))
    }

    @Test
    fun deleteOperationsRemoveEntries() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val vault = EncryptedVault.inDirectory(tempFolder.root, crypto)

        vault.setProfilePassword("p1", "pw1")
        vault.savePrivateKey(
            StoredPrivateKey(
                id = "k1",
                name = "k1",
                algorithm = KeyAlgorithm.ED25519,
                privateKeyPem = "pem",
                publicKeyOpenSsh = "ssh-ed25519 AAAA",
                fingerprint = "SHA256:fp"
            )
        )
        vault.saveAuthorizedPublicKey(
            AuthorizedPublicKey(
                id = "a1",
                label = "a1",
                algorithm = KeyAlgorithm.ED25519,
                publicKeyOpenSsh = "ssh-ed25519 AAAA",
                fingerprint = "SHA256:fp"
            )
        )

        vault.removeProfilePassword("p1")
        assertNull(vault.getProfilePassword("p1"))

        assertTrue(vault.deletePrivateKey("k1"))
        assertFalse(vault.deletePrivateKey("k1"))
        assertTrue(vault.listPrivateKeys().isEmpty())

        assertTrue(vault.deleteAuthorizedPublicKey("a1"))
        assertFalse(vault.deleteAuthorizedPublicKey("a1"))
        assertTrue(vault.listAuthorizedPublicKeys().isEmpty())
    }

    @Test
    fun persistsLoadsAndClearsProxyPasswordAndRedactsVaultData() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val vaultFile = File(tempFolder.root, EncryptedVault.VAULT_FILENAME)
        val vault = EncryptedVault(vaultFile, crypto)

        assertNull(vault.getProxyPassword())

        val secretProxyPassword = "ProxySecretPassword!789"
        vault.setProxyPassword(secretProxyPassword)

        val rawOnDisk = vaultFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(rawOnDisk.contains(secretProxyPassword))

        val reloaded = EncryptedVault(vaultFile, crypto)
        assertEquals(secretProxyPassword, reloaded.getProxyPassword())

        reloaded.setProxyPassword(null)
        assertNull(EncryptedVault(vaultFile, crypto).getProxyPassword())

        val vaultData = EncryptedVault.VaultData(
            serverPassword = "SECRET_SERVER_PASSWORD",
            proxyPassword = secretProxyPassword
        )
        val rendered = vaultData.toString()
        assertFalse(rendered.contains(secretProxyPassword))
        assertFalse(rendered.contains("SECRET_SERVER_PASSWORD"))
        assertTrue(rendered.contains("proxyPassword=<REDACTED>"))
    }

    @Test
    fun loadsLegacyVaultJsonWithoutProxyPasswordField() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        val vaultFile = File(tempFolder.root, EncryptedVault.VAULT_FILENAME)
        val legacyJson = JsonCodec.encode(
            linkedMapOf(
                "version" to 1,
                "serverPassword" to "LegacyServerPass",
                "profilePasswords" to mapOf("p1" to "LegacyProfilePass"),
                "privateKeys" to emptyList<Any>(),
                "authorizedPublicKeys" to emptyList<Any>()
            )
        )
        vaultFile.writeBytes(crypto.encryptString(legacyJson))

        val vault = EncryptedVault(vaultFile, crypto)
        assertEquals("LegacyServerPass", vault.getServerPassword())
        assertEquals("LegacyProfilePass", vault.getProfilePassword("p1"))
        assertNull(vault.getProxyPassword())
    }
}
