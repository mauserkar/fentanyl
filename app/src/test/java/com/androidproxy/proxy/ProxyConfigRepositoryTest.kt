package com.fentanyl.proxy

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.server.ServerConfigRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProxyConfigRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var configFile: File
    private lateinit var repository: ProxyConfigRepository

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        configFile = File(tempFolder.root, ProxyConfigRepository.CONFIG_FILENAME)
        repository = ProxyConfigRepository(configFile, vault)
    }

    @Test
    fun defaultsUsePort3030ProxyUsernameAndAuthDisabled() {
        val config = repository.getConfig()
        assertEquals(3030, config.port)
        assertEquals("proxy", config.username)
        assertFalse(config.authEnabled)
    }

    @Test
    fun acceptsValidNonPrivilegedPortsAndPersistsAcrossReload() {
        repository.updatePort(1025)
        assertEquals(1025, repository.getConfig().port)

        repository.updatePort(65535)
        assertEquals(65535, repository.getConfig().port)

        repository.updatePort(8080)
        repository.updateUsername("lanproxy")
        repository.setAuthEnabled(true)

        val reloaded = ProxyConfigRepository(configFile, vault)
        val config = reloaded.getConfig()
        assertEquals(8080, config.port)
        assertEquals("lanproxy", config.username)
        assertTrue(config.authEnabled)
    }

    @Test
    fun rejectsPrivilegedAndOutOfRangePortsRetainingPreviousValidPort() {
        repository.updatePort(8080)

        for (invalidPort in listOf(-1, 0, 80, 443, 1024, 65536, 99999)) {
            try {
                repository.updatePort(invalidPort)
                fail("Expected IllegalArgumentException for port $invalidPort")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            assertEquals(8080, repository.getConfig().port)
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
        assertEquals("proxy", repository.getConfig().username)
    }

    @Test
    fun rejectsUsernameWithColonOrControlCharacters() {
        val invalidUsernames = listOf(
            "user:name",
            ":leading",
            "trailing:",
            "user\rname",
            "user\nname",
            "user\u0000name",
            "user\tname",
            "user\u007Fname"
        )
        for (invalid in invalidUsernames) {
            try {
                repository.updateUsername(invalid)
                fail("Expected IllegalArgumentException for invalid username")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            assertEquals("proxy", repository.getConfig().username)
        }
    }

    @Test
    fun storesPasswordInEncryptedVaultNotInConfigJson() {
        val secret = "SuperSecretProxyPass!42"
        repository.setPassword(secret)

        assertTrue(repository.hasPassword())
        assertEquals(secret, repository.getPassword())

        repository.updatePort(3030)
        val configJson = configFile.readText(Charsets.UTF_8)
        assertFalse(configJson.contains(secret))
    }

    @Test
    fun rejectsBidirectionalPortCollisionBetweenSshServerAndHttpProxy() {
        var proxyRepoRef: ProxyConfigRepository? = null
        val sshRepo = ServerConfigRepository.inDirectory(
            filesDir = tempFolder.root,
            vault = vault,
            conflictingPortProvider = { proxyRepoRef?.getConfig()?.port }
        )
        val proxyRepo = ProxyConfigRepository.inDirectory(
            filesDir = tempFolder.root,
            vault = vault,
            conflictingPortProvider = { sshRepo.getConfig().port }
        )
        proxyRepoRef = proxyRepo

        // Proxy cannot take SSH's default port (2103)
        try {
            proxyRepo.updatePort(2103)
            fail("Expected IllegalArgumentException when proxy port collides with SSH port")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertEquals(3030, proxyRepo.getConfig().port)

        // SSH cannot take Proxy's default port (3030)
        try {
            sshRepo.updatePort(3030)
            fail("Expected IllegalArgumentException when SSH port collides with proxy port")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertEquals(2103, sshRepo.getConfig().port)

        // Updating Proxy to 8080 allows SSH to take 3030, and then Proxy cannot collide with 3030
        proxyRepo.updatePort(8080)
        sshRepo.updatePort(3030)
        assertEquals(8080, proxyRepo.getConfig().port)
        assertEquals(3030, sshRepo.getConfig().port)

        try {
            proxyRepo.updateConfig(proxyRepo.getConfig().copy(port = 3030))
            fail("Expected IllegalArgumentException when proxy updateConfig collides with SSH port")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertEquals(8080, proxyRepo.getConfig().port)
    }
}
