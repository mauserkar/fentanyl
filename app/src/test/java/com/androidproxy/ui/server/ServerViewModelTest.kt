package com.fentanyl.ui.server

import com.fentanyl.network.LocalIpEntry
import com.fentanyl.network.LocalIpState
import com.fentanyl.proxy.HttpProxyServerController
import com.fentanyl.proxy.ProxyConfigRepository
import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import com.fentanyl.server.ServerConfigRepository
import com.fentanyl.server.ServerHostKeyProvider
import com.fentanyl.server.SshServerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ServerViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var vault: EncryptedVault
    private lateinit var sshConfigRepository: ServerConfigRepository
    private lateinit var proxyConfigRepository: ProxyConfigRepository
    private lateinit var sshController: SshServerController
    private lateinit var proxyController: HttpProxyServerController

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        sshConfigRepository = ServerConfigRepository.inDirectory(
            filesDir = tempFolder.root,
            vault = vault,
            conflictingPortProvider = { proxyConfigRepository.getConfig().port }
        )
        proxyConfigRepository = ProxyConfigRepository.inDirectory(
            filesDir = tempFolder.root,
            vault = vault,
            conflictingPortProvider = { sshConfigRepository.getConfig().port }
        )
        val hostKeyProvider = ServerHostKeyProvider.inDirectory(tempFolder.root, crypto)
        val keyManager = SshKeyManager(vault)
        sshController = SshServerController(
            configRepository = sshConfigRepository,
            hostKeyProvider = hostKeyProvider,
            keyManager = keyManager,
            workingDir = tempFolder.root
        )
        proxyController = HttpProxyServerController(proxyConfigRepository)
    }

    @After
    fun tearDown() {
        sshController.stop()
        proxyController.stop()
        Dispatchers.resetMain()
    }

    @Test
    fun loadsDefaultPortsAndValidatesRangeAndBidirectionalPortCollision() = runTest(testDispatcher) {
        val localIpFlow = MutableStateFlow<LocalIpState>(
            LocalIpState.Available(
                listOf(
                    LocalIpEntry("192.168.1.99", "Wi-Fi", "wlan0", isVpn = false),
                    LocalIpEntry("10.8.0.4", "VPN", "tun0", isVpn = true)
                )
            )
        )
        val viewModel = ServerViewModel(
            configRepository = sshConfigRepository,
            serverController = sshController,
            proxyConfigRepository = proxyConfigRepository,
            proxyController = proxyController,
            localIpState = localIpFlow,
            onStartServer = {},
            onStopServer = {},
            onStartProxy = {},
            onStopProxy = {},
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()

        assertEquals("2103", viewModel.uiState.value.portInput)
        assertEquals("3030", viewModel.uiState.value.proxyPortInput)
        assertFalse(viewModel.uiState.value.proxyAuthEnabled)
        assertEquals("192.168.1.99", viewModel.uiState.value.localIpAddress)

        // Privileged port rejected
        viewModel.onProxyPortInputChanged("80")
        assertNotNull(viewModel.uiState.value.proxyPortError)

        // Port > 65535 rejected
        viewModel.onProxyPortInputChanged("70000")
        assertNotNull(viewModel.uiState.value.proxyPortError)

        // Proxy port colliding with SSH port flags both
        viewModel.onProxyPortInputChanged("2103")
        assertNotNull(viewModel.uiState.value.proxyPortError)
        assertNotNull(viewModel.uiState.value.portError)

        // Resolving proxy port clears both errors
        viewModel.onProxyPortInputChanged("8080")
        assertNull(viewModel.uiState.value.proxyPortError)
        assertNull(viewModel.uiState.value.portError)

        // SSH port colliding with proxy port flags both
        viewModel.onPortInputChanged("8080")
        assertNotNull(viewModel.uiState.value.portError)
        assertNotNull(viewModel.uiState.value.proxyPortError)
    }

    @Test
    fun saveProxySettingsPersistsConfigAndRedactsPasswordsInToString() = runTest(testDispatcher) {
        val viewModel = ServerViewModel(
            configRepository = sshConfigRepository,
            serverController = sshController,
            proxyConfigRepository = proxyConfigRepository,
            proxyController = proxyController,
            onStartServer = {},
            onStopServer = {},
            onStartProxy = {},
            onStopProxy = {},
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()

        viewModel.onPasswordInputChanged("ssh-super-secret")
        viewModel.onProxyPortInputChanged("8888")
        viewModel.onProxyUsernameInputChanged("proxyuser")
        viewModel.onProxyPasswordInputChanged("proxy-super-secret")
        viewModel.setProxyAuthEnabled(true)

        val serialized = viewModel.uiState.value.toString()
        assertFalse("SSH password must be redacted", serialized.contains("ssh-super-secret"))
        assertFalse("Proxy password must be redacted", serialized.contains("proxy-super-secret"))
        assertTrue(serialized.contains("passwordInput=[REDACTED]"))
        assertTrue(serialized.contains("proxyPasswordInput=[REDACTED]"))

        viewModel.saveProxySettings()
        advanceUntilIdle()

        assertEquals(8888, proxyConfigRepository.getConfig().port)
        assertEquals("proxyuser", proxyConfigRepository.getConfig().username)
        assertTrue(proxyConfigRepository.getConfig().authEnabled)
        assertEquals("proxy-super-secret", proxyConfigRepository.getPassword())
        assertTrue(viewModel.uiState.value.hasSavedProxyPassword)
        assertEquals("", viewModel.uiState.value.proxyPasswordInput)
        assertEquals("Proxy settings saved", viewModel.uiState.value.proxyFeedbackMessage)
    }

    @Test
    fun startAndStopCallbacksInvokeExpectedHandlers() = runTest(testDispatcher) {
        var sshStarts = 0
        var sshStops = 0
        var proxyStarts = 0
        var proxyStops = 0

        val viewModel = ServerViewModel(
            configRepository = sshConfigRepository,
            serverController = sshController,
            proxyConfigRepository = proxyConfigRepository,
            proxyController = proxyController,
            onStartServer = { sshStarts++ },
            onStopServer = { sshStops++ },
            onStartProxy = { proxyStarts++ },
            onStopProxy = { proxyStops++ },
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()

        viewModel.startServer()
        viewModel.stopServer()
        viewModel.startProxy()
        viewModel.stopProxy()

        assertEquals(1, sshStarts)
        assertEquals(1, sshStops)
        assertEquals(1, proxyStarts)
        assertEquals(1, proxyStops)
    }
}
