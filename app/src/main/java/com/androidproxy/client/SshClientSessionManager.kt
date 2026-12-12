package com.fentanyl.client

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import com.fentanyl.security.CryptoProviders
import com.fentanyl.security.SshKeyManager
import com.fentanyl.terminal.AnsiParser
import com.fentanyl.terminal.TerminalBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.io.nio2.Nio2ServiceFactoryFactory
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.server.forward.ForwardingFilter
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.server.forward.TcpForwardingFilter
import java.io.InputStream
import java.io.OutputStream

data class ActiveTunnel(
    val rule: TunnelRule,
    val boundHost: String,
    val boundPort: Int
) {
    fun formatSummary(): String = when (rule.type) {
        TunnelType.LOCAL -> "-L $boundHost:$boundPort -> ${rule.targetHost}:${rule.targetPort}"
        TunnelType.REMOTE -> "-R $boundHost:$boundPort -> ${rule.targetHost}:${rule.targetPort}"
        TunnelType.DYNAMIC -> "-D $boundHost:$boundPort (SOCKS5)"
    }
}

sealed interface ClientSessionState {
    data object Disconnected : ClientSessionState
    data class Connecting(val profile: ConnectionProfile) : ClientSessionState
    data class Connected(
        val profile: ConnectionProfile,
        val activeTunnels: List<ActiveTunnel> = emptyList()
    ) : ClientSessionState
    data class Error(val message: String) : ClientSessionState
}

/**
 * Manages an interactive Apache MINA [SshClient] session, TOFU host key verification,
 * PTY shell channel streaming into [TerminalBuffer], and outbound `-L`/`-R`/`-D` port forwarding.
 */
