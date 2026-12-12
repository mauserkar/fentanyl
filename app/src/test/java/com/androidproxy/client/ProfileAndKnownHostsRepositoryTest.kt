package com.fentanyl.client

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileAndKnownHostsRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var profileRepository: ProfileRepository
    private lateinit var knownHostsRepository: KnownHostsRepository

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        profileRepository = ProfileRepository.inDirectory(tempFolder.root, vault)
        knownHostsRepository = KnownHostsRepository.inDirectory(tempFolder.root)
    }

    @Test
    fun profileCrudPersistsAcrossReloadsAndStoresPasswordInVault() {
        val created = profileRepository.saveProfile(
            profile = ConnectionProfile(
                label = "Prod Bastion",
                host = "bastion.example.com",
                port = 2222,
                username = "ops",
                authMethod = ClientAuthMethod.PASSWORD_AND_KEY,
                privateKeyId = "key-1",
                tunnelRules = listOf(
                    TunnelRule(
                        type = TunnelType.LOCAL,
                        bindHost = "127.0.0.1",
                        localPort = 8080,
                        targetHost = "10.0.0.5",
                        targetPort = 80
                    ),
                    TunnelRule(
                        type = TunnelType.REMOTE,
                        bindHost = "127.0.0.1",
                        localPort = 9090,
                        targetHost = "127.0.0.1",
                        targetPort = 3000
                    ),
                    TunnelRule(
                        type = TunnelType.DYNAMIC,
                        bindHost = "127.0.0.1",
                        localPort = 1080
                    )
                )
            ),
            password = "super-secret-password"
        )

        assertEquals(1, profileRepository.profiles.value.size)
        assertEquals("super-secret-password", profileRepository.getProfilePassword(created.id))

        // Reload from disk
        val reloaded = ProfileRepository.inDirectory(tempFolder.root, vault)
        val loaded = reloaded.getProfile(created.id)
        assertNotNull(loaded)
        assertEquals("Prod Bastion", loaded!!.label)
        assertEquals("bastion.example.com", loaded.host)
        assertEquals(2222, loaded.port)
        assertEquals("ops", loaded.username)
        assertEquals(ClientAuthMethod.PASSWORD_AND_KEY, loaded.authMethod)
        assertEquals("key-1", loaded.privateKeyId)
        assertEquals(3, loaded.tunnelRules.size)
        assertEquals(TunnelType.LOCAL, loaded.tunnelRules[0].type)
        assertEquals(TunnelType.REMOTE, loaded.tunnelRules[1].type)
        assertEquals(TunnelType.DYNAMIC, loaded.tunnelRules[2].type)

        // Update profile
        reloaded.saveProfile(
            profile = loaded.copy(label = "Updated Bastion", port = 22),
            updatePassword = false
        )
        assertEquals("Updated Bastion", reloaded.getProfile(created.id)?.label)
        assertEquals(22, reloaded.getProfile(created.id)?.port)
        assertEquals("super-secret-password", reloaded.getProfilePassword(created.id))

        // Delete profile also removes password from vault
        assertTrue(reloaded.deleteProfile(created.id))
        assertTrue(reloaded.profiles.value.isEmpty())
        assertNull(reloaded.getProfilePassword(created.id))
        assertFalse(reloaded.deleteProfile(created.id))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankHost() {
        profileRepository.saveProfile(
            ConnectionProfile(label = "Bad", host = "   ", username = "user")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidPort() {
        profileRepository.saveProfile(
            ConnectionProfile(label = "BadPort", host = "example.com", port = 70000, username = "user")
        )
    }

    @Test
    fun knownHostsPersistFindAndRemove() {
        val entry = KnownHostEntry(
            hostKeyId = KnownHostsRepository.hostKeyId("Server.Example.COM", 22),
            keyType = "ssh-ed25519",
            fingerprint = "SHA256:abc123fingerprint"
        )
        knownHostsRepository.save(entry)

        val found = knownHostsRepository.find("server.example.com", 22)
        assertNotNull(found)
        assertEquals("ssh-ed25519", found!!.keyType)
        assertEquals("SHA256:abc123fingerprint", found.fingerprint)
        assertNull(knownHostsRepository.find("server.example.com", 2222))

        // Reload from disk
        val reloaded = KnownHostsRepository.inDirectory(tempFolder.root)
        assertEquals(1, reloaded.listAll().size)
        assertEquals("SHA256:abc123fingerprint", reloaded.find("server.example.com", 22)?.fingerprint)

        assertTrue(reloaded.remove("server.example.com", 22))
        assertNull(reloaded.find("server.example.com", 22))
        assertFalse(reloaded.remove("server.example.com", 22))
    }
}
