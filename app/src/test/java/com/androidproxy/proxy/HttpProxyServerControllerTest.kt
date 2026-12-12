package com.fentanyl.proxy

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class HttpProxyServerControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var configRepository: ProxyConfigRepository
    private lateinit var logRepository: ConnectionLogRepository
    private lateinit var controller: HttpProxyServerController
    private var proxyPort: Int = 0

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        configRepository = ProxyConfigRepository.inDirectory(tempFolder.root, vault)
        proxyPort = findFreeNonPrivilegedPort()
        configRepository.updatePort(proxyPort)
        logRepository = ConnectionLogRepository()
        controller = HttpProxyServerController(
            configRepository = configRepository,
            connectionLogRepository = logRepository,
            headerReadTimeoutMs = 5_000,
            upstreamConnectTimeoutMs = 3_000
        )
    }

    @After
    fun tearDown() {
        controller.stop()
    }

    @Test
    fun forwardsGetAndPostRequestsStrippingHopByHopAndProxyAuthHeaders() {
        val capturedRequest = AtomicReference<String>()
        val upstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstream.localPort
        val upstreamThread = Thread {
            try {
                repeat(2) {
                    upstream.accept().use { client ->
                        val input = client.getInputStream()
                        val rawHeaders = readHeadersRaw(input)
                        val contentLength = extractContentLength(rawHeaders)
                        val body = if (contentLength > 0) {
                            String(input.readNBytes(contentLength), Charsets.UTF_8)
                        } else {
                            ""
                        }
                        capturedRequest.set(rawHeaders + body)
                        val respBody = "echo:$body"
                        val resp = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: ${respBody.toByteArray(Charsets.UTF_8).size}\r\n" +
                            "Connection: close\r\n\r\n" +
                            respBody
                        client.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                        client.getOutputStream().flush()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val status = controller.start()
            assertEquals(ProxyStatus.Running(proxyPort), status)

            // 1) Passwordless GET with hop-by-hop headers and embedded URL credentials
            val getRaw = "GET http://alice:UrlSecret@127.0.0.1:$upstreamPort/hello?x=1 HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$upstreamPort\r\n" +
                "Proxy-Authorization: Basic dXNlcjpwYXNz\r\n" +
                "Proxy-Connection: keep-alive\r\n" +
                "Connection: keep-alive, X-Hop-Secret\r\n" +
                "Keep-Alive: timeout=10\r\n" +
                "X-Hop-Secret: should-not-forward\r\n" +
                "X-Keep-Me: preserved\r\n\r\n"

            val getResponse = sendRawAndReadAll(proxyPort, getRaw)
            assertTrue(getResponse.startsWith("HTTP/1.1 200 OK"))
            assertTrue(getResponse.endsWith("echo:"))

            val seenGet = capturedRequest.get()
            assertTrue(seenGet.startsWith("GET /hello?x=1 HTTP/1.1\r\n"))
            assertTrue(seenGet.contains("X-Keep-Me: preserved"))
            assertTrue(seenGet.contains("Connection: close"))
            assertFalse(seenGet.contains("Proxy-Authorization"))
            assertFalse(seenGet.contains("Proxy-Connection"))
            assertFalse(seenGet.contains("Keep-Alive"))
            assertFalse(seenGet.contains("X-Hop-Secret"))

            // 2) POST with Content-Length body
            val payload = "{\"msg\":\"hello-proxy\"}"
            val postRaw = "POST http://127.0.0.1:$upstreamPort/submit HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$upstreamPort\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${payload.toByteArray(Charsets.UTF_8).size}\r\n\r\n" +
                payload

            val postResponse = sendRawAndReadAll(proxyPort, postRaw)
            assertTrue(postResponse.startsWith("HTTP/1.1 200 OK"))
            assertTrue(postResponse.endsWith("echo:$payload"))
            assertTrue(capturedRequest.get().startsWith("POST /submit HTTP/1.1\r\n"))

            // Verify logs recorded and credentials redacted
            val logs = logRepository.entries.value
            assertTrue(logs.size >= 2)
            assertEquals(LogSource.HTTP_PROXY, logs[0].source)
            assertEquals("GET", logs[0].eventType)
            assertEquals("200", logs[0].status)
            assertFalse(logs.any { it.toString().contains("UrlSecret") || it.toString().contains("dXNlcjpwYXNz") })
        } finally {
            upstream.close()
            upstreamThread.join(2_000)
        }
    }

    @Test
    fun forwardsChunkedPostBody() {
        val receivedBody = AtomicReference<String>()
        val upstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstream.localPort
        val upstreamThread = Thread {
            try {
                upstream.accept().use { client ->
                    val input = client.getInputStream()
                    val headers = readHeadersRaw(input)
                    val reader = BufferedReader(InputStreamReader(input, Charsets.ISO_8859_1))
                    val sb = StringBuilder()
                    while (true) {
                        val sizeLine = reader.readLine() ?: break
                        val size = sizeLine.trim().toInt(16)
                        if (size == 0) {
                            reader.readLine()
                            break
                        }
                        val buf = CharArray(size)
                        var off = 0
                        while (off < size) {
                            val r = reader.read(buf, off, size - off)
                            if (r == -1) break
                            off += r
                        }
                        sb.append(buf, 0, off)
                        reader.readLine()
                    }
                    receivedBody.set(headers + sb.toString())
                    val resp = "HTTP/1.1 201 Created\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                    client.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                    client.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            controller.start()
            val chunkedReq = "POST http://127.0.0.1:$upstreamPort/chunked HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$upstreamPort\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "5\r\nhello\r\n" +
                "6\r\n world\r\n" +
                "0\r\n\r\n"

            val resp = sendRawAndReadAll(proxyPort, chunkedReq)
            assertTrue(resp.startsWith("HTTP/1.1 201 Created"))
            assertTrue(resp.endsWith("OK"))
            assertTrue(receivedBody.get().contains("Transfer-Encoding: chunked"))
            assertTrue(receivedBody.get().endsWith("hello world"))
        } finally {
            upstream.close()
            upstreamThread.join(2_000)
        }
    }

    @Test
    fun relaysBidirectionalTcpTrafficOverConnectTunnel() {
        val echoServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val echoPort = echoServer.localPort
        val echoThread = Thread {
            try {
                echoServer.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val out = sock.getOutputStream()
                    while (true) {
                        val line = reader.readLine() ?: break
                        out.write("ECHO:$line\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                        if (line == "bye") break
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            controller.start()
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))

                out.write("CONNECT 127.0.0.1:$echoPort HTTP/1.1\r\nHost: 127.0.0.1:$echoPort\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()

                val statusLine = reader.readLine()
                assertEquals("HTTP/1.1 200 Connection Established", statusLine)
                assertEquals("", reader.readLine())

                // Bidirectional opaque traffic
                out.write("ping-1\n".toByteArray(Charsets.UTF_8))
                out.flush()
                assertEquals("ECHO:ping-1", reader.readLine())

                out.write("bye\n".toByteArray(Charsets.UTF_8))
                out.flush()
                assertEquals("ECHO:bye", reader.readLine())
            }

            val connectLog = logRepository.entries.value.lastOrNull { it.eventType == "CONNECT" }
            assertEquals("200", connectLog?.status)
            assertEquals("127.0.0.1:$echoPort", connectLog?.target)
        } finally {
            echoServer.close()
            echoThread.join(2_000)
        }
    }

    @Test
    fun returns400ForMalformedAuthorityAnd502ForUnreachableTarget() {
        controller.start()

        val badResp = sendRawAndReadAll(proxyPort, "CONNECT not-a-port HTTP/1.1\r\n\r\n")
        assertTrue(badResp.startsWith("HTTP/1.1 400 Bad Request"))

        // Reserve and immediately close a port so connecting to it refuses cleanly -> 502
        val closedPort = findFreeNonPrivilegedPort()
        val gatewayConnectResp = sendRawAndReadAll(
            proxyPort,
            "CONNECT 127.0.0.1:$closedPort HTTP/1.1\r\nHost: 127.0.0.1:$closedPort\r\n\r\n"
        )
        assertTrue(gatewayConnectResp.startsWith("HTTP/1.1 502 Bad Gateway"))

        val gatewayHttpResp = sendRawAndReadAll(
            proxyPort,
            "GET http://127.0.0.1:$closedPort/test HTTP/1.1\r\nHost: 127.0.0.1:$closedPort\r\n\r\n"
        )
        assertTrue(gatewayHttpResp.startsWith("HTTP/1.1 502 Bad Gateway"))

        val statuses = logRepository.entries.value.map { it.status }
        assertTrue("400" in statuses)
        assertTrue("502" in statuses)
    }

    @Test
    fun enforces407BasicAuthWhenEnabledAndNeverLogsSecrets() {
        val upstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstream.localPort
        val upstreamThread = Thread {
            try {
                upstream.accept().use { client ->
                    readHeadersRaw(client.getInputStream())
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nAUTH"
                    client.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                    client.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val secretPassword = "TopSecretProxyPassword!99"
            configRepository.setAuthEnabled(true)
            configRepository.updateUsername("proxyuser")
            controller.start()

            // Fail-closed when no password saved yet
            val noPwResp = sendRawAndReadAll(
                proxyPort,
                "GET http://127.0.0.1:$upstreamPort/secret HTTP/1.1\r\nHost: 127.0.0.1:$upstreamPort\r\n\r\n"
            )
            assertTrue(noPwResp.startsWith("HTTP/1.1 407 Proxy Authentication Required"))
            assertTrue(noPwResp.contains("Proxy-Authenticate: Basic realm=\"fentanyl\""))

            // Set password in encrypted vault
            configRepository.setPassword(secretPassword)

            // Wrong credentials -> 407
            val wrongHeader = "Basic " + Base64.getEncoder().encodeToString("proxyuser:wrong".toByteArray(Charsets.UTF_8))
            val wrongResp = sendRawAndReadAll(
                proxyPort,
                "GET http://127.0.0.1:$upstreamPort/secret HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$upstreamPort\r\n" +
                    "Proxy-Authorization: $wrongHeader\r\n\r\n"
            )
            assertTrue(wrongResp.startsWith("HTTP/1.1 407 Proxy Authentication Required"))

            // Valid credentials -> 200
            val validToken = Base64.getEncoder().encodeToString("proxyuser:$secretPassword".toByteArray(Charsets.UTF_8))
            val validResp = sendRawAndReadAll(
                proxyPort,
                "GET http://127.0.0.1:$upstreamPort/secret HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$upstreamPort\r\n" +
                    "Proxy-Authorization: Basic $validToken\r\n\r\n"
            )
            assertTrue(validResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(validResp.endsWith("AUTH"))

            // Logs must never contain the password or base64 auth token
            val allLogs = logRepository.entries.value.joinToString("\n") { it.toString() }
            assertFalse(allLogs.contains(secretPassword))
            assertFalse(allLogs.contains(validToken))
            assertTrue(logRepository.entries.value.any { it.status == "407" })
            assertTrue(logRepository.entries.value.any { it.status == "200" })
        } finally {
            upstream.close()
            upstreamThread.join(2_000)
        }
    }

    @Test
    fun stopReleasesListeningSocketAndTerminatesActiveTunnels() {
        val connectedLatch = CountDownLatch(1)
        val idleUpstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val idlePort = idleUpstream.localPort
        val upstreamThread = Thread {
            try {
                idleUpstream.accept().use { sock ->
                    connectedLatch.countDown()
                    sock.getInputStream().read() // blocks until proxy closes tunnel
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            assertEquals(ProxyStatus.Running(proxyPort), controller.start())
            assertTrue(controller.isRunning())

            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(
                    "CONNECT 127.0.0.1:$idlePort HTTP/1.1\r\nHost: 127.0.0.1:$idlePort\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                )
                client.getOutputStream().flush()
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                assertEquals("HTTP/1.1 200 Connection Established", reader.readLine())
                assertEquals("", reader.readLine())
                assertTrue(connectedLatch.await(3, TimeUnit.SECONDS))

                // Stop proxy while tunnel is active
                assertEquals(ProxyStatus.Stopped, controller.stop())
                assertFalse(controller.isRunning())
                assertEquals(ProxyStatus.Stopped, controller.status.value)

                // Active tunnel should terminate cleanly (EOF or IOException)
                val next = try {
                    client.getInputStream().read()
                } catch (_: Exception) {
                    -1
                }
                assertEquals(-1, next)
            }

            // Port must be released and immediately re-bindable
            ServerSocket(proxyPort).use { rebound ->
                assertEquals(proxyPort, rebound.localPort)
            }
        } finally {
            idleUpstream.close()
            upstreamThread.join(2_000)
        }
    }

    @Test
    fun fallsBackAcrossMultipleResolvedAddressesWhenFirstIsUnreachable() {
        val upstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstream.localPort
        val upstreamThread = Thread {
            try {
                upstream.accept().use { client ->
                    readHeadersRaw(client.getInputStream())
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 8\r\nConnection: close\r\n\r\nFALLBACK"
                    client.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                    client.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val fallbackPort = findFreeNonPrivilegedPort()
        val fallbackConfig = ProxyConfigRepository.inDirectory(tempFolder.newFolder("fallback-cfg"), vault)
        fallbackConfig.updatePort(fallbackPort)
        val fallbackLogs = ConnectionLogRepository()
        val fallbackController = HttpProxyServerController(
            configRepository = fallbackConfig,
            connectionLogRepository = fallbackLogs,
            headerReadTimeoutMs = 5_000,
            upstreamConnectTimeoutMs = 3_000,
            addressResolver = { host ->
                if (host == "dualstack.example.test") {
                    arrayOf(
                        InetAddress.getByName("127.0.0.2"),
                        InetAddress.getByName("127.0.0.1")
                    )
                } else {
                    InetAddress.getAllByName(host)
                }
            }
        )

        try {
            assertEquals(ProxyStatus.Running(fallbackPort), fallbackController.start())

            val resp = sendRawAndReadAll(
                fallbackPort,
                "GET http://dualstack.example.test:$upstreamPort/ok HTTP/1.1\r\n" +
                    "Host: dualstack.example.test:$upstreamPort\r\n\r\n"
            )
            assertTrue(resp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(resp.endsWith("FALLBACK"))
            assertTrue(fallbackLogs.entries.value.any { it.status == "200" })
        } finally {
            fallbackController.stop()
            upstream.close()
            upstreamThread.join(2_000)
        }
    }

    @Test
    fun orderAddressesPreferIpv4PlacesIpv4BeforeIpv6PreservingRelativeOrder() {
        val v6First = InetAddress.getByName("2001:db8::1")
        val v4First = InetAddress.getByName("192.0.2.10")
        val v6Second = InetAddress.getByName("::1")
        val v4Second = InetAddress.getByName("127.0.0.1")

        val ordered = HttpProxyServerController.orderAddressesPreferIpv4(
            arrayOf(v6First, v4First, v6Second, v4Second)
        )

        assertEquals(listOf(v4First, v4Second, v6First, v6Second), ordered)
    }

    private fun sendRawAndReadAll(port: Int, rawRequest: String): String {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            sock.getOutputStream().write(rawRequest.toByteArray(Charsets.ISO_8859_1))
            sock.getOutputStream().flush()
            return String(sock.getInputStream().readAllBytes(), Charsets.ISO_8859_1)
        }
    }

    private fun readHeadersRaw(input: java.io.InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) break
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        return sb.toString()
    }

    private fun extractContentLength(rawHeaders: String): Int {
        for (line in rawHeaders.split("\r\n")) {
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                return line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        return 0
    }

    private fun findFreeNonPrivilegedPort(): Int {
        ServerSocket(0).use { socket ->
            return socket.localPort
        }
    }
}
