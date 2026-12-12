package com.fentanyl.proxy

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.JsonCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class ProxyConfig(
    val port: Int = ProxyConfigRepository.DEFAULT_PORT,
    val username: String = ProxyConfigRepository.DEFAULT_USERNAME,
    val authEnabled: Boolean = false
)

/**
 * Persists non-secret HTTP/HTTPS CONNECT proxy configuration in app-private JSON storage
 * (`proxy_config.json`) and stores the proxy Basic auth password encrypted in [EncryptedVault].
 */
class ProxyConfigRepository(
    private val configFile: File,
    private val vault: EncryptedVault,
    private val conflictingPortProvider: () -> Int? = { null }
) {
    private val lock = Any()
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<ProxyConfig> = _config.asStateFlow()

    fun getConfig(): ProxyConfig = _config.value

    fun updateConfig(newConfig: ProxyConfig) = synchronized(lock) {
        validatePortWithConflictCheck(newConfig.port)
        val trimmedUsername = validateUsername(newConfig.username)
        val normalized = newConfig.copy(username = trimmedUsername)
        saveConfig(normalized)
        _config.value = normalized
    }

    fun updatePort(port: Int) = synchronized(lock) {
        validatePortWithConflictCheck(port)
        updateConfig(_config.value.copy(port = port))
    }

    fun updateUsername(username: String) = synchronized(lock) {
        val trimmed = validateUsername(username)
        updateConfig(_config.value.copy(username = trimmed))
    }

    fun setAuthEnabled(enabled: Boolean) = synchronized(lock) {
        updateConfig(_config.value.copy(authEnabled = enabled))
    }

    fun getPassword(): String? = vault.getProxyPassword()

    fun setPassword(password: String?) {
        vault.setProxyPassword(password)
    }

    fun hasPassword(): Boolean = !vault.getProxyPassword().isNullOrEmpty()

    private fun validatePortWithConflictCheck(port: Int) {
        validatePort(port)
        val conflictingPort = conflictingPortProvider()
        if (conflictingPort != null && port == conflictingPort) {
            throw IllegalArgumentException(
                "HTTP proxy port $port conflicts with another configured service port"
            )
        }
    }

    private fun loadConfig(): ProxyConfig {
        if (!configFile.exists()) return ProxyConfig()
        return try {
            val map = JsonCodec.decodeObject(configFile.readText(Charsets.UTF_8))
            val port = (map["port"] as? Number)?.toInt() ?: DEFAULT_PORT
            val validPort = if (port in MIN_PORT..MAX_PORT) port else DEFAULT_PORT
            val username = (map["username"] as? String)
                ?.let { raw -> runCatching { validateUsername(raw) }.getOrNull() }
                ?: DEFAULT_USERNAME
            ProxyConfig(
                port = validPort,
                username = username,
                authEnabled = (map["authEnabled"] as? Boolean) ?: false
            )
        } catch (_: Exception) {
            ProxyConfig()
        }
    }

    private fun saveConfig(config: ProxyConfig) {
        val parent = configFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val payload = JsonCodec.encode(
            linkedMapOf(
                "port" to config.port,
                "username" to config.username,
                "authEnabled" to config.authEnabled
            )
        )
        val tmp = File(configFile.parentFile, "${configFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val CONFIG_FILENAME = "proxy_config.json"
        const val DEFAULT_PORT = 3030
        const val MIN_PORT = 1025
        const val MAX_PORT = 65535
        const val DEFAULT_USERNAME = "proxy"

        fun inDirectory(
            filesDir: File,
            vault: EncryptedVault,
            conflictingPortProvider: () -> Int? = { null }
        ): ProxyConfigRepository =
            ProxyConfigRepository(File(filesDir, CONFIG_FILENAME), vault, conflictingPortProvider)

        fun validatePort(port: Int) {
            if (port !in MIN_PORT..MAX_PORT) {
                throw IllegalArgumentException(
                    "HTTP proxy port must be in range $MIN_PORT..$MAX_PORT, got $port"
                )
            }
        }

        fun validateUsername(username: String): String {
            val trimmed = username.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("HTTP proxy username must not be blank")
            }
            if (trimmed.contains(':')) {
                throw IllegalArgumentException("HTTP proxy username must not contain ':'")
            }
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
                throw IllegalArgumentException("HTTP proxy username must not contain control characters")
            }
            return trimmed
        }
    }
}
