package com.fentanyl.ui.server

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.fentanyl.proxy.ProxyConfigRepository
import com.fentanyl.proxy.ProxyStatus
import com.fentanyl.server.ServerStatus

@Composable
fun ServerScreen(
    viewModel: ServerViewModel,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    var showPassword by remember { mutableStateOf(false) }
    var showProxyPassword by remember { mutableStateOf(false) }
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

    val isRunning = uiState.serverStatus is ServerStatus.Running
    val isStarting = uiState.serverStatus is ServerStatus.Starting

    val isProxyRunning = uiState.proxyStatus is ProxyStatus.Running
    val isProxyStarting = uiState.proxyStatus is ProxyStatus.Starting

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "SSH Server Configuration",
            style = MaterialTheme.typography.headlineSmall
        )

        // Status & Start/Stop card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val statusLabel = when (val status = uiState.serverStatus) {
                    ServerStatus.Stopped -> "Server Stopped"
                    ServerStatus.Starting -> "Starting SSH Server..."
                    is ServerStatus.Running -> "Running on port ${status.port}"
                    is ServerStatus.Error -> "Error: ${status.message}"
                }
                Text(
                    text = statusLabel,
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
                    Text(text = if (isRunning) "Stop Server" else "Start Server")
                }
            }
        }

        // Connection settings
        OutlinedTextField(
            value = uiState.portInput,
            onValueChange = { viewModel.onPortInputChanged(it) },
            label = { Text("Listening Port (1025-65535)") },
            isError = uiState.portError != null,
            supportingText = uiState.portError?.let { err -> { Text(err) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = uiState.usernameInput,
            onValueChange = { viewModel.onUsernameInputChanged(it) },
            label = { Text("Username") },
            isError = uiState.usernameError != null,
            supportingText = uiState.usernameError?.let { err -> { Text(err) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = uiState.passwordInput,
            onValueChange = { viewModel.onPasswordInputChanged(it) },
            label = {
                Text(
                    if (uiState.hasSavedPassword) "New Server Password (leave blank to keep current)"
                    else "Server Password"
                )
            },
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        imageVector = if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showPassword) "Hide password" else "Show password"
                    )
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedButton(
            onClick = { viewModel.saveSettings() },
            enabled = uiState.portError == null && uiState.usernameError == null,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save Settings")
        }

        uiState.feedbackMessage?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }

        // Feature toggles
        SettingSwitchRow(
            title = "Password Authentication",
            subtitle = "Allow clients to authenticate with username and password",
            checked = uiState.passwordAuthEnabled,
            onCheckedChange = { viewModel.setPasswordAuthEnabled(it) }
        )

        SettingSwitchRow(
            title = "Public Key Authentication",
            subtitle = "Allow clients matching authorized keys in the Keys tab",
            checked = uiState.publicKeyAuthEnabled,
            onCheckedChange = { viewModel.setPublicKeyAuthEnabled(it) }
        )

        SettingSwitchRow(
            title = "Direct TCP/IP Port Forwarding",
            subtitle = "Allow SSH clients to tunnel TCP connections through this device",
            checked = uiState.directTcpipForwardingEnabled,
            onCheckedChange = { viewModel.setDirectTcpipForwardingEnabled(it) }
        )

        // Host key fingerprint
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
                        text = "Host Key Fingerprint (Ed25519)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(uiState.hostKeyFingerprint))
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy fingerprint"
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = uiState.hostKeyFingerprint,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }

        HorizontalDivider()

        // HTTP/HTTPS CONNECT Proxy Section
        Text(
            text = "HTTP/HTTPS CONNECT Proxy",
            style = MaterialTheme.typography.headlineSmall
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val proxyStatusLabel = when (val status = uiState.proxyStatus) {
                    ProxyStatus.Stopped -> "Proxy Stopped"
                    ProxyStatus.Starting -> "Starting HTTP Proxy..."
                    is ProxyStatus.Running -> "Running on port ${status.port}"
                    is ProxyStatus.Error -> "Error: ${status.message}"
                }
                Text(
                    text = proxyStatusLabel,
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
                    Text(text = if (isProxyRunning) "Stop Proxy" else "Start Proxy")
                }
            }
        }

        OutlinedTextField(
            value = uiState.proxyPortInput,
            onValueChange = { viewModel.onProxyPortInputChanged(it) },
            label = { Text("Proxy Listening Port (1025-65535)") },
            isError = uiState.proxyPortError != null,
            supportingText = uiState.proxyPortError?.let { err -> { Text(err) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        SettingSwitchRow(
            title = "Require Basic Authentication",
            subtitle = "Require Proxy-Authorization Basic credentials on incoming requests",
            checked = uiState.proxyAuthEnabled,
            onCheckedChange = { viewModel.setProxyAuthEnabled(it) }
        )

        if (uiState.proxyAuthEnabled && !uiState.hasSavedProxyPassword && uiState.proxyPasswordInput.isEmpty()) {
            Text(
                text = "Warning: Basic auth is enabled without a saved password. All proxy requests will be rejected with 407 until a password is saved.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        OutlinedTextField(
            value = uiState.proxyUsernameInput,
            onValueChange = { viewModel.onProxyUsernameInputChanged(it) },
            label = { Text("Proxy Username") },
            isError = uiState.proxyUsernameError != null,
            supportingText = uiState.proxyUsernameError?.let { err -> { Text(err) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = uiState.proxyPasswordInput,
            onValueChange = { viewModel.onProxyPasswordInputChanged(it) },
            label = {
                Text(
                    if (uiState.hasSavedProxyPassword) "New Proxy Password (leave blank to keep current)"
                    else "Proxy Password"
                )
            },
            visualTransformation = if (showProxyPassword) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showProxyPassword = !showProxyPassword }) {
                    Icon(
                        imageVector = if (showProxyPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showProxyPassword) "Hide proxy password" else "Show proxy password"
                    )
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedButton(
            onClick = { viewModel.saveProxySettings() },
            enabled = uiState.proxyPortError == null && uiState.proxyUsernameError == null,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save Proxy Settings")
        }

        uiState.proxyFeedbackMessage?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }

        // Usage hint card
        val displayHost = uiState.localIpAddress ?: "<device-ip>"
        val displayPort = (uiState.proxyStatus as? ProxyStatus.Running)?.port?.toString()
            ?: uiState.proxyPortInput.trim().ifEmpty { ProxyConfigRepository.DEFAULT_PORT.toString() }
        val displayUser = uiState.proxyUsernameInput.trim().ifEmpty { ProxyConfigRepository.DEFAULT_USERNAME }
        val curlHint = if (uiState.proxyAuthEnabled) {
            "curl -x http://$displayUser:<password>@$displayHost:$displayPort https://ifconfig.me"
        } else {
            "curl -x http://$displayHost:$displayPort https://ifconfig.me"
        }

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
                        text = "Proxy Usage Example",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    IconButton(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(curlHint))
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy curl command"
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = curlHint,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
