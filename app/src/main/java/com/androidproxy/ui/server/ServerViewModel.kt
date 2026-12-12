package com.fentanyl.ui.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fentanyl.network.LocalIpObserver
import com.fentanyl.network.LocalIpState
import com.fentanyl.proxy.HttpProxyServerController
import com.fentanyl.proxy.ProxyConfigRepository
import com.fentanyl.proxy.ProxyStatus
import com.fentanyl.server.ServerConfigRepository
import com.fentanyl.server.ServerStatus
import com.fentanyl.server.SshServerController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ServerUiState(
    val portInput: String = ServerConfigRepository.DEFAULT_PORT.toString(),
    val portError: String? = null,
    val usernameInput: String = ServerConfigRepository.DEFAULT_USERNAME,
    val usernameError: String? = null,
    val passwordInput: String = "",
    val hasSavedPassword: Boolean = false,
    val passwordAuthEnabled: Boolean = true,
    val publicKeyAuthEnabled: Boolean = true,
    val directTcpipForwardingEnabled: Boolean = true,
    val hostKeyFingerprint: String = "",
    val serverStatus: ServerStatus = ServerStatus.Stopped,
    val feedbackMessage: String? = null,
    val proxyPortInput: String = ProxyConfigRepository.DEFAULT_PORT.toString(),
    val proxyPortError: String? = null,
    val proxyUsernameInput: String = ProxyConfigRepository.DEFAULT_USERNAME,
    val proxyUsernameError: String? = null,
    val proxyPasswordInput: String = "",
    val hasSavedProxyPassword: Boolean = false,
    val proxyAuthEnabled: Boolean = false,
    val proxyStatus: ProxyStatus = ProxyStatus.Stopped,
    val proxyFeedbackMessage: String? = null,
    val localIpAddress: String? = null
) {
    override fun toString(): String =
        "ServerUiState(portInput=$portInput, portError=$portError, usernameInput=$usernameInput, " +
            "usernameError=$usernameError, passwordInput=[REDACTED], hasSavedPassword=$hasSavedPassword, " +
            "passwordAuthEnabled=$passwordAuthEnabled, publicKeyAuthEnabled=$publicKeyAuthEnabled, " +
            "directTcpipForwardingEnabled=$directTcpipForwardingEnabled, " +
            "hostKeyFingerprint=$hostKeyFingerprint, serverStatus=$serverStatus, " +
            "feedbackMessage=$feedbackMessage, proxyPortInput=$proxyPortInput, " +
            "proxyPortError=$proxyPortError, proxyUsernameInput=$proxyUsernameInput, " +
            "proxyUsernameError=$proxyUsernameError, proxyPasswordInput=[REDACTED], " +
            "hasSavedProxyPassword=$hasSavedProxyPassword, proxyAuthEnabled=$proxyAuthEnabled, " +
            "proxyStatus=$proxyStatus, proxyFeedbackMessage=$proxyFeedbackMessage, " +
            "localIpAddress=$localIpAddress)"
}