class SshClientSessionManager(
    private val profileRepository: ProfileRepository,
    private val knownHostsRepository: KnownHostsRepository,
    private val keyManager: SshKeyManager,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val authTimeoutMs: Long = DEFAULT_AUTH_TIMEOUT_MS,
    private val channelTimeoutMs: Long = DEFAULT_CHANNEL_TIMEOUT_MS,
    private val connectionLogRepository: ConnectionLogRepository? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private val parserLock = Any()
    private val writeLock = Any()

    val terminalBuffer: TerminalBuffer = TerminalBuffer()
    private val ansiParser: AnsiParser = AnsiParser(terminalBuffer)

    private val _state = MutableStateFlow<ClientSessionState>(ClientSessionState.Disconnected)
    val state: StateFlow<ClientSessionState> = _state.asStateFlow()

    private val _pendingHostKeyPrompt = MutableStateFlow<HostKeyPrompt?>(null)
    val pendingHostKeyPrompt: StateFlow<HostKeyPrompt?> = _pendingHostKeyPrompt.asStateFlow()

    private val _hostKeyMismatch = MutableStateFlow<HostKeyMismatch?>(null)
    val hostKeyMismatch: StateFlow<HostKeyMismatch?> = _hostKeyMismatch.asStateFlow()

    @Volatile
    private var pendingPromptDeferred: CompletableDeferred<Boolean>? = null

    private var sshClient: SshClient? = null
    private var clientSession: ClientSession? = null
    private var shellChannel: ChannelShell? = null
    private var activeProfile: ConnectionProfile? = null
    private var activeTunnelHandles: List<BoundTunnelHandle> = emptyList()
    private var readerJobs: List<Job> = emptyList()

    private data class BoundTunnelHandle(
        val rule: TunnelRule,
        val boundAddress: SshdSocketAddress
    )

    init {
        CryptoProviders.ensureRegistered()
    }

    suspend fun connect(
        profile: ConnectionProfile,
        passwordOverride: String? = null
    ): ClientSessionState = withContext(Dispatchers.IO) {
        disconnect()

        _hostKeyMismatch.value = null
        _state.value = ClientSessionState.Connecting(profile)

        val profileTarget = "${profile.host}:${profile.port}"
        connectionLogRepository?.record(
            source = LogSource.SSH_CLIENT,
            eventType = "CONNECT_START",
            target = profileTarget,
            status = "CONNECTING",
            summary = "Connecting to ${profile.username}@$profileTarget"
        )

        synchronized(parserLock) {
            terminalBuffer.reset()
            ansiParser.reset()
        }

        val verifier = TofuServerKeyVerifier(
            knownHostsRepository = knownHostsRepository,
            onUnknownHost = { prompt -> awaitHostKeyConfirmation(prompt) },
            onHostKeyMismatch = { mismatch -> _hostKeyMismatch.value = mismatch }
        )

        var localClient: SshClient? = null
        var localSession: ClientSession? = null
        var localShell: ChannelShell? = null
        val startedTunnels = mutableListOf<BoundTunnelHandle>()

        try {
            val remoteTargets = profile.tunnelRules
                .filter { it.type == TunnelType.REMOTE }
                .map { it.targetHost.lowercase() to it.targetPort }
                .toSet()
            val clientForwardingFilter: ForwardingFilter = if (remoteTargets.isEmpty()) {
                RejectAllForwardingFilter.INSTANCE
            } else {
                ClientReverseForwardingFilter(remoteTargets)
            }

            localClient = SshClient.setUpDefaultClient().apply {
                ioServiceFactoryFactory = Nio2ServiceFactoryFactory()
                serverKeyVerifier = verifier
                forwardingFilter = clientForwardingFilter
                start()
            }

            localSession = localClient
                .connect(profile.username, profile.host, profile.port)
                .verify(connectTimeoutMs)
                .session

            configureAuthIdentities(localSession, profile, passwordOverride)
            localSession.auth().verify(authTimeoutMs)

            for (rule in profile.tunnelRules) {
                val boundAddress = startTunnel(localSession, rule)
                startedTunnels.add(BoundTunnelHandle(rule, boundAddress))
                connectionLogRepository?.record(
                    source = LogSource.SSH_CLIENT,
                    eventType = "TUNNEL_START",
                    target = formatTunnelTarget(rule, boundAddress),
                    status = "ACTIVE",
                    summary = "Started ${formatTunnelDescription(rule, boundAddress)}"
                )
            }

            localShell = localSession.createShellChannel().apply {
                ptyType = "xterm-256color"
                ptyColumns = terminalBuffer.cols
                ptyLines = terminalBuffer.rows
            }
            localShell.open().verify(channelTimeoutMs)

            val activeTunnels = startedTunnels.map { handle ->
                ActiveTunnel(
                    rule = handle.rule,
                    boundHost = handle.boundAddress.hostName,
                    boundPort = handle.boundAddress.port
                )
            }

            synchronized(sessionLock) {
                sshClient = localClient
                clientSession = localSession
                shellChannel = localShell
                activeProfile = profile
                activeTunnelHandles = startedTunnels.toList()
            }

            val stdoutJob = launchStreamReader(
                stream = localShell.invertedOut,
                onEof = { handleRemoteChannelClosed(localSession) }
            )
            val stderrJob = launchStreamReader(
                stream = localShell.invertedErr,
                onEof = null
            )

            synchronized(sessionLock) {
                if (clientSession === localSession) {
                    readerJobs = listOf(stdoutJob, stderrJob)
                } else {
                    stdoutJob.cancel()
                    stderrJob.cancel()
                }
            }

            val connected = ClientSessionState.Connected(
                profile = profile,
                activeTunnels = activeTunnels
            )
            _state.value = connected
            connectionLogRepository?.record(
                source = LogSource.SSH_CLIENT,
                eventType = "CONNECTED",
                target = profileTarget,
                status = "CONNECTED",
                summary = "Connected to ${profile.username}@$profileTarget"
            )
            connected
        } catch (e: CancellationException) {
            clearPendingHostKeyPrompt()
            recordTunnelsStopped(startedTunnels)
            cleanupResources(localClient, localSession, localShell, startedTunnels, emptyList())
            _state.value = ClientSessionState.Disconnected
            throw e
        } catch (e: Exception) {
            clearPendingHostKeyPrompt()
            recordTunnelsStopped(startedTunnels)
            cleanupResources(localClient, localSession, localShell, startedTunnels, emptyList())
            val mismatch = _hostKeyMismatch.value
            val errorMessage = when {
                mismatch != null ->
                    "Host key mismatch for ${mismatch.host}:${mismatch.port}"
                !e.message.isNullOrBlank() -> e.message!!
                else -> "SSH connection failed"
            }
            connectionLogRepository?.record(
                source = LogSource.SSH_CLIENT,
                eventType = "CONNECT_ERROR",
                target = profileTarget,
                status = "ERROR",
                summary = "Connection failed to $profileTarget: $errorMessage"
            )
            val errorState = ClientSessionState.Error(errorMessage)
            _state.value = errorState
            errorState
        }
    }

    fun respondToHostKeyPrompt(accept: Boolean) {
        val deferred = pendingPromptDeferred
        _pendingHostKeyPrompt.value = null
        pendingPromptDeferred = null
        deferred?.complete(accept)
    }

    fun dismissHostKeyMismatch() {
        _hostKeyMismatch.value = null
    }

    fun sendInput(text: String) {
        if (text.isEmpty()) return
        val channel = synchronized(sessionLock) { shellChannel } ?: return
        scope.launch {
            try {
                val out: OutputStream = channel.invertedIn ?: return@launch
                synchronized(writeLock) {
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (_: Exception) {
                // Channel closed or closing
            }
        }
    }

    fun sendWindowChange(cols: Int, rows: Int) {
        if (cols < 1 || rows < 1) return
        terminalBuffer.resize(cols, rows)
        val channel = synchronized(sessionLock) { shellChannel } ?: return
        scope.launch {
            try {
                if (channel.isOpen) {
                    channel.sendWindowChange(cols, rows)
                }
            } catch (_: Exception) {
                // Channel closed or server does not support window-change
            }
        }
    }

    fun disconnect() {
        clearPendingHostKeyPrompt()

        val clientToStop: SshClient?
        val sessionToClose: ClientSession?
        val channelToClose: ChannelShell?
        val disconnectedProfile: ConnectionProfile?
        val tunnelsToStop: List<BoundTunnelHandle>
        val jobsToCancel: List<Job>

        synchronized(sessionLock) {
            clientToStop = sshClient
            sessionToClose = clientSession
            channelToClose = shellChannel
            disconnectedProfile = activeProfile
            tunnelsToStop = activeTunnelHandles
            jobsToCancel = readerJobs

            sshClient = null
            clientSession = null
            shellChannel = null
            activeProfile = null
            activeTunnelHandles = emptyList()
            readerJobs = emptyList()
        }

        _state.value = ClientSessionState.Disconnected

        recordTunnelsStopped(tunnelsToStop)
        if (disconnectedProfile != null) {
            val target = "${disconnectedProfile.host}:${disconnectedProfile.port}"
            connectionLogRepository?.record(
                source = LogSource.SSH_CLIENT,
                eventType = "DISCONNECT",
                target = target,
                status = "DISCONNECTED",
                summary = "Disconnected from ${disconnectedProfile.username}@$target"
            )
        }

        if (clientToStop != null || sessionToClose != null || channelToClose != null ||
            tunnelsToStop.isNotEmpty() || jobsToCancel.isNotEmpty()
        ) {
            scope.launch(Dispatchers.IO) {
                cleanupResources(clientToStop, sessionToClose, channelToClose, tunnelsToStop, jobsToCancel)
            }
        }
    }

    private fun clearPendingHostKeyPrompt() {
        pendingPromptDeferred?.complete(false)
        pendingPromptDeferred = null
        _pendingHostKeyPrompt.value = null
    }

    internal fun activeClientSession(): ClientSession? = synchronized(sessionLock) {
        clientSession
    }

    private suspend fun awaitHostKeyConfirmation(prompt: HostKeyPrompt): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingPromptDeferred = deferred
        _pendingHostKeyPrompt.value = prompt
        return try {
            deferred.await()
        } finally {
            if (pendingPromptDeferred === deferred) {
                pendingPromptDeferred = null
            }
            if (_pendingHostKeyPrompt.value == prompt) {
                _pendingHostKeyPrompt.value = null
            }
        }
    }

    private fun configureAuthIdentities(
        session: ClientSession,
        profile: ConnectionProfile,
        passwordOverride: String?
    ) {
        val password = passwordOverride ?: profileRepository.getProfilePassword(profile.id)

        when (profile.authMethod) {
            ClientAuthMethod.PASSWORD -> {
                require(!password.isNullOrEmpty()) {
                    "No password configured for profile '${profile.label}'"
                }
                session.addPasswordIdentity(password)
            }
            ClientAuthMethod.PUBLIC_KEY -> {
                val keyId = requireNotNull(profile.privateKeyId) {
                    "No private key selected for profile '${profile.label}'"
                }
                val keyPair = requireNotNull(keyManager.loadKeyPairById(keyId)) {
                    "Selected private key was not found in vault"
                }
                session.addPublicKeyIdentity(keyPair)
            }
            ClientAuthMethod.PASSWORD_AND_KEY -> {
                val keyId = profile.privateKeyId
                val keyPair = keyId?.let { keyManager.loadKeyPairById(it) }
                if (keyPair != null) {
                    session.addPublicKeyIdentity(keyPair)
                }
                if (!password.isNullOrEmpty()) {
                    session.addPasswordIdentity(password)
                }
                require(keyPair != null || !password.isNullOrEmpty()) {
                    "Configure a private key and/or password for profile '${profile.label}'"
                }
            }
        }
    }

    private fun startTunnel(session: ClientSession, rule: TunnelRule): SshdSocketAddress {
        val bindAddress = SshdSocketAddress(rule.bindHost, rule.localPort)
        return when (rule.type) {
            TunnelType.LOCAL -> session.startLocalPortForwarding(
                bindAddress,
                SshdSocketAddress(rule.targetHost, rule.targetPort)
            )
            TunnelType.REMOTE -> session.startRemotePortForwarding(
                bindAddress,
                SshdSocketAddress(rule.targetHost, rule.targetPort)
            )
            TunnelType.DYNAMIC -> session.startDynamicPortForwarding(bindAddress)
        }
    }

    private fun launchStreamReader(
        stream: InputStream?,
        onEof: (() -> Unit)?
    ): Job = scope.launch {
        if (stream == null) return@launch
        val readBuffer = ByteArray(READ_BUFFER_SIZE)
        try {
            while (true) {
                val count = stream.read(readBuffer)
                if (count < 0) break
                if (count > 0) {
                    synchronized(parserLock) {
                        ansiParser.feed(readBuffer, 0, count)
                    }
                }
            }
        } catch (_: Exception) {
            // Stream closed on disconnect or remote exit
        } finally {
            onEof?.invoke()
        }
    }

    private fun handleRemoteChannelClosed(expectedSession: ClientSession) {
        val isCurrent = synchronized(sessionLock) { clientSession === expectedSession }
        if (isCurrent) {
            disconnect()
        }
    }

    private fun recordTunnelsStopped(tunnels: List<BoundTunnelHandle>) {
        val repo = connectionLogRepository ?: return
        for (handle in tunnels) {
            repo.record(
                source = LogSource.SSH_CLIENT,
                eventType = "TUNNEL_STOP",
                target = formatTunnelTarget(handle.rule, handle.boundAddress),
                status = "STOPPED",
                summary = "Stopped ${formatTunnelDescription(handle.rule, handle.boundAddress)}"
            )
        }
    }

    private fun formatTunnelTarget(rule: TunnelRule, boundAddress: SshdSocketAddress): String =
        when (rule.type) {
            TunnelType.LOCAL, TunnelType.REMOTE -> "${rule.targetHost}:${rule.targetPort}"
            TunnelType.DYNAMIC -> "${boundAddress.hostName}:${boundAddress.port}"
        }

    private fun formatTunnelDescription(rule: TunnelRule, boundAddress: SshdSocketAddress): String =
        when (rule.type) {
            TunnelType.LOCAL -> "-L ${boundAddress.hostName}:${boundAddress.port} -> ${rule.targetHost}:${rule.targetPort}"
            TunnelType.REMOTE -> "-R ${boundAddress.hostName}:${boundAddress.port} -> ${rule.targetHost}:${rule.targetPort}"
            TunnelType.DYNAMIC -> "-D ${boundAddress.hostName}:${boundAddress.port} (SOCKS5)"
        }

    private fun cleanupResources(
        client: SshClient?,
        session: ClientSession?,
        channel: ChannelShell?,
        tunnels: List<BoundTunnelHandle>,
        jobs: List<Job>
    ) {
        for (job in jobs) {
            job.cancel()
        }
        if (session != null) {
            for (handle in tunnels) {
                try {
                    when (handle.rule.type) {
                        TunnelType.LOCAL -> session.stopLocalPortForwarding(handle.boundAddress)
                        TunnelType.REMOTE -> session.stopRemotePortForwarding(handle.boundAddress)
                        TunnelType.DYNAMIC -> session.stopDynamicPortForwarding(handle.boundAddress)
                    }
                } catch (_: Exception) {
                    // Best-effort tunnel teardown
                }
            }
        }
        try {
            channel?.close(true)
        } catch (_: Exception) {
        }
        try {
            session?.close(true)
        } catch (_: Exception) {
        }
        try {
            client?.stop()
        } catch (_: Exception) {
        }
    }

    private class ClientReverseForwardingFilter(
        private val allowedRemoteTargets: Set<Pair<String, Int>>
    ) : ForwardingFilter {
        override fun canForwardAgent(session: Session?, requestType: String?): Boolean = false

        override fun canForwardX11(session: Session?, requestType: String?): Boolean = false

        override fun canListen(address: SshdSocketAddress?, session: Session?): Boolean = false

        override fun canConnect(
            type: TcpForwardingFilter.Type?,
            address: SshdSocketAddress?,
            session: Session?
        ): Boolean {
            if (type != TcpForwardingFilter.Type.Forwarded || address == null) return false
            return (address.hostName.lowercase() to address.port) in allowedRemoteTargets
        }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_AUTH_TIMEOUT_MS = 60_000L
        const val DEFAULT_CHANNEL_TIMEOUT_MS = 10_000L
        private const val READ_BUFFER_SIZE = 4096
    }
}
