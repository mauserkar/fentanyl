package com.fentanyl.client

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeyAlgorithm
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import com.fentanyl.server.ServerHostKeyProvider
import com.fentanyl.server.SystemShellFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.io.nio2.Nio2ServiceFactoryFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.PublicKey
import kotlin.concurrent.thread

class SshClientSessionManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var keyManager: SshKeyManager
    private lateinit var profileRepository: ProfileRepository
    private lateinit var knownHostsRepository: KnownHostsRepository
    private lateinit var connectionLogRepository: ConnectionLogRepository
    private lateinit var sessionManager: SshClientSessionManager
    private lateinit var server: SshServer
    private val authorizedKeys = mutableListOf<PublicKey>()
    private var serverPort: Int = 0

    private fun testShellExecutable(): String =
        if (File(SystemShellFactory.DEFAULT_SHELL_EXECUTABLE).exists()) {
            SystemShellFactory.DEFAULT_SHELL_EXECUTABLE
        } else {
            "/bin/sh"
        }

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        keyManager = SshKeyManager(vault)
        profileRepository = ProfileRepository.inDirectory(tempFolder.root, vault)
        knownHostsRepository = KnownHostsRepository.inDirectory(tempFolder.root)
        connectionLogRepository = ConnectionLogRepository()
        sessionManager = SshClientSessionManager(
            profileRepository = profileRepository,
            knownHostsRepository = knownHostsRepository,
            keyManager = keyManager,
            connectionLogRepository = connectionLogRepository
        )

        val hostKeyProvider = ServerHostKeyProvider.inDirectory(tempFolder.root, crypto)
        serverPort = ServerSocket(0).use { it.localPort }
        server = SshServer.setUpDefaultServer().apply {
            ioServiceFactoryFactory = Nio2ServiceFactoryFactory()
            port = serverPort
            keyPairProvider = hostKeyProvider
            setPasswordAuthenticator { username, password, _ ->
                username == "alice" && password == "secret123"
            }
            setPublickeyAuthenticator { username, key, _ ->
                username == "alice" && authorizedKeys.any { KeyUtils.compareKeys(it, key) }
            }
            shellFactory = SystemShellFactory(
                workingDir = tempFolder.root,
                tmpDir = File(tempFolder.root, "tmp"),
                shellExecutable = testShellExecutable()
            )
            forwardingFilter = AcceptAllForwardingFilter.INSTANCE
            start()
        }
    }

    @After
    fun tearDown() {
        sessionManager.disconnect()
        try {
            server.stop(true)
        } catch (_: Exception) {
        }
    }

    @Test
    fun passwordAuthWithTofuPromptAndShellIoWorks() = runBlocking {
        val profile = profileRepository.saveProfile(
            profile = ConnectionProfile(
                label = "Loopback Password",
                host = "127.0.0.1",
                port = serverPort,
                username = "alice",
                authMethod = ClientAuthMethod.PASSWORD
            ),
            password = "secret123"
        )

        val connectDeferred = async(Dispatchers.IO) {
            sessionManager.connect(profile)
        }

        val prompt = waitForValue(5_000L) { sessionManager.pendingHostKeyPrompt.value }
        assertEquals("127.0.0.1", prompt.host)
        assertEquals(serverPort, prompt.port)
        sessionManager.respondToHostKeyPrompt(true)

        val state = connectDeferred.await()
        assertTrue("Expected Connected, got $state", state is ClientSessionState.Connected)

        sessionManager.sendInput("echo client_shell_ok\n")
        val outputMatched = waitForCondition(5_000L) {
            val snap = sessionManager.terminalBuffer.snapshot()
            val allText = (snap.scrollbackLines + snap.screenLines).joinToString("\n") { row ->
                row.joinToString("") { it.char.toString() }.trimEnd()
            }
            allText.contains("client_shell_ok")
        }
        assertTrue("Expected shell output to appear in terminal buffer", outputMatched)

        sessionManager.disconnect()
        assertEquals(ClientSessionState.Disconnected, sessionManager.state.value)

        val logs = connectionLogRepository.entries.value
        assertTrue(logs.all { it.source == LogSource.SSH_CLIENT })
        assertTrue("Expected CONNECT_START log", logs.any { it.eventType == "CONNECT_START" && it.target == "127.0.0.1:$serverPort" })
        assertTrue("Expected CONNECTED log", logs.any { it.eventType == "CONNECTED" && it.target == "127.0.0.1:$serverPort" })
        assertTrue("Expected DISCONNECT log", logs.any { it.eventType == "DISCONNECT" && it.target == "127.0.0.1:$serverPort" })
        val serialized = logs.joinToString("\n") { "${it.eventType} ${it.summary} ${it.target} ${it.status}" }
        assertFalse("Must never log SSH client password", serialized.contains("secret123"))
    }

    @Test
    fun ed25519KeyAuthAndLocalRemoteDynamicForwardingWorkAndCleanUp() = runBlocking {
        val storedKey = keyManager.generateKeyPair("client-ed25519", KeyAlgorithm.ED25519)
        authorizedKeys.add(keyManager.loadKeyPair(storedKey).public)

        val echoServer = ServerSocket(0)
        val echoThread = thread(isDaemon = true) {
            try {
                while (!echoServer.isClosed) {
                    val socket = echoServer.accept()
                    thread(isDaemon = true) {
                        socket.use { s ->
                            val line = s.getInputStream().bufferedReader().readLine()
                            if (line != null) {
                                s.getOutputStream().write("echo:$line\n".toByteArray(Charsets.UTF_8))
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        try {
            val profile = profileRepository.saveProfile(
                profile = ConnectionProfile(
                    label = "Loopback Key + Tunnels",
                    host = "127.0.0.1",
                    port = serverPort,
                    username = "alice",
                    authMethod = ClientAuthMethod.PUBLIC_KEY,
                    privateKeyId = storedKey.id,
                    tunnelRules = listOf(
                        TunnelRule(
                            type = TunnelType.LOCAL,
                            bindHost = "127.0.0.1",
                            localPort = 0,
                            targetHost = "127.0.0.1",
                            targetPort = echoServer.localPort
                        ),
                        TunnelRule(
                            type = TunnelType.REMOTE,
                            bindHost = "127.0.0.1",
                            localPort = 0,
                            targetHost = "127.0.0.1",
                            targetPort = echoServer.localPort
                        ),
                        TunnelRule(
                            type = TunnelType.DYNAMIC,
                            bindHost = "127.0.0.1",
                            localPort = 0
                        )
                    )
                )
            )

            val connectDeferred = async(Dispatchers.IO) {
                sessionManager.connect(profile)
            }
            waitForValue(5_000L) { sessionManager.pendingHostKeyPrompt.value }
            sessionManager.respondToHostKeyPrompt(true)

            val state = connectDeferred.await()
            assertTrue("Expected Connected, got $state", state is ClientSessionState.Connected)
            val connected = state as ClientSessionState.Connected
            assertEquals(3, connected.activeTunnels.size)

            val localTunnel = connected.activeTunnels.first { it.rule.type == TunnelType.LOCAL }
            val remoteTunnel = connected.activeTunnels.first { it.rule.type == TunnelType.REMOTE }
            val dynamicTunnel = connected.activeTunnels.first { it.rule.type == TunnelType.DYNAMIC }

            // Verify -L local forwarding
            Socket("127.0.0.1", localTunnel.boundPort).use { s ->
                s.soTimeout = 3_000
                s.getOutputStream().write("local_ping\n".toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                assertEquals("echo:local_ping", s.getInputStream().bufferedReader().readLine())
            }

            // Verify -R remote forwarding
            Socket("127.0.0.1", remoteTunnel.boundPort).use { s ->
                s.soTimeout = 3_000
                s.getOutputStream().write("remote_ping\n".toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                assertEquals("echo:remote_ping", s.getInputStream().bufferedReader().readLine())
            }

            // Verify -D SOCKS5 dynamic forwarding
            Socket("127.0.0.1", dynamicTunnel.boundPort).use { s ->
                s.soTimeout = 3_000
                val out = s.getOutputStream()
                val inp = s.getInputStream()

                // SOCKS5 greeting: VER=5, NMETHODS=1, METHOD=NO_AUTH(0)
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val greetingReply = ByteArray(2)
                assertEquals(2, inp.read(greetingReply))
                assertEquals(0x05.toByte(), greetingReply[0])
                assertEquals(0x00.toByte(), greetingReply[1])

                // SOCKS5 CONNECT to 127.0.0.1:echoServer.localPort
                val targetPort = echoServer.localPort
                out.write(
                    byteArrayOf(
                        0x05, 0x01, 0x00, 0x01,
                        127, 0, 0, 1,
                        ((targetPort shr 8) and 0xFF).toByte(),
                        (targetPort and 0xFF).toByte()
                    )
                )
                out.flush()

                val connectReply = ByteArray(10)
                var totalRead = 0
                while (totalRead < 10) {
                    val n = inp.read(connectReply, totalRead, 10 - totalRead)
                    if (n < 0) break
                    totalRead += n
                }
                assertEquals(10, totalRead)
                assertEquals(0x05.toByte(), connectReply[0])
                assertEquals(0x00.toByte(), connectReply[1])

                out.write("socks_ping\n".toByteArray(Charsets.UTF_8))
                out.flush()
                assertEquals("echo:socks_ping", inp.bufferedReader().readLine())
            }

            // Disconnect and verify all bound tunnel ports are closed
            sessionManager.disconnect()
            assertEquals(ClientSessionState.Disconnected, sessionManager.state.value)

            val tunnelLogs = connectionLogRepository.entries.value.filter { it.source == LogSource.SSH_CLIENT }
            assertEquals(3, tunnelLogs.count { it.eventType == "TUNNEL_START" })
            assertEquals(3, tunnelLogs.count { it.eventType == "TUNNEL_STOP" })

            for (tunnel in connected.activeTunnels) {
                val closed = waitForCondition(3_000L) {
                    try {
                        Socket("127.0.0.1", tunnel.boundPort).use { false }
                    } catch (_: IOException) {
                        true
                    }
                }
                assertTrue(
                    "Expected tunnel port ${tunnel.boundPort} (${tunnel.rule.type}) to be closed",
                    closed
                )
            }
        } finally {
            echoServer.close()
            echoThread.interrupt()
        }
    }

    @Test
    fun failedConnectionLogsConnectErrorWithoutSecretLeakage() = runBlocking {
        val profile = profileRepository.saveProfile(
            profile = ConnectionProfile(
                label = "Bad Password",
                host = "127.0.0.1",
                port = serverPort,
                username = "alice",
                authMethod = ClientAuthMethod.PASSWORD
            ),
            password = "super-wrong-secret"
        )

        val connectDeferred = async(Dispatchers.IO) {
            sessionManager.connect(profile)
        }
        waitForValue(5_000L) { sessionManager.pendingHostKeyPrompt.value }
        sessionManager.respondToHostKeyPrompt(true)

        val state = connectDeferred.await()
        assertTrue("Expected Error state, got $state", state is ClientSessionState.Error)

        val logs = connectionLogRepository.entries.value
        assertTrue("Expected CONNECT_START log", logs.any { it.source == LogSource.SSH_CLIENT && it.eventType == "CONNECT_START" })
        assertTrue("Expected CONNECT_ERROR log", logs.any { it.source == LogSource.SSH_CLIENT && it.eventType == "CONNECT_ERROR" })
        val serialized = logs.joinToString("\n") { "${it.eventType} ${it.summary} ${it.target} ${it.status}" }
        assertFalse("Must never log failed password", serialized.contains("super-wrong-secret"))
    }

    private suspend fun <T> waitForValue(timeoutMs: Long, supplier: () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            supplier()?.let { return it }
            delay(25L)
        }
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for value")
    }

    private suspend fun waitForCondition(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(50L)
        }
        return predicate()
    }
}
