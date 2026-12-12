package com.fentanyl.server

import com.fentanyl.security.CryptoProviders
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.SessionContext
import java.io.File
import java.security.KeyPair

/**
 * Provides a persistent Ed25519 SSH server host key encrypted at rest in app-private storage
 * (`filesDir/ssh_host_ed25519_key.enc`), generating it on first use and reusing it across restarts.
 */
class ServerHostKeyProvider(
    private val hostKeyFile: File,
    private val crypto: KeystoreCrypto = KeystoreCrypto()
) : KeyPairProvider {

    private val lock = Any()
    @Volatile
    private var cachedKeyPair: KeyPair? = null

    init {
        CryptoProviders.ensureRegistered()
    }

    fun getOrCreateHostKeyPair(): KeyPair {
        cachedKeyPair?.let { return it }
        return synchronized(lock) {
            cachedKeyPair?.let { return it }

            val loaded = if (hostKeyFile.exists() && hostKeyFile.length() > 0L) {
                val decryptedPem = crypto.decryptString(hostKeyFile.readBytes())
                SshKeyManager.parsePrivateKey(
                    privateKeyPem = decryptedPem,
                    passphrase = null,
                    resourceName = hostKeyFile.name
                )
            } else {
                val generated = SshKeyManager.generateEd25519KeyPair()
                persistKeyPair(generated)
                generated
            }
            cachedKeyPair = loaded
            loaded
        }
    }

    fun getFingerprint(): String =
        SshKeyManager.computeFingerprint(getOrCreateHostKeyPair().public)

    fun getPublicKeyOpenSsh(): String =
        SshKeyManager.formatOpenSshPublicKey(getOrCreateHostKeyPair().public, "fentalyl-host")

    override fun loadKeys(session: SessionContext?): Iterable<KeyPair> =
        listOf(getOrCreateHostKeyPair())

    private fun persistKeyPair(keyPair: KeyPair) {
        val parent = hostKeyFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val pem = SshKeyManager.encodeEd25519OpenSshPrivateKey(keyPair, "fentalyl-host")
        val encryptedBytes = crypto.encryptString(pem)
        val tmp = File(hostKeyFile.parentFile, "${hostKeyFile.name}.tmp")
        writeOwnerOnlyBytes(tmp, encryptedBytes)
        if (!tmp.renameTo(hostKeyFile)) {
            writeOwnerOnlyBytes(hostKeyFile, encryptedBytes)
            tmp.delete()
        }
    }

    private fun writeOwnerOnlyBytes(target: File, data: ByteArray) {
        if (!target.exists()) {
            target.createNewFile()
        }
        target.setReadable(false, false)
        target.setReadable(true, true)
        target.setWritable(false, false)
        target.setWritable(true, true)
        target.setExecutable(false, false)
        target.writeBytes(data)
    }

    companion object {
        const val HOST_KEY_FILENAME = "ssh_host_ed25519_key.enc"

        fun inDirectory(
            filesDir: File,
            crypto: KeystoreCrypto = KeystoreCrypto()
        ): ServerHostKeyProvider =
            ServerHostKeyProvider(File(filesDir, HOST_KEY_FILENAME), crypto)
    }
}
