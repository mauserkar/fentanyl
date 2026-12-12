package com.fentanyl.network

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PublicIpResolverTest {

    @Test
    fun returnsPrimaryIpWhenPrimarySucceeds() = runTest {
        val requestedUrls = mutableListOf<String>()
        val resolver = PublicIpResolver(
            connectivityChecker = { true },
            httpFetcher = { url, timeoutMs ->
                requestedUrls.add(url)
                assertEquals(PublicIpResolver.DEFAULT_TIMEOUT_MS, timeoutMs)
                "203.0.113.42\n"
            }
        )

        val result = resolver.refresh()

        assertEquals(PublicIpState.Available("203.0.113.42"), result)
        assertEquals(PublicIpState.Available("203.0.113.42"), resolver.state.value)
        assertEquals(listOf(PublicIpResolver.PRIMARY_ENDPOINT), requestedUrls)
    }

    @Test
    fun fallsBackToSecondaryEndpointWhenPrimaryFails() = runTest {
        val requestedUrls = mutableListOf<String>()
        val resolver = PublicIpResolver(
            connectivityChecker = { true },
            httpFetcher = { url, _ ->
                requestedUrls.add(url)
                if (url == PublicIpResolver.PRIMARY_ENDPOINT) {
                    throw IOException("Primary timed out")
                }
                "2001:db8::42"
            }
        )

        val result = resolver.refresh()

        assertEquals(PublicIpState.Available("2001:db8::42"), result)
        assertEquals(
            listOf(PublicIpResolver.PRIMARY_ENDPOINT, PublicIpResolver.FALLBACK_ENDPOINT),
            requestedUrls
        )
    }

    @Test
    fun emitsOfflineWithoutNetworkRequestsWhenOffline() = runTest {
        var fetchCalled = false
        val resolver = PublicIpResolver(
            connectivityChecker = { false },
            httpFetcher = { _, _ ->
                fetchCalled = true
                "203.0.113.1"
            }
        )

        val result = resolver.refresh()

        assertEquals(PublicIpState.Offline, result)
        assertEquals(PublicIpState.Offline, resolver.state.value)
        assertFalse(fetchCalled)
    }

    @Test
    fun rejectsInvalidResponsesAndEmitsUnavailable() = runTest {
        val resolver = PublicIpResolver(
            connectivityChecker = { true },
            httpFetcher = { url, _ ->
                if (url == PublicIpResolver.PRIMARY_ENDPOINT) {
                    "<html><body>502 Bad Gateway</body></html>"
                } else {
                    "999.999.999.999"
                }
            }
        )

        val result = resolver.refresh()

        assertEquals(PublicIpState.Unavailable, result)
        assertEquals(PublicIpState.Unavailable, resolver.state.value)
    }

    @Test
    fun manualRefreshReQueriesAndUpdatesState() = runTest {
        var attempt = 0
        val resolver = PublicIpResolver(
            connectivityChecker = { true },
            httpFetcher = { _, _ ->
                attempt++
                if (attempt == 1) "198.51.100.1" else "198.51.100.2"
            }
        )

        assertEquals(PublicIpState.Available("198.51.100.1"), resolver.refresh())
        assertEquals(PublicIpState.Available("198.51.100.2"), resolver.refresh())
    }

    @Test
    fun ipAddressValidationChecksIpv4AndIpv6Syntax() {
        assertTrue(isValidIpAddress("1.2.3.4"))
        assertTrue(isValidIpAddress("255.255.255.0"))
        assertTrue(isValidIpAddress("2001:db8::1"))
        assertTrue(isValidIpAddress("::1"))
        assertTrue(isValidIpAddress("2001:0db8:85a3:0000:0000:8a2e:0370:7334"))

        assertFalse(isValidIpAddress(""))
        assertFalse(isValidIpAddress("example.com"))
        assertFalse(isValidIpAddress("256.1.1.1"))
        assertFalse(isValidIpAddress("01.2.3.4"))
        assertFalse(isValidIpAddress("1.2.3"))
        assertFalse(isValidIpAddress("2001:db8:::1"))
        assertFalse(isValidIpAddress("<html>error</html>"))
    }
}
