package com.fentanyl.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fentanyl.network.LocalIpObserver
import com.fentanyl.network.LocalIpState
import com.fentanyl.network.PublicIpResolver
import com.fentanyl.network.PublicIpState
import com.fentanyl.proxy.HttpProxyServerController
import com.fentanyl.proxy.ProxyConfig
import com.fentanyl.proxy.ProxyConfigRepository
import com.fentanyl.proxy.ProxyStatus
import com.fentanyl.server.ServerConfig
import com.fentanyl.server.ServerConfigRepository
import com.fentanyl.server.ServerStatus
import com.fentanyl.server.SshServerController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeUiState(
    val localIpState: LocalIpState = LocalIpState.Unavailable,
    val publicIpState: PublicIpState = PublicIpState.Loading,
    val serverStatus: ServerStatus = ServerStatus.Stopped,
    val configuredPort: Int = ServerConfigRepository.DEFAULT_PORT,
    val proxyStatus: ProxyStatus = ProxyStatus.Stopped,
    val configuredProxyPort: Int = ProxyConfigRepository.DEFAULT_PORT
)

/**
 * Combines [LocalIpObserver], [PublicIpResolver], SSH server status, and HTTP proxy status
 * into a single reactive [HomeUiState] stream for the startup Home screen.
 */
class HomeViewModel(
    localIpState: StateFlow<LocalIpState>,
    publicIpState: StateFlow<PublicIpState>,
    serverStatus: StateFlow<ServerStatus>,
    serverConfig: StateFlow<ServerConfig>,
    proxyStatus: StateFlow<ProxyStatus> = MutableStateFlow(ProxyStatus.Stopped),
    proxyConfig: StateFlow<ProxyConfig> = MutableStateFlow(ProxyConfig()),
    private val onStartLocalIpObserver: () -> Unit,
    private val onStopLocalIpObserver: () -> Unit,
    private val onRefreshLocalIps: () -> Unit = {},
    private val onRefreshPublicIp: suspend () -> PublicIpState,
    private val onStartServer: () -> Unit,
    private val onStopServer: () -> Unit,
    private val onStartProxy: () -> Unit = {},
    private val onStopProxy: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    val uiState: StateFlow<HomeUiState> = combine(
        combine(localIpState, publicIpState) { localIp, publicIp -> localIp to publicIp },
        combine(serverStatus, serverConfig) { status, config -> status to config },
        combine(proxyStatus, proxyConfig) { status, config -> status to config }
    ) { (localIp, publicIp), (sshStatus, sshConfig), (pStatus, pConfig) ->
        HomeUiState(
            localIpState = localIp,
            publicIpState = publicIp,
            serverStatus = sshStatus,
            configuredPort = sshConfig.port,
            proxyStatus = pStatus,
            configuredProxyPort = pConfig.port
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = HomeUiState(
            localIpState = localIpState.value,
            publicIpState = publicIpState.value,
            serverStatus = serverStatus.value,
            configuredPort = serverConfig.value.port,
            proxyStatus = proxyStatus.value,
            configuredProxyPort = proxyConfig.value.port
        )
    )

    init {
        onStartLocalIpObserver()
        refreshPublicIp()
    }

    fun refreshLocalIps() {
        viewModelScope.launch(ioDispatcher) {
            onRefreshLocalIps()
        }
    }

    fun refreshPublicIp() {
        viewModelScope.launch(ioDispatcher) {
            onRefreshPublicIp()
        }
    }

    fun startServer() {
        onStartServer()
    }

    fun stopServer() {
        onStopServer()
    }

    fun toggleServer() {
        when (uiState.value.serverStatus) {
            is ServerStatus.Running, ServerStatus.Starting -> onStopServer()
            ServerStatus.Stopped, is ServerStatus.Error -> onStartServer()
        }
    }

    fun startProxy() {
        onStartProxy()
    }

    fun stopProxy() {
        onStopProxy()
    }

    fun toggleProxy() {
        when (uiState.value.proxyStatus) {
            is ProxyStatus.Running, ProxyStatus.Starting -> onStopProxy()
            ProxyStatus.Stopped, is ProxyStatus.Error -> onStartProxy()
        }
    }

    override fun onCleared() {
        onStopLocalIpObserver()
        super.onCleared()
    }

    class Factory(
        private val localIpObserver: LocalIpObserver,
        private val publicIpResolver: PublicIpResolver,
        private val sshServerController: SshServerController,
        private val serverConfigRepository: ServerConfigRepository,
        private val httpProxyServerController: HttpProxyServerController,
        private val proxyConfigRepository: ProxyConfigRepository,
        private val onStartServer: () -> Unit,
        private val onStopServer: () -> Unit,
        private val onStartProxy: () -> Unit,
        private val onStopProxy: () -> Unit
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return HomeViewModel(
                localIpState = localIpObserver.state,
                publicIpState = publicIpResolver.state,
                serverStatus = sshServerController.status,
                serverConfig = serverConfigRepository.config,
                proxyStatus = httpProxyServerController.status,
                proxyConfig = proxyConfigRepository.config,
                onStartLocalIpObserver = { localIpObserver.start() },
                onStopLocalIpObserver = { localIpObserver.stop() },
                onRefreshLocalIps = { localIpObserver.refresh() },
                onRefreshPublicIp = { publicIpResolver.refresh() },
                onStartServer = onStartServer,
                onStopServer = onStopServer,
                onStartProxy = onStartProxy,
                onStopProxy = onStopProxy
            ) as T
        }
    }
}
