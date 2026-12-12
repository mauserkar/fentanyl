package com.fentanyl.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

sealed interface PublicIpState {
    data object Loading : PublicIpState
    data class Available(val ipAddress: String) : PublicIpState
    data object Offline : PublicIpState
    data object Unavailable : PublicIpState
}

fun interface HttpTextFetcher {
    suspend fun fetch(url: String, timeoutMs: Int): String
}

fun interface ConnectivityChecker {
    fun hasValidatedInternet(): Boolean
}

class AndroidConnectivityChecker(
    private val connectivityManager: ConnectivityManager
) : ConnectivityChecker {

    constructor(context: Context) : this(
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    )

    override fun hasValidatedInternet(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}

class HttpsTextFetcher : HttpTextFetcher {
    override suspend fun fetch(url: String, timeoutMs: Int): String = withContext(Dispatchers.IO) {
        val parsedUrl = URL(url)
        if (!parsedUrl.protocol.equals("https", ignoreCase = true)) {
            throw IOException("Only HTTPS endpoints are permitted for public IP resolution")
        }
        val connection = (parsedUrl.openConnection() as HttpsURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            useCaches = false
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code from $url")
            }
            connection.inputStream.use { input ->
                val buffer = ByteArray(MAX_RESPONSE_BYTES)
                val read = input.read(buffer)
                if (read <= 0) "" else String(buffer, 0, read, Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 256
    }
}

/**
 * Pure syntax validation for IPv4 and IPv6 literals without triggering DNS resolution.
 */
fun isValidIpAddress(candidate: String): Boolean {
    val trimmed = candidate.trim()
    if (trimmed.isEmpty() || trimmed.length > 45) return false
    return isValidIpv4(trimmed) || isValidIpv6(trimmed)
}

private fun isValidIpv4(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return false
        if (part.length > 1 && part[0] == '0') return false
        if (!part.all { it in '0'..'9' }) return false
        val num = part.toIntOrNull() ?: return false
        if (num !in 0..255) return false
    }
    return true
}

private fun isValidIpv6(value: String): Boolean {
    if (!value.contains(':')) return false
    val doubleColonIndex = value.indexOf("::")
    if (doubleColonIndex != -1 && value.indexOf("::", doubleColonIndex + 2) != -1) {
        return false
    }

    val halves = if (doubleColonIndex != -1) {
        listOf(value.substring(0, doubleColonIndex), value.substring(doubleColonIndex + 2))
    } else {
        listOf(value)
    }

    var groupCount = 0
    for ((halfIndex, half) in halves.withIndex()) {
        if (half.isEmpty()) continue
        val groups = half.split(':')
        for ((groupIndex, group) in groups.withIndex()) {
            val isLastGroup = halfIndex == halves.lastIndex && groupIndex == groups.lastIndex
            if (isLastGroup && group.contains('.')) {
                if (!isValidIpv4(group)) return false
                groupCount += 2
            } else {
                if (group.isEmpty() || group.length > 4) return false
                if (!group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
                groupCount += 1
            }
        }
    }

    return if (doubleColonIndex != -1) {
        groupCount < 8
    } else {
        groupCount == 8
    }
}

/**
 * Resolves the device's public IP address over HTTPS using a primary endpoint with automatic
 * fallback, response validation, offline detection, and manual refresh support.
 */
class PublicIpResolver(
    private val connectivityChecker: ConnectivityChecker,
    private val httpFetcher: HttpTextFetcher = HttpsTextFetcher(),
    private val primaryUrl: String = PRIMARY_ENDPOINT,
    private val fallbackUrl: String = FALLBACK_ENDPOINT,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS
) {
    constructor(context: Context) : this(
        connectivityChecker = AndroidConnectivityChecker(context)
    )

    private val _state = MutableStateFlow<PublicIpState>(PublicIpState.Loading)
    val state: StateFlow<PublicIpState> = _state.asStateFlow()

    suspend fun refresh(): PublicIpState {
        _state.value = PublicIpState.Loading
        if (!connectivityChecker.hasValidatedInternet()) {
            _state.value = PublicIpState.Offline
            return PublicIpState.Offline
        }

        val endpoints = listOf(primaryUrl, fallbackUrl)
        for (endpoint in endpoints) {
            val resolved = tryFetchValidIp(endpoint)
            if (resolved != null) {
                val result = PublicIpState.Available(resolved)
                _state.value = result
                return result
            }
        }

        _state.value = PublicIpState.Unavailable
        return PublicIpState.Unavailable
    }

    private suspend fun tryFetchValidIp(url: String): String? {
        return try {
            val body = httpFetcher.fetch(url, timeoutMs).trim()
            if (isValidIpAddress(body)) body else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val PRIMARY_ENDPOINT = "https://api.ipify.org"
        const val FALLBACK_ENDPOINT = "https://ifconfig.me/ip"
        const val DEFAULT_TIMEOUT_MS = 5_000
    }
}
