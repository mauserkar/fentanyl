package com.fentanyl.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

class HttpProxyParserTest {

    @Test
    fun parsesConnectIpv4HostnameAndIpv6Authorities() {
        val ipv4 = parse(
            "CONNECT 192.168.1.50:443 HTTP/1.1\r\n" +
                "Host: 192.168.1.50:443\r\n" +
                "Proxy-Authorization: Basic cHJveHk6c2VjcmV0\r\n" +
                "\r\n"
        ) as ParsedProxyRequest.Connect
        assertEquals("CONNECT", ipv4.method)
        assertEquals("HTTP/1.1", ipv4.httpVersion)
        assertEquals("192.168.1.50", ipv4.targetHost)
        assertEquals(443, ipv4.targetPort)
        assertEquals("Basic cHJveHk6c2VjcmV0", ipv4.proxyAuthorization)
        assertFalse(ipv4.toString().contains("cHJveHk6c2VjcmV0"))

        val ipv6 = parse(
            "CONNECT [::1]:8443 HTTP/1.1\r\n" +
                "Host: [::1]:8443\r\n" +
                "\r\n"
        ) as ParsedProxyRequest.Connect
        assertEquals("::1", ipv6.targetHost)
        assertEquals(8443, ipv6.targetPort)
    }

    @Test
    fun rejectsMalformedConnectAuthorities() {
        val malformed = listOf(
            "CONNECT example.com HTTP/1.1\r\n\r\n",
            "CONNECT example.com: HTTP/1.1\r\n\r\n",
            "CONNECT example.com:abc HTTP/1.1\r\n\r\n",
            "CONNECT example.com:0 HTTP/1.1\r\n\r\n",
            "CONNECT example.com:65536 HTTP/1.1\r\n\r\n",
            "CONNECT :443 HTTP/1.1\r\n\r\n",
            "CONNECT [::1] HTTP/1.1\r\n\r\n",
            "CONNECT []:443 HTTP/1.1\r\n\r\n",
            "CONNECT ::1:443 HTTP/1.1\r\n\r\n",
            "CONNECT http://example.com:443 HTTP/1.1\r\n\r\n"
        )
        for (raw in malformed) {
            try {
                parse(raw)
                fail("Expected HttpProxyParseException for: $raw")
            } catch (_: HttpProxyParseException) {
                // Expected
            }
        }
    }

