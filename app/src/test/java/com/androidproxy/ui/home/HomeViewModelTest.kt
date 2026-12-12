package com.fentanyl.ui.home

import com.fentanyl.network.LocalIpEntry
import com.fentanyl.network.LocalIpState
import com.fentanyl.network.PublicIpState
import com.fentanyl.proxy.ProxyConfig
import com.fentanyl.proxy.ProxyStatus
import com.fentanyl.server.ServerConfig
import com.fentanyl.server.ServerStatus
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun startupStartsLocalIpObserverAndTriggersInitialPublicIpLookup() = runTest(testDispatcher) {
        val localIpFlow = MutableStateFlow<LocalIpState>(LocalIpState.Unavailable)
        val publicIpFlow = MutableStateFlow<PublicIpState>(PublicIpState.Loading)
        val serverStatusFlow = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
        val serverConfigFlow = MutableStateFlow(ServerConfig(port = 2103))

        var observerStarted = false
        var refreshCount = 0

        val viewModel = HomeViewModel(
            localIpState = localIpFlow,
            publicIpState = publicIpFlow,
            serverStatus = serverStatusFlow,
            serverConfig = serverConfigFlow,
            onStartLocalIpObserver = {
                observerStarted = true
                localIpFlow.value = LocalIpState.Available(
                    listOf(LocalIpEntry("192.168.1.42", "Wi-Fi", "wlan0", isVpn = false))
                )
            },
            onStopLocalIpObserver = {},
            onRefreshPublicIp = {
                refreshCount++
                val next = PublicIpState.Available("203.0.113.10")
                publicIpFlow.value = next
                next
            },
            onStartServer = {},
            onStopServer = {},
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()

        assertTrue(observerStarted)
        assertEquals(1, refreshCount)
        assertEquals(
            LocalIpState.Available(
                listOf(LocalIpEntry("192.168.1.42", "Wi-Fi", "wlan0", isVpn = false))
            ),
            viewModel.uiState.value.localIpState
        )
        assertEquals(PublicIpState.Available("203.0.113.10"), viewModel.uiState.value.publicIpState)
        assertEquals(2103, viewModel.uiState.value.configuredPort)
        assertEquals(ServerStatus.Stopped, viewModel.uiState.value.serverStatus)
    }

    @Test
    fun manualRefreshUpdatesPublicIpState() = runTest(testDispatcher) {
        val localIpFlow = MutableStateFlow<LocalIpState>(
            LocalIpState.Available(listOf(LocalIpEntry("10.0.0.5", "Wi-Fi", "wlan0")))
        )
        val publicIpFlow = MutableStateFlow<PublicIpState>(PublicIpState.Loading)
        val serverStatusFlow = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
        val serverConfigFlow = MutableStateFlow(ServerConfig())

        var calls = 0
        val viewModel = HomeViewModel(
            localIpState = localIpFlow,
            publicIpState = publicIpFlow,
            serverStatus = serverStatusFlow,
            serverConfig = serverConfigFlow,
            onStartLocalIpObserver = {},
            onStopLocalIpObserver = {},
            onRefreshPublicIp = {
                calls++
                val state = if (calls == 1) {
                    PublicIpState.Offline
                } else {
                    PublicIpState.Available("198.51.100.7")
                }
                publicIpFlow.value = state
                state
            },
            onStartServer = {},
            onStopServer = {},
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()
        assertEquals(PublicIpState.Offline, viewModel.uiState.value.publicIpState)

        viewModel.refreshPublicIp()
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(PublicIpState.Available("198.51.100.7"), viewModel.uiState.value.publicIpState)
    }

    @Test
    fun toggleServerStartsAndStopsAndReflectsStatusTransitions() = runTest(testDispatcher) {
        val localIpFlow = MutableStateFlow<LocalIpState>(LocalIpState.Unavailable)
        val publicIpFlow = MutableStateFlow<PublicIpState>(PublicIpState.Unavailable)
        val serverStatusFlow = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
        val serverConfigFlow = MutableStateFlow(ServerConfig(port = 2222))

        var startCalls = 0
        var stopCalls = 0

        val viewModel = HomeViewModel(
            localIpState = localIpFlow,
            publicIpState = publicIpFlow,
            serverStatus = serverStatusFlow,
            serverConfig = serverConfigFlow,
            onStartLocalIpObserver = {},
            onStopLocalIpObserver = {},
            onRefreshPublicIp = { PublicIpState.Unavailable },
            onStartServer = {
                startCalls++
                serverStatusFlow.value = ServerStatus.Running(2222, "SHA256:test")
            },
            onStopServer = {
                stopCalls++
                serverStatusFlow.value = ServerStatus.Stopped
            },
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()
        assertEquals(ServerStatus.Stopped, viewModel.uiState.value.serverStatus)

        viewModel.toggleServer()
        advanceUntilIdle()
        assertEquals(1, startCalls)
        assertEquals(0, stopCalls)
        assertTrue(viewModel.uiState.value.serverStatus is ServerStatus.Running)

        viewModel.toggleServer()
        advanceUntilIdle()
        assertEquals(1, startCalls)
        assertEquals(1, stopCalls)
        assertEquals(ServerStatus.Stopped, viewModel.uiState.value.serverStatus)
    }

    @Test
    fun proxyStartAndStopOperateIndependentlyFromSshServer() = runTest(testDispatcher) {
        val localIpFlow = MutableStateFlow<LocalIpState>(
            LocalIpState.Available(listOf(LocalIpEntry("192.168.1.50", "Wi-Fi", "wlan0")))
        )
        val publicIpFlow = MutableStateFlow<PublicIpState>(PublicIpState.Available("203.0.113.20"))
        val serverStatusFlow = MutableStateFlow<ServerStatus>(ServerStatus.Running(2103, "SHA256:test"))
        val serverConfigFlow = MutableStateFlow(ServerConfig(port = 2103))
        val proxyStatusFlow = MutableStateFlow<ProxyStatus>(ProxyStatus.Stopped)
        val proxyConfigFlow = MutableStateFlow(ProxyConfig(port = 3030))

        var sshStartCalls = 0
        var sshStopCalls = 0
        var proxyStartCalls = 0
        var proxyStopCalls = 0

        val viewModel = HomeViewModel(
            localIpState = localIpFlow,
            publicIpState = publicIpFlow,
            serverStatus = serverStatusFlow,
            serverConfig = serverConfigFlow,
            proxyStatus = proxyStatusFlow,
            proxyConfig = proxyConfigFlow,
            onStartLocalIpObserver = {},
            onStopLocalIpObserver = {},
            onRefreshPublicIp = { PublicIpState.Available("203.0.113.20") },
            onStartServer = { sshStartCalls++ },
            onStopServer = { sshStopCalls++ },
            onStartProxy = {
                proxyStartCalls++
                proxyStatusFlow.value = ProxyStatus.Running(3030)
            },
            onStopProxy = {
                proxyStopCalls++
                proxyStatusFlow.value = ProxyStatus.Stopped
            },
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()
        assertEquals(3030, viewModel.uiState.value.configuredProxyPort)
        assertEquals(ProxyStatus.Stopped, viewModel.uiState.value.proxyStatus)
        assertTrue(viewModel.uiState.value.serverStatus is ServerStatus.Running)

        viewModel.startProxy()
        advanceUntilIdle()
        assertEquals(1, proxyStartCalls)
        assertEquals(0, proxyStopCalls)
        assertEquals(ProxyStatus.Running(3030), viewModel.uiState.value.proxyStatus)
        assertTrue(viewModel.uiState.value.serverStatus is ServerStatus.Running)

        proxyConfigFlow.value = ProxyConfig(port = 8080)
        advanceUntilIdle()
        assertEquals(8080, viewModel.uiState.value.configuredProxyPort)

        viewModel.stopProxy()
        advanceUntilIdle()
        assertEquals(1, proxyStartCalls)
        assertEquals(1, proxyStopCalls)
        assertEquals(ProxyStatus.Stopped, viewModel.uiState.value.proxyStatus)
        assertEquals(0, sshStartCalls)
        assertEquals(0, sshStopCalls)
        assertTrue(viewModel.uiState.value.serverStatus is ServerStatus.Running)
    }

    @Test
    fun manualRefreshLocalIpsInvokesCallbackAndUpdatesState() = runTest(testDispatcher) {
        val localIpFlow = MutableStateFlow<LocalIpState>(LocalIpState.Unavailable)
        val publicIpFlow = MutableStateFlow<PublicIpState>(PublicIpState.Available("203.0.113.10"))
        val serverStatusFlow = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
        val serverConfigFlow = MutableStateFlow(ServerConfig())

        var localRefreshCalls = 0
        val updatedState = LocalIpState.Available(
            listOf(
                LocalIpEntry("192.168.1.42", "Wi-Fi", "wlan0", isVpn = false),
                LocalIpEntry("10.8.0.2", "VPN", "tun0", isVpn = true)
            )
        )

        val viewModel = HomeViewModel(
            localIpState = localIpFlow,
            publicIpState = publicIpFlow,
            serverStatus = serverStatusFlow,
            serverConfig = serverConfigFlow,
            onStartLocalIpObserver = {},
            onStopLocalIpObserver = {},
            onRefreshLocalIps = {
                localRefreshCalls++
                localIpFlow.value = updatedState
            },
            onRefreshPublicIp = { PublicIpState.Available("203.0.113.10") },
            onStartServer = {},
            onStopServer = {},
            ioDispatcher = testDispatcher
        )

        advanceUntilIdle()
        assertEquals(0, localRefreshCalls)
        assertEquals(LocalIpState.Unavailable, viewModel.uiState.value.localIpState)

        viewModel.refreshLocalIps()
        advanceUntilIdle()
        assertEquals(1, localRefreshCalls)
        assertEquals(updatedState, viewModel.uiState.value.localIpState)
    }
}
