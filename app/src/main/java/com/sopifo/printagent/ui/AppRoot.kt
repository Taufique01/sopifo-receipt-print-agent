package com.sopifo.printagent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sopifo.printagent.SopifoApp
import com.sopifo.printagent.data.db.PrinterRole
import com.sopifo.printagent.ui.pages.ActivityViewModel
import com.sopifo.printagent.ui.pages.LocalOpenDashboard
import com.sopifo.printagent.ui.pages.rememberOpenTrusted
import com.sopifo.printagent.ui.pages.LockGate
import com.sopifo.printagent.ui.pages.MorePage
import com.sopifo.printagent.ui.pages.MoreScreen
import com.sopifo.printagent.ui.pages.QuickPrintScreen
import com.sopifo.printagent.ui.pages.WebLinks
import com.sopifo.printagent.ui.pages.rememberServerBaseUrl
import com.sopifo.printagent.ui.screens.DashboardWebScreen
import com.sopifo.printagent.ui.screens.HelpScreen
import com.sopifo.printagent.ui.screens.HomeScreen
import com.sopifo.printagent.ui.shell.AppSettings
import com.sopifo.printagent.ui.shell.AppShell
import com.sopifo.printagent.ui.shell.FullScreenOverlay
import com.sopifo.printagent.ui.shell.SharedFile
import com.sopifo.printagent.ui.shell.StartRoute
import com.sopifo.printagent.ui.shell.GuestHome
import com.sopifo.printagent.ui.shell.QuickOverlay
import com.sopifo.printagent.ui.shell.SharedAutoPrint
import com.sopifo.printagent.ui.shell.WebLoginScreen
import com.sopifo.printagent.ui.shell.WebSession
import com.sopifo.printagent.ui.print.PrinterSetupScreen
import com.sopifo.printagent.ui.shell.FullScreenPage
import com.sopifo.printagent.ui.shell.strings
import com.sopifo.printagent.ui.screens.PrintersScreen
import com.sopifo.printagent.ui.pages.QuickMode
import com.sopifo.printagent.ui.pages.QuickPrintViewModel
import androidx.activity.compose.BackHandler
import com.sopifo.printagent.ui.screens.RegistrationScreen
import com.sopifo.printagent.ui.screens.printerStateGood
import com.sopifo.printagent.ui.theme.AppIcons
import com.sopifo.printagent.ui.theme.StatusBad
import com.sopifo.printagent.ui.theme.StatusGood
import com.sopifo.printagent.ui.theme.StatusNeutral

/** Print-station mode (a phone next to the printer): status, Quick print and setup only. */
enum class Tab(val title: String, val icon: ImageVector) {
    HOME("Home", Icons.Filled.Home),
    QUICK("Quick", AppIcons.Bolt),
    MORE("More", Icons.Filled.Menu),
}

