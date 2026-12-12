package com.fentanyl.logging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LogSource {
    HTTP_PROXY,
    SSH_SERVER,
    SSH_CLIENT
}

data class ConnectionLogEntry(
    val id: Long,
    val timestampEpochMs: Long,
    val source: LogSource,
    val eventType: String,
    val clientAddress: String? = null,
    val target: String? = null,
    val status: String? = null,
    val summary: String
)

/**
 * Thread-safe, bounded in-memory ring buffer for connection and request activity logs
 * shared across HTTP Proxy, SSH Server, and SSH Client.
 *
 * Entries in [entries] are exposed in chronological order (oldest first, newest last),
 * evicting the oldest entries once [maxEntries] is exceeded.
 */
class ConnectionLogRepository(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive, got $maxEntries" }
    }

    private val lock = Any()
    private val buffer = ArrayDeque<ConnectionLogEntry>(minOf(maxEntries, DEFAULT_MAX_ENTRIES))
    private var nextId: Long = 1L

    private val _entries = MutableStateFlow<List<ConnectionLogEntry>>(emptyList())
    val entries: StateFlow<List<ConnectionLogEntry>> = _entries.asStateFlow()

    fun record(
        source: LogSource,
        eventType: String,
        summary: String,
        clientAddress: String? = null,
        target: String? = null,
        status: String? = null,
        timestampEpochMs: Long = System.currentTimeMillis()
    ): ConnectionLogEntry {
        val sanitizedTarget = target?.let(::sanitizeTarget)
        val entry = synchronized(lock) {
            val created = ConnectionLogEntry(
                id = nextId++,
                timestampEpochMs = timestampEpochMs,
                source = source,
                eventType = eventType,
                clientAddress = clientAddress,
                target = sanitizedTarget,
                status = status,
                summary = summary
            )
            while (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(created)
            _entries.value = buffer.toList()
            created
        }
        return entry
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500

        /**
         * Strips any `user[:pass]@` userinfo segment from URLs or authority strings
         * so embedded credentials are never stored in activity logs.
         */
        fun sanitizeTarget(rawTarget: String): String {
            val trimmed = rawTarget.trim()
            if (trimmed.isEmpty()) return trimmed

            val schemeEnd = trimmed.indexOf("://")
            val authorityStart = if (schemeEnd >= 0) schemeEnd + 3 else 0
            val authorityEnd = findAuthorityEnd(trimmed, authorityStart)
            val atIndex = trimmed.lastIndexOf('@', authorityEnd - 1)
            if (atIndex < authorityStart) {
                return trimmed
            }

            val prefix = if (schemeEnd >= 0) trimmed.substring(0, authorityStart) else ""
            val remainder = trimmed.substring(atIndex + 1)
            return prefix + remainder
        }

        private fun findAuthorityEnd(value: String, startIndex: Int): Int {
            for (i in startIndex until value.length) {
                val c = value[i]
                if (c == '/' || c == '?' || c == '#') {
                    return i
                }
            }
            return value.length
        }
    }
}
