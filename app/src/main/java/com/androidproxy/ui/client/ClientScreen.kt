package com.fentanyl.ui.client

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.fentanyl.client.ClientAuthMethod
import com.fentanyl.client.ClientSessionState
import com.fentanyl.client.ConnectionProfile
import com.fentanyl.client.HostKeyMismatch
import com.fentanyl.client.HostKeyPrompt
import com.fentanyl.client.ProfileRepository
import com.fentanyl.client.TunnelRule
import com.fentanyl.client.TunnelType
import com.fentanyl.security.StoredPrivateKey

@Composable
fun ClientScreen(
    viewModel: ClientViewModel,
    onOpenTerminal: () -> Unit,
    modifier: Modifier = Modifier
) {
    val profiles by viewModel.profiles.collectAsState()
    val sessionState by viewModel.sessionState.collectAsState()
    val pendingPrompt by viewModel.pendingHostKeyPrompt.collectAsState()
    val hostKeyMismatch by viewModel.hostKeyMismatch.collectAsState()
    val privateKeys by viewModel.privateKeys.collectAsState()

    var editingProfile by remember { mutableStateOf<ConnectionProfile?>(null) }
    var showEditorDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refreshPrivateKeys()
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "SSH Client Profiles",
                style = MaterialTheme.typography.headlineSmall
            )

            // Active session banner
            when (val state = sessionState) {
                is ClientSessionState.Connected -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Connected: ${state.profile.label}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = "${state.profile.username}@${state.profile.host}:${state.profile.port}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Button(onClick = onOpenTerminal) {
                                Icon(Icons.Default.Terminal, contentDescription = null)
                                Spacer(modifier = Modifier.size(6.dp))
                                Text("Terminal")
                            }
                        }
                    }
                }
                is ClientSessionState.Connecting -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Connecting to ${state.profile.host}:${state.profile.port}...")
                        }
                    }
                }
                is ClientSessionState.Error -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Text(
                            text = state.message,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                ClientSessionState.Disconnected -> Unit
            }

            if (profiles.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No saved SSH profiles yet. Tap + to add one.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(profiles, key = { it.id }) { profile ->
                        ProfileCard(
                            profile = profile,
                            isConnecting = sessionState is ClientSessionState.Connecting,
                            onConnect = { viewModel.connect(profile) },
                            onEdit = {
                                viewModel.refreshPrivateKeys()
                                editingProfile = profile
                                showEditorDialog = true
                            },
                            onDelete = { viewModel.deleteProfile(profile.id) }
                        )
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = {
                viewModel.refreshPrivateKeys()
                editingProfile = null
                showEditorDialog = true
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = "Add SSH Profile")
        }
    }

    if (showEditorDialog) {
        ProfileEditorDialog(
            initialProfile = editingProfile,
            hasExistingPassword = editingProfile?.let { viewModel.hasProfilePassword(it.id) } ?: false,
            privateKeys = privateKeys,
            onDismiss = { showEditorDialog = false },
            onSave = { profile, password, updatePassword ->
                val result = viewModel.saveProfile(profile, password, updatePassword)
                if (result.isSuccess) {
                    showEditorDialog = false
                }
                result.exceptionOrNull()?.message
            }
        )
    }

    pendingPrompt?.let { prompt ->
        HostKeyPromptDialog(
            prompt = prompt,
            onAccept = { viewModel.respondToHostKeyPrompt(true) },
            onReject = { viewModel.respondToHostKeyPrompt(false) }
        )
    }

    hostKeyMismatch?.let { mismatch ->
        HostKeyMismatchDialog(
            mismatch = mismatch,
            onDismiss = { viewModel.dismissHostKeyMismatch() }
        )
    }
}

