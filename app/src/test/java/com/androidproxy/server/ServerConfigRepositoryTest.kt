package com.fentanyl.server

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerConfigRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var configFile: File
    private lateinit var repository: ServerConfigRepository

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        configFile = File(tempFolder.root, ServerConfigRepository.CONFIG_FILENAME)
        repository = ServerConfigRepository(configFile, vault)
    }

    @Test
    fun defaultsUsePort2103AndAndroidUsername() {
        val config = repository.getConfig()
        assertEquals(2103, config.port)
        assertEquals("android", config.username)
        assertTrue(config.passwordAuthEnabled)
        assertTrue(config.publicKeyAuthEnabled)
        assertTrue(config.directTcpipForwardingEnabled)
    }

    @Test
    fun acceptsValidNonPrivilegedPortsAndPersistsAcrossReload() {
        repository.updatePort(1025)
        assertEquals(1025, repository.getConfig().port)

        repository.updatePort(65535)
        assertEquals(65535, repository.getConfig().port)

        repository.updatePort(2222)
        repository.updateUsername("devuser")
        repository.setPasswordAuthEnabled(false)
        repository.setPublicKeyAuthEnabled(true)
        repository.setDirectTcpipForwardingEnabled(false)

        val reloaded = ServerConfigRepository(configFile, vault)
        val config = reloaded.getConfig()
        assertEquals(2222, config.port)
        assertEquals("devuser", config.username)
        assertFalse(config.passwordAuthEnabled)
        assertTrue(config.publicKeyAuthEnabled)
        assertFalse(config.directTcpipForwardingEnabled)
    }

    @Test
    fun rejectsPrivilegedAndOutOfRangePortsRetainingPreviousValidPort() {
        repository.updatePort(2222)

        for (invalidPort in listOf(-1, 0, 22, 1024, 65536, 99999)) {
            try {
                repository.updatePort(invalidPort)
                fail("Expected IllegalArgumentException for port $invalidPort")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            assertEquals(2222, repository.getConfig().port)
        }
    }

    @Test
    fun rejectsBlankUsername() {
        try {
            repository.updateUsername("   ")
            fail("Expected IllegalArgumentException for blank username")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertEquals("android", repository.getConfig().username)
    }

    @Test
    fun storesPasswordInEncryptedVaultNotInConfigJson() {
        val secret = "SuperSecretServerPass!42"
        repository.setPassword(secret)

        assertTrue(repository.hasPassword())
        assertEquals(secret, repository.getPassword())

        repository.updatePort(2103)
        val configJson = configFile.readText(Charsets.UTF_8)
        assertFalse(configJson.contains(secret))
    }
}
