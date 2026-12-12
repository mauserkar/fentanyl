package com.fentanyl.proxy

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.Locale

class HttpProxyParseException(message: String) : IllegalArgumentException(message)

data class HttpHeader(
    val name: String,
    val value: String
)

sealed interface ParsedProxyRequest {
    val method: String
    val httpVersion: String
    val targetHost: String
    val targetPort: Int
    val rawTarget: String
    val proxyAuthorization: String?

    data class Connect(
        override val httpVersion: String,
        override val targetHost: String,
        override val targetPort: Int,
        override val rawTarget: String,
        override val proxyAuthorization: String?
    ) : ParsedProxyRequest {
        override val method: String = "CONNECT"

        override fun toString(): String =
            "Connect(httpVersion=$httpVersion, targetHost=$targetHost, targetPort=$targetPort, proxyAuthorization=${if (proxyAuthorization != null) "<REDACTED>" else "null"})"
    }

    data class Http(
        override val method: String,
        override val httpVersion: String,
        override val targetHost: String,
        override val targetPort: Int,
        override val rawTarget: String,
        val originFormTarget: String,
        val headers: List<HttpHeader>,
        val contentLength: Long?,
        val isChunked: Boolean,
        override val proxyAuthorization: String?
    ) : ParsedProxyRequest {
        override fun toString(): String =
            "Http(method=$method, httpVersion=$httpVersion, targetHost=$targetHost, targetPort=$targetPort, originFormTarget=$originFormTarget, headersCount=${headers.size}, contentLength=$contentLength, isChunked=$isChunked, proxyAuthorization=${if (proxyAuthorization != null) "<REDACTED>" else "null"})"
    }
}

/**
 * Pure-Kotlin bounded HTTP/1.x proxy request parser supporting `CONNECT` tunnels
 * and standard forward-proxied HTTP requests.
 */
object HttpProxyParser {

    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_HEADERS = 100
    const val MAX_REQUEST_LINE_BYTES = 8 * 1024

    val SUPPORTED_HTTP_METHODS: Set<String> = setOf(
        "GET",
        "POST",
        "PUT",
        "DELETE",
        "HEAD",
        "OPTIONS",
        "PATCH"
    )

    private val HOP_BY_HOP_HEADERS: Set<String> = setOf(
        "connection",
        "proxy-connection",
        "keep-alive",
        "te",
        "trailers",
        "upgrade",
        "proxy-authenticate",
        "proxy-authorization"
    )

    private val PROTECTED_END_TO_END_HEADERS: Set<String> = setOf(
        "content-length",
        "transfer-encoding",
        "host"
    )

