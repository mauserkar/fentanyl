package com.fentanyl.client

import com.fentanyl.security.SshKeyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.util.net.SshdSocketAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.security.PublicKey

data class HostKeyPrompt(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String
)

data class HostKeyMismatch(
    val host: String,
    val port: Int,
    val keyType: String,
    val expectedFingerprint: String,
    val actualFingerprint: String
)

/**
 * Trust-On-First-Use (TOFU) [ServerKeyVerifier] backed by [KnownHostsRepository]:
 * - Auto-accepts when `(host, port)` matches the stored `(keyType, fingerprint)`.
 * - Suspends on [onUnknownHost] when the host is unknown, saving the key if accepted.
 * - Immediately rejects and invokes [onHostKeyMismatch] when a known host presents a different key.
 */
class TofuServerKeyVerifier(
    private val knownHostsRepository: KnownHostsRepository,
    private val onUnknownHost: suspend (HostKeyPrompt) -> Boolean,
    private val onHostKeyMismatch: (HostKeyMismatch) -> Unit = {}
) : ServerKeyVerifier {

    override fun verifyServerKey(
        clientSession: ClientSession?,
        remoteAddress: SocketAddress?,
        serverKey: PublicKey?
    ): Boolean {
        if (serverKey == null) return false

        val (host, port) = resolveHostAndPort(remoteAddress ?: clientSession?.connectAddress)
            ?: return false
        val keyType = KeyUtils.getKeyType(serverKey) ?: serverKey.algorithm
        val fingerprint = try {
            SshKeyManager.computeFingerprint(serverKey)
        } catch (_: Exception) {
            return false
        }

        val existing = knownHostsRepository.find(host, port)
        if (existing != null) {
            if (existing.keyType == keyType && existing.fingerprint == fingerprint) {
                return true
            }
            onHostKeyMismatch(
                HostKeyMismatch(
                    host = host,
                    port = port,
                    keyType = keyType,
                    expectedFingerprint = existing.fingerprint,
                    actualFingerprint = fingerprint
                )
            )
            return false
        }

        val prompt = HostKeyPrompt(
            host = host,
            port = port,
            keyType = keyType,
            fingerprint = fingerprint
        )
        val accepted = try {
            runBlocking(Dispatchers.IO) {
                onUnknownHost(prompt)
            }
        } catch (_: Exception) {
            false
        }

        if (accepted) {
            knownHostsRepository.save(
                KnownHostEntry(
                    hostKeyId = KnownHostsRepository.hostKeyId(host, port),
                    keyType = keyType,
                    fingerprint = fingerprint
                )
            )
            return true
        }
        return false
    }

    private fun resolveHostAndPort(address: SocketAddress?): Pair<String, Int>? = when (address) {
        is InetSocketAddress -> address.hostString to address.port
        is SshdSocketAddress -> address.hostName to address.port
        else -> null
    }
}