    @Test
    fun rewritesAbsoluteHttpUriToOriginFormAndPreservesBodyStreamPosition() {
        val raw = "POST http://example.com:8080/api/items?page=2 HTTP/1.1\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: 13\r\n" +
            "\r\n" +
            "{\"ok\":true}\r\n"
        val stream = ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1))

        val req = HttpProxyParser.parse(stream) as ParsedProxyRequest.Http
        assertEquals("POST", req.method)
        assertEquals("example.com", req.targetHost)
        assertEquals(8080, req.targetPort)
        assertEquals("/api/items?page=2", req.originFormTarget)
        assertEquals(13L, req.contentLength)
        assertFalse(req.isChunked)
        // Missing Host header is synthesized automatically
        assertEquals("example.com:8080", req.headers.first { it.name.equals("Host", ignoreCase = true) }.value)

        // InputStream must remain positioned at the exact first byte of the body
        val remainingBody = stream.readBytes().toString(Charsets.UTF_8)
        assertEquals("{\"ok\":true}\r\n", remainingBody)
    }

    @Test
    fun defaultsEmptyPathToSlashAndPortTo80() {
        val req = parse(
            "GET http://example.com HTTP/1.1\r\n" +
                "\r\n"
        ) as ParsedProxyRequest.Http
        assertEquals("example.com", req.targetHost)
        assertEquals(80, req.targetPort)
        assertEquals("/", req.originFormTarget)
        assertEquals("example.com", req.headers.first { it.name == "Host" }.value)
    }

    @Test
    fun stripsProxyAuthorizationAndHopByHopHeadersIncludingConnectionNominated() {
        val raw = "GET http://example.com/test HTTP/1.1\r\n" +
            "Host: example.com\r\n" +
            "Proxy-Authorization: Basic dXNlcjpwYXNz\r\n" +
            "Proxy-Connection: keep-alive\r\n" +
            "Connection: keep-alive, X-Custom-Hop, X-Another-Hop\r\n" +
            "Keep-Alive: timeout=5\r\n" +
            "TE: trailers\r\n" +
            "Trailers: X-Checksum\r\n" +
            "Upgrade: websocket\r\n" +
            "X-Custom-Hop: secret-hop\r\n" +
            "X-Another-Hop: drop-me\r\n" +
            "X-End-To-End: keep-me\r\n" +
            "\r\n"

        val req = parse(raw) as ParsedProxyRequest.Http
        assertEquals("Basic dXNlcjpwYXNz", req.proxyAuthorization)

        val names = req.headers.map { it.name.lowercase() }
        assertFalse("proxy-authorization" in names)
        assertFalse("proxy-connection" in names)
        assertFalse("connection" in names)
        assertFalse("keep-alive" in names)
        assertFalse("te" in names)
        assertFalse("trailers" in names)
        assertFalse("upgrade" in names)
        assertFalse("x-custom-hop" in names)
        assertFalse("x-another-hop" in names)
        assertTrue("host" in names)
        assertTrue("x-end-to-end" in names)
    }

    @Test
    fun rejectsOversizedRequestLineHeaderBlockAndHeaderCount() {
        val longTarget = "http://example.com/" + "a".repeat(HttpProxyParser.MAX_REQUEST_LINE_BYTES)
        try {
            parse("GET $longTarget HTTP/1.1\r\n\r\n")
            fail("Expected HttpProxyParseException for oversized request line")
        } catch (_: HttpProxyParseException) {
            // Expected
        }

        val tooManyHeaders = buildString {
            append("GET http://example.com/ HTTP/1.1\r\n")
            for (i in 1..101) {
                append("X-Header-$i: val\r\n")
            }
            append("\r\n")
        }
        try {
            parse(tooManyHeaders)
            fail("Expected HttpProxyParseException for too many headers")
        } catch (_: HttpProxyParseException) {
            // Expected
        }

        val hugeHeaders = buildString {
            append("GET http://example.com/ HTTP/1.1\r\n")
            for (i in 1..20) {
                append("X-Big-$i: ")
                append("x".repeat(1000))
                append("\r\n")
            }
            append("\r\n")
        }
        try {
            parse(hugeHeaders)
            fail("Expected HttpProxyParseException for oversized header block")
        } catch (_: HttpProxyParseException) {
            // Expected
        }
    }

    @Test
    fun returnsNullOnCleanEofBeforeAnyBytes() {
        assertNull(parse(""))
    }

    @Test
    fun rejectsConflictingTransferEncodingAndContentLength() {
        val cases = listOf(
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Content-Length: 5\r\n" +
                "\r\n",
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Transfer-Encoding: gzip\r\n" +
                "Content-Length: 5\r\n" +
                "\r\n",
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Transfer-Encoding: gzip\r\n" +
                "\r\n",
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Transfer-Encoding: chunked, gzip\r\n" +
                "\r\n"
        )
        for (raw in cases) {
            try {
                parse(raw)
                fail("Expected HttpProxyParseException for invalid TE/CL combination: $raw")
            } catch (_: HttpProxyParseException) {
                // Expected
            }
        }
    }

    @Test
    fun rejectsBareCrAndControlCharactersInRequestLineTargetAndHeaders() {
        val malformed = listOf(
            "GET http://example.com/path\rInjected HTTP/1.1\r\nHost: example.com\r\n\r\n",
            "GET http://example.com/path\u0000null HTTP/1.1\r\nHost: example.com\r\n\r\n",
            "GET http://example.com/path\u0007bell HTTP/1.1\r\nHost: example.com\r\n\r\n",
            "GET http://example.com/path HTTP/1.1\r\nHost: example.com\r\nX-Test: val\rInjected: 1\r\n\r\n",
            "GET http://example.com/path HTTP/1.1\r\nHost: example.com\r\nX-Test: val\u0000zero\r\n\r\n",
            "GET http://example.com/path HTTP/1.1\r\nHost: example.com\r\nX-Test: val\u007Fdel\r\n\r\n"
        )
        for (raw in malformed) {
            try {
                parse(raw)
                fail("Expected HttpProxyParseException for CTL/bare-CR request")
            } catch (_: HttpProxyParseException) {
                // Expected
            }
        }
    }

    @Test
    fun rejectsDuplicateHostHeaders() {
        val duplicateHttp = "GET http://example.com/test HTTP/1.1\r\n" +
            "Host: example.com\r\n" +
            "Host: evil.example\r\n" +
            "\r\n"
        try {
            parse(duplicateHttp)
            fail("Expected HttpProxyParseException for duplicate Host headers on HTTP request")
        } catch (_: HttpProxyParseException) {
            // Expected
        }

        val duplicateConnect = "CONNECT example.com:443 HTTP/1.1\r\n" +
            "Host: example.com:443\r\n" +
            "Host: evil.example:443\r\n" +
            "\r\n"
        try {
            parse(duplicateConnect)
            fail("Expected HttpProxyParseException for duplicate Host headers on CONNECT request")
        } catch (_: HttpProxyParseException) {
            // Expected
        }
    }

    @Test
    fun preservesProtectedEndToEndHeadersNominatedInConnectionHeader() {
        val contentLengthReq = parse(
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Connection: content-length, transfer-encoding, host, X-Custom-Hop\r\n" +
                "Content-Length: 4\r\n" +
                "X-Custom-Hop: drop-me\r\n" +
                "\r\n" +
                "body"
        ) as ParsedProxyRequest.Http

        val clNames = contentLengthReq.headers.map { it.name.lowercase() }
        assertTrue("host" in clNames)
        assertTrue("content-length" in clNames)
        assertFalse("connection" in clNames)
        assertFalse("x-custom-hop" in clNames)

        val chunkedReq = parse(
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Connection: content-length, transfer-encoding, host, X-Custom-Hop\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "X-Custom-Hop: drop-me\r\n" +
                "\r\n"
        ) as ParsedProxyRequest.Http

        val teNames = chunkedReq.headers.map { it.name.lowercase() }
        assertTrue("host" in teNames)
        assertTrue("transfer-encoding" in teNames)
        assertTrue(chunkedReq.isChunked)
        assertFalse("connection" in teNames)
        assertFalse("x-custom-hop" in teNames)
    }

    private fun parse(raw: String): ParsedProxyRequest? =
        HttpProxyParser.parse(ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1)))
}