    /**
     * Reads and parses a single HTTP proxy request from [input].
     *
     * Returns `null` if the stream reaches EOF cleanly before any bytes of the request line are read.
     * Leaves [input] positioned at the first byte of the request body (if any).
     *
     * @param deadlineNanos Optional [System.nanoTime] deadline bounding total header-read duration.
     * @throws HttpProxyParseException if the request violates bounds or HTTP proxy syntax.
     * @throws SocketTimeoutException if [deadlineNanos] expires before headers complete.
     */
    fun parse(input: InputStream, deadlineNanos: Long? = null): ParsedProxyRequest? {
        val totalBytes = intArrayOf(0)
        val requestLine = readLineBounded(
            input = input,
            maxLineBytes = MAX_REQUEST_LINE_BYTES,
            totalBytes = totalBytes,
            allowCleanEof = true,
            deadlineNanos = deadlineNanos
        ) ?: return null

        if (requestLine.isEmpty()) {
            throw HttpProxyParseException("Empty HTTP request line")
        }
        if (containsAnyControlChar(requestLine)) {
            throw HttpProxyParseException("HTTP request line contains disallowed control characters")
        }

        val parts = requestLine.split(' ')
        if (parts.size != 3) {
            throw HttpProxyParseException("Malformed HTTP request line")
        }

        val method = parts[0]
        val rawTarget = parts[1]
        val httpVersion = parts[2]

        if (method.isEmpty() || rawTarget.isEmpty()) {
            throw HttpProxyParseException("Missing HTTP method or target")
        }
        if (httpVersion != "HTTP/1.1" && httpVersion != "HTTP/1.0") {
            throw HttpProxyParseException("Unsupported HTTP version: $httpVersion")
        }

        val rawHeaders = ArrayList<HttpHeader>()
        while (true) {
            val line = readLineBounded(
                input = input,
                maxLineBytes = MAX_HEADER_BYTES,
                totalBytes = totalBytes,
                allowCleanEof = false,
                deadlineNanos = deadlineNanos
            ) ?: throw HttpProxyParseException("Unexpected EOF while reading HTTP headers")

            if (line.isEmpty()) {
                break
            }

            if (rawHeaders.size >= MAX_HEADERS) {
                throw HttpProxyParseException("Header count exceeds limit of $MAX_HEADERS")
            }

            if (line[0] == ' ' || line[0] == '\t') {
                throw HttpProxyParseException("Obsolete line folding is not supported")
            }

            val colonIndex = line.indexOf(':')
            if (colonIndex <= 0) {
                throw HttpProxyParseException("Malformed HTTP header line")
            }
            val name = line.substring(0, colonIndex)
            if (!isValidHeaderName(name)) {
                throw HttpProxyParseException("Invalid HTTP header name")
            }
            val value = line.substring(colonIndex + 1).trim()
            if (containsDisallowedHeaderControlChar(value)) {
                throw HttpProxyParseException("HTTP header value contains disallowed control characters")
            }
            rawHeaders.add(HttpHeader(name, value))
        }

        val hostHeaderCount = rawHeaders.count { it.name.equals("Host", ignoreCase = true) }
        if (hostHeaderCount > 1) {
            throw HttpProxyParseException("Multiple Host headers are not allowed")
        }

        val proxyAuth = rawHeaders.firstOrNull {
            it.name.equals("Proxy-Authorization", ignoreCase = true)
        }?.value

        if (method == "CONNECT") {
            val (host, port) = parseConnectAuthority(rawTarget)
            return ParsedProxyRequest.Connect(
                httpVersion = httpVersion,
                targetHost = host,
                targetPort = port,
                rawTarget = rawTarget,
                proxyAuthorization = proxyAuth
            )
        }

        if (method !in SUPPORTED_HTTP_METHODS) {
            throw HttpProxyParseException("Unsupported HTTP method: $method")
        }

        val parsedUri = parseAbsoluteHttpUri(rawTarget)
        val nominatedHopByHop = collectNominatedHopByHopHeaders(rawHeaders)
        val stripSet = HOP_BY_HOP_HEADERS + nominatedHopByHop

        var contentLength: Long? = null
        var hasTransferEncoding = false
        val transferEncodings = ArrayList<String>()
        var hasHostHeader = false

        val filteredHeaders = ArrayList<HttpHeader>(rawHeaders.size + 1)
        for (header in rawHeaders) {
            val lowerName = header.name.lowercase(Locale.ROOT)
            if (lowerName == "content-length") {
                if (header.value.isEmpty() || !header.value.all { it in '0'..'9' }) {
                    throw HttpProxyParseException("Invalid Content-Length header")
                }
                val parsedLength = header.value.toLongOrNull()
                    ?: throw HttpProxyParseException("Invalid Content-Length header")
                if (contentLength != null && contentLength != parsedLength) {
                    throw HttpProxyParseException("Conflicting Content-Length headers")
                }
                contentLength = parsedLength
            }
            if (lowerName == "transfer-encoding") {
                hasTransferEncoding = true
                val encodings = header.value.split(',')
                    .map { it.trim().lowercase(Locale.ROOT) }
                    .filter { it.isNotEmpty() }
                if (encodings.isEmpty()) {
                    throw HttpProxyParseException("Empty Transfer-Encoding header")
                }
                transferEncodings.addAll(encodings)
            }
            if (lowerName in stripSet) {
                continue
            }
            if (lowerName == "host") {
                if (header.value.isNotEmpty()) {
                    hasHostHeader = true
                    filteredHeaders.add(header)
                }
                continue
            }
            filteredHeaders.add(header)
        }

        if (hasTransferEncoding && contentLength != null) {
            throw HttpProxyParseException("Both Transfer-Encoding and Content-Length are present")
        }

        val isChunked = if (hasTransferEncoding) {
            if (transferEncodings.lastOrNull() != "chunked" || transferEncodings.count { it == "chunked" } != 1) {
                throw HttpProxyParseException("Transfer-Encoding must end with chunked")
            }
            true
        } else {
            false
        }

        if (!hasHostHeader) {
            filteredHeaders.add(0, HttpHeader("Host", formatHostHeader(parsedUri.host, parsedUri.port)))
        }

        return ParsedProxyRequest.Http(
            method = method,
            httpVersion = httpVersion,
            targetHost = parsedUri.host,
            targetPort = parsedUri.port,
            rawTarget = rawTarget,
            originFormTarget = parsedUri.originFormTarget,
            headers = filteredHeaders,
            contentLength = contentLength,
            isChunked = isChunked,
            proxyAuthorization = proxyAuth
        )
    }

