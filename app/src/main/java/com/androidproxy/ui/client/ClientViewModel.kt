package com.fentanyl.ui.client

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fentanyl.client.ClientSessionState
import com.fentanyl.client.ConnectionProfile
import com.fentanyl.client.HostKeyMismatch
import com.fentanyl.client.HostKeyPrompt
import com.fentanyl.client.ProfileRepository
import com.fentanyl.client.SshClientSessionManager
import com.fentanyl.security.SshKeyManager
import com.fentanyl.security.StoredPrivateKey
import com.fentanyl.terminal.TerminalBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ClientViewModel(
    private val profileRepository: ProfileRepository,
    private val sessionManager: SshClientSessionManager,
    private val keyManager: SshKeyManager
) : ViewModel() {

    val profiles: StateFlow<List<ConnectionProfile>> = profileRepository.profiles
    val sessionState: StateFlow<ClientSessionState> = sessionManager.state
    val pendingHostKeyPrompt: StateFlow<HostKeyPrompt?> = sessionManager.pendingHostKeyPrompt
    val hostKeyMismatch: StateFlow<HostKeyMismatch?> = sessionManager.hostKeyMismatch
    val terminalBuffer: TerminalBuffer = sessionManager.terminalBuffer

    private val _privateKeys = MutableStateFlow(keyManager.listPrivateKeys())
    val privateKeys: StateFlow<List<StoredPrivateKey>> = _privateKeys.asStateFlow()

    fun refreshPrivateKeys() {
        _privateKeys.value = keyManager.listPrivateKeys()
    }

    fun hasProfilePassword(profileId: String): Boolean =
        profileRepository.hasProfilePassword(profileId)

    fun saveProfile(
        profile: ConnectionProfile,
        password: String? = null,
        updatePassword: Boolean = password != null
    ): Result<ConnectionProfile> = runCatching {
        profileRepository.saveProfile(profile, password, updatePassword)
    }

    fun deleteProfile(id: String) {
        profileRepository.deleteProfile(id)
    }

    fun connect(profile: ConnectionProfile) {
        viewModelScope.launch {
            sessionManager.connect(profile)
        }
    }

    fun disconnect() {
        sessionManager.disconnect()
    }

    fun respondToHostKeyPrompt(accept: Boolean) {
        sessionManager.respondToHostKeyPrompt(accept)
    }

    fun dismissHostKeyMismatch() {
        sessionManager.dismissHostKeyMismatch()
    }

    fun sendInput(text: String) {
        sessionManager.sendInput(text)
    }

    fun sendWindowChange(cols: Int, rows: Int) {
        sessionManager.sendWindowChange(cols, rows)
    }

    class Factory(
        private val profileRepository: ProfileRepository,
        private val sessionManager: SshClientSessionManager,
        private val keyManager: SshKeyManager
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ClientViewModel(
                profileRepository = profileRepository,
                sessionManager = sessionManager,
                keyManager = keyManager
            ) as T
        }
    }
}
