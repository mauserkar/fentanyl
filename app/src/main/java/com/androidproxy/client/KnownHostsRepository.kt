package com.fentanyl.client

import com.fentanyl.security.JsonCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class KnownHostEntry(
    val hostKeyId: String,
    val keyType: String,
    val fingerprint: String,
    val trustedAtEpochMs: Long = System.currentTimeMillis()
)

/**
 * Persists trusted SSH server host keys keyed by `host:port` in `filesDir/known_hosts.json`.
 */
class KnownHostsRepository(
    private val knownHostsFile: File
) {
    private val lock = Any()
    private val _entries = MutableStateFlow(loadEntries())
    val entries: StateFlow<List<KnownHostEntry>> = _entries.asStateFlow()

    fun find(host: String, port: Int): KnownHostEntry? {
        val keyId = hostKeyId(host, port)
        return synchronized(lock) {
            _entries.value.firstOrNull { it.hostKeyId == keyId }
        }
    }

    fun save(entry: KnownHostEntry) = synchronized(lock) {
        val normalized = entry.copy(hostKeyId = entry.hostKeyId.trim().lowercase())
        val updated = _entries.value.filterNot { it.hostKeyId == normalized.hostKeyId } + normalized
        persistEntries(updated)
        _entries.value = updated
    }

    fun remove(host: String, port: Int): Boolean = synchronized(lock) {
        val keyId = hostKeyId(host, port)
        val current = _entries.value
        val updated = current.filterNot { it.hostKeyId == keyId }
        if (updated.size == current.size) {
            return@synchronized false
        }
        persistEntries(updated)
        _entries.value = updated
        true
    }

    fun listAll(): List<KnownHostEntry> = _entries.value

    @Suppress("UNCHECKED_CAST")
    private fun loadEntries(): List<KnownHostEntry> {
        if (!knownHostsFile.exists()) return emptyList()
        return try {
            val root = JsonCodec.decodeObject(knownHostsFile.readText(Charsets.UTF_8))
            val rawList = root["knownHosts"] as? List<Any?> ?: return emptyList()
            rawList.mapNotNull { item ->
                val obj = item as? Map<String, Any?> ?: return@mapNotNull null
                val hostKeyId = (obj["hostKeyId"] as? String)?.trim()?.lowercase()
                    ?: return@mapNotNull null
                val keyType = obj["keyType"] as? String ?: return@mapNotNull null
                val fingerprint = obj["fingerprint"] as? String ?: return@mapNotNull null
                val trustedAt = (obj["trustedAtEpochMs"] as? Number)?.toLong() ?: 0L
                KnownHostEntry(
                    hostKeyId = hostKeyId,
                    keyType = keyType,
                    fingerprint = fingerprint,
                    trustedAtEpochMs = trustedAt
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistEntries(entries: List<KnownHostEntry>) {
        val parent = knownHostsFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val payload = JsonCodec.encode(
            linkedMapOf(
                "version" to SCHEMA_VERSION,
                "knownHosts" to entries.map { entry ->
                    linkedMapOf(
                        "hostKeyId" to entry.hostKeyId,
                        "keyType" to entry.keyType,
                        "fingerprint" to entry.fingerprint,
                        "trustedAtEpochMs" to entry.trustedAtEpochMs
                    )
                }
            )
        )
        val tmp = File(knownHostsFile.parentFile, "${knownHostsFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(knownHostsFile)) {
            knownHostsFile.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val KNOWN_HOSTS_FILENAME = "known_hosts.json"
        private const val SCHEMA_VERSION = 1

        fun hostKeyId(host: String, port: Int): String = "${host.trim().lowercase()}:$port"

        fun inDirectory(filesDir: File): KnownHostsRepository =
            KnownHostsRepository(File(filesDir, KNOWN_HOSTS_FILENAME))
    }
}