class ServerViewModel(
    private val configRepository: ServerConfigRepository,
    private val serverController: SshServerController,
    private val proxyConfigRepository: ProxyConfigRepository,
    private val proxyController: HttpProxyServerController,
    private val localIpState: StateFlow<LocalIpState> = MutableStateFlow(LocalIpState.Unavailable),
    private val onStartServer: () -> Unit,
    private val onStopServer: () -> Unit,
    private val onStartProxy: () -> Unit = {},
    private val onStopProxy: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ServerUiState(
            serverStatus = serverController.status.value,
            proxyStatus = proxyController.status.value,
            localIpAddress = (localIpState.value as? LocalIpState.Available)?.ipAddress
        )
    )
    val uiState: StateFlow<ServerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            serverController.status.collect { status ->
                _uiState.update { it.copy(serverStatus = status) }
            }
        }
        viewModelScope.launch {
            proxyController.status.collect { status ->
                _uiState.update { it.copy(proxyStatus = status) }
            }
        }
        viewModelScope.launch {
            localIpState.collect { ipState ->
                val ip = (ipState as? LocalIpState.Available)?.ipAddress
                _uiState.update { it.copy(localIpAddress = ip) }
            }
        }
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) {
                loadInitialState()
            }
            _uiState.update { current ->
                loaded.copy(
                    serverStatus = current.serverStatus,
                    proxyStatus = current.proxyStatus,
                    localIpAddress = current.localIpAddress
                )
            }
        }
    }

    private fun loadInitialState(): ServerUiState {
        val config = configRepository.getConfig()
        val proxyConfig = proxyConfigRepository.getConfig()
        val fingerprint = try {
            serverController.getHostKeyFingerprint()
        } catch (_: Exception) {
            "Unavailable"
        }
        return ServerUiState(
            portInput = config.port.toString(),
            usernameInput = config.username,
            hasSavedPassword = configRepository.hasPassword(),
            passwordAuthEnabled = config.passwordAuthEnabled,
            publicKeyAuthEnabled = config.publicKeyAuthEnabled,
            directTcpipForwardingEnabled = config.directTcpipForwardingEnabled,
            hostKeyFingerprint = fingerprint,
            serverStatus = serverController.status.value,
            proxyPortInput = proxyConfig.port.toString(),
            proxyUsernameInput = proxyConfig.username,
            hasSavedProxyPassword = proxyConfigRepository.hasPassword(),
            proxyAuthEnabled = proxyConfig.authEnabled,
            proxyStatus = proxyController.status.value,
            localIpAddress = (localIpState.value as? LocalIpState.Available)?.ipAddress
        )
    }

    fun onPortInputChanged(value: String) {
        _uiState.update { current ->
            val sshError = validateSshPort(value, current.proxyPortInput)
            val proxyError = validateProxyPort(current.proxyPortInput, value)
            current.copy(
                portInput = value,
                portError = sshError,
                proxyPortError = proxyError,
                feedbackMessage = null
            )
        }
    }

    fun onUsernameInputChanged(value: String) {
        val error = if (value.isBlank()) "Username must not be blank" else null
        _uiState.update { it.copy(usernameInput = value, usernameError = error, feedbackMessage = null) }
    }

    fun onPasswordInputChanged(value: String) {
        _uiState.update { it.copy(passwordInput = value, feedbackMessage = null) }
    }

    fun setPasswordAuthEnabled(enabled: Boolean) {
        _uiState.update { it.copy(passwordAuthEnabled = enabled, feedbackMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            configRepository.setPasswordAuthEnabled(enabled)
        }
    }

    fun setPublicKeyAuthEnabled(enabled: Boolean) {
        _uiState.update { it.copy(publicKeyAuthEnabled = enabled, feedbackMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            configRepository.setPublicKeyAuthEnabled(enabled)
        }
    }

    fun setDirectTcpipForwardingEnabled(enabled: Boolean) {
        _uiState.update { it.copy(directTcpipForwardingEnabled = enabled, feedbackMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            configRepository.setDirectTcpipForwardingEnabled(enabled)
        }
    }

    fun saveSettings() {
        val state = _uiState.value
        val sshPortError = validateSshPort(state.portInput, state.proxyPortInput)
        if (sshPortError != null) {
            _uiState.update { it.copy(portError = sshPortError) }
            return
        }
        val parsedPort = state.portInput.trim().toInt()
        val trimmedUser = state.usernameInput.trim()
        if (trimmedUser.isEmpty()) {
            _uiState.update { it.copy(usernameError = "Username must not be blank") }
            return
        }

        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                runCatching {
                    val updatedConfig = configRepository.getConfig().copy(
                        port = parsedPort,
                        username = trimmedUser,
                        passwordAuthEnabled = state.passwordAuthEnabled,
                        publicKeyAuthEnabled = state.publicKeyAuthEnabled,
                        directTcpipForwardingEnabled = state.directTcpipForwardingEnabled
                    )
                    configRepository.updateConfig(updatedConfig)

                    if (state.passwordInput.isNotEmpty()) {
                        configRepository.setPassword(state.passwordInput)
                    }
                    configRepository.hasPassword()
                }
            }

            result.onSuccess { hasPassword ->
                _uiState.update { current ->
                    current.copy(
                        portInput = parsedPort.toString(),
                        portError = null,
                        proxyPortError = validateProxyPort(current.proxyPortInput, parsedPort.toString()),
                        usernameInput = trimmedUser,
                        usernameError = null,
                        passwordInput = "",
                        hasSavedPassword = hasPassword,
                        feedbackMessage = "Server settings saved"
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        portError = error.message ?: "Failed to save server settings",
                        feedbackMessage = null
                    )
                }
            }
        }
    }

    fun onProxyPortInputChanged(value: String) {
        _uiState.update { current ->
            val proxyError = validateProxyPort(value, current.portInput)
            val sshError = validateSshPort(current.portInput, value)
            current.copy(
                proxyPortInput = value,
                proxyPortError = proxyError,
                portError = sshError,
                proxyFeedbackMessage = null
            )
        }
    }

    fun onProxyUsernameInputChanged(value: String) {
        val error = validateProxyUsername(value)
        _uiState.update {
            it.copy(
                proxyUsernameInput = value,
                proxyUsernameError = error,
                proxyFeedbackMessage = null
            )
        }
    }

    fun onProxyPasswordInputChanged(value: String) {
        _uiState.update { it.copy(proxyPasswordInput = value, proxyFeedbackMessage = null) }
    }

    fun setProxyAuthEnabled(enabled: Boolean) {
        _uiState.update { it.copy(proxyAuthEnabled = enabled, proxyFeedbackMessage = null) }
        viewModelScope.launch(ioDispatcher) {
            proxyConfigRepository.setAuthEnabled(enabled)
        }
    }

    fun saveProxySettings() {
        val state = _uiState.value
        val proxyPortError = validateProxyPort(state.proxyPortInput, state.portInput)
        if (proxyPortError != null) {
            _uiState.update { it.copy(proxyPortError = proxyPortError) }
            return
        }
        val parsedPort = state.proxyPortInput.trim().toInt()
        val proxyUsernameError = validateProxyUsername(state.proxyUsernameInput)
        if (proxyUsernameError != null) {
            _uiState.update { it.copy(proxyUsernameError = proxyUsernameError) }
            return
        }
        val trimmedUser = state.proxyUsernameInput.trim()

        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                runCatching {
                    val updatedConfig = proxyConfigRepository.getConfig().copy(
                        port = parsedPort,
                        username = trimmedUser,
                        authEnabled = state.proxyAuthEnabled
                    )
                    proxyConfigRepository.updateConfig(updatedConfig)

                    if (state.proxyPasswordInput.isNotEmpty()) {
                        proxyConfigRepository.setPassword(state.proxyPasswordInput)
                    }
                    proxyConfigRepository.hasPassword()
                }
            }

            result.onSuccess { hasPassword ->
                _uiState.update { current ->
                    current.copy(
                        proxyPortInput = parsedPort.toString(),
                        proxyPortError = null,
                        portError = validateSshPort(current.portInput, parsedPort.toString()),
                        proxyUsernameInput = trimmedUser,
                        proxyUsernameError = null,
                        proxyPasswordInput = "",
                        hasSavedProxyPassword = hasPassword,
                        proxyFeedbackMessage = "Proxy settings saved"
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        proxyPortError = error.message ?: "Failed to save proxy settings",
                        proxyFeedbackMessage = null
                    )
                }
            }
        }
    }

    fun startServer() {
        onStartServer()
    }

    fun stopServer() {
        onStopServer()
    }

    fun startProxy() {
        onStartProxy()
    }

    fun stopProxy() {
        onStopProxy()
    }

    private fun validateSshPort(input: String, proxyPortInput: String): String? {
        val parsed = input.trim().toIntOrNull()
        val proxyPort = proxyPortInput.trim().toIntOrNull() ?: proxyConfigRepository.getConfig().port
        return when {
            input.isBlank() -> "Port is required"
            parsed == null -> "Port must be a valid integer"
            parsed !in ServerConfigRepository.MIN_PORT..ServerConfigRepository.MAX_PORT ->
                "Port must be between ${ServerConfigRepository.MIN_PORT} and ${ServerConfigRepository.MAX_PORT}"
            parsed == proxyPort -> "Port conflicts with HTTP proxy port ($proxyPort)"
            else -> null
        }
    }

    private fun validateProxyPort(input: String, sshPortInput: String): String? {
        val parsed = input.trim().toIntOrNull()
        val sshPort = sshPortInput.trim().toIntOrNull() ?: configRepository.getConfig().port
        return when {
            input.isBlank() -> "Port is required"
            parsed == null -> "Port must be a valid integer"
            parsed !in ProxyConfigRepository.MIN_PORT..ProxyConfigRepository.MAX_PORT ->
                "Port must be between ${ProxyConfigRepository.MIN_PORT} and ${ProxyConfigRepository.MAX_PORT}"
            parsed == sshPort -> "Port conflicts with SSH server port ($sshPort)"
            else -> null
        }
    }

    private fun validateProxyUsername(input: String): String? {
        val trimmed = input.trim()
        return when {
            trimmed.isEmpty() -> "Username must not be blank"
            trimmed.contains(':') -> "Username must not contain ':'"
            trimmed.any { it.code < 0x20 || it.code == 0x7F } -> "Username must not contain control characters"
            else -> null
        }
    }

    class Factory(
        private val configRepository: ServerConfigRepository,
        private val serverController: SshServerController,
        private val proxyConfigRepository: ProxyConfigRepository,
        private val proxyController: HttpProxyServerController,
        private val localIpObserver: LocalIpObserver,
        private val onStartServer: () -> Unit,
        private val onStopServer: () -> Unit,
        private val onStartProxy: () -> Unit,
        private val onStopProxy: () -> Unit
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ServerViewModel(
                configRepository = configRepository,
                serverController = serverController,
                proxyConfigRepository = proxyConfigRepository,
                proxyController = proxyController,
                localIpState = localIpObserver.state,
                onStartServer = onStartServer,
                onStopServer = onStopServer,
                onStartProxy = onStartProxy,
                onStopProxy = onStopProxy
            ) as T
        }
    }
}
