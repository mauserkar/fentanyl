package com.fentanyl.ui.home

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.fentanyl.network.LocalIpState
import com.fentanyl.network.PublicIpState
import com.fentanyl.proxy.ProxyStatus
import com.fentanyl.server.ServerStatus

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var pendingStartAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val action = pendingStartAction
        pendingStartAction = null
        action?.invoke()
    }

    val runWithNotificationPermissionCheck: (() -> Unit) -> Unit = { startAction ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startAction()
            } else {
                pendingStartAction = startAction
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            startAction()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Network & Service Status",
            style = MaterialTheme.typography.headlineSmall
        )

        // Local IP Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Local IP Address",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(onClick = { viewModel.refreshLocalIps() }) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh local IP addresses"
                        )
                    }
                }
                when (val state = uiState.localIpState) {
                    is LocalIpState.Available -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.addresses.forEach { entry ->
                                val displayLabel = if (
                                    !entry.interfaceName.isNullOrBlank() &&
                                    !entry.interfaceName.equals(entry.label, ignoreCase = true)
                                ) {
                                    "${entry.label} (${entry.interfaceName})"
                                } else {
                                    entry.label
                                }
                                Column {
                                    Text(
                                        text = displayLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (entry.isVpn) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                    Text(
                                        text = entry.ipAddress,
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = FontFamily.Monospace
                                        )
                                    )
                                }
                            }
                        }
                    }
                    LocalIpState.Unavailable -> {
                        Text(
                            text = "Unavailable (No active network)",
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontFamily = FontFamily.Monospace
                            )
                        )
                    }
                }
            }
        }

        // Public IP Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Public IP Address",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(onClick = { viewModel.refreshPublicIp() }) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh public IP"
                        )
                    }
                }
                when (val state = uiState.publicIpState) {
                    PublicIpState.Loading -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                            Text(
                                text = "Resolving...",
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                    is PublicIpState.Available -> {
                        Text(
                            text = state.ipAddress,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontFamily = FontFamily.Monospace
                            )
                        )
                    }
                    PublicIpState.Offline -> {
                        Text(
                            text = "Offline",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    PublicIpState.Unavailable -> {
                        Text(
                            text = "Unavailable (Lookup failed)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // Quick SSH Server Control Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Local SSH Server",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val isRunning = uiState.serverStatus is ServerStatus.Running
                val isStarting = uiState.serverStatus is ServerStatus.Starting

                val statusText = when (val status = uiState.serverStatus) {
                    ServerStatus.Stopped -> "Stopped (Configured port: ${uiState.configuredPort})"
                    ServerStatus.Starting -> "Starting on port ${uiState.configuredPort}..."
                    is ServerStatus.Running -> "Running on port ${status.port}"
                    is ServerStatus.Error -> "Error: ${status.message}"
                }

                Text(
                    text = statusText,
                    style = MaterialTheme.typography.titleMedium,
                    color = when (uiState.serverStatus) {
                        is ServerStatus.Running -> MaterialTheme.colorScheme.primary
                        is ServerStatus.Error -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                )

                Button(
                    onClick = {
                        if (isRunning || isStarting) {
                            viewModel.stopServer()
                        } else {
                            runWithNotificationPermissionCheck { viewModel.startServer() }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (isRunning) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Icon(
                        imageVector = if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(text = if (isRunning) "Stop SSH Server" else "Start SSH Server")
                }
            }
        }

        // Quick HTTP/HTTPS Proxy Control Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "HTTP/HTTPS CONNECT Proxy",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val isProxyRunning = uiState.proxyStatus is ProxyStatus.Running
                val isProxyStarting = uiState.proxyStatus is ProxyStatus.Starting

                val proxyStatusText = when (val status = uiState.proxyStatus) {
                    ProxyStatus.Stopped -> "Stopped (Configured port: ${uiState.configuredProxyPort})"
                    ProxyStatus.Starting -> "Starting on port ${uiState.configuredProxyPort}..."
                    is ProxyStatus.Running -> "Running on port ${status.port}"
                    is ProxyStatus.Error -> "Error: ${status.message}"
                }

                Text(
                    text = proxyStatusText,
                    style = MaterialTheme.typography.titleMedium,
                    color = when (uiState.proxyStatus) {
                        is ProxyStatus.Running -> MaterialTheme.colorScheme.primary
                        is ProxyStatus.Error -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                )

                Button(
                    onClick = {
                        if (isProxyRunning || isProxyStarting) {
                            viewModel.stopProxy()
                        } else {
                            runWithNotificationPermissionCheck { viewModel.startProxy() }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (isProxyRunning) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Icon(
                        imageVector = if (isProxyRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(text = if (isProxyRunning) "Stop HTTP Proxy" else "Start HTTP Proxy")
                }
            }
        }
    }
}