@Composable
private fun ProfileCard(
    profile: ConnectionProfile,
    isConnecting: Boolean,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = profile.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "${profile.username}@${profile.host}:${profile.port}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row {
                    IconButton(onClick = onEdit) {
                        Icon(Icons.Default.Edit, contentDescription = "Edit profile")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete profile")
                    }
                }
            }

            Text(
                text = "Auth: ${profile.authMethod.name.replace('_', ' ')} • Tunnels: ${profile.tunnelRules.size}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Button(
                onClick = onConnect,
                enabled = !isConnecting,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(modifier = Modifier.size(6.dp))
                Text("Connect")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileEditorDialog(
    initialProfile: ConnectionProfile?,
    hasExistingPassword: Boolean,
    privateKeys: List<StoredPrivateKey>,
    onDismiss: () -> Unit,
    onSave: (ConnectionProfile, String?, Boolean) -> String?
) {
    var label by remember(initialProfile) { mutableStateOf(initialProfile?.label.orEmpty()) }
    var host by remember(initialProfile) { mutableStateOf(initialProfile?.host.orEmpty()) }
    var portText by remember(initialProfile) {
        mutableStateOf((initialProfile?.port ?: ProfileRepository.DEFAULT_SSH_PORT).toString())
    }
    var username by remember(initialProfile) { mutableStateOf(initialProfile?.username.orEmpty()) }
    var authMethod by remember(initialProfile) {
        mutableStateOf(initialProfile?.authMethod ?: ClientAuthMethod.PASSWORD)
    }
    var password by remember(initialProfile) { mutableStateOf("") }
    var selectedKeyId by remember(initialProfile) {
        mutableStateOf(initialProfile?.privateKeyId ?: privateKeys.firstOrNull()?.id)
    }

    val tunnels = remember(initialProfile) {
        mutableStateListOf<TunnelRule>().apply {
            addAll(initialProfile?.tunnelRules.orEmpty())
        }
    }

    // Inline tunnel rule inputs
    var newTunnelType by remember { mutableStateOf(TunnelType.LOCAL) }
    var newBindHost by remember { mutableStateOf(TunnelRule.DEFAULT_BIND_HOST) }
    var newLocalPort by remember { mutableStateOf("") }
    var newTargetHost by remember { mutableStateOf("127.0.0.1") }
    var newTargetPort by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialProfile == null) "New SSH Profile" else "Edit SSH Profile") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Label (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Host / IP") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it },
                    label = { Text("Port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Authentication", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ClientAuthMethod.entries.forEach { method ->
                        FilterChip(
                            selected = authMethod == method,
                            onClick = { authMethod = method },
                            label = {
                                Text(
                                    when (method) {
                                        ClientAuthMethod.PASSWORD -> "Password"
                                        ClientAuthMethod.PUBLIC_KEY -> "Key"
                                        ClientAuthMethod.PASSWORD_AND_KEY -> "Both"
                                    }
                                )
                            }
                        )
                    }
                }

                if (authMethod == ClientAuthMethod.PASSWORD || authMethod == ClientAuthMethod.PASSWORD_AND_KEY) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = {
                            Text(
                                if (hasExistingPassword) "Password (leave blank to keep)"
                                else "Password"
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (authMethod == ClientAuthMethod.PUBLIC_KEY || authMethod == ClientAuthMethod.PASSWORD_AND_KEY) {
                    Text("Private Key", style = MaterialTheme.typography.labelMedium)
                    if (privateKeys.isEmpty()) {
                        Text(
                            text = "No private keys available. Generate or import one in the Keys tab.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            privateKeys.forEach { key ->
                                FilterChip(
                                    selected = selectedKeyId == key.id,
                                    onClick = { selectedKeyId = key.id },
                                    label = { Text("${key.name} (${key.algorithm.name})") }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()
                Text("Port Forwarding Rules (-L / -R / -D)", style = MaterialTheme.typography.labelLarge)

                tunnels.forEach { rule ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = rule.formatSummary(),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { tunnels.remove(rule) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove tunnel")
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TunnelType.entries.forEach { type ->
                        FilterChip(
                            selected = newTunnelType == type,
                            onClick = { newTunnelType = type },
                            label = { Text(type.cliFlag) }
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newBindHost,
                        onValueChange = { newBindHost = it },
                        label = { Text("Bind Host") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = newLocalPort,
                        onValueChange = { newLocalPort = it },
                        label = { Text(if (newTunnelType == TunnelType.REMOTE) "Remote Port" else "Local Port") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (newTunnelType != TunnelType.DYNAMIC) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newTargetHost,
                            onValueChange = { newTargetHost = it },
                            label = { Text("Target Host") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = newTargetPort,
                            onValueChange = { newTargetPort = it },
                            label = { Text("Target Port") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                OutlinedButton(
                    onClick = {
                        val lp = newLocalPort.trim().toIntOrNull()
                        val tp = if (newTunnelType == TunnelType.DYNAMIC) 0 else newTargetPort.trim().toIntOrNull()
                        if (lp == null || lp !in 1..65535) {
                            errorMessage = "Tunnel listen port must be 1..65535"
                        } else if (newTunnelType != TunnelType.DYNAMIC && (newTargetHost.isBlank() || tp == null || tp !in 1..65535)) {
                            errorMessage = "Target host and port (1..65535) are required for ${newTunnelType.cliFlag}"
                        } else {
                            tunnels.add(
                                TunnelRule(
                                    type = newTunnelType,
                                    bindHost = newBindHost.trim().ifEmpty { TunnelRule.DEFAULT_BIND_HOST },
                                    localPort = lp,
                                    targetHost = if (newTunnelType == TunnelType.DYNAMIC) "" else newTargetHost.trim(),
                                    targetPort = tp ?: 0
                                )
                            )
                            newLocalPort = ""
                            newTargetPort = ""
                            errorMessage = null
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Add Tunnel Rule")
                }

                errorMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsedPort = portText.trim().toIntOrNull()
                    if (parsedPort == null || parsedPort !in 1..65535) {
                        errorMessage = "Port must be between 1 and 65535"
                        return@Button
                    }
                    val profile = ConnectionProfile(
                        id = initialProfile?.id ?: java.util.UUID.randomUUID().toString(),
                        label = label,
                        host = host,
                        port = parsedPort,
                        username = username,
                        authMethod = authMethod,
                        privateKeyId = selectedKeyId,
                        tunnelRules = tunnels.toList()
                    )
                    val shouldUpdatePassword = password.isNotEmpty()
                    val saveError = onSave(profile, password.takeIf { it.isNotEmpty() }, shouldUpdatePassword)
                    if (saveError != null) {
                        errorMessage = saveError
                    }
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun HostKeyPromptDialog(
    prompt: HostKeyPrompt,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = { Text("Verify Host Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The authenticity of host '${prompt.host}:${prompt.port}' cannot be verified.")
                Text("Key type: ${prompt.keyType}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = prompt.fingerprint,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                Text("Do you want to trust this host key and continue connecting?")
            }
        },
        confirmButton = {
            Button(onClick = onAccept) {
                Text("Trust & Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onReject) {
                Text("Reject")
            }
        }
    )
}

@Composable
private fun HostKeyMismatchDialog(
    mismatch: HostKeyMismatch,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Host Key Mismatch Warning",
                color = MaterialTheme.colorScheme.error
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "WARNING: The host key for '${mismatch.host}:${mismatch.port}' has changed. " +
                        "Connection was blocked to protect against man-in-the-middle attacks."
                )
                Text("Expected fingerprint:", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = mismatch.expectedFingerprint,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                Text("Presented fingerprint:", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = mismatch.actualFingerprint,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Dismiss")
            }
        }
    )
}
