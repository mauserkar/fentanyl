package com.fentanyl.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fentanyl.fentanylApp
import com.fentanyl.R
import com.fentanyl.proxy.HttpProxyServerController
import com.fentanyl.proxy.ProxyConfigRepository
import com.fentanyl.proxy.ProxyStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure-Kotlin helper for [SshServerService] foreground lifecycle decisions and
 * dynamic notification content formatting, kept free of Android framework dependencies
 * so it can be verified directly in JVM unit tests.
 */
object SharedServiceLifecycle {
    fun isSshActive(status: ServerStatus): Boolean =
        status is ServerStatus.Running || status is ServerStatus.Starting

    fun isProxyActive(status: ProxyStatus): Boolean =
        status is ProxyStatus.Running || status is ProxyStatus.Starting

    fun shouldKeepForegroundAlive(sshStatus: ServerStatus, proxyStatus: ProxyStatus): Boolean =
        isSshActive(sshStatus) || isProxyActive(proxyStatus)

    fun formatNotificationText(
        sshStatus: ServerStatus,
        proxyStatus: ProxyStatus,
        configuredSshPort: Int = ServerConfigRepository.DEFAULT_PORT,
        configuredProxyPort: Int = ProxyConfigRepository.DEFAULT_PORT
    ): String {
        val parts = mutableListOf<String>()
        when (sshStatus) {
            is ServerStatus.Running -> parts.add("SSH :${sshStatus.port}")
            ServerStatus.Starting -> parts.add("SSH :$configuredSshPort (starting)")
            else -> Unit
        }
        when (proxyStatus) {
            is ProxyStatus.Running -> parts.add("HTTP Proxy :${proxyStatus.port}")
            ProxyStatus.Starting -> parts.add("HTTP Proxy :$configuredProxyPort (starting)")
            else -> Unit
        }
        return if (parts.isEmpty()) "Stopping services..." else parts.joinToString(" | ")
    }
}

/**
 * Shared Android [Service] running the in-app SSH server and HTTP/HTTPS CONNECT proxy
 * as a single foreground service (`specialUse` on API 34+) with dynamic notification text
 * and independent start/stop actions.
 */
class SshServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sshDesiredActive: Boolean = false

    @Volatile
    private var proxyDesiredActive: Boolean = false

    private val sshController: SshServerController
        get() = (application as fentanylApp).container.sshServerController

    private val sshConfigRepository: ServerConfigRepository
        get() = (application as fentanylApp).container.serverConfigRepository

    private val proxyController: HttpProxyServerController
        get() = (application as fentanylApp).container.httpProxyServerController

    private val proxyConfigRepository: ProxyConfigRepository
        get() = (application as fentanylApp).container.proxyConfigRepository

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                sshDesiredActive = false
                proxyDesiredActive = false
                stopAllServices()
            }
            ACTION_STOP, ACTION_STOP_SSH -> {
                sshDesiredActive = false
                stopSshOnly()
            }
            ACTION_STOP_PROXY -> {
                proxyDesiredActive = false
                stopProxyOnly()
            }
            ACTION_START_PROXY -> {
                proxyDesiredActive = true
                promoteToForeground(effectiveSshStatus(), effectiveProxyStatus())
                serviceScope.launch {
                    val result = proxyController.start()
                    if (result !is ProxyStatus.Running) {
                        proxyDesiredActive = false
                    }
                    withContext(Dispatchers.Main) {
                        refreshNotificationOrStop()
                    }
                }
            }
            ACTION_START, ACTION_START_SSH, null -> {
                sshDesiredActive = true
                promoteToForeground(effectiveSshStatus(), effectiveProxyStatus())
                serviceScope.launch {
                    val result = sshController.start()
                    if (result !is ServerStatus.Running) {
                        sshDesiredActive = false
                    }
                    withContext(Dispatchers.Main) {
                        refreshNotificationOrStop()
                    }
                }
            }
            else -> {
                refreshNotificationOrStop()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        sshDesiredActive = false
        proxyDesiredActive = false
        serviceScope.cancel()
        CoroutineScope(Dispatchers.IO).launch {
            sshController.stop()
            proxyController.stop()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopSshOnly() {
        serviceScope.launch {
            sshController.stop()
            withContext(Dispatchers.Main) {
                refreshNotificationOrStop()
            }
        }
    }

    private fun stopProxyOnly() {
        serviceScope.launch {
            proxyController.stop()
            withContext(Dispatchers.Main) {
                refreshNotificationOrStop()
            }
        }
    }

    private fun stopAllServices() {
        serviceScope.launch {
            sshController.stop()
            proxyController.stop()
            withContext(Dispatchers.Main) {
                refreshNotificationOrStop()
            }
        }
    }

    private fun effectiveSshStatus(): ServerStatus {
        val current = sshController.status.value
        return if (sshDesiredActive && !SharedServiceLifecycle.isSshActive(current)) {
            ServerStatus.Starting
        } else {
            current
        }
    }

    private fun effectiveProxyStatus(): ProxyStatus {
        val current = proxyController.status.value
        return if (proxyDesiredActive && !SharedServiceLifecycle.isProxyActive(current)) {
            ProxyStatus.Starting
        } else {
            current
        }
    }

    private fun refreshNotificationOrStop() {
        val sshStatus = effectiveSshStatus()
        val proxyStatus = effectiveProxyStatus()
        if (SharedServiceLifecycle.shouldKeepForegroundAlive(sshStatus, proxyStatus)) {
            updateNotification(sshStatus, proxyStatus)
        } else {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun promoteToForeground(sshStatus: ServerStatus, proxyStatus: ProxyStatus) {
        val notification = buildNotification(sshStatus, proxyStatus)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(sshStatus: ServerStatus, proxyStatus: ProxyStatus) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(sshStatus, proxyStatus))
    }

    private fun buildNotification(sshStatus: ServerStatus, proxyStatus: ProxyStatus): Notification {
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopAllIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = SharedServiceLifecycle.formatNotificationText(
            sshStatus = sshStatus,
            proxyStatus = proxyStatus,
            configuredSshPort = sshConfigRepository.getConfig().port,
            configuredProxyPort = proxyConfigRepository.getConfig().port
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.ssh_server_channel_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.ssh_server_notification_stop),
                stopPendingIntent
            )
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.ssh_server_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.ssh_server_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "ssh_server_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.fentanyl.server.ACTION_START"
        const val ACTION_STOP = "com.fentanyl.server.ACTION_STOP"
        const val ACTION_START_SSH = "com.fentanyl.server.ACTION_START_SSH"
        const val ACTION_STOP_SSH = "com.fentanyl.server.ACTION_STOP_SSH"
        const val ACTION_START_PROXY = "com.fentanyl.server.ACTION_START_PROXY"
        const val ACTION_STOP_PROXY = "com.fentanyl.server.ACTION_STOP_PROXY"
        const val ACTION_STOP_ALL = "com.fentanyl.server.ACTION_STOP_ALL"
        private const val STOP_REQUEST_CODE = 1002

        fun startIntent(context: Context): Intent = startSshIntent(context)

        fun stopIntent(context: Context): Intent = stopSshIntent(context)

        fun startSshIntent(context: Context): Intent =
            Intent(context, SshServerService::class.java).setAction(ACTION_START_SSH)

        fun stopSshIntent(context: Context): Intent =
            Intent(context, SshServerService::class.java).setAction(ACTION_STOP_SSH)

        fun startProxyIntent(context: Context): Intent =
            Intent(context, SshServerService::class.java).setAction(ACTION_START_PROXY)

        fun stopProxyIntent(context: Context): Intent =
            Intent(context, SshServerService::class.java).setAction(ACTION_STOP_PROXY)

        fun stopAllIntent(context: Context): Intent =
            Intent(context, SshServerService::class.java).setAction(ACTION_STOP_ALL)

        fun start(context: Context) {
            startSsh(context)
        }

        fun stop(context: Context) {
            stopSsh(context)
        }

        fun startSsh(context: Context) {
            ContextCompat.startForegroundService(context, startSshIntent(context))
        }

        fun stopSsh(context: Context) {
            dispatchStopAction(context, ACTION_STOP_SSH)
        }

        fun startProxy(context: Context) {
            ContextCompat.startForegroundService(context, startProxyIntent(context))
        }

        fun stopProxy(context: Context) {
            dispatchStopAction(context, ACTION_STOP_PROXY)
        }

        fun stopAll(context: Context) {
            dispatchStopAction(context, ACTION_STOP_ALL)
        }

        private fun dispatchStopAction(context: Context, action: String) {
            val intent = Intent(context, SshServerService::class.java).setAction(action)
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                context.stopService(Intent(context, SshServerService::class.java))
            }
        }
    }
}