@Composable
fun AppRoot(
    vm: AgentViewModel,
    onRequestPermissions: () -> Unit,
    openRequest: String? = null,
    onOpenHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val container = (context.applicationContext as SopifoApp).container
    val settings = AppSettings.get(context)
    val registered by vm.registered.collectAsStateWithLifecycle()
    val station by settings.station.collectAsStateWithLifecycle()
    val config by vm.deviceConfig.collectAsStateWithLifecycle()
    var loggedIn by rememberSaveable { mutableStateOf(WebSession.isLoggedIn(container)) }
    var route by rememberSaveable { mutableStateOf<StartRoute?>(null) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    if (showHelp) {
        HelpScreen(onClose = { showHelp = false })
        return
    }
    // A Print → Sopifo notice was tapped while logged out: Log in / Printers.
    LaunchedEffect(openRequest, loggedIn, station) {
        if (loggedIn || station) return@LaunchedEffect
        when (openRequest) {
            MainActivity.OPEN_LOGIN -> { route = StartRoute.LOGIN; onOpenHandled() }
            MainActivity.OPEN_PRINTERS -> { route = StartRoute.PRINTERS; onOpenHandled() }
        }
    }
    // Share → Sopifo works without an account too (2.1.20): Quick print opens with the file.
    val shared by SharedFile.item.collectAsStateWithLifecycle()
    var advanced by rememberSaveable { mutableStateOf(false) }
    var quickMode by rememberSaveable { mutableStateOf(QuickMode.PDF) }
    val t = strings()
    LaunchedEffect(shared, loggedIn, station) {
        val file = shared ?: return@LaunchedEffect
        if (loggedIn || station) return@LaunchedEffect
        quickMode = if (file.isPdf) QuickMode.PDF else QuickMode.IMAGE
        route = StartRoute.QUICK
    }
    // "Try →" on the auto-print strip's tip: sign-up.
    val signUpAsked by SharedAutoPrint.signUpRequested.collectAsStateWithLifecycle()
    LaunchedEffect(signUpAsked, loggedIn) {
        if (!signUpAsked) return@LaunchedEffect
        SharedAutoPrint.signUpRequested.value = false
        if (!loggedIn && !station) route = StartRoute.SIGNUP
    }
    fun openQuick(q: com.sopifo.printagent.ui.print.QuickStart) {
        quickMode = when (q) {
            com.sopifo.printagent.ui.print.QuickStart.PDF -> QuickMode.PDF
            com.sopifo.printagent.ui.print.QuickStart.PHOTO -> QuickMode.IMAGE
            com.sopifo.printagent.ui.print.QuickStart.TEXT -> QuickMode.TEXT
        }
        route = StartRoute.QUICK
    }

    when {
        registered == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        // Print station: the simple status screen; prints come from everyone in the shop.
        station && registered == true -> MainTabs(vm, onRequestPermissions, onHelp = { showHelp = true }, openRequest, onOpenHandled)
        station -> RegistrationScreen(vm, onHelp = { showHelp = true })
        loggedIn -> {
            // Already logged in from an earlier session: make sure the print service knows.
            LaunchedEffect(Unit) { WebSession.rememberLogin(container) }
            // Only the Store menu's Log out forgets the login (WebSession.logOut); a web session
            // that ended just shows the start screen, so Print → Sopifo keeps printing.
            AppShell(vm, openRequest = openRequest, onOpenHandled = onOpenHandled, onLoggedOut = {
                loggedIn = false
            })
        }
        route == StartRoute.LOGIN || route == StartRoute.SIGNUP -> WebLoginScreen(
            path = if (route == StartRoute.SIGNUP) "sign-up?redirect_url=%2Fdashboard" else "sign-in?redirect_url=%2Fdashboard",
            onBack = { route = null },
            onDone = {
                WebSession.rememberLogin(container)
                // 2.1.23: logging in makes this phone print for the shop, even after an earlier Disconnect.
                com.sopifo.printagent.ui.shell.AppSettings.get(container.appContext).setUserDisconnected(false)
                route = null
                loggedIn = true
            },
        )
        advanced -> FullScreenOverlay(onClose = { advanced = false }) { PrintersScreen(vm) }
        route == StartRoute.ABOUT -> FullScreenPage(onClose = { route = null }) {
            com.sopifo.printagent.ui.shell.AboutScreen(onClose = { route = null })
        }
        route == StartRoute.QUICK -> FullScreenOverlay(onClose = { route = null; SharedFile.item.value = null }, title = t.quickPrint) {
            QuickOverlay(quickMode)
        }
        route == StartRoute.PRINTERS -> FullScreenPage(onClose = { route = null }) {
            PrinterSetupScreen(
                onBack = { route = null },
                onAdvanced = { advanced = true },
                onQuick = ::openQuick,
                loggedIn = false,
                onLogin = { route = StartRoute.LOGIN },
                onSignup = { route = StartRoute.SIGNUP },
            )
        }
        // Not signed in: straight to printing (2.1.20).
        else -> GuestHome(vm, onOpen = { route = it }, onQuick = ::openQuick, onTutorial = { showHelp = true })
    }
}

/** Top-bar button: the Sopifo dashboard (app.sopifo.com) full screen in Chrome, without the address bar. */
@Composable
private fun DashboardButton() {
    val openTrusted = rememberOpenTrusted()
    IconButton(onClick = { openTrusted(WebLinks.DASHBOARD) }, modifier = Modifier.testTag("dashboard_button")) {
        Icon(AppIcons.Dashboard, contentDescription = "Sopifo dashboard")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTabs(
    vm: AgentViewModel,
    onRequestPermissions: () -> Unit,
    onHelp: () -> Unit,
    openRequest: String?,
    onOpenHandled: () -> Unit,
) {
    val context = LocalContext.current
    val lock = (context.applicationContext as SopifoApp).container.appLock
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }
    val activity: ActivityViewModel = viewModel()
    // A print notification opens More → Activity.
    var moreRequest by remember { mutableStateOf<MorePage?>(null) }
    LaunchedEffect(openRequest) {
        if (openRequest == MainActivity.OPEN_ACTIVITY) {
            tab = Tab.MORE
            moreRequest = MorePage.ACTIVITY
            onOpenHandled()
        }
    }
    val locked: @Composable (@Composable () -> Unit) -> Unit = { content -> LockGate(lock, onRepair = vm::unregister, content = content) }
    // A dashboard page (app.sopifo.com) shown inside the app, over the tabs so they keep their state.
    var dashboardPath by rememberSaveable { mutableStateOf<String?>(null) }
    val baseUrl = rememberServerBaseUrl()

    CompositionLocalProvider(LocalOpenDashboard provides { path -> dashboardPath = path }) {
    Box(Modifier.fillMaxSize()) {
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Sopifo · Print station") },
                actions = {
                    PrinterStatusChips(vm)
                    // Leave print-station mode: back to the full app.
                    IconButton(onClick = { AppSettings.get(context).setStation(false) }, modifier = Modifier.testTag("leave_station")) {
                        Icon(AppIcons.Station, contentDescription = "Leave print station mode")
                    }
                },
            )
        },
        bottomBar = {
            Column {
                RunStrip(activity) { tab = Tab.MORE; moreRequest = MorePage.ACTIVITY }
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = { Icon(t.icon, contentDescription = null) },
                            label = { Text(t.title, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip) },
                            modifier = Modifier.testTag("tab_${t.name.lowercase()}"),
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (tab) {
                Tab.HOME -> HomeScreen(vm, onRequestPermissions, onOpenPrinters = { tab = Tab.MORE; moreRequest = MorePage.PRINTERS })
                Tab.QUICK -> QuickPrintScreen(viewModel(), snackbar)
                Tab.MORE -> MoreScreen(vm, activity, lock, onHelp, moreRequest, { moreRequest = null }, locked)
            }
        }
    }
    dashboardPath?.let { path ->
        DashboardWebScreen(url = WebLinks.url(baseUrl, path), onClose = { dashboardPath = null })
    }
    }
    }
}

