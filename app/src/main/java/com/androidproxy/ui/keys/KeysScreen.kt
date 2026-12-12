package com.fentanyl.ui.keys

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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.fentanyl.security.AuthorizedPublicKey
import com.fentanyl.security.KeyAlgorithm
import com.fentanyl.security.StoredPrivateKey

@Composable
fun KeysScreen(
    viewModel: KeysViewModel,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val clipboardManager = LocalClipboardManager.current

    var showGenerateDialog by remember { mutableStateOf(false) }
    var showImportPrivateDialog by remember { mutableStateOf(false) }
    var showImportAuthorizedDialog by remember { mutableStateOf(false) }
    var clipboardNotice by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "SSH Keys & Credentials",
            style = MaterialTheme.typography.headlineSmall
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    viewModel.clearMessages()
                    showGenerateDialog = true
                },
                enabled = !uiState.isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Generate Key")
            }
            OutlinedButton(
                onClick = {
                    viewModel.clearMessages()
                    showImportPrivateDialog = true
                },
                enabled = !uiState.isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Import Private")
            }
        }

        if (uiState.isBusy) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("Processing key material...")
            }
        }

        uiState.feedbackMessage?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        clipboardNotice?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        uiState.errorMessage?.let { err ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Text(
                    text = err,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // Managed Private Key Pairs
        Text(
            text = "Client Key Pairs (${uiState.privateKeys.size})",
            style = MaterialTheme.typography.titleMedium
        )

        if (uiState.privateKeys.isEmpty()) {
            Text(
                text = "No client key pairs stored yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            uiState.privateKeys.forEach { key ->
                PrivateKeyCard(
                    key = key,
                    onCopyPublicKey = {
                        clipboardManager.setText(AnnotatedString(key.publicKeyOpenSsh))
                        clipboardNotice = "Copied public key for '${key.name}'"
                    },
                    onDelete = { viewModel.deletePrivateKey(key.id) }
                )
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        // Server Authorized Public Keys
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Server Authorized Keys (${uiState.authorizedKeys.size})",
                style = MaterialTheme.typography.titleMedium
            )
            OutlinedButton(
                onClick = {
                    viewModel.clearMessages()
                    showImportAuthorizedDialog = true
                },
                enabled = !uiState.isBusy
            ) {
                Text("Add Public Key")
            }
        }

        if (uiState.authorizedKeys.isEmpty()) {
            Text(
                text = "No authorized client public keys added for the local SSH server.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            uiState.authorizedKeys.forEach { key ->
                AuthorizedKeyCard(
                    key = key,
                    onDelete = { viewModel.deleteAuthorizedPublicKey(key.id) }
                )
            }
        }
    }

    if (showGenerateDialog) {
        GenerateKeyDialog(
            onDismiss = { showGenerateDialog = false },
            onGenerate = { name, algorithm ->
                showGenerateDialog = false
                viewModel.generateKeyPair(name, algorithm)
            }
        )
    }

    if (showImportPrivateDialog) {
        ImportPrivateKeyDialog(
            onDismiss = { showImportPrivateDialog = false },
            onImport = { name, pem, passphrase ->
                showImportPrivateDialog = false
                viewModel.importPrivateKey(name, pem, passphrase)
            }
        )
    }

    if (showImportAuthorizedDialog) {
        ImportAuthorizedKeyDialog(
            onDismiss = { showImportAuthorizedDialog = false },
            onImport = { openSshKey, label ->
                showImportAuthorizedDialog = false
                viewModel.importAuthorizedPublicKey(openSshKey, label)
            }
        )
    }
}

@Composable
private fun PrivateKeyCard(
    key: StoredPrivateKey,
    onCopyPublicKey: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = key.name, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = key.algorithm.sshKeyType,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Row {
                    IconButton(onClick = onCopyPublicKey) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy OpenSSH public key")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete private key")
                    }
                }
            }
            Text(
                text = key.fingerprint,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AuthorizedKeyCard(
    key: AuthorizedPublicKey,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = key.label, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = key.algorithm.sshKeyType,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = key.fingerprint,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Delete authorized key")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GenerateKeyDialog(
    onDismiss: () -> Unit,
    onGenerate: (String, KeyAlgorithm) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var algorithm by remember { mutableStateOf(KeyAlgorithm.ED25519) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Generate SSH Key Pair") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Key Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Algorithm", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    KeyAlgorithm.entries.forEach { alg ->
                        FilterChip(
                            selected = algorithm == alg,
                            onClick = { algorithm = alg },
                            label = { Text(alg.name) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onGenerate(name, algorithm) },
                enabled = name.isNotBlank()
            ) {
                Text("Generate")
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
private fun ImportPrivateKeyDialog(
    onDismiss: () -> Unit,
    onImport: (String, String, String?) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var pem by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import Private Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Key Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pem,
                    onValueChange = { pem = it },
                    label = { Text("OpenSSH / PEM Private Key") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Passphrase (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onImport(name, pem, passphrase.takeIf { it.isNotEmpty() }) },
                enabled = name.isNotBlank() && pem.isNotBlank()
            ) {
                Text("Import")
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
private fun ImportAuthorizedKeyDialog(
    onDismiss: () -> Unit,
    onImport: (String, String?) -> Unit
) {
    var openSshKey by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Server Authorized Public Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Label (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(2.dp))
                OutlinedTextField(
                    value = openSshKey,
                    onValueChange = { openSshKey = it },
                    label = { Text("OpenSSH Public Key (ssh-ed25519 / ssh-rsa)") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onImport(openSshKey, label.takeIf { it.isNotBlank() }) },
                enabled = openSshKey.isNotBlank()
            ) {
                Text("Add Key")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
