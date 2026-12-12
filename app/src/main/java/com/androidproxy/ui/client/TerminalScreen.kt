package com.fentanyl.ui.client

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fentanyl.client.ClientSessionState
import com.fentanyl.terminal.SpecialKeysBar
import com.fentanyl.terminal.TerminalView

@Composable
fun TerminalScreen(
    viewModel: ClientViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sessionState by viewModel.sessionState.collectAsState()
    var ctrlActive by remember { mutableStateOf(false) }
    var showTunnelsDetails by remember { mutableStateOf(false) }

    val connected = sessionState as? ClientSessionState.Connected

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
    ) {
        // Top bar
        Surface(
            tonalElevation = 4.dp,
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to profiles"
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = connected?.profile?.label ?: "Disconnected",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitle = if (connected != null) {
                            "${connected.profile.username}@${connected.profile.host}:${connected.profile.port}"
                        } else {
                            "SSH session ended"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (connected != null && connected.activeTunnels.isNotEmpty()) {
                        AssistChip(
                            onClick = { showTunnelsDetails = !showTunnelsDetails },
                            label = { Text("${connected.activeTunnels.size} tunnels") }
                        )
                    }

                    if (connected != null) {
                        Button(
                            onClick = {
                                viewModel.disconnect()
                                onNavigateBack()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text("Disconnect")
                        }
                    }
                }

                if (showTunnelsDetails && connected != null && connected.activeTunnels.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        connected.activeTunnels.forEach { tunnel ->
                            Text(
                                text = tunnel.formatSummary(),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        if (connected == null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Session disconnected.",
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        TerminalView(
            buffer = viewModel.terminalBuffer,
            onInput = { viewModel.sendInput(it) },
            onResize = { cols, rows -> viewModel.sendWindowChange(cols, rows) },
            ctrlActive = ctrlActive,
            onCtrlConsumed = { ctrlActive = false },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )

        SpecialKeysBar(
            ctrlActive = ctrlActive,
            onCtrlToggle = { ctrlActive = !ctrlActive },
            onKeySequence = { seq -> viewModel.sendInput(seq) }
        )
    }
}
