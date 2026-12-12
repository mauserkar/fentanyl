package com.fentanyl.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ProxyBasicAuthenticatorTest {

    @Test
    fun permitsRequestsWithoutHeaderWhenAuthDisabled() {
        val authenticator = ProxyBasicAuthenticator(
            configProvider = { ProxyConfig(authEnabled = false) },
            passwordProvider = { null }
        )

        assertTrue(authenticator.isAuthorized(null))
        assertTrue(authenticator.isAuthorized(""))
        assertTrue(authenticator.isAuthorized("Basic invalid"))
    }

    @Test
    fun failsClosedWhenAuthEnabledAndPasswordMissingOrEmpty() {
        val nullPwAuth = ProxyBasicAuthenticator(
            configProvider = { ProxyConfig(username = "proxy", authEnabled = true) },
            passwordProvider = { null }
        )
        val emptyPwAuth = ProxyBasicAuthenticator(
            configProvider = { ProxyConfig(username = "proxy", authEnabled = true) },
            passwordProvider = { "" }
        )

        assertFalse(nullPwAuth.isAuthorized(basicHeader("proxy", "")))
        assertFalse(nullPwAuth.isAuthorized(null))
        assertFalse(emptyPwAuth.isAuthorized(basicHeader("proxy", "")))
    }

    @Test
    fun verifiesValidAndInvalidBasicCredentialsIncludingColonsInPassword() {
        val authenticator = ProxyBasicAuthenticator(
            configProvider = { ProxyConfig(username = "proxyuser", authEnabled = true) },
            passwordProvider = { "p@ss:with:colons" }
        )

        assertTrue(authenticator.isAuthorized(basicHeader("proxyuser", "p@ss:with:colons")))
        // Case-insensitive Basic scheme
        val lowerScheme = basicHeader("proxyuser", "p@ss:with:colons").replaceFirst("Basic", "basic")
        assertTrue(authenticator.isAuthorized(lowerScheme))

        assertFalse(authenticator.isAuthorized(null))
        assertFalse(authenticator.isAuthorized(""))
        assertFalse(authenticator.isAuthorized("Bearer some-token"))
        assertFalse(authenticator.isAuthorized("Basic !!!not-base64!!!"))
        assertFalse(authenticator.isAuthorized("Basic " + Base64.getEncoder().encodeToString("nocolon".toByteArray())))
        assertFalse(authenticator.isAuthorized(basicHeader("wronguser", "p@ss:with:colons")))
        assertFalse(authenticator.isAuthorized(basicHeader("proxyuser", "wrongpass")))
    }

    private fun basicHeader(username: String, password: String): String {
        val encoded = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
        return "Basic $encoded"
    }
}
