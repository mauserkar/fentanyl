package com.fentanyl.ui.keys

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fentanyl.security.AuthorizedPublicKey
import com.fentanyl.security.KeyAlgorithm
import com.fentanyl.security.SshKeyManager
import com.fentanyl.security.StoredPrivateKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class KeysUiState(
    val privateKeys: List<StoredPrivateKey> = emptyList(),
    val authorizedKeys: List<AuthorizedPublicKey> = emptyList(),
    val isBusy: Boolean = false,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null
)

class KeysViewModel(
    private val keyManager: SshKeyManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(KeysUiState())
    val uiState: StateFlow<KeysUiState> = _uiState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                loadKeysState()
            }
            _uiState.update {
                it.copy(
                    privateKeys = loaded.privateKeys,
                    authorizedKeys = loaded.authorizedKeys
                )
            }
        }
    }

    fun generateKeyPair(name: String, algorithm: KeyAlgorithm) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, feedbackMessage = null, errorMessage = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val generated = keyManager.generateKeyPair(name, algorithm)
                    generated to keyManager.listPrivateKeys()
                }
            }
            result.fold(
                onSuccess = { (generated, updatedKeys) ->
                    _uiState.update {
                        it.copy(
                            privateKeys = updatedKeys,
                            isBusy = false,
                            feedbackMessage = "Generated ${generated.algorithm.name} key '${generated.name}'"
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            errorMessage = error.message ?: "Failed to generate key pair"
                        )
                    }
                }
            )
        }
    }

    fun importPrivateKey(name: String, privateKeyPem: String, passphrase: String?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, feedbackMessage = null, errorMessage = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val imported = keyManager.importPrivateKey(
                        name = name,
                        privateKeyPem = privateKeyPem,
                        passphrase = passphrase?.takeIf { it.isNotEmpty() }
                    )
                    imported to keyManager.listPrivateKeys()
                }
            }
            result.fold(
                onSuccess = { (imported, updatedKeys) ->
                    _uiState.update {
                        it.copy(
                            privateKeys = updatedKeys,
                            isBusy = false,
                            feedbackMessage = "Imported ${imported.algorithm.name} private key '${imported.name}'"
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            errorMessage = error.message ?: "Failed to import private key"
                        )
                    }
                }
            )
        }
    }

    fun importAuthorizedPublicKey(openSshPublicKey: String, label: String?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, feedbackMessage = null, errorMessage = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val imported = keyManager.importAuthorizedPublicKey(
                        openSshPublicKey = openSshPublicKey,
                        label = label?.takeIf { it.isNotBlank() }
                    )
                    imported to keyManager.listAuthorizedPublicKeys()
                }
            }
            result.fold(
                onSuccess = { (imported, updatedKeys) ->
                    _uiState.update {
                        it.copy(
                            authorizedKeys = updatedKeys,
                            isBusy = false,
                            feedbackMessage = "Authorized key '${imported.label}' added"
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            errorMessage = error.message ?: "Failed to import authorized public key"
                        )
                    }
                }
            )
        }
    }

    fun deletePrivateKey(id: String) {
        viewModelScope.launch {
            val updatedKeys = withContext(Dispatchers.IO) {
                keyManager.deletePrivateKey(id)
                keyManager.listPrivateKeys()
            }
            _uiState.update {
                it.copy(
                    privateKeys = updatedKeys,
                    feedbackMessage = "Private key deleted",
                    errorMessage = null
                )
            }
        }
    }

    fun deleteAuthorizedPublicKey(id: String) {
        viewModelScope.launch {
            val updatedKeys = withContext(Dispatchers.IO) {
                keyManager.deleteAuthorizedPublicKey(id)
                keyManager.listAuthorizedPublicKeys()
            }
            _uiState.update {
                it.copy(
                    authorizedKeys = updatedKeys,
                    feedbackMessage = "Authorized key deleted",
                    errorMessage = null
                )
            }
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(feedbackMessage = null, errorMessage = null) }
    }

    private fun loadKeysState(): KeysUiState = KeysUiState(
        privateKeys = keyManager.listPrivateKeys(),
        authorizedKeys = keyManager.listAuthorizedPublicKeys()
    )

    class Factory(
        private val keyManager: SshKeyManager
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return KeysViewModel(keyManager) as T
        }
    }
}
