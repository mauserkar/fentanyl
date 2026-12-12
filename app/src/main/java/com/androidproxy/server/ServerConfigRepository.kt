package com.fentanyl.server

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.JsonCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class ServerConfig(
    val port: Int = ServerConfigRepository.DEFAULT_PORT,
    val username: String = ServerConfigRepository.DEFAULT_USERNAME,
    val passwordAuthEnabled: Boolean = true,
    val publicKeyAuthEnabled: Boolean = true,
    val directTcpipForwardingEnabled: Boolean = true
)

/**
 * Persists non-secret SSH server configuration in app-private JSON storage and stores
 * the server login password encrypted in [EncryptedVault].
 */
class ServerConfigRepository(
    private val configFile: File,
    private val vault: EncryptedVault,
    private val conflictingPortProvider: () -> Int? = { null }
) {
    private val lock = Any()
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<ServerConfig> = _config.asStateFlow()

    fun getConfig(): ServerConfig = _config.value

    fun updateConfig(newConfig: ServerConfig) = synchronized(lock) {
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

    fun setPasswordAuthEnabled(enabled: Boolean) = synchronized(lock) {
        updateConfig(_config.value.copy(passwordAuthEnabled = enabled))
    }

    fun setPublicKeyAuthEnabled(enabled: Boolean) = synchronized(lock) {
        updateConfig(_config.value.copy(publicKeyAuthEnabled = enabled))
    }

    fun setDirectTcpipForwardingEnabled(enabled: Boolean) = synchronized(lock) {
        updateConfig(_config.value.copy(directTcpipForwardingEnabled = enabled))
    }

    fun getPassword(): String? = vault.getServerPassword()

    fun setPassword(password: String?) {
        vault.setServerPassword(password)
    }

    fun hasPassword(): Boolean = !vault.getServerPassword().isNullOrEmpty()

    private fun validatePortWithConflictCheck(port: Int) {
        validatePort(port)
        val conflictingPort = conflictingPortProvider()
        if (conflictingPort != null && port == conflictingPort) {
            throw IllegalArgumentException(
                "SSH server port $port conflicts with another configured service port"
            )
        }
    }

    private fun loadConfig(): ServerConfig {
        if (!configFile.exists()) return ServerConfig()
        return try {
            val map = JsonCodec.decodeObject(configFile.readText(Charsets.UTF_8))
            val port = (map["port"] as? Number)?.toInt() ?: DEFAULT_PORT
            val validPort = if (port in MIN_PORT..MAX_PORT) port else DEFAULT_PORT
            val username = (map["username"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_USERNAME
            ServerConfig(
                port = validPort,
                username = username,
                passwordAuthEnabled = (map["passwordAuthEnabled"] as? Boolean) ?: true,
                publicKeyAuthEnabled = (map["publicKeyAuthEnabled"] as? Boolean) ?: true,
                directTcpipForwardingEnabled = (map["directTcpipForwardingEnabled"] as? Boolean) ?: true
            )
        } catch (_: Exception) {
            ServerConfig()
        }
    }

    private fun saveConfig(config: ServerConfig) {
        val parent = configFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val payload = JsonCodec.encode(
            linkedMapOf(
                "port" to config.port,
                "username" to config.username,
                "passwordAuthEnabled" to config.passwordAuthEnabled,
                "publicKeyAuthEnabled" to config.publicKeyAuthEnabled,
                "directTcpipForwardingEnabled" to config.directTcpipForwardingEnabled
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
        const val CONFIG_FILENAME = "server_config.json"
        const val DEFAULT_PORT = 2103
        const val MIN_PORT = 1025
        const val MAX_PORT = 65535
        const val DEFAULT_USERNAME = "android"

        fun inDirectory(
            filesDir: File,
            vault: EncryptedVault,
            conflictingPortProvider: () -> Int? = { null }
        ): ServerConfigRepository =
            ServerConfigRepository(File(filesDir, CONFIG_FILENAME), vault, conflictingPortProvider)

        fun validatePort(port: Int) {
            if (port !in MIN_PORT..MAX_PORT) {
                throw IllegalArgumentException(
                    "SSH server port must be in range $MIN_PORT..$MAX_PORT, got $port"
                )
            }
        }

        fun validateUsername(username: String): String {
            val trimmed = username.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("SSH server username must not be blank")
            }
            return trimmed
        }
    }
}
