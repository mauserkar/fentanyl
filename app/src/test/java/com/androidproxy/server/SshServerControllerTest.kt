package com.fentanyl.server

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.InMemoryCipherProvider
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.common.io.nio2.Nio2ServiceFactoryFactory
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.EnumSet
import kotlin.concurrent.thread

class SshServerControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var vault: EncryptedVault
    private lateinit var keyManager: SshKeyManager
    private lateinit var configRepository: ServerConfigRepository
    private lateinit var hostKeyProvider: ServerHostKeyProvider
    private lateinit var connectionLogRepository: ConnectionLogRepository
    private lateinit var controller: SshServerController
    private lateinit var client: SshClient
    private var boundPort: Int = 0

    private fun testShellExecutable(): String =
        if (File(SystemShellFactory.DEFAULT_SHELL_EXECUTABLE).exists()) {
            SystemShellFactory.DEFAULT_SHELL_EXECUTABLE
        } else {
            "/bin/sh"
        }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

    @Before
    fun setUp() {
        val crypto = KeystoreCrypto(InMemoryCipherProvider())
        vault = EncryptedVault.inDirectory(tempFolder.root, crypto)
        keyManager = SshKeyManager(vault)
        configRepository = ServerConfigRepository.inDirectory(tempFolder.root, vault)
        hostKeyProvider = ServerHostKeyProvider.inDirectory(tempFolder.root, crypto)

        boundPort = findFreePort()
        configRepository.updatePort(boundPort)
        configRepository.updateUsername("testuser")
        configRepository.setPassword("testpass123")

        connectionLogRepository = ConnectionLogRepository()
        controller = SshServerController(
            configRepository = configRepository,
            hostKeyProvider = hostKeyProvider,
            keyManager = keyManager,
            workingDir = tempFolder.root,
            shellExecutable = testShellExecutable(),
            connectionLogRepository = connectionLogRepository
        )
        val status = controller.start()
        assertTrue("Server should be running, got $status", status is ServerStatus.Running)

        client = SshClient.setUpDefaultClient().apply {
            ioServiceFactoryFactory = Nio2ServiceFactoryFactory()
            serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            start()
        }
    }

    @After
    fun tearDown() {
        try {
            client.stop()
        } catch (_: Exception) {
        }
        controller.stop()
    }

    @Test
    fun passwordAuthAndExecChannelWorkOverLoopback() {
        client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
            session.addPasswordIdentity("testpass123")
            session.auth().verify(5_000L)

            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            session.createExecChannel("echo loopback_ok").use { channel ->
                channel.out = out
                channel.err = err
                channel.open().verify(5_000L)
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 5_000L)
                assertEquals(0, channel.exitStatus)
            }
            assertTrue(out.toString(Charsets.UTF_8).contains("loopback_ok"))
        }

        // Invalid password must be rejected
        client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
            session.addPasswordIdentity("wrong-password")
            try {
                session.auth().verify(5_000L)
                fail("Expected authentication failure for wrong password")
            } catch (_: Exception) {
                // Expected
            }
        }

        // Wait briefly for async sessionClosed callbacks
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline &&
            connectionLogRepository.entries.value.none { it.eventType == "DISCONNECT" }
        ) {
            Thread.sleep(25L)
        }

        val logs = connectionLogRepository.entries.value
        assertTrue(logs.all { it.source == LogSource.SSH_SERVER })
        assertTrue("Expected CONNECT log", logs.any { it.eventType == "CONNECT" && it.clientAddress != null })
        assertTrue("Expected AUTH_OK log", logs.any { it.eventType == "AUTH_OK" && it.summary.contains("testuser") })
        assertTrue("Expected AUTH_FAIL log", logs.any { it.eventType == "AUTH_FAIL" && it.summary.contains("testuser") })
        assertTrue("Expected DISCONNECT log", logs.any { it.eventType == "DISCONNECT" })

        val serializedLogs = logs.joinToString("\n") { "${it.eventType} ${it.summary} ${it.target} ${it.status}" }
        assertFalse("Must never log valid password", serializedLogs.contains("testpass123"))
        assertFalse("Must never log invalid password", serializedLogs.contains("wrong-password"))
    }

    @Test
    fun publicKeyAuthWorksForEd25519AndRejectsUnauthorizedKeys() {
        val authorizedPair = SshKeyManager.generateEd25519KeyPair()
        val unauthorizedPair = SshKeyManager.generateEd25519KeyPair()
        keyManager.importAuthorizedPublicKey(
            SshKeyManager.formatOpenSshPublicKey(authorizedPair.public, "client-ed25519")
        )

        client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
            session.addPublicKeyIdentity(authorizedPair)
            session.auth().verify(5_000L)
            assertTrue(session.isAuthenticated)
        }

        client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
            session.addPublicKeyIdentity(unauthorizedPair)
            try {
                session.auth().verify(5_000L)
                fail("Expected authentication failure for unauthorized public key")
            } catch (_: Exception) {
                // Expected
            }
        }
    }

    @Test
    fun directTcpipForwardingWorksWhenEnabledAndRejectsWhenDisabled() {
        val echoServer = ServerSocket(0)
        val echoThread = thread(isDaemon = true) {
            try {
                while (!echoServer.isClosed) {
                    val sock = echoServer.accept()
                    sock.use {
                        val line = it.getInputStream().bufferedReader().readLine()
                        if (line != null) {
                            it.getOutputStream().write("echo:$line\n".toByteArray(Charsets.UTF_8))
                            it.getOutputStream().flush()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        try {
            // Enabled: forwarding succeeds
            configRepository.setDirectTcpipForwardingEnabled(true)
            client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
                session.addPasswordIdentity("testpass123")
                session.auth().verify(5_000L)

                val localAddr = session.startLocalPortForwarding(
                    SshdSocketAddress("127.0.0.1", 0),
                    SshdSocketAddress("127.0.0.1", echoServer.localPort)
                )
                try {
                    Socket("127.0.0.1", localAddr.port).use { tunnelSocket ->
                        tunnelSocket.soTimeout = 3_000
                        tunnelSocket.getOutputStream().write("hello_tunnel\n".toByteArray(Charsets.UTF_8))
                        tunnelSocket.getOutputStream().flush()
                        val response = tunnelSocket.getInputStream().bufferedReader().readLine()
                        assertEquals("echo:hello_tunnel", response)
                    }
                } finally {
                    session.stopLocalPortForwarding(localAddr)
                }
            }

            // Disabled: forwarding is rejected
            configRepository.setDirectTcpipForwardingEnabled(false)
            client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
                session.addPasswordIdentity("testpass123")
                session.auth().verify(5_000L)

                val localAddr = session.startLocalPortForwarding(
                    SshdSocketAddress("127.0.0.1", 0),
                    SshdSocketAddress("127.0.0.1", echoServer.localPort)
                )
                try {
                    val response = try {
                        Socket("127.0.0.1", localAddr.port).use { tunnelSocket ->
                            tunnelSocket.soTimeout = 2_000
                            tunnelSocket.getOutputStream().write("should_fail\n".toByteArray(Charsets.UTF_8))
                            tunnelSocket.getOutputStream().flush()
                            tunnelSocket.getInputStream().bufferedReader().readLine()
                        }
                    } catch (_: Exception) {
                        null
                    }
                    assertFalse("Forwarding must not succeed when disabled", response == "echo:should_fail")
                } finally {
                    session.stopLocalPortForwarding(localAddr)
                }
            }
        } finally {
            echoServer.close()
            echoThread.interrupt()
        }

        val logs = connectionLogRepository.entries.value
        val expectedTarget = "127.0.0.1:${echoServer.localPort}"
        assertTrue(
            "Expected FORWARD_ALLOW log for $expectedTarget",
            logs.any { it.source == LogSource.SSH_SERVER && it.eventType == "FORWARD_ALLOW" && it.target == expectedTarget }
        )
        assertTrue(
            "Expected FORWARD_DENY log for $expectedTarget",
            logs.any { it.source == LogSource.SSH_SERVER && it.eventType == "FORWARD_DENY" && it.target == expectedTarget }
        )
    }

    @Test
    fun sftpSubsystemIsRejectedWithoutCrashingSession() {
        client.connect("testuser", "127.0.0.1", boundPort).verify(5_000L).session.use { session ->
            session.addPasswordIdentity("testpass123")
            session.auth().verify(5_000L)

            val sftpChannel = session.createSubsystemChannel("sftp")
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

            assertTrue("Session should remain open after SFTP rejection", session.isOpen)
        }
    }

    @Test
    fun stopReleasesServerAndUpdatesStatus() {
        assertTrue(controller.isRunning())
        val stopped = controller.stop()
        assertEquals(ServerStatus.Stopped, stopped)
        assertEquals(ServerStatus.Stopped, controller.status.value)
        assertFalse(controller.isRunning())
    }
}
