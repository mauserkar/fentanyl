package com.fentanyl.security

import java.io.File
import java.io.IOException

enum class KeyAlgorithm(val sshKeyType: String) {
    ED25519("ssh-ed25519"),
    RSA("ssh-rsa");

    companion object {
        fun fromSshKeyType(type: String): KeyAlgorithm? = when (type) {
            "ssh-ed25519" -> ED25519
            "ssh-rsa" -> RSA
            else -> null
        }

        fun fromName(name: String): KeyAlgorithm =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unsupported key algorithm: $name")
    }
}

data class StoredPrivateKey(
    val id: String,
    val name: String,
    val algorithm: KeyAlgorithm,
    val privateKeyPem: String,
    val publicKeyOpenSsh: String,
    val fingerprint: String,
    val passphrase: String? = null,
    val createdAtEpochMs: Long = System.currentTimeMillis()
) {
    override fun toString(): String =
        "StoredPrivateKey(id=$id, name=$name, algorithm=$algorithm, fingerprint=$fingerprint, privateKeyPem=<REDACTED>, passphrase=<REDACTED>)"
}

data class AuthorizedPublicKey(
    val id: String,
    val label: String,
    val algorithm: KeyAlgorithm,
    val publicKeyOpenSsh: String,
    val fingerprint: String,
    val addedAtEpochMs: Long = System.currentTimeMillis()
)

data class ServerPasswordCredential(
    val password: String
) {
    override fun toString(): String = "ServerPasswordCredential(password=<REDACTED>)"
}

data class ProfilePasswordCredential(
    val profileId: String,
    val password: String
) {
    override fun toString(): String =
        "ProfilePasswordCredential(profileId=$profileId, password=<REDACTED>)"
}

/**
 * Encrypted JSON credential store persisted to app-private storage (`filesDir/vault.enc`).
 * Every write encrypts the serialized JSON with [KeystoreCrypto] (AES-256-GCM + fresh IV)
 * and atomically replaces the vault file.
 */
