package com.fentanyl.client

import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.JsonCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

enum class ClientAuthMethod {
    PASSWORD,
    PUBLIC_KEY,
    PASSWORD_AND_KEY;

    companion object {
        fun fromName(name: String): ClientAuthMethod =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: PASSWORD
    }
}

enum class TunnelType(val cliFlag: String) {
    LOCAL("-L"),
    REMOTE("-R"),
    DYNAMIC("-D");

    companion object {
        fun fromName(name: String): TunnelType =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unsupported tunnel type: $name")
    }
}

/**
 * Outbound SSH port-forwarding rule attached to a [ConnectionProfile].
 *
 * - [TunnelType.LOCAL] (`-L`): listens on `bindHost:localPort` locally and forwards to `targetHost:targetPort` via the remote SSH server.
 * - [TunnelType.REMOTE] (`-R`): listens on `bindHost:localPort` on the remote SSH server and forwards to `targetHost:targetPort` locally.
 * - [TunnelType.DYNAMIC] (`-D`): starts a local SOCKS4/SOCKS5 proxy on `bindHost:localPort`.
 */
data class TunnelRule(
    val id: String = UUID.randomUUID().toString(),
    val type: TunnelType,
    val bindHost: String = DEFAULT_BIND_HOST,
    val localPort: Int,
    val targetHost: String = "",
    val targetPort: Int = 0
) {
    fun formatSummary(): String = when (type) {
        TunnelType.LOCAL -> "-L $bindHost:$localPort -> $targetHost:$targetPort"
        TunnelType.REMOTE -> "-R $bindHost:$localPort -> $targetHost:$targetPort"
        TunnelType.DYNAMIC -> "-D $bindHost:$localPort (SOCKS5)"
    }

    companion object {
        const val DEFAULT_BIND_HOST = "127.0.0.1"
    }
}

data class ConnectionProfile(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val host: String,
    val port: Int = ProfileRepository.DEFAULT_SSH_PORT,
    val username: String,
    val authMethod: ClientAuthMethod = ClientAuthMethod.PASSWORD,
    val privateKeyId: String? = null,
    val tunnelRules: List<TunnelRule> = emptyList()
)

/**
 * Persists SSH client [ConnectionProfile] metadata in app-private JSON storage (`filesDir/profiles.json`)
 * and stores profile passwords encrypted in [EncryptedVault].
 */
