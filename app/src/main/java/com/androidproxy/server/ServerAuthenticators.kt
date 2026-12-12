package com.fentanyl.server

import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import com.fentanyl.security.SshKeyManager
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.session.Session
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.session.ServerSession
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.PublicKey

internal fun extractRemoteAddress(session: Session?): String? {
    val remote = session?.ioSession?.remoteAddress ?: return null
    return when (remote) {
        is InetSocketAddress -> remote.address?.hostAddress ?: remote.hostString
        else -> remote.toString().removePrefix("/")
    }
}

/**
 * Authenticates SSH password logins using constant-time byte comparisons via [MessageDigest.isEqual].
 * Never logs passwords or credentials.
 */
class ServerPasswordAuthenticator(
    private val configRepository: ServerConfigRepository,
    private val connectionLogRepository: ConnectionLogRepository? = null
) : PasswordAuthenticator {

    override fun authenticate(
        username: String?,
        password: String?,
        session: ServerSession?
    ): Boolean {
        val authenticated = evaluate(username, password)
        val userLabel = username ?: "unknown"
        connectionLogRepository?.record(
            source = LogSource.SSH_SERVER,
            eventType = if (authenticated) "AUTH_OK" else "AUTH_FAIL",
            clientAddress = extractRemoteAddress(session),
            status = if (authenticated) "OK" else "DENIED",
            summary = "Password auth ${if (authenticated) "succeeded" else "failed"} for $userLabel"
        )
        return authenticated
    }

    private fun evaluate(username: String?, password: String?): Boolean {
        val config = configRepository.getConfig()
        if (!config.passwordAuthEnabled) return false
        if (username == null || password == null) return false

        val expectedPassword = configRepository.getPassword()
        if (expectedPassword.isNullOrEmpty()) return false

        val usernameMatches = constantTimeEquals(config.username, username)
        val passwordMatches = constantTimeEquals(expectedPassword, password)
        return usernameMatches && passwordMatches
    }

    private fun constantTimeEquals(expected: String, actual: String): Boolean {
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8)
        )
    }
}

/**
 * Authenticates SSH public-key logins against stored Ed25519/RSA authorized keys in [SshKeyManager].
 */
class ServerPublicKeyAuthenticator(
    private val configRepository: ServerConfigRepository,
    private val keyManager: SshKeyManager,
    private val connectionLogRepository: ConnectionLogRepository? = null
) : PublickeyAuthenticator {

    override fun authenticate(
        username: String?,
        key: PublicKey?,
        session: ServerSession?
    ): Boolean {
        val authenticated = evaluate(username, key)
        val userLabel = username ?: "unknown"
        connectionLogRepository?.record(
            source = LogSource.SSH_SERVER,
            eventType = if (authenticated) "AUTH_OK" else "AUTH_FAIL",
            clientAddress = extractRemoteAddress(session),
            status = if (authenticated) "OK" else "DENIED",
            summary = "Public key auth ${if (authenticated) "succeeded" else "failed"} for $userLabel"
        )
        return authenticated
    }

    private fun evaluate(username: String?, key: PublicKey?): Boolean {
        val config = configRepository.getConfig()
        if (!config.publicKeyAuthEnabled) return false
        if (username == null || key == null) return false

        val usernameMatches = MessageDigest.isEqual(
            config.username.toByteArray(Charsets.UTF_8),
            username.toByteArray(Charsets.UTF_8)
        )
        if (!usernameMatches) return false

        if (SshKeyManager.detectSupportedAlgorithm(key) == null) return false

        val authorizedKeys = keyManager.resolveAuthorizedPublicKeys()
        return authorizedKeys.any { authorized -> KeyUtils.compareKeys(authorized, key) }
    }
}
