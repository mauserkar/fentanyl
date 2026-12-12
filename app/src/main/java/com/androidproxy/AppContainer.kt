package com.fentanyl

import android.content.Context
import com.fentanyl.client.KnownHostsRepository
import com.fentanyl.client.ProfileRepository
import com.fentanyl.client.SshClientSessionManager
import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.network.LocalIpObserver
import com.fentanyl.network.PublicIpResolver
import com.fentanyl.proxy.HttpProxyServerController
import com.fentanyl.proxy.ProxyConfigRepository
import com.fentanyl.security.EncryptedVault
import com.fentanyl.security.KeystoreCrypto
import com.fentanyl.security.SshKeyManager
import com.fentanyl.server.ServerConfigRepository
import com.fentanyl.server.ServerHostKeyProvider
import com.fentanyl.server.SshServerController
import java.io.File

/**
 * Manual dependency container initialized once in [fentanylApp.onCreate].
 * Repositories, crypto services, logging, and SSH/HTTP proxy controllers are wired here.
 */
class AppContainer(
    val applicationContext: Context
) {
    private val filesDir = applicationContext.filesDir

    val keystoreCrypto: KeystoreCrypto by lazy {
        KeystoreCrypto()
    }

    val encryptedVault: EncryptedVault by lazy {
        EncryptedVault.inDirectory(filesDir, keystoreCrypto)
    }

    val sshKeyManager: SshKeyManager by lazy {
        SshKeyManager(encryptedVault)
    }

    val connectionLogRepository: ConnectionLogRepository by lazy {
        ConnectionLogRepository()
    }

    val localIpObserver: LocalIpObserver by lazy {
        LocalIpObserver(applicationContext)
    }

    val publicIpResolver: PublicIpResolver by lazy {
        PublicIpResolver(applicationContext)
    }

    val serverConfigRepository: ServerConfigRepository by lazy {
        ServerConfigRepository.inDirectory(
            filesDir = filesDir,
            vault = encryptedVault,
            conflictingPortProvider = { proxyConfigRepository.getConfig().port }
        )
    }

    val proxyConfigRepository: ProxyConfigRepository by lazy {
        ProxyConfigRepository.inDirectory(
            filesDir = filesDir,
            vault = encryptedVault,
            conflictingPortProvider = { serverConfigRepository.getConfig().port }
        )
    }

    val serverHostKeyProvider: ServerHostKeyProvider by lazy {
        ServerHostKeyProvider.inDirectory(filesDir, keystoreCrypto)
    }

    val sshServerController: SshServerController by lazy {
        SshServerController(
            configRepository = serverConfigRepository,
            hostKeyProvider = serverHostKeyProvider,
            keyManager = sshKeyManager,
            workingDir = File(filesDir, "home"),
            connectionLogRepository = connectionLogRepository
        )
    }

    val httpProxyServerController: HttpProxyServerController by lazy {
        HttpProxyServerController(
            configRepository = proxyConfigRepository,
            connectionLogRepository = connectionLogRepository
        )
    }

    val profileRepository: ProfileRepository by lazy {
        ProfileRepository.inDirectory(filesDir, encryptedVault)
    }

    val knownHostsRepository: KnownHostsRepository by lazy {
        KnownHostsRepository.inDirectory(filesDir)
    }

    val sshClientSessionManager: SshClientSessionManager by lazy {
        SshClientSessionManager(
            profileRepository = profileRepository,
            knownHostsRepository = knownHostsRepository,
            keyManager = sshKeyManager,
            connectionLogRepository = connectionLogRepository
        )
    }
}