    internal fun parseConnectAuthority(authority: String): Pair<String, Int> {
        if (authority.isEmpty() || authority.any { it.isWhitespace() || it == '/' || it == '?' || it == '#' || it == '@' }) {
            throw HttpProxyParseException("Malformed CONNECT authority")
        }

        val host: String
        val portStr: String

        if (authority.startsWith('[')) {
            val closeBracket = authority.indexOf(']')
            if (closeBracket <= 1) {
                throw HttpProxyParseException("Malformed IPv6 CONNECT authority")
            }
            host = authority.substring(1, closeBracket)
            if (closeBracket + 1 >= authority.length || authority[closeBracket + 1] != ':') {
                throw HttpProxyParseException("Missing port in IPv6 CONNECT authority")
            }
            portStr = authority.substring(closeBracket + 2)
        } else {
            val firstColon = authority.indexOf(':')
            val lastColon = authority.lastIndexOf(':')
            if (firstColon <= 0 || firstColon != lastColon) {
                throw HttpProxyParseException("Malformed CONNECT authority")
            }
            host = authority.substring(0, firstColon)
            portStr = authority.substring(firstColon + 1)
        }

        if (host.isEmpty()) {
            throw HttpProxyParseException("Empty host in CONNECT authority")
        }

        val port = parsePort(portStr)
        return host to port
    }

    private data class ParsedHttpUri(
        val host: String,
        val port: Int,
        val originFormTarget: String
    )

