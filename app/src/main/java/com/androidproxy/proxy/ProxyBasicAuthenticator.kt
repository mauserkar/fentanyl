package com.fentanyl.proxy

import java.security.MessageDigest
import java.util.Base64

/**
 * Verifies HTTP `Proxy-Authorization: Basic` headers against configured proxy credentials
 * using constant-time byte comparisons. Fails closed when authentication is enabled without
 * a saved password, and never logs credentials or raw authorization headers.
 */
class ProxyBasicAuthenticator(
    private val configProvider: () -> ProxyConfig,
    private val passwordProvider: () -> String?
) {
    constructor(configRepository: ProxyConfigRepository) : this(
        configProvider = { configRepository.getConfig() },
        passwordProvider = { configRepository.getPassword() }
    )

    fun isAuthorized(proxyAuthorizationHeader: String?): Boolean {
        val config = configProvider()
        if (!config.authEnabled) {
            return true
        }

        val expectedPassword = passwordProvider()
        if (expectedPassword.isNullOrEmpty()) {
            return false
        }

        val header = proxyAuthorizationHeader?.trim() ?: return false
        if (header.length <= BASIC_PREFIX_LENGTH ||
            !header.regionMatches(0, "Basic", 0, 5, ignoreCase = true) ||
            !header[5].isWhitespace()
        ) {
            return false
        }

        val base64Token = header.substring(6).trim()
        if (base64Token.isEmpty()) {
            return false
        }

        val decodedBytes = try {
            Base64.getDecoder().decode(base64Token)
        } catch (_: IllegalArgumentException) {
            return false
        }

        val decoded = String(decodedBytes, Charsets.UTF_8)
        val colonIndex = decoded.indexOf(':')
        if (colonIndex < 0) {
            return false
        }

        val providedUsername = decoded.substring(0, colonIndex)
        val providedPassword = decoded.substring(colonIndex + 1)

        val usernameMatches = MessageDigest.isEqual(
            providedUsername.toByteArray(Charsets.UTF_8),
            config.username.toByteArray(Charsets.UTF_8)
        )
        val passwordMatches = MessageDigest.isEqual(
            providedPassword.toByteArray(Charsets.UTF_8),
            expectedPassword.toByteArray(Charsets.UTF_8)
        )
        return usernameMatches && passwordMatches
    }

    companion object {
        const val PROXY_AUTHENTICATE_CHALLENGE = "Basic realm=\"fentanyl\""
        private const val BASIC_PREFIX_LENGTH = 6
    }
}
