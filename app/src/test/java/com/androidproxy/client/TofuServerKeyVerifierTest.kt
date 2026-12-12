package com.fentanyl.client

import com.fentanyl.security.SshKeyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.SocketAddress

class TofuServerKeyVerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var knownHostsRepository: KnownHostsRepository

    @Before
    fun setUp() {
        knownHostsRepository = KnownHostsRepository.inDirectory(tempFolder.root)
    }

    @Test
    fun unknownHostPromptsUserAndSavesWhenAccepted() {
        val keyPair = SshKeyManager.generateEd25519KeyPair()
        val expectedFingerprint = SshKeyManager.computeFingerprint(keyPair.public)
        var capturedPrompt: HostKeyPrompt? = null

        val verifier = TofuServerKeyVerifier(
            knownHostsRepository = knownHostsRepository,
            onUnknownHost = { prompt ->
                capturedPrompt = prompt
                true
            }
        )

        val addr = InetSocketAddress.createUnresolved("127.0.0.1", 2103)
        assertTrue(verifier.verifyServerKey(null, addr, keyPair.public))
        assertNotNull(capturedPrompt)
        assertEquals("127.0.0.1", capturedPrompt!!.host)
        assertEquals(2103, capturedPrompt!!.port)
        assertEquals("ssh-ed25519", capturedPrompt!!.keyType)
        assertEquals(expectedFingerprint, capturedPrompt!!.fingerprint)

        val saved = knownHostsRepository.find("127.0.0.1", 2103)
        assertNotNull(saved)
        assertEquals(expectedFingerprint, saved!!.fingerprint)
    }

    @Test
    fun unknownHostIsNotSavedWhenRejected() {
        val keyPair = SshKeyManager.generateEd25519KeyPair()
        val verifier = TofuServerKeyVerifier(
            knownHostsRepository = knownHostsRepository,
            onUnknownHost = { false }
        )

        val addr = InetSocketAddress.createUnresolved("127.0.0.1", 2103)
        assertFalse(verifier.verifyServerKey(null, addr, keyPair.public))
        assertNull(knownHostsRepository.find("127.0.0.1", 2103))
    }

    @Test
    fun knownHostMatchingKeyIsAutoAcceptedWithoutPrompt() {
        val keyPair = SshKeyManager.generateEd25519KeyPair()
        val fingerprint = SshKeyManager.computeFingerprint(keyPair.public)
        knownHostsRepository.save(
            KnownHostEntry(
                hostKeyId = KnownHostsRepository.hostKeyId("127.0.0.1", 2103),
                keyType = "ssh-ed25519",
                fingerprint = fingerprint
            )
        )

        var promptInvoked = false
        val verifier = TofuServerKeyVerifier(
            knownHostsRepository = knownHostsRepository,
            onUnknownHost = {
                promptInvoked = true
                false
            }
        )

        val addr = InetSocketAddress.createUnresolved("127.0.0.1", 2103)
        assertTrue(verifier.verifyServerKey(null, addr, keyPair.public))
        assertFalse(promptInvoked)
    }

    @Test
    fun knownHostWithChangedKeyIsRejectedAndReportsMismatch() {
        val originalKey = SshKeyManager.generateEd25519KeyPair()
        val rotatedKey = SshKeyManager.generateEd25519KeyPair()
        val expectedFingerprint = SshKeyManager.computeFingerprint(originalKey.public)
        val actualFingerprint = SshKeyManager.computeFingerprint(rotatedKey.public)

        knownHostsRepository.save(
            KnownHostEntry(
                hostKeyId = KnownHostsRepository.hostKeyId("127.0.0.1", 2103),
                keyType = "ssh-ed25519",
                fingerprint = expectedFingerprint
            )
        )

        var capturedMismatch: HostKeyMismatch? = null
        var promptInvoked = false
        val verifier = TofuServerKeyVerifier(
            knownHostsRepository = knownHostsRepository,
            onUnknownHost = {
                promptInvoked = true
                true
            },
            onHostKeyMismatch = { mismatch ->
                capturedMismatch = mismatch
            }
        )

        val addr = InetSocketAddress.createUnresolved("127.0.0.1", 2103)
        assertFalse(verifier.verifyServerKey(null, addr, rotatedKey.public))
        assertFalse(promptInvoked)
        assertNotNull(capturedMismatch)
        assertEquals(expectedFingerprint, capturedMismatch!!.expectedFingerprint)
        assertEquals(actualFingerprint, capturedMismatch!!.actualFingerprint)
    }

    @Test
    fun unresolvableOrUnsupportedSocketAddressFailsClosed() {
        val keyPair = SshKeyManager.generateEd25519KeyPair()
        var promptInvoked = false
        val verifier = TofuServerKeyVerifier(
            knownHostsRepository = knownHostsRepository,
            onUnknownHost = {
                promptInvoked = true
                true
            }
        )

        val customAddress = object : SocketAddress() {}
        assertFalse(verifier.verifyServerKey(null, null, keyPair.public))
        assertFalse(verifier.verifyServerKey(null, customAddress, keyPair.public))
        assertFalse(promptInvoked)
    }
}
