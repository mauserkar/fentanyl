package com.fentanyl.proxy

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

sealed interface ProxyStatus {
    data object Stopped : ProxyStatus
    data object Starting : ProxyStatus
    data class Running(val port: Int) : ProxyStatus
    data class Error(val message: String) : ProxyStatus
}

/**
 * Pure-Kotlin HTTP/1.1 forward proxy and HTTPS `CONNECT` TCP tunnel server.
 *
 * Manages a [ServerSocket], bounded concurrent client connections, socket timeouts,
 * optional Basic authentication, and clean shutdown without Android framework dependencies.
 */
class HttpProxyServerController(
    private val configRepository: ProxyConfigRepository,
    private val authenticator: ProxyBasicAuthenticator = ProxyBasicAuthenticator(configRepository),
    private val connectionLogRepository: ConnectionLogRepository? = null,
    private val maxConcurrentConnections: Int = DEFAULT_MAX_CONCURRENT_CONNECTIONS,
    private val headerReadTimeoutMs: Int = DEFAULT_HEADER_READ_TIMEOUT_MS,
    private val upstreamConnectTimeoutMs: Int = DEFAULT_UPSTREAM_CONNECT_TIMEOUT_MS,
    private val upstreamReadTimeoutMs: Int = DEFAULT_UPSTREAM_READ_TIMEOUT_MS,
    private val tunnelIdleTimeoutMs: Int = DEFAULT_TUNNEL_IDLE_TIMEOUT_MS,
    private val addressResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
) {
    private class ClientBodyFramingException(message: String) : IOException(message)
    private data class UpstreamConnectResult(val socket: Socket?, val errorReason: String?)

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var serverScope: CoroutineScope? = null
    private var serverDispatcher: ExecutorCoroutineDispatcher? = null
    private val activeSockets: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    private val _status = MutableStateFlow<ProxyStatus>(ProxyStatus.Stopped)
    val status: StateFlow<ProxyStatus> = _status.asStateFlow()

    fun start(portOverride: Int? = null): ProxyStatus = synchronized(lock) {
        val existing = serverSocket
        if (existing != null && !existing.isClosed) {
            return _status.value
        }

        _status.value = ProxyStatus.Starting
        var createdSocket: ServerSocket? = null
        var createdDispatcher: ExecutorCoroutineDispatcher? = null
        try {
            val requestedPort = portOverride ?: configRepository.getConfig().port
            if (portOverride == null || portOverride != 0) {
                ProxyConfigRepository.validatePort(requestedPort)
            }

            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(requestedPort))
            }
            createdSocket = socket

            val dispatcher = createBoundedDispatcher()
            createdDispatcher = dispatcher
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val permits = Semaphore(maxConcurrentConnections)

            serverSocket = socket
            serverDispatcher = dispatcher
            serverScope = scope

            val boundPort = socket.localPort
            val running = ProxyStatus.Running(boundPort)
            _status.value = running

            scope.launch {
                acceptLoop(socket, scope, permits)
            }

            running
        } catch (e: Exception) {
            safeClose(createdSocket)
            serverSocket = null
            serverScope?.cancel()
            serverScope = null
            serverDispatcher = null
            runCatching { createdDispatcher?.close() }
            val error = ProxyStatus.Error(e.message ?: "Failed to start HTTP proxy server")
            _status.value = error
            error
        }
    }

    fun stop(): ProxyStatus = synchronized(lock) {
        val currentSocket = serverSocket
        val currentScope = serverScope
        val currentDispatcher = serverDispatcher
        serverSocket = null
        serverScope = null
        serverDispatcher = null

        safeClose(currentSocket)

        val socketsSnapshot = activeSockets.toList()
        activeSockets.clear()
        for (socket in socketsSnapshot) {
            safeClose(socket)
        }

        currentScope?.cancel()
        runCatching { currentDispatcher?.close() }

        _status.value = ProxyStatus.Stopped
        ProxyStatus.Stopped
    }

    fun isRunning(): Boolean = synchronized(lock) {
        val s = serverSocket
        s != null && !s.isClosed
    }

    private fun createBoundedDispatcher(): ExecutorCoroutineDispatcher {
        val poolSize = maxConcurrentConnections * 2 + 2
        val threadCounter = AtomicInteger(0)
        val threadFactory = ThreadFactory { runnable ->
            Thread(runnable, "http-proxy-worker-${threadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
        val executor = ThreadPoolExecutor(
            poolSize,
            poolSize,
            WORKER_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            threadFactory
        ).apply {
            allowCoreThreadTimeOut(true)
        }
        return executor.asCoroutineDispatcher()
    }

    private fun acceptLoop(listenSocket: ServerSocket, scope: CoroutineScope, permits: Semaphore) {
        while (scope.isActive && !listenSocket.isClosed) {
            val clientSocket = try {
                listenSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (listenSocket.isClosed) break
                continue
            }

            if (!permits.tryAcquire()) {
                try {
                    clientSocket.soTimeout = 2_000
                    writeErrorResponse(clientSocket.getOutputStream(), 503, "Service Unavailable")
                } catch (_: IOException) {
                } finally {
                    safeClose(clientSocket)
                }
                continue
            }

            activeSockets.add(clientSocket)
            if (listenSocket.isClosed || !scope.isActive) {
                activeSockets.remove(clientSocket)
                safeClose(clientSocket)
                permits.release()
                break
            }

            val job = scope.launch {
                handleClient(clientSocket)
            }
            job.invokeOnCompletion {
                activeSockets.remove(clientSocket)
                safeClose(clientSocket)
                permits.release()
            }
        }
    }

    private suspend fun handleClient(clientSocket: Socket) {
        val clientIp = clientSocket.inetAddress?.hostAddress ?: "unknown"
        val clientIn: InputStream
        val clientOut: OutputStream
        try {
            clientSocket.soTimeout = headerReadTimeoutMs
            clientIn = clientSocket.getInputStream()
            clientOut = clientSocket.getOutputStream()
        } catch (_: IOException) {
            return
        }

        val headerDeadlineNanos = System.nanoTime() + headerReadTimeoutMs * 1_000_000L
        val deadlineClientIn = DeadlineInputStream(
            socket = clientSocket,
            delegate = clientIn,
            deadlineNanos = headerDeadlineNanos,
            initialTimeoutMs = headerReadTimeoutMs
        )

        val request = try {
            HttpProxyParser.parse(deadlineClientIn, deadlineNanos = headerDeadlineNanos) ?: return
        } catch (e: HttpProxyParseException) {
            safeWriteError(clientOut, 400, "Bad Request")
            recordLog(
                clientIp = clientIp,
                eventType = "BAD_REQUEST",
                target = null,
                status = "400",
                summary = "400 Bad Request (${e.message ?: "malformed request"})"
            )
            return
        } catch (_: IOException) {
            return
        }

        val logTarget = when (request) {
            is ParsedProxyRequest.Connect -> formatAuthority(request.targetHost, request.targetPort)
            is ParsedProxyRequest.Http -> request.rawTarget
        }

        if (!authenticator.isAuthorized(request.proxyAuthorization)) {
            safeWriteProxyAuthRequired(clientOut)
            recordLog(
                clientIp = clientIp,
                eventType = request.method,
                target = logTarget,
                status = "407",
                summary = "${request.method} ${ConnectionLogRepository.sanitizeTarget(logTarget)} -> 407"
            )
            return
        }

        when (request) {
            is ParsedProxyRequest.Connect -> handleConnect(clientSocket, clientIn, clientOut, clientIp, request)
            is ParsedProxyRequest.Http -> handleHttp(clientSocket, clientIn, clientOut, clientIp, request)
        }
    }

    private suspend fun handleConnect(
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        clientIp: String,
        request: ParsedProxyRequest.Connect
    ) {
        val authority = formatAuthority(request.targetHost, request.targetPort)
        val connectResult = connectUpstream(request.targetHost, request.targetPort)
        val upstream = connectResult.socket
        if (upstream == null) {
            val reason = connectResult.errorReason ?: "ConnectFailed"
            safeWriteError(clientOut, 502, "Bad Gateway")
            recordLog(
                clientIp = clientIp,
                eventType = "CONNECT",
                target = authority,
                status = "502",
                summary = "CONNECT $authority -> 502 ($reason)"
            )
            return
        }

        activeSockets.add(upstream)
        try {
            clientSocket.soTimeout = tunnelIdleTimeoutMs
            upstream.soTimeout = tunnelIdleTimeoutMs

            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            recordLog(
                clientIp = clientIp,
                eventType = "CONNECT",
                target = authority,
                status = "200",
                summary = "CONNECT $authority -> 200"
            )

            val upstreamIn = upstream.getInputStream()
            val upstreamOut = upstream.getOutputStream()

            coroutineScope {
                val clientToUpstream = launch {
                    try {
                        copyStream(clientIn, upstreamOut)
                        runCatching { upstream.shutdownOutput() }
                    } catch (_: IOException) {
                        safeClose(upstream)
                        safeClose(clientSocket)
                    }
                }
                val upstreamToClient = launch {
                    try {
                        copyStream(upstreamIn, clientOut)
                        runCatching { clientSocket.shutdownOutput() }
                    } catch (_: IOException) {
                        safeClose(clientSocket)
                        safeClose(upstream)
                    }
                }
                clientToUpstream.join()
                upstreamToClient.join()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            // Connection closed mid-tunnel
        } finally {
            activeSockets.remove(upstream)
            safeClose(upstream)
        }
    }

    private fun handleHttp(
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        clientIp: String,
        request: ParsedProxyRequest.Http
    ) {
        val sanitizedTarget = ConnectionLogRepository.sanitizeTarget(request.rawTarget)
        val connectResult = connectUpstream(request.targetHost, request.targetPort)
        val upstream = connectResult.socket
        if (upstream == null) {
            val reason = connectResult.errorReason ?: "ConnectFailed"
            safeWriteError(clientOut, 502, "Bad Gateway")
            recordLog(
                clientIp = clientIp,
                eventType = request.method,
                target = request.rawTarget,
                status = "502",
                summary = "${request.method} $sanitizedTarget -> 502 ($reason)"
            )
            return
        }

        activeSockets.add(upstream)
        var responseStarted = false
        try {
            clientSocket.soTimeout = headerReadTimeoutMs
            upstream.soTimeout = upstreamReadTimeoutMs
            val upstreamOut = upstream.getOutputStream()
            val upstreamIn = upstream.getInputStream()

            val headerBuilder = StringBuilder(256)
            headerBuilder.append(request.method)
                .append(' ')
                .append(request.originFormTarget)
                .append(" HTTP/1.1\r\n")
            for (header in request.headers) {
                headerBuilder.append(header.name)
                    .append(": ")
                    .append(header.value)
                    .append("\r\n")
            }
            headerBuilder.append("Connection: close\r\n\r\n")
            upstreamOut.write(headerBuilder.toString().toByteArray(Charsets.ISO_8859_1))

            if (request.isChunked) {
                forwardChunkedBody(clientIn, upstreamOut)
            } else if (request.contentLength != null && request.contentLength > 0L) {
                copyExactBytes(clientIn, upstreamOut, request.contentLength)
            }
            upstreamOut.flush()

            val responseStatus = relayHttpResponse(upstreamIn, clientOut) {
                responseStarted = true
            }
            clientOut.flush()

            recordLog(
                clientIp = clientIp,
                eventType = request.method,
                target = request.rawTarget,
                status = responseStatus,
                summary = "${request.method} $sanitizedTarget -> $responseStatus"
            )
        } catch (e: ClientBodyFramingException) {
            if (!responseStarted) {
                safeWriteError(clientOut, 400, "Bad Request")
                recordLog(
                    clientIp = clientIp,
                    eventType = request.method,
                    target = request.rawTarget,
                    status = "400",
                    summary = "${request.method} $sanitizedTarget -> 400 (${e.message ?: "malformed body"})"
                )
            }
        } catch (e: IOException) {
            if (!responseStarted) {
                val reason = e.javaClass.simpleName
                safeWriteError(clientOut, 502, "Bad Gateway")
                recordLog(
                    clientIp = clientIp,
                    eventType = request.method,
                    target = request.rawTarget,
                    status = "502",
                    summary = "${request.method} $sanitizedTarget -> 502 ($reason)"
                )
            }
        } finally {
            activeSockets.remove(upstream)
            safeClose(upstream)
        }
    }

    private fun connectUpstream(host: String, port: Int): UpstreamConnectResult {
        val resolved = try {
            addressResolver(host)
        } catch (e: Exception) {
            return UpstreamConnectResult(null, e.javaClass.simpleName)
        }
        val candidates = orderAddressesPreferIpv4(resolved)
        if (candidates.isEmpty()) {
            return UpstreamConnectResult(null, "NoAddresses")
        }
        val attemptTimeoutMs = if (candidates.size > 1) {
            minOf(upstreamConnectTimeoutMs, MULTI_ADDRESS_ATTEMPT_TIMEOUT_MS)
        } else {
            upstreamConnectTimeoutMs
        }
        var lastError: Exception? = null
        for (address in candidates) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(address, port), attemptTimeoutMs)
                return UpstreamConnectResult(socket, null)
            } catch (e: Exception) {
                safeClose(socket)
                lastError = e
            }
        }
        return UpstreamConnectResult(null, lastError?.javaClass?.simpleName ?: "ConnectFailed")
    }

    private fun relayHttpResponse(
        upstreamIn: InputStream,
        clientOut: OutputStream,
        onResponseStarted: () -> Unit
    ): String {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var statusCode: String? = null
        val firstLineBuf = ByteArrayOutputStream(64)
        var firstLineDone = false
        var started = false

        while (true) {
            val read = upstreamIn.read(buffer)
            if (read == -1) break
            if (!firstLineDone) {
                for (i in 0 until read) {
                    val b = buffer[i].toInt() and 0xFF
                    if (b == '\n'.code || firstLineBuf.size() >= 128) {
                        firstLineDone = true
                        statusCode = parseStatusCode(String(firstLineBuf.toByteArray(), Charsets.ISO_8859_1))
                        break
                    }
                    if (b != '\r'.code) {
                        firstLineBuf.write(b)
                    }
                }
            }
            if (!started) {
                started = true
                onResponseStarted()
            }
            clientOut.write(buffer, 0, read)
        }

        if (statusCode == null && firstLineBuf.size() > 0) {
            statusCode = parseStatusCode(String(firstLineBuf.toByteArray(), Charsets.ISO_8859_1))
        }
        return statusCode ?: "200"
    }

    private fun parseStatusCode(statusLine: String): String? {
        val parts = statusLine.trim().split(' ')
        if (parts.size >= 2 && parts[0].startsWith("HTTP/", ignoreCase = true)) {
            val code = parts[1]
            if (code.length == 3 && code.all { it in '0'..'9' }) {
                return code
            }
        }
        return null
    }

    private fun forwardChunkedBody(input: InputStream, output: OutputStream) {
        while (true) {
            val sizeLineBytes = readRawLineBytes(input, MAX_CHUNK_LINE_BYTES)
            if (sizeLineBytes.size < 2 ||
                sizeLineBytes[sizeLineBytes.size - 2] != '\r'.code.toByte() ||
                sizeLineBytes[sizeLineBytes.size - 1] != '\n'.code.toByte()
            ) {
                throw ClientBodyFramingException("Chunk size line must terminate with CRLF")
            }
            val sizeLine = String(sizeLineBytes, 0, sizeLineBytes.size - 2, Charsets.ISO_8859_1)
            val semiIndex = sizeLine.indexOf(';')
            val hexPart = (if (semiIndex >= 0) sizeLine.substring(0, semiIndex) else sizeLine).trim()
            if (!CHUNK_SIZE_HEX_REGEX.matches(hexPart)) {
                throw ClientBodyFramingException("Invalid chunk size: $hexPart")
            }
            val chunkSize = hexPart.toLongOrNull(16)
                ?: throw ClientBodyFramingException("Chunk size out of range: $hexPart")

            output.write(sizeLineBytes)

            if (chunkSize == 0L) {
                var trailerCount = 0
                var trailerBytes = 0
                while (true) {
                    val trailerLine = readRawLineBytes(input, MAX_CHUNK_LINE_BYTES)
                    if (trailerLine.size < 2 ||
                        trailerLine[trailerLine.size - 2] != '\r'.code.toByte() ||
                        trailerLine[trailerLine.size - 1] != '\n'.code.toByte()
                    ) {
                        throw ClientBodyFramingException("Chunk trailer line must terminate with CRLF")
                    }
                    trailerBytes += trailerLine.size
                    if (trailerBytes > MAX_CHUNK_TRAILER_BYTES) {
                        throw ClientBodyFramingException("Chunk trailers exceed $MAX_CHUNK_TRAILER_BYTES bytes")
                    }
                    if (trailerLine.size == 2) {
                        output.write(trailerLine)
                        return
                    }
                    trailerCount++
                    if (trailerCount > MAX_CHUNK_TRAILERS) {
                        throw ClientBodyFramingException("Chunk trailer count exceeds $MAX_CHUNK_TRAILERS")
                    }
                    output.write(trailerLine)
                }
            }

            copyExactBytes(input, output, chunkSize)
            val cr = input.read()
            val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) {
                throw ClientBodyFramingException("Expected CRLF after chunk data")
            }
            output.write(cr)
            output.write(lf)
        }
    }

    private fun readRawLineBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(64)
        var count = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                throw ClientBodyFramingException("Unexpected EOF while reading chunked body")
            }
            out.write(b)
            count++
            if (b == '\n'.code) {
                return out.toByteArray()
            }
            if (count >= maxBytes) {
                throw ClientBodyFramingException("Chunk line exceeds $maxBytes bytes")
            }
        }
    }

    private fun copyExactBytes(input: InputStream, output: OutputStream, byteCount: Long) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var remaining = byteCount
        while (remaining > 0L) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == -1) {
                throw ClientBodyFramingException("Unexpected EOF while reading request body")
            }
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun formatAuthority(host: String, port: Int): String =
        if (host.contains(':') && !host.startsWith('[')) "[$host]:$port" else "$host:$port"

    private class DeadlineInputStream(
        private val socket: Socket,
        private val delegate: InputStream,
        private val deadlineNanos: Long,
        initialTimeoutMs: Int
    ) : InputStream() {
        private var lastSetTimeoutMs: Int = initialTimeoutMs

        override fun read(): Int {
            enforceDeadline()
            return delegate.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            enforceDeadline()
            return delegate.read(b, off, len)
        }

        private fun enforceDeadline() {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw SocketTimeoutException("HTTP header read deadline exceeded")
            }
            val remainingMs = ((remainingNanos + 999_999L) / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            if (remainingMs < lastSetTimeoutMs - 500 || (remainingMs <= 500 && remainingMs < lastSetTimeoutMs)) {
                socket.soTimeout = remainingMs
                lastSetTimeoutMs = remainingMs
            }
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun writeErrorResponse(output: OutputStream, statusCode: Int, reason: String) {
        val response = "HTTP/1.1 $statusCode $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(response.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun safeWriteError(output: OutputStream, statusCode: Int, reason: String) {
        try {
            writeErrorResponse(output, statusCode, reason)
        } catch (_: IOException) {
        }
    }

    private fun safeWriteProxyAuthRequired(output: OutputStream) {
        try {
            val response = "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                "Proxy-Authenticate: ${ProxyBasicAuthenticator.PROXY_AUTHENTICATE_CHALLENGE}\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            output.write(response.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        } catch (_: IOException) {
        }
    }

    private fun recordLog(
        clientIp: String,
        eventType: String,
        target: String?,
        status: String,
        summary: String
    ) {
        connectionLogRepository?.record(
            source = LogSource.HTTP_PROXY,
            eventType = eventType,
            clientAddress = clientIp,
            target = target,
            status = status,
            summary = summary
        )
    }

    private fun safeClose(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun safeClose(socket: ServerSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CONNECTIONS = 64
        const val DEFAULT_HEADER_READ_TIMEOUT_MS = 15_000
        const val DEFAULT_UPSTREAM_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_UPSTREAM_READ_TIMEOUT_MS = 30_000
        const val DEFAULT_TUNNEL_IDLE_TIMEOUT_MS = 600_000
        private const val MULTI_ADDRESS_ATTEMPT_TIMEOUT_MS = 4_000
        private const val WORKER_KEEP_ALIVE_SECONDS = 30L
        private const val IO_BUFFER_SIZE = 8192
        private const val MAX_CHUNK_LINE_BYTES = 4096
        private const val MAX_CHUNK_TRAILERS = 100
        private const val MAX_CHUNK_TRAILER_BYTES = 16 * 1024
        private val CHUNK_SIZE_HEX_REGEX = Regex("^[0-9a-fA-F]+$")

        internal fun orderAddressesPreferIpv4(addresses: Array<InetAddress>): List<InetAddress> {
            val ipv4 = ArrayList<InetAddress>(addresses.size)
            val other = ArrayList<InetAddress>(addresses.size)
            for (address in addresses) {
                if (address is Inet4Address) {
                    ipv4.add(address)
                } else {
                    other.add(address)
                }
            }
            ipv4.addAll(other)
            return ipv4
        }
    }
}