/** Receipt ● Label ●: whether each set-up printer is reachable, on every page. */
@Composable
private fun PrinterStatusChips(vm: AgentViewModel) {
    val configs by vm.printerConfigs.collectAsStateWithLifecycle()
    val status by vm.printerStatus.collectAsStateWithLifecycle()
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        // Both printers always: green / red when set up, grey when not chosen yet.
        for (role in PrinterRole.entries) {
            val good = if (configs.none { it.role == role }) null else printerStateGood(status[role])
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("printer_chip_${role.name.lowercase()}")) {
                Surface(Modifier.size(8.dp), shape = CircleShape, color = when (good) { true -> StatusGood; false -> StatusBad; null -> StatusNeutral }) {}
                Text(
                    " " + if (role == PrinterRole.RECEIPT) "Receipt" else "Label",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/** While the app prints: "Printing 12 of 40 · Stop", above the tabs on every page. */
@Composable
private fun RunStrip(activity: ActivityViewModel, onOpen: () -> Unit) {
    val run by activity.current.collectAsStateWithLifecycle()
    val r = run ?: return
    val done = r.printed + r.failed
    Surface(tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth().testTag("run_strip")) {
        Column(Modifier.clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Printing ${r.title.lowercase()} · $done of ${r.total}" + if (r.failed > 0) " · ${r.failed} failed" else "",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { activity.stop(r.id) }) { Text("Stop") }
            }
            LinearProgressIndicator({ done.toFloat() / r.total.coerceAtLeast(1) }, Modifier.fillMaxWidth())
        }
    }
}