class ProfileRepository(
    private val profilesFile: File,
    private val vault: EncryptedVault
) {
    private val lock = Any()
    private val _profiles = MutableStateFlow(loadProfiles())
    val profiles: StateFlow<List<ConnectionProfile>> = _profiles.asStateFlow()

    fun listProfiles(): List<ConnectionProfile> = _profiles.value

    fun getProfile(id: String): ConnectionProfile? =
        _profiles.value.firstOrNull { it.id == id }

    fun saveProfile(
        profile: ConnectionProfile,
        password: String? = null,
        updatePassword: Boolean = password != null
    ): ConnectionProfile = synchronized(lock) {
        val normalized = normalizeAndValidate(profile)
        val current = _profiles.value
        val existingIndex = current.indexOfFirst { it.id == normalized.id }
        val updated = if (existingIndex >= 0) {
            current.toMutableList().apply { set(existingIndex, normalized) }
        } else {
            current + normalized
        }

        persistProfiles(updated)
        if (updatePassword) {
            vault.setProfilePassword(normalized.id, password)
        }
        _profiles.value = updated
        normalized
    }

    fun deleteProfile(id: String): Boolean = synchronized(lock) {
        val current = _profiles.value
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) {
            return@synchronized false
        }
        persistProfiles(updated)
        vault.removeProfilePassword(id)
        _profiles.value = updated
        true
    }

    fun getProfilePassword(profileId: String): String? = vault.getProfilePassword(profileId)

    fun setProfilePassword(profileId: String, password: String?) {
        vault.setProfilePassword(profileId, password)
    }

    fun hasProfilePassword(profileId: String): Boolean =
        !vault.getProfilePassword(profileId).isNullOrEmpty()

    private fun normalizeAndValidate(profile: ConnectionProfile): ConnectionProfile {
        val trimmedHost = profile.host.trim()
        require(trimmedHost.isNotEmpty()) { "Host must not be blank" }
        require(profile.port in MIN_PORT..MAX_PORT) {
            "Port must be in range $MIN_PORT..$MAX_PORT, got ${profile.port}"
        }
        val trimmedUsername = profile.username.trim()
        require(trimmedUsername.isNotEmpty()) { "Username must not be blank" }

        val effectiveLabel = profile.label.trim().ifEmpty { "$trimmedUsername@$trimmedHost" }
        val normalizedTunnels = profile.tunnelRules.map { normalizeAndValidateTunnel(it) }

        return profile.copy(
            id = profile.id.ifBlank { UUID.randomUUID().toString() },
            label = effectiveLabel,
            host = trimmedHost,
            username = trimmedUsername,
            privateKeyId = profile.privateKeyId?.trim()?.takeIf { it.isNotEmpty() },
            tunnelRules = normalizedTunnels
        )
    }

    private fun normalizeAndValidateTunnel(rule: TunnelRule): TunnelRule {
        val bindHost = rule.bindHost.trim().ifEmpty { TunnelRule.DEFAULT_BIND_HOST }
        require(rule.localPort in 0..MAX_PORT) {
            "Tunnel listen port must be in range 0..$MAX_PORT, got ${rule.localPort}"
        }
        return when (rule.type) {
            TunnelType.DYNAMIC -> rule.copy(
                id = rule.id.ifBlank { UUID.randomUUID().toString() },
                bindHost = bindHost,
                targetHost = "",
                targetPort = 0
            )
            TunnelType.LOCAL, TunnelType.REMOTE -> {
                val targetHost = rule.targetHost.trim()
                require(targetHost.isNotEmpty()) {
                    "Tunnel target host must not be blank for ${rule.type.cliFlag}"
                }
                require(rule.targetPort in MIN_PORT..MAX_PORT) {
                    "Tunnel target port must be in range $MIN_PORT..$MAX_PORT, got ${rule.targetPort}"
                }
                rule.copy(
                    id = rule.id.ifBlank { UUID.randomUUID().toString() },
                    bindHost = bindHost,
                    targetHost = targetHost
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadProfiles(): List<ConnectionProfile> {
        if (!profilesFile.exists()) return emptyList()
        return try {
            val root = JsonCodec.decodeObject(profilesFile.readText(Charsets.UTF_8))
            val rawList = root["profiles"] as? List<Any?> ?: return emptyList()
            rawList.mapNotNull { item ->
                val obj = item as? Map<String, Any?> ?: return@mapNotNull null
                val id = obj["id"] as? String ?: return@mapNotNull null
                val host = obj["host"] as? String ?: return@mapNotNull null
                val username = obj["username"] as? String ?: return@mapNotNull null
                val port = (obj["port"] as? Number)?.toInt() ?: DEFAULT_SSH_PORT
                val label = (obj["label"] as? String)?.takeIf { it.isNotBlank() }
                    ?: "$username@$host"
                val authMethod = ClientAuthMethod.fromName(obj["authMethod"] as? String ?: "")
                val privateKeyId = obj["privateKeyId"] as? String
                val rawTunnels = obj["tunnelRules"] as? List<Any?> ?: emptyList()
                val tunnels = rawTunnels.mapNotNull { decodeTunnelRule(it as? Map<String, Any?>) }
                ConnectionProfile(
                    id = id,
                    label = label,
                    host = host,
                    port = port.coerceIn(MIN_PORT, MAX_PORT),
                    username = username,
                    authMethod = authMethod,
                    privateKeyId = privateKeyId,
                    tunnelRules = tunnels
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun decodeTunnelRule(obj: Map<String, Any?>?): TunnelRule? {
        if (obj == null) return null
        val typeName = obj["type"] as? String ?: return null
        val type = try {
            TunnelType.fromName(typeName)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return TunnelRule(
            id = (obj["id"] as? String)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
            type = type,
            bindHost = (obj["bindHost"] as? String)?.takeIf { it.isNotBlank() }
                ?: TunnelRule.DEFAULT_BIND_HOST,
            localPort = (obj["localPort"] as? Number)?.toInt() ?: 0,
            targetHost = obj["targetHost"] as? String ?: "",
            targetPort = (obj["targetPort"] as? Number)?.toInt() ?: 0
        )
    }

    private fun persistProfiles(profiles: List<ConnectionProfile>) {
        val parent = profilesFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val payload = JsonCodec.encode(
            linkedMapOf(
                "version" to SCHEMA_VERSION,
                "profiles" to profiles.map { profile ->
                    linkedMapOf(
                        "id" to profile.id,
                        "label" to profile.label,
                        "host" to profile.host,
                        "port" to profile.port,
                        "username" to profile.username,
                        "authMethod" to profile.authMethod.name,
                        "privateKeyId" to profile.privateKeyId,
                        "tunnelRules" to profile.tunnelRules.map { rule ->
                            linkedMapOf(
                                "id" to rule.id,
                                "type" to rule.type.name,
                                "bindHost" to rule.bindHost,
                                "localPort" to rule.localPort,
                                "targetHost" to rule.targetHost,
                                "targetPort" to rule.targetPort
                            )
                        }
                    )
                }
            )
        )
        val tmp = File(profilesFile.parentFile, "${profilesFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(profilesFile)) {
            profilesFile.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val PROFILES_FILENAME = "profiles.json"
        const val DEFAULT_SSH_PORT = 22
        const val MIN_PORT = 1
        const val MAX_PORT = 65535
        private const val SCHEMA_VERSION = 1

        fun inDirectory(filesDir: File, vault: EncryptedVault): ProfileRepository =
            ProfileRepository(File(filesDir, PROFILES_FILENAME), vault)
    }
}