    private fun parseAbsoluteHttpUri(uri: String): ParsedHttpUri {
        if (!uri.startsWith("http://", ignoreCase = true)) {
            throw HttpProxyParseException("HTTP proxy target must be an absolute http:// URI")
        }
        val afterScheme = uri.substring(7)
        if (afterScheme.isEmpty()) {
            throw HttpProxyParseException("Missing host in HTTP URI")
        }

        val fragmentIndex = afterScheme.indexOf('#')
        val withoutFragment = if (fragmentIndex >= 0) afterScheme.substring(0, fragmentIndex) else afterScheme

        val pathOrQueryStart = findPathOrQueryStart(withoutFragment)
        val rawAuthority = withoutFragment.substring(0, pathOrQueryStart)
        val rawPathAndQuery = withoutFragment.substring(pathOrQueryStart)

        if (rawAuthority.isEmpty()) {
            throw HttpProxyParseException("Missing authority in HTTP URI")
        }

        // Strip any embedded userinfo (user:pass@) so credentials never leak into Host header
        val atIndex = rawAuthority.lastIndexOf('@')
        val hostPort = if (atIndex >= 0) rawAuthority.substring(atIndex + 1) else rawAuthority
        if (hostPort.isEmpty() || hostPort.any { it.isWhitespace() }) {
            throw HttpProxyParseException("Malformed authority in HTTP URI")
        }

        val host: String
        val port: Int
        if (hostPort.startsWith('[')) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) {
                throw HttpProxyParseException("Malformed IPv6 host in HTTP URI")
            }
            host = hostPort.substring(1, closeBracket)
            val rest = hostPort.substring(closeBracket + 1)
            port = when {
                rest.isEmpty() -> 80
                rest.startsWith(':') -> parsePort(rest.substring(1))
                else -> throw HttpProxyParseException("Malformed IPv6 authority in HTTP URI")
            }
        } else {
            val firstColon = hostPort.indexOf(':')
            val lastColon = hostPort.lastIndexOf(':')
            if (firstColon < 0) {
                host = hostPort
                port = 80
            } else if (firstColon == lastColon && firstColon > 0) {
                host = hostPort.substring(0, firstColon)
                port = parsePort(hostPort.substring(firstColon + 1))
            } else {
                throw HttpProxyParseException("Malformed host:port in HTTP URI")
            }
        }

        if (host.isEmpty()) {
            throw HttpProxyParseException("Empty host in HTTP URI")
        }

        val originForm = when {
            rawPathAndQuery.isEmpty() -> "/"
            rawPathAndQuery.startsWith('?') -> "/$rawPathAndQuery"
            else -> rawPathAndQuery
        }
        if (containsAnyControlChar(originForm) || originForm.any { it.isWhitespace() }) {
            throw HttpProxyParseException("HTTP request target contains disallowed characters")
        }

        return ParsedHttpUri(host = host, port = port, originFormTarget = originForm)
    }

    private fun findPathOrQueryStart(value: String): Int {
        for (i in value.indices) {
            val ch = value[i]
            if (ch == '/' || ch == '?') return i
        }
        return value.length
    }

    private fun parsePort(portStr: String): Int {
        if (portStr.isEmpty() || !portStr.all { it in '0'..'9' }) {
            throw HttpProxyParseException("Invalid port: $portStr")
        }
        val port = portStr.toIntOrNull()
            ?: throw HttpProxyParseException("Port out of range: $portStr")
        if (port !in 1..65535) {
            throw HttpProxyParseException("Port out of range: $port")
        }
        return port
    }

    private fun formatHostHeader(host: String, port: Int): String {
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        return if (port == 80) formattedHost else "$formattedHost:$port"
    }

    private fun collectNominatedHopByHopHeaders(headers: List<HttpHeader>): Set<String> {
        val nominated = HashSet<String>()
        for (header in headers) {
            if (header.name.equals("Connection", ignoreCase = true)) {
                for (token in header.value.split(',')) {
                    val normalized = token.trim().lowercase(Locale.ROOT)
                    if (normalized.isNotEmpty() && normalized !in PROTECTED_END_TO_END_HEADERS) {
                        nominated.add(normalized)
                    }
                }
            }
        }
        return nominated
    }

    private fun isValidHeaderName(name: String): Boolean {
        if (name.isEmpty()) return false
        for (ch in name) {
            if (ch <= ' ' || ch >= '\u007F' || ch == ':') return false
        }
        return true
    }

    private fun containsAnyControlChar(value: String): Boolean {
        for (ch in value) {
            val code = ch.code
            if (code in 0x00..0x1F || code == 0x7F) return true
        }
        return false
    }

    private fun containsDisallowedHeaderControlChar(value: String): Boolean {
        for (ch in value) {
            val code = ch.code
            if (code in 0x00..0x08 || code in 0x0A..0x1F || code == 0x7F) return true
        }
        return false
    }

    private fun readLineBounded(
        input: InputStream,
        maxLineBytes: Int,
        totalBytes: IntArray,
        allowCleanEof: Boolean,
        deadlineNanos: Long? = null
    ): String? {
        val out = ByteArrayOutputStream(128)
        var lineBytes = 0
        while (true) {
            if (deadlineNanos != null && System.nanoTime() > deadlineNanos) {
                throw SocketTimeoutException("HTTP header read deadline exceeded")
            }
            val b = input.read()
            if (deadlineNanos != null && System.nanoTime() > deadlineNanos) {
                throw SocketTimeoutException("HTTP header read deadline exceeded")
            }
            if (b == -1) {
                if (lineBytes == 0 && allowCleanEof) {
                    return null
                }
                throw HttpProxyParseException("Unexpected EOF while reading HTTP request")
            }
            totalBytes[0]++
            if (totalBytes[0] > MAX_HEADER_BYTES) {
                throw HttpProxyParseException("HTTP header block exceeds $MAX_HEADER_BYTES bytes")
            }
            lineBytes++
            if (lineBytes > maxLineBytes) {
                throw HttpProxyParseException("HTTP line exceeds $maxLineBytes bytes")
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val length = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                for (i in 0 until length) {
                    val unsigned = bytes[i].toInt() and 0xFF
                    if (unsigned in 0x00..0x08 || unsigned in 0x0A..0x1F || unsigned == 0x7F) {
                        throw HttpProxyParseException("HTTP line contains disallowed control character")
                    }
                }
                return String(bytes, 0, length, Charsets.ISO_8859_1)
            }
            out.write(b)
        }
    }
}