class EncryptedVault(
    private val vaultFile: File,
    private val crypto: KeystoreCrypto
) {
    private val lock = Any()

    fun getServerPassword(): String? = synchronized(lock) {
        loadVault().serverPassword
    }

    fun getServerPasswordCredential(): ServerPasswordCredential? = synchronized(lock) {
        loadVault().serverPassword?.let { ServerPasswordCredential(it) }
    }

    fun setServerPassword(password: String?) = synchronized(lock) {
        val current = loadVault()
        saveVault(current.copy(serverPassword = password))
    }

    fun getProxyPassword(): String? = synchronized(lock) {
        loadVault().proxyPassword
    }

    fun setProxyPassword(password: String?) = synchronized(lock) {
        val current = loadVault()
        saveVault(current.copy(proxyPassword = password))
    }

    fun getProfilePassword(profileId: String): String? = synchronized(lock) {
        loadVault().profilePasswords[profileId]
    }

    fun getProfilePasswordCredential(profileId: String): ProfilePasswordCredential? = synchronized(lock) {
        loadVault().profilePasswords[profileId]?.let { ProfilePasswordCredential(profileId, it) }
    }

    fun setProfilePassword(profileId: String, password: String?) = synchronized(lock) {
        val current = loadVault()
        val updated = current.profilePasswords.toMutableMap()
        if (password == null) {
            updated.remove(profileId)
        } else {
            updated[profileId] = password
        }
        saveVault(current.copy(profilePasswords = updated))
    }

    fun removeProfilePassword(profileId: String) = setProfilePassword(profileId, null)

    fun listPrivateKeys(): List<StoredPrivateKey> = synchronized(lock) {
        loadVault().privateKeys.toList()
    }

    fun getPrivateKey(id: String): StoredPrivateKey? = synchronized(lock) {
        loadVault().privateKeys.firstOrNull { it.id == id }
    }

    fun savePrivateKey(key: StoredPrivateKey) = synchronized(lock) {
        val current = loadVault()
        val updated = current.privateKeys.filterNot { it.id == key.id } + key
        saveVault(current.copy(privateKeys = updated))
    }

    fun deletePrivateKey(id: String): Boolean = synchronized(lock) {
        val current = loadVault()
        val updated = current.privateKeys.filterNot { it.id == id }
        if (updated.size == current.privateKeys.size) {
            false
        } else {
            saveVault(current.copy(privateKeys = updated))
            true
        }
    }

    fun listAuthorizedPublicKeys(): List<AuthorizedPublicKey> = synchronized(lock) {
        loadVault().authorizedPublicKeys.toList()
    }

    fun saveAuthorizedPublicKey(key: AuthorizedPublicKey) = synchronized(lock) {
        val current = loadVault()
        val updated = current.authorizedPublicKeys.filterNot { it.id == key.id } + key
        saveVault(current.copy(authorizedPublicKeys = updated))
    }

    fun deleteAuthorizedPublicKey(id: String): Boolean = synchronized(lock) {
        val current = loadVault()
        val updated = current.authorizedPublicKeys.filterNot { it.id == id }
        if (updated.size == current.authorizedPublicKeys.size) {
            false
        } else {
            saveVault(current.copy(authorizedPublicKeys = updated))
            true
        }
    }

    fun clearAll() = synchronized(lock) {
        saveVault(VaultData())
    }

    private fun loadVault(): VaultData {
        if (!vaultFile.exists()) {
            return VaultData()
        }
        val encryptedBytes = vaultFile.readBytes()
        if (encryptedBytes.isEmpty()) {
            return VaultData()
        }
        val json = crypto.decryptString(encryptedBytes)
        return decodeVault(JsonCodec.decodeObject(json))
    }

    private fun saveVault(data: VaultData) {
        val parent = vaultFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val json = JsonCodec.encode(encodeVault(data))
        val encryptedBytes = crypto.encryptString(json)

        val tempFile = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        tempFile.writeBytes(encryptedBytes)
        if (!tempFile.renameTo(vaultFile)) {
            vaultFile.writeBytes(encryptedBytes)
            tempFile.delete()
        }
        if (!vaultFile.exists()) {
            throw IOException("Failed to persist encrypted vault file")
        }
    }

    private fun encodeVault(data: VaultData): Map<String, Any?> = linkedMapOf(
        "version" to VAULT_SCHEMA_VERSION,
        "serverPassword" to data.serverPassword,
        "proxyPassword" to data.proxyPassword,
        "profilePasswords" to data.profilePasswords,
        "privateKeys" to data.privateKeys.map { key ->
            linkedMapOf(
                "id" to key.id,
                "name" to key.name,
                "algorithm" to key.algorithm.name,
                "privateKeyPem" to key.privateKeyPem,
                "publicKeyOpenSsh" to key.publicKeyOpenSsh,
                "fingerprint" to key.fingerprint,
                "passphrase" to key.passphrase,
                "createdAtEpochMs" to key.createdAtEpochMs
            )
        },
        "authorizedPublicKeys" to data.authorizedPublicKeys.map { key ->
            linkedMapOf(
                "id" to key.id,
                "label" to key.label,
                "algorithm" to key.algorithm.name,
                "publicKeyOpenSsh" to key.publicKeyOpenSsh,
                "fingerprint" to key.fingerprint,
                "addedAtEpochMs" to key.addedAtEpochMs
            )
        }
    )

    @Suppress("UNCHECKED_CAST")
    private fun decodeVault(root: Map<String, Any?>): VaultData {
        val serverPassword = root["serverPassword"] as? String
        val proxyPassword = root["proxyPassword"] as? String
        val rawProfilePasswords = root["profilePasswords"] as? Map<String, Any?> ?: emptyMap()
        val profilePasswords = LinkedHashMap<String, String>()
        for ((k, v) in rawProfilePasswords) {
            if (v is String) {
                profilePasswords[k] = v
            }
        }

        val rawPrivateKeys = root["privateKeys"] as? List<Any?> ?: emptyList()
        val privateKeys = rawPrivateKeys.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            StoredPrivateKey(
                id = obj["id"] as? String ?: return@mapNotNull null,
                name = obj["name"] as? String ?: return@mapNotNull null,
                algorithm = KeyAlgorithm.fromName(obj["algorithm"] as? String ?: return@mapNotNull null),
                privateKeyPem = obj["privateKeyPem"] as? String ?: return@mapNotNull null,
                publicKeyOpenSsh = obj["publicKeyOpenSsh"] as? String ?: return@mapNotNull null,
                fingerprint = obj["fingerprint"] as? String ?: return@mapNotNull null,
                passphrase = obj["passphrase"] as? String,
                createdAtEpochMs = (obj["createdAtEpochMs"] as? Number)?.toLong() ?: 0L
            )
        }

        val rawAuthorizedKeys = root["authorizedPublicKeys"] as? List<Any?> ?: emptyList()
        val authorizedPublicKeys = rawAuthorizedKeys.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            AuthorizedPublicKey(
                id = obj["id"] as? String ?: return@mapNotNull null,
                label = obj["label"] as? String ?: return@mapNotNull null,
                algorithm = KeyAlgorithm.fromName(obj["algorithm"] as? String ?: return@mapNotNull null),
                publicKeyOpenSsh = obj["publicKeyOpenSsh"] as? String ?: return@mapNotNull null,
                fingerprint = obj["fingerprint"] as? String ?: return@mapNotNull null,
                addedAtEpochMs = (obj["addedAtEpochMs"] as? Number)?.toLong() ?: 0L
            )
        }

        return VaultData(
            serverPassword = serverPassword,
            proxyPassword = proxyPassword,
            profilePasswords = profilePasswords,
            privateKeys = privateKeys,
            authorizedPublicKeys = authorizedPublicKeys
        )
    }

    internal data class VaultData(
        val serverPassword: String? = null,
        val proxyPassword: String? = null,
        val profilePasswords: Map<String, String> = emptyMap(),
        val privateKeys: List<StoredPrivateKey> = emptyList(),
        val authorizedPublicKeys: List<AuthorizedPublicKey> = emptyList()
    ) {
        override fun toString(): String =
            "VaultData(serverPassword=<REDACTED>, proxyPassword=<REDACTED>, profilePasswordsCount=${profilePasswords.size}, privateKeysCount=${privateKeys.size}, authorizedPublicKeysCount=${authorizedPublicKeys.size})"
    }

    companion object {
        const val VAULT_FILENAME = "vault.enc"
        private const val VAULT_SCHEMA_VERSION = 1

        fun inDirectory(filesDir: File, crypto: KeystoreCrypto): EncryptedVault =
            EncryptedVault(File(filesDir, VAULT_FILENAME), crypto)
    }
}
