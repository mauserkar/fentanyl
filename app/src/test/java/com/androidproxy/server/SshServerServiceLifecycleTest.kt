package com.fentanyl.server

import com.fentanyl.proxy.ProxyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshServerServiceLifecycleTest {

    @Test
    fun formatsNotificationForSshOnly() {
        val text = SharedServiceLifecycle.formatNotificationText(
            sshStatus = ServerStatus.Running(2103, "SHA256:test"),
            proxyStatus = ProxyStatus.Stopped
        )
        assertEquals("SSH :2103", text)
    }

    @Test
    fun formatsNotificationForProxyOnly() {
        val text = SharedServiceLifecycle.formatNotificationText(
            sshStatus = ServerStatus.Stopped,
            proxyStatus = ProxyStatus.Running(3030)
        )
        assertEquals("HTTP Proxy :3030", text)
    }

    @Test
    fun formatsNotificationForBothRunningServices() {
        val text = SharedServiceLifecycle.formatNotificationText(
            sshStatus = ServerStatus.Running(2103, "SHA256:test"),
            proxyStatus = ProxyStatus.Running(3030)
        )
        assertEquals("SSH :2103 | HTTP Proxy :3030", text)
    }

    @Test
    fun formatsNotificationWhenStarting() {
        val text = SharedServiceLifecycle.formatNotificationText(
            sshStatus = ServerStatus.Starting,
            proxyStatus = ProxyStatus.Running(8080),
            configuredSshPort = 2222,
            configuredProxyPort = 8080
        )
        assertEquals("SSH :2222 (starting) | HTTP Proxy :8080", text)
    }

    @Test
    fun keepsForegroundAliveWhileEitherServiceIsRunningOrStarting() {
        assertTrue(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Running(2103, "SHA256:test"),
                ProxyStatus.Stopped
            )
        )
        assertTrue(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Stopped,
                ProxyStatus.Running(3030)
            )
        )
        assertTrue(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Starting,
                ProxyStatus.Error("bind failed")
            )
        )
        assertTrue(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Error("bind failed"),
                ProxyStatus.Starting
            )
        )
        assertTrue(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Running(2103, "SHA256:test"),
                ProxyStatus.Running(3030)
            )
        )
    }

    @Test
    fun stopsForegroundOnlyWhenBothServicesAreStoppedOrErrored() {
        assertFalse(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Stopped,
                ProxyStatus.Stopped
            )
        )
        assertFalse(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Error("ssh failed"),
                ProxyStatus.Stopped
            )
        )
        assertFalse(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Stopped,
                ProxyStatus.Error("proxy failed")
            )
        )
        assertFalse(
            SharedServiceLifecycle.shouldKeepForegroundAlive(
                ServerStatus.Error("ssh failed"),
                ProxyStatus.Error("proxy failed")
            )
        )
    }
}
