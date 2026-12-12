package com.fentanyl

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.fentanyl.client.ClientSessionState
import com.fentanyl.server.SshServerService
import com.fentanyl.ui.client.ClientScreen
import com.fentanyl.ui.client.ClientViewModel
import com.fentanyl.ui.client.TerminalScreen
import com.fentanyl.ui.home.HomeScreen
import com.fentanyl.ui.home.HomeViewModel
import com.fentanyl.ui.keys.KeysScreen
import com.fentanyl.ui.keys.KeysViewModel
import com.fentanyl.ui.logs.LogsScreen
import com.fentanyl.ui.logs.LogsViewModel
import com.fentanyl.ui.server.ServerScreen
import com.fentanyl.ui.server.ServerViewModel
import com.fentanyl.ui.theme.fentanylTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as fentanylApp).container
        setContent {
            fentanylTheme {
                fentanylMainScaffold(container = container)
            }
        }
    }
}

private enum class TopLevelTab(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    HOME("home", "Home", Icons.Default.Home),
    SERVER("server", "Server", Icons.Default.Dns),
    CLIENT("client", "Client", Icons.Default.Terminal),
    KEYS("keys", "Keys", Icons.Default.VpnKey),
    LOGS("logs", "Logs", Icons.AutoMirrored.Filled.List)
}

private const val ROUTE_TERMINAL = "terminal"

@Composable
private fun fentanylMainScaffold(container: AppContainer) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    val homeViewModel: HomeViewModel = viewModel(
        factory = HomeViewModel.Factory(
            localIpObserver = container.localIpObserver,
            publicIpResolver = container.publicIpResolver,
            sshServerController = container.sshServerController,
            serverConfigRepository = container.serverConfigRepository,
            httpProxyServerController = container.httpProxyServerController,
            proxyConfigRepository = container.proxyConfigRepository,
            onStartServer = { SshServerService.startSsh(context) },
            onStopServer = { SshServerService.stopSsh(context) },
            onStartProxy = { SshServerService.startProxy(context) },
            onStopProxy = { SshServerService.stopProxy(context) }
        )
    )

    val serverViewModel: ServerViewModel = viewModel(
        factory = ServerViewModel.Factory(
            configRepository = container.serverConfigRepository,
            serverController = container.sshServerController,
            proxyConfigRepository = container.proxyConfigRepository,
            proxyController = container.httpProxyServerController,
            localIpObserver = container.localIpObserver,
            onStartServer = { SshServerService.startSsh(context) },
            onStopServer = { SshServerService.stopSsh(context) },
            onStartProxy = { SshServerService.startProxy(context) },
            onStopProxy = { SshServerService.stopProxy(context) }
        )
    )

    val clientViewModel: ClientViewModel = viewModel(
        factory = ClientViewModel.Factory(
            profileRepository = container.profileRepository,
            sessionManager = container.sshClientSessionManager,
            keyManager = container.sshKeyManager
        )
    )

    val keysViewModel: KeysViewModel = viewModel(
        factory = KeysViewModel.Factory(
            keyManager = container.sshKeyManager
        )
    )

    val logsViewModel: LogsViewModel = viewModel(
        factory = LogsViewModel.Factory(
            logRepository = container.connectionLogRepository
        )
    )

    val clientSessionState by clientViewModel.sessionState.collectAsState()
    LaunchedEffect(clientSessionState) {
        if (clientSessionState is ClientSessionState.Connected && currentRoute != ROUTE_TERMINAL) {
            navController.navigate(ROUTE_TERMINAL) {
                launchSingleTop = true
            }
        }
    }

    Scaffold(
        bottomBar = {
            if (currentRoute != ROUTE_TERMINAL) {
                NavigationBar {
                    TopLevelTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = TopLevelTab.HOME.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(TopLevelTab.HOME.route) {
                HomeScreen(viewModel = homeViewModel)
            }
            composable(TopLevelTab.SERVER.route) {
                ServerScreen(viewModel = serverViewModel)
            }
            composable(TopLevelTab.CLIENT.route) {
                ClientScreen(
                    viewModel = clientViewModel,
                    onOpenTerminal = {
                        navController.navigate(ROUTE_TERMINAL) {
                            launchSingleTop = true
                        }
                    }
                )
            }
            composable(TopLevelTab.KEYS.route) {
                KeysScreen(viewModel = keysViewModel)
            }
            composable(TopLevelTab.LOGS.route) {
                LogsScreen(viewModel = logsViewModel)
            }
            composable(ROUTE_TERMINAL) {
                TerminalScreen(
                    viewModel = clientViewModel,
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
        }
    }
}
