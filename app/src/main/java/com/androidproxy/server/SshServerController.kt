package com.fentanyl.server

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import com.fentanyl.security.CryptoProviders
import com.fentanyl.security.SshKeyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.apache.sshd.common.io.nio2.Nio2ServiceFactoryFactory
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.forward.ForwardingFilter
import org.apache.sshd.server.forward.TcpForwardingFilter
import java.io.File

sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data object Starting : ServerStatus
    data class Running(val port: Int, val hostKeyFingerprint: String) : ServerStatus
    data class Error(val message: String) : ServerStatus
}

/**
 * Configures and manages the Apache MINA [SshServer] lifecycle:
 * - NIO2 transport ([Nio2ServiceFactoryFactory]) for Android API 26+ compatibility
 * - Persistent Ed25519 host key
 * - Password and public-key authenticators
 * - Pure-JVM `/system/bin/sh` shell and exec factories
 * - Configurable `direct-tcpip` forwarding (with `canListen` disabled)
 * - Empty subsystem list (SFTP intentionally excluded)
 */
class SshServerController(
    private val configRepository: ServerConfigRepository,
    private val hostKeyProvider: ServerHostKeyProvider,
    private val keyManager: SshKeyManager,
    private val workingDir: File,
    private val tmpDir: File = File(workingDir, "tmp"),
    private val shellExecutable: String = SystemShellFactory.DEFAULT_SHELL_EXECUTABLE,
    private val connectionLogRepository: ConnectionLogRepository? = null
) {
    private val lock = Any()
    private var sshServer: SshServer? = null

    private val _status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    init {
        CryptoProviders.ensureRegistered()
    }

    fun start(): ServerStatus = synchronized(lock) {
        val existing = sshServer
        if (existing != null && existing.isStarted) {
            return _status.value
        }

        _status.value = ServerStatus.Starting
        var createdServer: SshServer? = null
        try {
            val config = configRepository.getConfig()
            ServerConfigRepository.validatePort(config.port)

            // Ensure host key exists before binding so fingerprint is ready immediately.
            val fingerprint = hostKeyProvider.getFingerprint()

            val server = SshServer.setUpDefaultServer().apply {
                ioServiceFactoryFactory = Nio2ServiceFactoryFactory()
                port = config.port
                keyPairProvider = hostKeyProvider
                passwordAuthenticator = ServerPasswordAuthenticator(configRepository, connectionLogRepository)
                publickeyAuthenticator = ServerPublicKeyAuthenticator(
                    configRepository,
                    keyManager,
                    connectionLogRepository
                )
                shellFactory = SystemShellFactory(workingDir, tmpDir, shellExecutable)
                commandFactory = SystemCommandFactory(workingDir, tmpDir, shellExecutable)
                subsystemFactories = emptyList()
                forwardingFilter = createForwardingFilter()
                if (connectionLogRepository != null) {
                    addSessionListener(createSessionListener())
                }
            }

            createdServer = server
            server.start()
            sshServer = server

            val running = ServerStatus.Running(
                port = server.port,
                hostKeyFingerprint = fingerprint
            )
            _status.value = running
            running
        } catch (e: Exception) {
            try {
                (createdServer ?: sshServer)?.stop(true)
            } catch (_: Exception) {
            }
            sshServer = null
            val error = ServerStatus.Error(e.message ?: "Failed to start SSH server")
            _status.value = error
            error
        }
    }

    fun stop(): ServerStatus = synchronized(lock) {
        val current = sshServer
        sshServer = null
        if (current != null) {
            try {
                current.stop(true)
            } catch (_: Exception) {
                // Best-effort cleanup of active sessions and listening socket
            }
        }
        _status.value = ServerStatus.Stopped
        ServerStatus.Stopped
    }

    fun isRunning(): Boolean = synchronized(lock) {
        sshServer?.isStarted == true
    }

    fun getHostKeyFingerprint(): String = hostKeyProvider.getFingerprint()

    private fun createSessionListener(): SessionListener = object : SessionListener {
        override fun sessionCreated(session: Session) {
            val remote = extractRemoteAddress(session)
            connectionLogRepository?.record(
                source = LogSource.SSH_SERVER,
                eventType = "CONNECT",
                clientAddress = remote,
                status = "OPEN",
                summary = "SSH client connected${if (remote != null) " from $remote" else ""}"
            )
        }

        override fun sessionClosed(session: Session) {
            val remote = extractRemoteAddress(session)
            connectionLogRepository?.record(
                source = LogSource.SSH_SERVER,
                eventType = "DISCONNECT",
                clientAddress = remote,
                status = "CLOSED",
                summary = "SSH client disconnected${if (remote != null) " from $remote" else ""}"
            )
        }
    }

    private fun createForwardingFilter(): ForwardingFilter = object : ForwardingFilter {
        override fun canForwardAgent(session: Session?, requestType: String?): Boolean = false

        override fun canForwardX11(session: Session?, requestType: String?): Boolean = false

        override fun canListen(address: SshdSocketAddress?, session: Session?): Boolean = false

        override fun canConnect(
            type: TcpForwardingFilter.Type?,
            address: SshdSocketAddress?,
            session: Session?
        ): Boolean {
            val allowed = type == TcpForwardingFilter.Type.Direct &&
                configRepository.getConfig().directTcpipForwardingEnabled
            val target = address?.let { "${it.hostName}:${it.port}" }
            connectionLogRepository?.record(
                source = LogSource.SSH_SERVER,
                eventType = if (allowed) "FORWARD_ALLOW" else "FORWARD_DENY",
                clientAddress = extractRemoteAddress(session),
                target = target,
                status = if (allowed) "ALLOWED" else "DENIED",
                summary = "direct-tcpip ${if (allowed) "allowed" else "denied"}${if (target != null) " -> $target" else ""}"
            )
            return allowed
        }
    }
}
