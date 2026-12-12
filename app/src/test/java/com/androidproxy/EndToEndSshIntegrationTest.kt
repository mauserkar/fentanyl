package com.fentanyl

import com.fentanyl.client.ClientAuthMethod
import com.fentanyl.client.ClientSessionState
import com.fentanyl.client.ConnectionProfile
import com.fentanyl.client.KnownHostsRepository
import com.fentanyl.client.ProfileRepository
import com.fentanyl.client.SshClientSessionManager
import com.fentanyl.client.TunnelRule
import com.fentanyl.client.TunnelType
import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeyAlgorithm
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import com.fentanyl.server.ServerConfigRepository
import com.fentanyl.server.ServerHostKeyProvider
import com.fentanyl.server.ServerStatus
import com.fentanyl.server.SshServerController
import com.fentanyl.server.SystemShellFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.apache.sshd.client.channel.ClientChannelEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.EnumSet
import kotlin.concurrent.thread

/**
 * End-to-end loopback JVM integration test exercising the in-app [SshServerController]
 * and [SshClientSessionManager] together:
 * - Password and Ed25519 key authentication
 * - TOFU host key confirmation and subsequent auto-acceptance
 * - Interactive shell command execution via `/system/bin/sh` (or `/bin/sh` on JVM host)
 * - Inbound `direct-tcpip` paired with outbound `-L` and `-D` (SOCKS5) forwarding
 * - Clean rejection of SFTP subsystem requests
 */
class EndToEndSshIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var keyManager: SshKeyManager
    private lateinit var serverConfigRepository: ServerConfigRepository
    private lateinit var serverHostKeyProvider: ServerHostKeyProvider
    private lateinit var serverController: SshServerController
    private lateinit var profileRepository: ProfileRepository
    private lateinit var knownHostsRepository: KnownHostsRepository
    private lateinit var clientSessionManager: SshClientSessionManager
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

        serverConfigRepository = ServerConfigRepository.inDirectory(tempFolder.root, vault)
        serverHostKeyProvider = ServerHostKeyProvider.inDirectory(tempFolder.root, crypto)
        serverPort = ServerSocket(0).use { it.localPort }

        serverConfigRepository.updatePort(serverPort)
        serverConfigRepository.updateUsername("android")
        serverConfigRepository.setPassword("e2e-pass-2026")
        serverConfigRepository.setPasswordAuthEnabled(true)
        serverConfigRepository.setPublicKeyAuthEnabled(true)
        serverConfigRepository.setDirectTcpipForwardingEnabled(true)

        serverController = SshServerController(
            configRepository = serverConfigRepository,
            hostKeyProvider = serverHostKeyProvider,
            keyManager = keyManager,
            workingDir = tempFolder.root,
            shellExecutable = testShellExecutable()
        )
        val status = serverController.start()
        assertTrue("Expected server Running, got $status", status is ServerStatus.Running)

        profileRepository = ProfileRepository.inDirectory(tempFolder.root, vault)
        knownHostsRepository = KnownHostsRepository.inDirectory(tempFolder.root)
        clientSessionManager = SshClientSessionManager(
            profileRepository = profileRepository,
            knownHostsRepository = knownHostsRepository,
            keyManager = keyManager
        )
    }

    @After
    fun tearDown() {
        clientSessionManager.disconnect()
        serverController.stop()
    }

    @Test
    fun endToEndPasswordAndEd25519ShellForwardingAndSftpRejection() = runBlocking {
        // 1. Connect using password auth and confirm TOFU prompt on first connection
        val passwordProfile = profileRepository.saveProfile(
            profile = ConnectionProfile(
                label = "E2E Password",
                host = "127.0.0.1",
                port = serverPort,
                username = "android",
                authMethod = ClientAuthMethod.PASSWORD
            ),
            password = "e2e-pass-2026"
        )

        val firstConnect = async(Dispatchers.IO) {
            clientSessionManager.connect(passwordProfile)
        }
        val prompt = waitForValue(5_000L) { clientSessionManager.pendingHostKeyPrompt.value }
        assertEquals(serverHostKeyProvider.getFingerprint(), prompt.fingerprint)
        clientSessionManager.respondToHostKeyPrompt(true)

        val firstState = firstConnect.await()
        assertTrue("Expected Connected, got $firstState", firstState is ClientSessionState.Connected)

        clientSessionManager.sendInput("echo e2e_password_shell_ok\n")
        assertTrue(
            "Expected password shell command output",
            waitForTerminalText("e2e_password_shell_ok", 5_000L)
        )
        clientSessionManager.disconnect()
        assertEquals(ClientSessionState.Disconnected, clientSessionManager.state.value)

        // 2. Generate Ed25519 key pair, authorize it on the server, and connect with -L and -D tunnels
        val clientKey = keyManager.generateKeyPair("e2e-ed25519", KeyAlgorithm.ED25519)
        keyManager.importAuthorizedPublicKey(clientKey.publicKeyOpenSsh, "e2e-ed25519")

        val echoServer = ServerSocket(0)
        val echoThread = thread(isDaemon = true) {
            try {
                while (!echoServer.isClosed) {
                    val sock = echoServer.accept()
                    thread(isDaemon = true) {
                        sock.use { s ->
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
            val keyProfile = profileRepository.saveProfile(
                profile = ConnectionProfile(
                    label = "E2E Ed25519 + Tunnels",
                    host = "127.0.0.1",
                    port = serverPort,
                    username = "android",
                    authMethod = ClientAuthMethod.PUBLIC_KEY,
                    privateKeyId = clientKey.id,
                    tunnelRules = listOf(
                        TunnelRule(
                            type = TunnelType.LOCAL,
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

            // Known host is already trusted from step 1, so no TOFU prompt should appear
            val secondState = clientSessionManager.connect(keyProfile)
            assertNull(clientSessionManager.pendingHostKeyPrompt.value)
            assertTrue("Expected Connected, got $secondState", secondState is ClientSessionState.Connected)
            val connected = secondState as ClientSessionState.Connected
            assertEquals(2, connected.activeTunnels.size)

            // Execute shell command over Ed25519-authenticated session
            clientSessionManager.sendInput("echo e2e_ed25519_shell_ok\n")
            assertTrue(
                "Expected Ed25519 shell command output",
                waitForTerminalText("e2e_ed25519_shell_ok", 5_000L)
            )

            // Verify -L local port forwarding through server direct-tcpip
            val localTunnel = connected.activeTunnels.first { it.rule.type == TunnelType.LOCAL }
            Socket("127.0.0.1", localTunnel.boundPort).use { s ->
                s.soTimeout = 3_000
                s.getOutputStream().write("e2e_local\n".toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                assertEquals("echo:e2e_local", s.getInputStream().bufferedReader().readLine())
            }

            // Verify -D SOCKS5 dynamic port forwarding through server direct-tcpip
            val dynamicTunnel = connected.activeTunnels.first { it.rule.type == TunnelType.DYNAMIC }
            Socket("127.0.0.1", dynamicTunnel.boundPort).use { s ->
                s.soTimeout = 3_000
                val out = s.getOutputStream()
                val inp = s.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val greetingReply = ByteArray(2)
                assertEquals(2, inp.read(greetingReply))
                assertEquals(0x05.toByte(), greetingReply[0])
                assertEquals(0x00.toByte(), greetingReply[1])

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
                var read = 0
                while (read < 10) {
                    val n = inp.read(connectReply, read, 10 - read)
                    if (n < 0) break
                    read += n
                }
                assertEquals(10, read)
                assertEquals(0x05.toByte(), connectReply[0])
                assertEquals(0x00.toByte(), connectReply[1])

                out.write("e2e_socks5\n".toByteArray(Charsets.UTF_8))
                out.flush()
                assertEquals("echo:e2e_socks5", inp.bufferedReader().readLine())
            }

            // Verify SFTP subsystem request is rejected cleanly while session remains open
            val activeSession = clientSessionManager.activeClientSession()!!
            val sftpChannel = activeSession.createSubsystemChannel("sftp")
            var sftpActive = false
            try {
                sftpChannel.open().verify(5_000L)
                // Send an SFTP v3 SSH_FXP_INIT packet; with no SFTP subsystem registered,
                // the server must reject/ignore it and never return an SSH_FXP_VERSION reply.
                sftpChannel.invertedIn.write(byteArrayOf(0, 0, 0, 5, 1, 0, 0, 0, 3))
                sftpChannel.invertedIn.flush()
                val events = sftpChannel.waitFor(
                    EnumSet.of(ClientChannelEvent.CLOSED, ClientChannelEvent.EOF),
                    500L
                )
                sftpActive = !events.contains(ClientChannelEvent.CLOSED) &&
                    !events.contains(ClientChannelEvent.EOF) &&
                    sftpChannel.invertedOut.available() > 0
            } catch (_: Exception) {
                sftpActive = false
            } finally {
                sftpChannel.close(true)
            }
            assertFalse("Expected SFTP subsystem to be unavailable", sftpActive)
            assertTrue("Session should remain open after SFTP rejection", activeSession.isOpen)

            // Disconnect and confirm tunnel ports are closed
            clientSessionManager.disconnect()
            assertEquals(ClientSessionState.Disconnected, clientSessionManager.state.value)
            for (tunnel in connected.activeTunnels) {
                val closed = waitForPortClosed(tunnel.boundPort, 3_000L)
                assertTrue("Expected tunnel port ${tunnel.boundPort} to be closed after disconnect", closed)
            }
        } finally {
            echoServer.close()
            echoThread.interrupt()
        }
    }

    private suspend fun <T> waitForValue(timeoutMs: Long, supplier: () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            supplier()?.let { return it }
            delay(25L)
        }
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for value")
    }

    private suspend fun waitForTerminalText(needle: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snap = clientSessionManager.terminalBuffer.snapshot()
            val text = (snap.scrollbackLines + snap.screenLines).joinToString("\n") { row ->
                row.joinToString("") { it.char.toString() }.trimEnd()
            }
            if (text.contains(needle)) return true
            delay(50L)
        }
        return false
    }

    private suspend fun waitForPortClosed(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket("127.0.0.1", port).use { }
            } catch (_: IOException) {
                return true
            }
            delay(50L)
        }
        return false
    }
}
