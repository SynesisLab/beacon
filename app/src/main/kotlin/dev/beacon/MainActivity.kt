package dev.beacon

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.navigation.NavType
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import kotlinx.coroutines.launch
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import dagger.hilt.android.AndroidEntryPoint
import dev.beacon.core.data.local.ChatEntity
import dev.beacon.feature.chat.ChatActions
import dev.beacon.feature.chat.ChatScreen
import dev.beacon.feature.chat.ChatViewModel
import dev.beacon.feature.onboarding.OnboardingActions
import dev.beacon.feature.onboarding.OnboardingScreen
import dev.beacon.feature.onboarding.OnboardingViewModel
import dev.beacon.feature.settings.SettingsScreen
import dev.beacon.feature.settings.SettingsViewModel
import dev.beacon.ui.theme.BeaconTheme

private const val ROUTE_ONBOARDING = "onboarding"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_CHAT_NEW = "chat/new"
private const val ROUTE_CHAT = "chat/{chatId}"
// UI v3 navigation (beacon-ui-design.md §2): the sidebar owns it; routes here.
private const val ROUTE_CHATS_HOME = "chats"
private const val ROUTE_NOTES_TAB = "notes"
private const val ROUTE_FILES_TAB = "files"

/** The v2 tab bar was retired by v3 (the sidebar owns navigation). */

@AndroidEntryPoint
// FragmentActivity: the AppLock BiometricPrompt requires it (ComponentActivity throws).
class MainActivity : androidx.fragment.app.FragmentActivity() {
    @javax.inject.Inject
    lateinit var session: dev.beacon.core.data.SessionStore

    @OptIn(androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)
        setContent {
            val windowSizeClass = androidx.compose.material3.windowsizeclass.calculateWindowSizeClass(this)
            // Appearance (user request 2026-11-03): Settings → Appearance forces
            // Light/Dark or follows the system; DataStore rides live.
            val settings by session.settings.collectAsState(
                initial = dev.beacon.core.data.ServerSettings(),
            )
            val darkTheme = when (val mode = settings.themeMode) {
                dev.beacon.core.data.ThemeMode.System -> androidx.compose.foundation.isSystemInDarkTheme()
                dev.beacon.core.data.ThemeMode.Light -> false
                dev.beacon.core.data.ThemeMode.Dark -> true
            }
            BeaconTheme(darkTheme = darkTheme) {
                AppLockGate(
                    activity = this@MainActivity,
                    enabled = settings.appLock,
                    content = { BeaconNavHost(windowSizeClass = windowSizeClass) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * §9.3 share-target: shared text → a new chat with the draft pre-filled.
     * When no instance is onboarded yet, the share text is dropped (honest).
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == android.content.Intent.ACTION_SEND) {
            val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) {
                dev.beacon.feature.chat.ShareSeed.pending = text
                dev.beacon.feature.chat.ShareSeed.requestCount.value++
                intent.removeExtra(android.content.Intent.EXTRA_TEXT)
            }
        } else if (intent?.action == "dev.beacon.NEW_CHAT") {
            dev.beacon.feature.chat.ShareSeed.requestCount.value++
        } else if (intent?.action == "dev.beacon.OPEN_CHAT") {
            // C5 · the home-screen widget's chat row: open that chat.
            intent.getStringExtra("chatId")?.let { chatId ->
                dev.beacon.feature.chat.ShareSeed.openChatId = chatId
                dev.beacon.feature.chat.ShareSeed.openChatCount.value++
            }
        }
    }
}

@Composable
@kotlin.OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private fun BeaconNavHost(
    windowSizeClass: androidx.compose.material3.windowsizeclass.WindowSizeClass,
) {
    val main: MainViewModel = hiltViewModel()
    val settings by main.settings.collectAsStateWithLifecycle()
    // v4 FoldAware (beacon-foldable-design.md §1): the single BeaconPosture flow,
    // collected at the route root from WindowInfoTracker + the width class.
    // Layout switches are recompositions, never re-navigation — nothing below
    // is keyed by posture, so back stack / scroll / composer drafts survive.
    val activity = LocalActivity.current!!
    val posture = dev.beacon.feature.home.rememberBeaconPosture(activity, windowSizeClass.widthSizeClass)

    when (val snapshot = settings) {
        null -> Surface(Modifier.fillMaxSize()) { } // DataStore hydration flash
        else -> key(snapshot.isOnboarded) {
            val nav = rememberNavController()
            // §9.3 share-target / shortcut: jump to a fresh chat when requested.
            LaunchedEffect(Unit) {
                dev.beacon.feature.chat.ShareSeed.requestCount.collect { count ->
                    if (count > 0 && snapshot.isOnboarded) {
                        nav.navigate("chat/new") { launchSingleTop = true }
                    }
                }
            }
            // C5 · the home-screen widget's chat row: open that chat.
            LaunchedEffect(Unit) {
                dev.beacon.feature.chat.ShareSeed.openChatCount.collect { count ->
                    if (count > 0 && snapshot.isOnboarded) {
                        dev.beacon.feature.chat.ShareSeed.openChatId?.let { chatId ->
                            nav.navigate("chat/$chatId") { launchSingleTop = true }
                        }
                    }
                }
            }
            // ── v3 SIDEBAR scope (primary nav, beacon-ui-design.md §2) ─────
            // ONE ChatsHomeViewModel (activity-scoped) feeds the sidebar's
            // chats section AND the Chats home route; SurfaceViewModel owns
            // the gates; the host carries the shared row-actions sheet.
            val navScope = rememberCoroutineScope()
            val drawerState = androidx.compose.material3.rememberDrawerState(
                androidx.compose.material3.DrawerValue.Closed,
            )
            val homeVm: dev.beacon.feature.home.ChatsHomeViewModel = hiltViewModel()
            val surfacesVm: dev.beacon.feature.surfaces.SurfaceViewModel = hiltViewModel()
            var sidebarMenuChat by remember { mutableStateOf<dev.beacon.core.data.local.ChatEntity?>(null) }
            var sidebarFolderCreate by remember { mutableStateOf(false) }
            suspend fun openSidebar() {
                // The drawer reads the same feeds; refresh silently while it opens.
                homeVm.refreshQuiet()
                surfacesVm.refresh()
                drawerState.open()
            }
            val context = androidx.compose.ui.platform.LocalContext.current
            val currentEntry by nav.currentBackStackEntryAsState()

            // v4 FoldAware: the SAME state/actions feed the v3 drawer (phone /
            // on-demand in book) and the book-mode icon rail — no new screens,
            // only new containers (§2.1).
            val homeUi = homeVm.ui.collectAsStateWithLifecycle().value
            val gateUi = surfacesVm.state.collectAsStateWithLifecycle().value
            val sidebarState = dev.beacon.feature.home.SidebarState(
                chats = homeUi.chats,
                folders = homeUi.folders,
                search = homeUi.search,
                memoriesGate = gateUi.memoriesGate,
                channelsGate = gateUi.channelsGate,
                tasksGate = gateUi.tasksGate,
                automationsGate = gateUi.automationsGate,
                calendarGate = gateUi.calendarGate,
                teamsGate = gateUi.teamsGate,
                notificationsGate = gateUi.notificationsGate,
                appsGate = gateUi.appsGate,
                sessionsGate = gateUi.sessionsGate,
                userName = snapshot.userName,
                userEmail = snapshot.signedInEmail,
                userRole = snapshot.userRole,
                serverVersion = snapshot.serverVersion,
                hiddenRows = snapshot.hiddenNavRowsSet,
                activeRow = when (currentEntry?.destination?.route) {
                    ROUTE_NOTES_TAB -> "notes"
                    ROUTE_FILES_TAB, "terminal", "machine/desktop/{id}", "machine/browser/{id}", "machine/shell/{id}" -> "files"
                    ROUTE_SETTINGS, "settings/headers" -> "settings"
                    ROUTE_CHAT_NEW, ROUTE_CHAT -> "chats"
                    "surface/workspace" -> "workspace"
                    "surface/memories" -> "memories"
                    "surface/channels" -> "channels"
                    "surface/tasks" -> "tasks"
                    "surface/automations" -> "automations"
                    "surface/calendar" -> "calendar"
                    "surface/teams" -> "teams"
                    "surface/skills" -> "skills"
                    "surface/activity" -> "activity"
                    "surface/notifications" -> "notifications"
                    "surface/apps" -> "apps"
                    "surface/sessions" -> "sessions"
                    "surface/playground" -> "playground"
                    else -> "chats"
                },
            )
            fun navGoto(key: String) {
                homeVm.setSearch("")
                when (key) {
                    "chats" -> nav.navigate(ROUTE_CHATS_HOME) { launchSingleTop = true }
                    "notes" -> nav.navigate(ROUTE_NOTES_TAB) { launchSingleTop = true }
                    "files" -> nav.navigate(ROUTE_FILES_TAB) { launchSingleTop = true }
                    "settings" -> nav.navigate(ROUTE_SETTINGS)
                    "folders" -> nav.navigate("surface/folders") { launchSingleTop = true }
                    else -> nav.navigate("surface/$key") { launchSingleTop = true }
                }
            }
            val sidebarActions = dev.beacon.feature.home.SidebarActions(
                search = homeVm::setSearch,
                goto = { key ->
                    navScope.launch { drawerState.close() }
                    navGoto(key)
                },
                openChat = { chatId ->
                    navScope.launch { drawerState.close() }
                    homeVm.setSearch("")
                    nav.navigate("chat/$chatId")
                },
                chatActions = { chat ->
                    navScope.launch { drawerState.close() }
                    sidebarMenuChat = chat
                },
                createFolder = { sidebarFolderCreate = true },
                newChat = {
                    navScope.launch { drawerState.close() }
                    nav.navigate(ROUTE_CHAT_NEW)
                },
            )
            // The book-mode rail's actions: identical targets, but the rail is
            // resident — no drawer to close.
            val railActions = dev.beacon.feature.home.RailActions(
                goto = { key -> navGoto(key) },
                openChat = { chatId ->
                    homeVm.setSearch("")
                    nav.navigate("chat/$chatId")
                },
                chatActions = { chat -> sidebarMenuChat = chat },
                newChat = { nav.navigate(ROUTE_CHAT_NEW) },
                expandDrawer = {
                    navScope.launch { surfacesVm.refresh(); drawerState.open() }
                },
                chatsPopoverOpened = { homeVm.refreshQuiet() },
                search = homeVm::setSearch,
            )

            androidx.compose.material3.ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = true,
                drawerContent = {
                    androidx.compose.material3.ModalDrawerSheet(
                        Modifier.width(320.dp),
                        drawerContainerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        dev.beacon.feature.home.BeaconSidebar(
                            state = sidebarState,
                            actions = sidebarActions,
                        )
                    }
                },
            ) {
                androidx.compose.runtime.CompositionLocalProvider(
                    dev.beacon.feature.home.LocalSidebarOpener provides {
                        navScope.launch { openSidebar() }
                    },
                    dev.beacon.feature.home.LocalPosture provides posture,
                ) {
            // v4 FoldAware §2: in book the v3 drawer demotes to a resident 72dp
            // icon rail; onboarding always runs full-window single-pane (§2.3).
            val chrome = posture.isBook && currentEntry?.destination?.route != ROUTE_ONBOARDING
            androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
                if (chrome) {
                    // v4.1: the rail is RESIDENT in book — including while an
                    // artifact is docked (no auto-hide, no glyph chip). The
                    // artifact split lives in the content pane right of the rail.
                    androidx.compose.foundation.layout.Row {
                        dev.beacon.feature.home.IconRail(state = sidebarState, actions = railActions)
                        // half-opened VERTICAL hinge in book = pane divider (§1)
                        posture.hinge?.let { h ->
                            if (!h.isHorizontal) dev.beacon.feature.home.HingeGap(h)
                        }
                    }
                }
                androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxSize()) {
            NavHost(
                navController = nav,
                // BOOT = a fresh chat (user instruction 2026-11-06 — the Chats
                // home rides one tab away; recents = Chats home).
                startDestination = if (snapshot.isOnboarded) ROUTE_CHAT_NEW else ROUTE_ONBOARDING,
                // Transitions ("better transitions" user request): the forward
                // push fades-in w/ a slight right-to-left slide; the BACK gesture
                // (predictive) previews a scale-down + slide-out — Claude-app calm.
                enterTransition = {
                    androidx.compose.animation.fadeIn(
                        androidx.compose.animation.core.tween(240, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                    ) + androidx.compose.animation.slideInHorizontally(
                        androidx.compose.animation.core.tween(280, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                    ) { fullWidth -> fullWidth / 8 }
                },
                exitTransition = {
                    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180))
                },
                popEnterTransition = {
                    androidx.compose.animation.fadeIn(
                        androidx.compose.animation.core.tween(240, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                    ) + androidx.compose.animation.slideInHorizontally(
                        androidx.compose.animation.core.tween(280, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                    ) { fullWidth -> -fullWidth / 10 }
                },
                popExitTransition = {
                    // The predictive-back shape: scale-down + slide right.
                    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(200)) +
                        androidx.compose.animation.scaleOut(
                            animationSpec = androidx.compose.animation.core.tween(240, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                            targetScale = 0.92f,
                        ) +
                        androidx.compose.animation.slideOutHorizontally(
                            androidx.compose.animation.core.tween(240, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                        ) { fullWidth -> fullWidth / 6 }
                },
            ) {
                composable(ROUTE_ONBOARDING) {
                    val vm: OnboardingViewModel = hiltViewModel()
                    val state by vm.state.collectAsStateWithLifecycle()
                    LaunchedEffectOnce { vm.onFinished = { navPopToChatHome(nav) } }
                    OnboardingScreen(
                        state = state,
                        actions = OnboardingActions(
                            setUrlDraft = vm::setUrlDraft,
                            probeServer = vm::probeServer,
                            setAuthMode = vm::setAuthMode,
                            setApiKeyDraft = vm::setApiKeyDraft,
                            submitApiKey = vm::submitApiKey,
                            setEmailDraft = vm::setEmailDraft,
                            setPasswordDraft = vm::setPasswordDraft,
                            submitPassword = vm::submitPassword,
                            setMfaCodeDraft = vm::setMfaCodeDraft,
                            setMfaRecoveryMode = vm::setMfaRecoveryMode,
                            submitMfaCode = vm::submitMfaCode,
                            submitMfaEnrollConfirm = vm::submitMfaEnrollConfirm,
                            continueAfterRecoveryCodes = vm::continueAfterRecoveryCodes,
                            chooseModel = vm::chooseModel,
                            finish = vm::finish,
                            startOAuth = vm::startOAuth,
                            closeOAuth = vm::closeOAuth,
                            onOAuthResult = vm::onOAuthResult,
                            onProxyCookies = vm::onProxyCookies,
                        ),
                    )
                }
                // Boot surface: a fresh chat (chats live in the drawer).
                composable(ROUTE_CHAT_NEW) {
                    BeaconChatSurface(nav, chatIdArg = "new", posture = posture)
                }
                composable(
                    route = ROUTE_CHAT,
                    arguments = listOf(navArgument("chatId") { type = NavType.StringType }),
                ) { entry ->
                    BeaconChatSurface(nav, chatIdArg = entry.arguments?.getString("chatId"), posture = posture)
                }
                // ── v2 tab-level surfaces (each hosts the tab bar) ────────
                composable(ROUTE_CHATS_HOME) {
                    // The hoisted (activity-scoped) home VM = the SAME instance
                    // the sidebar reads — one source for recents/search.
                    val homeState = homeVm.ui.collectAsStateWithLifecycle().value
                    val homeBanners = homeVm.banners.collectAsStateWithLifecycle().value
                    // Re-fetch on every resume of this entry: returning from a
                    // chat (title/tag changes on the server) shows fresh data —
                    // the SurfaceRoute stale-list fix, same mechanism.
                    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                        homeVm.refreshQuiet()
                        onPauseOrDispose { }
                    }
                    dev.beacon.feature.home.ChatsHomeScreen(
                        state = homeState,
                        banners = homeBanners,
                        onDismissBanner = homeVm::dismissBanner,
                        actions = dev.beacon.feature.home.ChatsHomeActions(
                            search = homeVm::setSearch,
                            openChat = { chat ->
                                // A fresh entry every time (the drawer lesson:
                                // same-args singleTop nuked entries to blank).
                                nav.navigate("chat/$chat")
                            },
                            openFolderChats = { folderId, folderName ->
                                nav.navigate("folder/$folderId/${android.net.Uri.encode(folderName)}/chats")
                            },
                            openArchived = { nav.navigate("archived") },
                            newChat = { nav.navigate(ROUTE_CHAT_NEW) },
                            pinToggle = homeVm::togglePin,
                            archive = homeVm::toggleArchive,
                            delete = homeVm::delete,
                            shareLink = { chatId ->
                                homeVm.shareLink(chatId)?.let { link ->
                                    context.startActivity(
                                        android.content.Intent.createChooser(
                                            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(android.content.Intent.EXTRA_TEXT, link)
                                            },
                                            "Share chat",
                                        ),
                                    )
                                }
                            },
                            createFolder = { name -> homeVm.createFolder(name) },
                            renameFolder = { id, name -> homeVm.renameFolder(id, name) },
                            deleteFolder = homeVm::deleteFolder,
                            setTagFilter = homeVm::setTagFilter,
                            openTagEditor = homeVm::openTagEditor,
                            closeTagEditor = homeVm::closeTagEditor,
                            addTag = { chatId, name -> homeVm.addTag(chatId, name) },
                            deleteTag = { chatId, name -> homeVm.deleteTag(chatId, name) },
                        ),
                        // v4 FoldAware §3: tabletop splits home into list (far
                        // pane) + FAB (near pane); phone/book unchanged.
                        posture = posture,
                    )
                }
                // ── sidebar-reached surfaces: Notes / Files ────────────────
                composable(ROUTE_NOTES_TAB) {
                    val surfacesVm2: dev.beacon.feature.surfaces.SurfaceViewModel = hiltViewModel()
                    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
                    val state = surfacesVm2.state.collectAsStateWithLifecycle().value
                    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                        surfacesVm2.refresh()
                        onPauseOrDispose { }
                    }
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                        dev.beacon.feature.surfaces.NotesScreen(
                            writeModel = writeVm,
                            loaderState = state,
                            onBack = { nav.popBackStack() },
                            onOpenNote = { note -> nav.navigate("note/$note") },
                            onNewNote = { nav.navigate("note/new") },
                            onChanged = { surfacesVm2.refresh() },
                            // v2 tab chrome: serif Notes (the FAB still creates).
                            header = { dev.beacon.feature.home.TabHeader("Notes") },
                        )
                    }
                }
                composable(ROUTE_FILES_TAB) {
                    // v3 Files (mockup 08): ONE list, source chips — Uploads +
                    // one per terminal server — breadcrumb, folders-first,
                    // contextual Upload FAB.
                    val filesVm: dev.beacon.feature.terminal.FilesViewModel = hiltViewModel()
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val save = androidx.activity.compose.rememberLauncherForActivityResult(
                        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream"),
                    ) { uri ->
                        filesVm.pendingSave.value?.let { (bytes, _) ->
                            uri?.let {
                                runCatching {
                                    context.contentResolver.openOutputStream(it)?.use { out ->
                                        bytes.inputStream().copyTo(out)
                                    }
                                }
                            }
                            filesVm.clearPendingSave()
                        }
                    }
                    val pickUpload = androidx.activity.compose.rememberLauncherForActivityResult(
                        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
                    ) { uri ->
                        if (uri != null) {
                            runCatching {
                                val name = dev.beacon.core.data.contentQueryName(context, uri)
                                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching
                                filesVm.uploadToActiveSource(name, bytes)
                            }
                        }
                    }
                    dev.beacon.feature.terminal.FilesScreen(
                        vm = filesVm,
                        onOpenInstanceFile = { fileId, name, mime ->
                            nav.navigate(
                                "file/${android.net.Uri.encode(fileId)}/${android.net.Uri.encode(name)}/${android.net.Uri.encode(mime)}",
                            )
                        },
                        onOpenTerminalFile = { serverId, path, name ->
                            nav.navigate(
                                "file/-/${android.net.Uri.encode(name)}/application/octet-stream" +
                                    "?server=${android.net.Uri.encode(serverId)}&path=${android.net.Uri.encode(path)}",
                            )
                        },
                        onOpenShell = { serverId -> nav.navigate("machine/shell/${android.net.Uri.encode(serverId)}") },
                        onOpenDesktop = { serverId -> nav.navigate("machine/desktop/${android.net.Uri.encode(serverId)}") },
                        onOpenBrowser = { serverId -> nav.navigate("machine/browser/${android.net.Uri.encode(serverId)}") },
                        onPickUpload = { pickUpload.launch(arrayOf("*/*")) },
                        onSaveDownload = { bytes, name ->
                            save.launch(name)
                        },
                        header = { dev.beacon.feature.home.TabHeader("Files") },
                    )
                }
                // (v3: the More tab died — its rows are sidebar rows.)
                composable(ROUTE_SETTINGS) {
                    val vm: SettingsViewModel = hiltViewModel()
                    SettingsScreen(
                        state = vm.state.collectAsStateWithLifecycle().value,
                        onSignOut = vm::signOut,
                        onThemeMode = vm::setThemeMode,
                        onOpenHeaders = { nav.navigate("settings/headers") },
                        onNavRowVisible = { row, visible -> vm.setNavRowHidden(row, !visible) },
                        onAppLock = vm::setAppLock,
                        onChangePassword = vm::changePassword,
                        onClose = { nav.popBackStack() },
                    )
                }
                // M4 advanced auth: name/value editor for instance-bound headers
                // (org-routing / gateway keys / reverse-proxy Cookie).
                composable("settings/headers") {
                    val vm: dev.beacon.feature.settings.HeadersViewModel = hiltViewModel()
                    dev.beacon.feature.settings.HeadersEditorScreen(
                        state = vm.state.collectAsStateWithLifecycle().value,
                        onSave = vm::save,
                        onAdd = vm::addDraft,
                        onRemove = vm::removeDraft,
                        onName = vm::setName,
                        onValue = vm::setValue,
                        onBack = { nav.popBackStack() },
                    )
                }
                // M4-d1 drawer surfaces (read-only): folders / notes / channels /
                // files / workspace.
                composable(
                    route = "surface/{key}",
                    arguments = listOf(navArgument("key") { type = NavType.StringType }),
                ) { entry ->
                    SurfaceRoute(
                        nav = nav,
                        key = entry.arguments?.getString("key").orEmpty(),
                        onBack = { nav.popBackStack() },
                    )
                }
                composable(
                    route = "folder/{id}/{name}/chats",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        writeVm.folderChats(entry.arguments?.getString("id").orEmpty())
                    }
                    dev.beacon.feature.surfaces.FolderChatsScreen(
                        writeModel = writeVm,
                        folderName = android.net.Uri.decode(entry.arguments?.getString("name").orEmpty()),
                        onBack = { nav.popBackStack() },
                        onOpenChat = { chatId -> nav.navigate("chat/$chatId") },
                    )
                }
                // Archived chats (0.3): GET /chats/archived lite rows + unarchive.
                composable("archived") {
                    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
                    dev.beacon.feature.surfaces.ArchivedChatsScreen(
                        writeModel = writeVm,
                        onBack = { nav.popBackStack() },
                        onOpenChat = { chatId -> nav.navigate("chat/$chatId") },
                    )
                }
                composable(
                    route = "note/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
                    dev.beacon.feature.surfaces.NoteEditorScreen(
                        writeModel = writeVm,
                        noteId = entry.arguments?.getString("id"),
                        title = "",
                        onBack = { nav.popBackStack() },
                        onCreated = { }, // list refresh = surface reload on back
                        onSaved = { nav.popBackStack() },
                    )
                }
                composable("note/new") { _ ->
                    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
                    dev.beacon.feature.surfaces.NoteEditorScreen(
                        writeModel = writeVm,
                        noteId = null,
                        title = "",
                        onBack = { nav.popBackStack() },
                        onCreated = { id -> nav.navigate("note/$id") { popUpTo("note/new") { inclusive = true } } },
                        onSaved = { nav.popBackStack() },
                    )
                }
                composable(
                    route = "channel/{id}/{name}",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
                    val channelId = entry.arguments?.getString("id").orEmpty()
                    dev.beacon.feature.surfaces.ChannelChatScreen(
                        writeModel = writeVm,
                        channelId = channelId,
                        channelName = android.net.Uri.decode(entry.arguments?.getString("name").orEmpty()),
                        encryptedGate = gateUi.encryptedChannelsGate,
                        onOpenEncrypted = { nav.navigate("channel/$channelId/encrypted") },
                        onBack = { nav.popBackStack() },
                    )
                }
                composable(
                    route = "channel/{id}/encrypted",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val e2eeVm: dev.beacon.feature.surfaces.EncryptedChannelViewModel = hiltViewModel()
                    val e2eeUi by e2eeVm.ui.collectAsStateWithLifecycle()
                    val channelId = entry.arguments?.getString("id").orEmpty()
                    androidx.compose.runtime.LaunchedEffect(channelId) { e2eeVm.start(channelId) }
                    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { e2eeVm.stop() } }
                    dev.beacon.feature.surfaces.EncryptedChannelScreen(
                        ui = e2eeUi,
                        onBack = { nav.popBackStack() },
                        onSend = e2eeVm::send,
                    )
                }
                composable(
                    route = "file/{fileId}/{name}/{mime}?server={server}&path={path}",
                    arguments = listOf(
                        navArgument("fileId") { type = NavType.StringType; defaultValue = "" },
                        navArgument("name") { type = NavType.StringType; defaultValue = "" },
                        navArgument("mime") { type = NavType.StringType; defaultValue = "" },
                        navArgument("server") { type = NavType.StringType; defaultValue = "" },
                        navArgument("path") { type = NavType.StringType; defaultValue = "" },
                    ),
                ) { entry ->
                    val fileVm: dev.beacon.feature.chat.FileViewerViewModel = hiltViewModel()
                    dev.beacon.feature.chat.FileViewerScreen(
                        filesApi = fileVm.api,
                        terminalsApi = fileVm.terminals,
                        // "-" = the terminal-file placeholder (no instance id).
                        fileId = android.net.Uri.decode(entry.arguments?.getString("fileId").orEmpty())
                            .takeIf { it.isNotEmpty() && it != "-" }.orEmpty(),
                        name = android.net.Uri.decode(entry.arguments?.getString("name").orEmpty()),
                        mime = android.net.Uri.decode(entry.arguments?.getString("mime").orEmpty()),
                        terminalServerId = entry.arguments?.getString("server")
                            ?.takeIf { it.isNotBlank() },
                        terminalPath = entry.arguments?.getString("path")
                            ?.takeIf { it.isNotBlank() }?.let { android.net.Uri.decode(it) },
                        onBack = { nav.popBackStack() },
                    )
                }
                composable(route = "terminal") { _ ->
                    val vm: dev.beacon.feature.terminal.TerminalViewModel = hiltViewModel()
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val save = androidx.activity.compose.rememberLauncherForActivityResult(
                        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream"),
                    ) { uri ->
                        vm.pendingDownload?.let { (bytes, _) ->
                            uri?.let {
                                runCatching {
                                    context.contentResolver.openOutputStream(it)?.use { out ->
                                        bytes.inputStream().copyTo(out)
                                    }
                                }
                            }
                            vm.pendingDownload = null
                        }
                    }
                    dev.beacon.feature.terminal.TerminalScreen(
                        vm = vm,
                        onBack = { nav.popBackStack() },
                        onSaveDownload = { bytes, name ->
                            vm.pendingDownload = bytes to name
                            save.launch(name)
                        },
                        onOpenShell = { serverId ->
                            nav.navigate("machine/shell/${android.net.Uri.encode(serverId)}")
                        },
                    )
                }
                // B17 · machine streaming surfaces (shell/desktop/browser) —
                // reached from the Files surface's machine breadcrumb.
                composable(
                    route = "machine/shell/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val vm: dev.beacon.feature.terminal.TerminalShellViewModel = hiltViewModel()
                    dev.beacon.feature.terminal.TerminalShellScreen(
                        vm = vm,
                        machineId = android.net.Uri.decode(entry.arguments?.getString("id").orEmpty()),
                        onBack = {
                            vm.close()
                            nav.popBackStack()
                        },
                    )
                }
                composable(
                    route = "machine/desktop/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val vm: dev.beacon.feature.terminal.DesktopViewModel = hiltViewModel()
                    dev.beacon.feature.terminal.DesktopScreen(
                        vm = vm,
                        machineId = android.net.Uri.decode(entry.arguments?.getString("id").orEmpty()),
                        onBack = { nav.popBackStack() },
                    )
                }
                composable(
                    route = "machine/browser/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.StringType }),
                ) { entry ->
                    val vm: dev.beacon.feature.terminal.BrowserViewModel = hiltViewModel()
                    dev.beacon.feature.terminal.BrowserScreen(
                        vm = vm,
                        machineId = android.net.Uri.decode(entry.arguments?.getString("id").orEmpty()),
                        onBack = { nav.popBackStack() },
                    )
                }
            }
                } // content Box (rail's host)
            } // Row
            } // CompositionLocalProvider

            // ── sidebar-host sheets (the shared row actions / new folder) ──
            sidebarMenuChat?.let { chat ->
                androidx.compose.material3.ModalBottomSheet(onDismissRequest = { sidebarMenuChat = null }) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(
                            chat.title.ifBlank { "Chat" },
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                        Text(
                            if (chat.pinned) "Unpin" else "Pin",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { sidebarMenuChat = null; homeVm.togglePin(chat.chatId) }
                                .padding(vertical = 13.dp),
                        )
                        Text(
                            "Delete",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { sidebarMenuChat = null; homeVm.delete(chat.chatId) }
                                .padding(vertical = 13.dp),
                        )
                    }
                }
            }
            if (sidebarFolderCreate) {
                var folderDraft by remember { mutableStateOf("") }
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { sidebarFolderCreate = false },
                    title = { Text("New folder") },
                    text = {
                        androidx.compose.material3.OutlinedTextField(
                            value = folderDraft,
                            onValueChange = { folderDraft = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            homeVm.createFolder(folderDraft.trim()) { }
                            sidebarFolderCreate = false
                        }) { Text("Create") }
                    },
                    dismissButton = {
                        TextButton(onClick = { sidebarFolderCreate = false }) { Text("Cancel") }
                    },
                )
            }
        }
    }
}
}

@Composable
private fun LaunchedEffectOnce(block: () -> Unit) {
    androidx.compose.runtime.LaunchedEffect(Unit) { block() }
}

/** The M4-d1 read-only surfaces (folders/notes/channels/files/workspace). */
@Composable
private fun SurfaceRoute(
    nav: androidx.navigation.NavController,
    key: String,
    onBack: () -> Unit,
) {
    val vm: dev.beacon.feature.surfaces.SurfaceViewModel = hiltViewModel()
    val writeVm: dev.beacon.feature.surfaces.SurfaceWriteViewModel = hiltViewModel()
    val state = vm.state.collectAsStateWithLifecycle().value
    // Re-fetch on every resume of the backstack entry: returning from a note
    // editor / folder detail shows fresh data (M4 fix: stale lists).
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose { }
    }
    when (key) {
        "folders" -> dev.beacon.feature.surfaces.FoldersScreen(
            writeModel = writeVm,
            loaderState = state,
            onBack = onBack,
            onOpenFolderChats = { id ->
                val folder = state.folders.firstOrNull { it.id == id }
                nav.navigate("folder/$id/${android.net.Uri.encode(folder?.name ?: "")}/chats")
            },
            onChanged = { vm.refresh() },
        )
        "notes" -> dev.beacon.feature.surfaces.NotesScreen(
            writeModel = writeVm,
            loaderState = state,
            onBack = onBack,
            onOpenNote = { note -> nav.navigate("note/$note") },
            onNewNote = { nav.navigate("note/new") },
            onChanged = { vm.refresh() },
        )
        "tasks" -> {
            // B3 tasks surface (tasks.enable gate — main.py:2414). Own VM: the
            // list is paged (50/page server-side) and the drawer loader has no
            // tasks slot, so it stays out of SurfaceViewModel's data.
            val tasksVm: dev.beacon.feature.surfaces.TasksViewModel = hiltViewModel()
            val tasksUi = tasksVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                tasksVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.TasksScreen(
                ui = tasksUi,
                folders = state.folders,
                actions = dev.beacon.feature.surfaces.TasksActions(
                    onBack = onBack,
                    onCreate = tasksVm::create,
                    onSave = tasksVm::save,
                    onDelete = tasksVm::delete,
                    onOpenTask = tasksVm::openTask,
                    onCloseTask = tasksVm::closeTask,
                    onAddTag = tasksVm::addTag,
                    onRemoveTag = tasksVm::removeTag,
                    onLoadMore = tasksVm::loadMore,
                ),
            )
        }
        "automations" -> {
            // B4 automations surface (automations.enable gate — main.py:2539).
            // Own VM: the list is paged (30/page server-side, no has_more on
            // the wire) and the drawer loader has no automations slot.
            val autoVm: dev.beacon.feature.surfaces.AutomationsViewModel = hiltViewModel()
            val autoUi = autoVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                autoVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.AutomationsScreen(
                ui = autoUi,
                actions = dev.beacon.feature.surfaces.AutomationsActions(
                    onBack = onBack,
                    onCreate = autoVm::create,
                    onSave = autoVm::save,
                    onToggle = autoVm::toggle,
                    onRun = autoVm::run,
                    onDelete = autoVm::delete,
                    onOpen = autoVm::open,
                    onClose = autoVm::close,
                    onLoadMore = autoVm::loadMore,
                ),
            )
        }
        "calendar" -> {
            // B5 calendar surface (calendar.enable gate — main.py:2535).
            // Own VM: the month agenda is a bare list on the wire (no paging)
            // and the drawer loader has no calendar slot.
            val calVm: dev.beacon.feature.surfaces.CalendarViewModel = hiltViewModel()
            val calUi = calVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                calVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.CalendarScreen(
                ui = calUi,
                actions = dev.beacon.feature.surfaces.CalendarActions(
                    onBack = onBack,
                    onPrevMonth = calVm::prevMonth,
                    onNextMonth = calVm::nextMonth,
                    onSelectCalendar = calVm::selectCalendar,
                    onSearch = calVm::search,
                    onClearSearch = calVm::clearSearch,
                    onCreateEvent = calVm::createEvent,
                    onCreateCalendar = calVm::createCalendar,
                    onSaveEvent = calVm::saveEvent,
                    onDeleteEvent = calVm::deleteEvent,
                    onRsvp = calVm::rsvp,
                    onOpen = calVm::open,
                    onClose = calVm::close,
                ),
            )
        }
        "teams" -> {
            // B6 teams surface (teams.enable gate — main.py:2531; the router
            // itself 404s when the gate is off, routers/teams.py:37-40). Own
            // VM: teams + members are separate lists and the drawer loader
            // has no teams slot.
            val teamsVm: dev.beacon.feature.surfaces.TeamsViewModel = hiltViewModel()
            val teamsUi = teamsVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                teamsVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.TeamsScreen(
                ui = teamsUi,
                actions = dev.beacon.feature.surfaces.TeamsActions(
                    onBack = onBack,
                    onOpen = teamsVm::open,
                    onClose = teamsVm::close,
                    onCreate = teamsVm::create,
                    onAddMembers = teamsVm::addMembers,
                    onSearchMembers = teamsVm::searchMembers,
                    onCloseSearch = teamsVm::closeSearch,
                    onRemoveMember = teamsVm::removeMember,
                    onSetRole = teamsVm::setRole,
                    onJoin = teamsVm::join,
                ),
            )
        }
        "activity" -> {
            // B2 activity feed: NO config gate — the router is always mounted
            // (main.py:807). Read-only surface; own VM.
            val activityVm: dev.beacon.feature.surfaces.ActivityViewModel = hiltViewModel()
            val activityUi = activityVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                activityVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.ActivityScreen(
                ui = activityUi,
                actions = dev.beacon.feature.surfaces.ActivityActions(
                    onBack = onBack,
                    onSetKind = activityVm::setKind,
                ),
            )
        }
        "notifications" -> {
            // B9 notifications inbox: gated by features.enable_notifications
            // (main.py:2543; server default TRUE config.py:2197). Own VM;
            // the FIRST resume POSTs /open (web parity: the panel's first
            // load acknowledges every unseen row and returns the fresh page,
            // InboxPanel.svelte:65-82); later resumes re-sync the count only.
            val notificationsVm: dev.beacon.feature.surfaces.NotificationsViewModel = hiltViewModel()
            val notificationsUi = notificationsVm.state.collectAsStateWithLifecycle().value
            var notificationsLoaded by remember { mutableStateOf(false) }
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                if (notificationsLoaded) {
                    notificationsVm.refresh()
                } else {
                    notificationsLoaded = true
                    notificationsVm.load()
                }
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.NotificationsScreen(
                ui = notificationsUi,
                actions = dev.beacon.feature.surfaces.NotificationsActions(
                    onBack = onBack,
                    onOpenRoute = { route -> nav.navigate(route) { launchSingleTop = true } },
                ),
                onSelect = { row ->
                    notificationsVm.select(row) { route -> nav.navigate(route) { launchSingleTop = true } }
                },
                onLoadMore = notificationsVm::loadMore,
            )
        }
        "apps" -> {
            // B10 external apps: gated by features.enable_apps (main.py:2534;
            // server default FALSE config.py:2156). READ-ONLY list — the
            // create/preview/connect/uninstall admin flows stay on the web
            // (Settings/Apps.svelte); the API layer carries them for the wire
            // tests. Own VM; resume re-syncs the list.
            val appsVm: dev.beacon.feature.surfaces.AppsViewModel = hiltViewModel()
            val appsUi = appsVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                appsVm.load()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.AppsScreen(
                ui = appsUi,
                onBack = onBack,
                onRefresh = appsVm::refresh,
            )
        }
        "sessions" -> {
            // B11 session management: gated by features.auth_sessions
            // (main.py:2497; hardcoded True on v0.14.0+, omitted pre-0.14).
            // Own VM; resume re-syncs the list. Revoke DELETEs the session —
            // the next call with its token 401s and the device signs out.
            val sessionsVm: dev.beacon.feature.surfaces.SessionsViewModel = hiltViewModel()
            val sessionsUi = sessionsVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                sessionsVm.load()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.SessionsScreen(
                ui = sessionsUi,
                onBack = onBack,
                onRevoke = sessionsVm::revoke,
            )
        }
        "playground" -> {
            // B15 playground: gated by the ADMIN role (Sidebar.svelte:486-487),
            // NOT a config flag. Own VM; resume re-syncs the model picker.
            val playgroundVm: dev.beacon.feature.playground.PlaygroundViewModel = hiltViewModel()
            val playgroundUi = playgroundVm.ui.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                playgroundVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.playground.PlaygroundScreen(
                ui = playgroundUi,
                onBack = onBack,
                onSelectModel = playgroundVm::selectModel,
                onSetSystemPrompt = playgroundVm::setSystemPrompt,
                onSendChat = playgroundVm::sendChat,
                onSendCompletion = playgroundVm::sendCompletion,
                onGenerateImages = playgroundVm::generateImages,
                onStop = playgroundVm::stop,
            )
        }
        "memories" -> dev.beacon.feature.surfaces.MemoriesScreen(
            writeModel = writeVm,
            loaderState = state,
            onBack = onBack,
            onChanged = { vm.refresh() },
        )
        "channels" -> dev.beacon.feature.surfaces.ListSurfaceScreen(
            title = "Channels",
            items = state.channels.filter { it.id.isNotEmpty() },
            loading = state.loading,
            error = state.error,
            rowKey = { it.id },
            onBack = onBack,
            onItem = { channel ->
                nav.navigate(
                    "channel/${channel.id}/${android.net.Uri.encode(channel.name ?: "")}",
                )
            }
        ) { channel ->
            androidx.compose.foundation.layout.Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                channel.name?.let {
                    androidx.compose.material3.Text(it, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                }
                channel.description?.let {
                    androidx.compose.material3.Text(
                        it,
                        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                    )
                }
            }
        }
        "files" -> dev.beacon.feature.surfaces.ListSurfaceScreen(
            title = "Files",
            items = state.files.filter { it.id.isNotEmpty() },
            loading = state.loading,
            error = state.error,
            rowKey = { it.id },
            onBack = onBack,
            onItem = { file ->
                // The file viewer is a real surface since M2-3; mime from the
                // row's meta.content_type (files.py:54) so images render natively.
                nav.navigate(
                    "file/${android.net.Uri.encode(file.id)}/${android.net.Uri.encode(file.filename ?: "")}/" +
                        android.net.Uri.encode(file.meta?.content_type ?: "application/octet-stream"),
                )
            },
        ) { file ->
            androidx.compose.foundation.layout.Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                file.filename?.let {
                    androidx.compose.material3.Text(it, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                }
            }
        }
        "workspace" -> {
            val vm: dev.beacon.feature.surfaces.SurfaceViewModel = hiltViewModel()
            val state = vm.state.collectAsStateWithLifecycle().value
            dev.beacon.feature.surfaces.WorkspaceScreen(
                state = state,
                actions = dev.beacon.feature.surfaces.WorkspaceActions(
                    onPrompt = { prompt ->
                        dev.beacon.feature.chat.ShareSeed.pending = promptContent(prompt)
                        nav.navigate(ROUTE_CHAT_NEW)
                    },
                    onSkills = { nav.navigate("surface/skills") },
                    createPrompt = vm::createPrompt,
                    updatePrompt = vm::updatePrompt,
                    deletePrompt = vm::deletePrompt,
                    createModel = vm::createModel,
                    updateModel = vm::updateModel,
                    toggleModel = vm::toggleModel,
                    deleteModel = vm::deleteModel,
                ),
                onBack = onBack,
            )
        }
        "skills" -> {
            // B7 skills surface: gated by the PER-USER workspace permission
            // `skills` (auths.py:256 — not a config flag); the drawer loader
            // resolved the gate (WorkspaceApisLoader) and WorkspaceScreen hides
            // the entry when it is off. Own VM: the list carries write_access
            // and the detail overlay fetches content + files per row.
            val skillsVm: dev.beacon.feature.surfaces.SkillsViewModel = hiltViewModel()
            val skillsUi = skillsVm.state.collectAsStateWithLifecycle().value
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                skillsVm.refresh()
                onPauseOrDispose { }
            }
            dev.beacon.feature.surfaces.SkillsScreen(
                ui = skillsUi,
                actions = dev.beacon.feature.surfaces.SkillsActions(
                    onBack = onBack,
                    onOpen = skillsVm::open,
                    onClose = skillsVm::close,
                    onCreate = skillsVm::create,
                    onToggle = skillsVm::toggle,
                    onDelete = skillsVm::delete,
                    onStartEdit = skillsVm::startEdit,
                    onCancelEdit = skillsVm::cancelEdit,
                    onSaveEdit = skillsVm::saveEdit,
                ),
            )
        }
        else -> onBack()
    }
}

private fun promptContent(prompt: dev.beacon.core.api.PromptRow): String = prompt.content.orEmpty()

private fun navPopToChatHome(nav: androidx.navigation.NavController) {
    nav.navigate(ROUTE_CHATS_HOME) {
        popUpTo(ROUTE_ONBOARDING) { inclusive = true }
    }
}

/**
 * The chat surface (v2): the drawer is GONE — the chat lives in tab 1's stack
 * (back ⇒ Chats home); the boot/new surface = the landing hero.
 */
@Composable
@androidx.compose.material3.ExperimentalMaterial3Api
private fun BeaconChatSurface(
    nav: androidx.navigation.NavController,
    chatIdArg: String?,
    posture: dev.beacon.feature.home.PostureState,
) {
    val vm: ChatViewModel = hiltViewModel()
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var addToChatOpen by rememberSaveable { mutableStateOf(false) }
    var webpageOpen by rememberSaveable { mutableStateOf(false) }
    /** B19 · the drive connector picker sheet (Google Drive / OneDrive). */
    var drivePickerOpen by remember { mutableStateOf<dev.beacon.feature.chat.DrivePickerKind?>(null) }
    /** C1 · the voice call overlay (hands-free realtime audio loop). */
    var callOpen by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current

    val docPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.attach(name = dev.beacon.core.data.contentQueryName(context, uri), mime = "", uri = uri)
        }
    }
    val photoPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            vm.attach(name = dev.beacon.core.data.contentQueryName(context, uri), mime = "", uri = uri)
        }
    }
    val cameraPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.TakePicturePreview(),
    ) { bmp ->
        if (bmp != null) {
            // Persist the snapshot into the FileProvider-covered cache dir,
            // then attach it like any file.
            runCatching {
                val dir = java.io.File(context.cacheDir, "files").apply { mkdirs() }
                val f = java.io.File(dir, "camera-${System.currentTimeMillis()}.jpg")
                java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
                vm.attach(
                    name = f.name,
                    mime = "image/jpeg",
                    uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", f),
                )
            }
        }
    }
    val micPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) vm.startDictation() }

    // M4-d3: the model's ask_user interaction rides the socket; render it as
    // a native dialog on top of the chat surface.
    val inputPrompt by vm.inputPrompt.collectAsStateWithLifecycle()
    inputPrompt?.let { prompt ->
        dev.beacon.feature.chat.InputPromptDialog(
            prompt = prompt,
            onAnswer = vm::answerInput,
            onCancel = vm::cancelInput,
        )
    }

    // M4: a held NON-ask_user tool call — approve runs it, reject answers the
    // model with the rejection (both via the resolve route; tool_approval.py).
    val toolApproval by vm.toolApproval.collectAsStateWithLifecycle()
    toolApproval?.let { request ->
        dev.beacon.feature.chat.ToolApprovalDialog(
            request = request,
            onApprove = vm::approveToolCall,
            onReject = vm::rejectToolCall,
        )
    }

    // Live socket calls keep their original ack. Only the first queued request
    // is shown; resolving it reveals the next one without losing any call.
    val hostInteractions by vm.hostInteractions.collectAsStateWithLifecycle()
    hostInteractions.firstOrNull()?.let { request ->
        dev.beacon.feature.chat.HostInteractionDialog(
            request = request,
            onConfirm = { vm.confirmHostInteraction(request.id) },
            onCancel = { vm.cancelHostInteraction(request.id) },
            onInput = { value -> vm.submitHostInput(request.id, value) },
            onElicitation = { action, content -> vm.respondToElicitation(request.id, action, content) },
            onOpenLink = { url ->
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)),
                    )
                }.isSuccess
            },
        )
    }

    val surfacesVm: dev.beacon.feature.surfaces.SurfaceViewModel = hiltViewModel()
    // M4: the interceptor raises session.authExpired on any credentialed 401 —
    // surface a re-auth banner instead of silently-empty screens (2026-11-03:
    // the expired token 401'd EVERYTHING behind /api/config).
    val authExpired by vm.authExpired.collectAsStateWithLifecycle()

    // v4 FoldAware §2.3b/§2.4: in book ≥840dp, artifacts (file rows, ⤢ on
    // tool cards) DOCK into the right companion pane instead of navigating.
    // Docking is view-state, not navigation — back never closes it first.
    val canDock = posture.canDockArtifacts
    val fileVm: dev.beacon.feature.chat.FileViewerViewModel = hiltViewModel()
    var dockHistory by remember(chatIdArg) { mutableStateOf(listOf<dev.beacon.feature.chat.DockedArtifact>()) }
    /** The last non-null dock — covers the pane's exit-animation frames. */
    var lastDocked by remember { mutableStateOf<dev.beacon.feature.chat.DockedArtifact?>(null) }
    var dockIndex by remember(chatIdArg) { mutableStateOf(-1) }
    var paneFraction by rememberSaveable { mutableStateOf(0.45f) }
    val docked: dev.beacon.feature.chat.DockedArtifact? =
        if (dockIndex in dockHistory.indices) dockHistory[dockIndex] else null
    fun dock(artifact: dev.beacon.feature.chat.DockedArtifact) {
        val next = (dockHistory + artifact).takeLast(dev.beacon.feature.chat.DOCK_HISTORY_LIMIT)
        dockHistory = next
        dockIndex = next.lastIndex
    }
    fun closeDock() { dockIndex = -1 }
    /** v4 §2.4: book ≥840dp docks a tapped file into the companion pane;
     *  phone navigates to the fullscreen viewer (the "-" placeholder trick). */
    fun dockOrNavFile(
        fileId: String,
        name: String,
        mime: String,
        terminalServer: String?,
        terminalPath: String?,
    ) {
        if (canDock) {
            dock(dev.beacon.feature.chat.DockedArtifact(
                id = "file:${fileId.ifBlank { "-" }}:$name",
                kind = dev.beacon.feature.chat.DockedArtifact.Kind.File,
                title = name,
                fileId = fileId,
                name = name,
                mime = mime,
                terminalServerId = terminalServer,
                terminalPath = terminalPath,
            ))
            return
        }
        // Terminal files carry NO fileId — an empty path segment can't match
        // the {fileId} nav pattern (NavController needs ≥1 char/segment; the
        // old "file//…" tap silently died). "-" stands in and decodes back.
        val id = fileId.ifBlank { "-" }
        val base = "file/${android.net.Uri.encode(id)}/${android.net.Uri.encode(name)}/${android.net.Uri.encode(mime)}"
        val suffix = buildString {
            if (terminalServer != null) append("?server=${android.net.Uri.encode(terminalServer)}")
            if (terminalPath != null) append(
                (if (terminalServer == null) "?" else "&") + "path=${android.net.Uri.encode(terminalPath)}",
            )
        }
        nav.navigate(base + suffix)
    }
    // §2.4 lifecycle: fold back to phone → an open docked FILE becomes the
    // full-screen artifact route (state preserved, same content); a card just
    // collapses back inline (phone behavior).
    LaunchedEffect(posture.isPhone, docked) {
        val d = docked ?: return@LaunchedEffect
        if (posture.isPhone) {
            if (d.kind == dev.beacon.feature.chat.DockedArtifact.Kind.File) {
                val id = d.fileId.ifBlank { "-" }
                val base = "file/${android.net.Uri.encode(id)}/${android.net.Uri.encode(d.name)}/${android.net.Uri.encode(d.mime)}"
                val suffix = buildString {
                    d.terminalServerId?.let { append("?server=${android.net.Uri.encode(it)}") }
                    d.terminalPath?.let {
                        append((if (d.terminalServerId == null) "?" else "&") + "path=${android.net.Uri.encode(it)}")
                    }
                }
                nav.navigate(base + suffix)
            }
            dockHistory = emptyList()
            dockIndex = -1
        }
    }
    val chatUiState = vm.ui.collectAsStateWithLifecycle().value

    // B8 comments: gated by features.enable_comments (main.py:2542, default
    // FALSE — config.py:2196) AND a real chat; the overlay rides resource_type
    // "chat" like the web's chat tab (Tabs.svelte:2453).
    val commentsVm: dev.beacon.feature.comments.CommentsViewModel = hiltViewModel()
    val commentsUi by commentsVm.ui.collectAsStateWithLifecycle()
    var commentsOpen by androidx.compose.runtime.remember { mutableStateOf(false) }
    val commentsGate = chatUiState.featuresGate?.enable_comments == true && chatUiState.engine.chatId != null

    // v4 §2.3b/§2.4 layout: docked → Row[thread | divider | companion pane].
    // The Row is always present (thread takes weight 1 when nothing is docked)
    // so the chat area is never conditionally skipped.
    val dockedNow = canDock && docked != null
    if (docked != null) lastDocked = docked
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val dockDensity = androidx.compose.ui.platform.LocalDensity.current
        // v4.1 split: pane min 280dp, thread floor 320dp; the rest is the pane.
        val fMin = (280.dp / maxWidth).coerceIn(0.2f, 0.6f)
        val fMax = (1f - (320.dp / maxWidth)).coerceIn(fMin, 0.7f)
        // Animated fraction: the pane glides open/closed (~200ms) and the
        // thread reflows with it (weight(1f) takes whatever remains).
        val targetF = if (dockedNow) paneFraction.coerceIn(fMin, fMax) else 0f
        val animF by androidx.compose.animation.core.animateFloatAsState(
            targetF,
            animationSpec = androidx.compose.animation.core.tween(200),
        )
        val paneWidth = maxWidth * animF
        val maxWidthPx = with(dockDensity) { maxWidth.toPx() }
        androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
        val syncing by vm.syncing.collectAsStateWithLifecycle()
        ChatScreen(
            state = chatUiState,
            posture = posture,
            onDockCard = if (canDock) {
                { card ->
                    dock(dev.beacon.feature.chat.DockedArtifact(
                        id = "card:${card.id}",
                        kind = dev.beacon.feature.chat.DockedArtifact.Kind.Card,
                        title = card.title ?: "Card",
                        card = card,
                    ))
                }
            } else null,
            syncing = syncing,
            actions = androidx.compose.runtime.remember(canDock) {
                ChatActions(
                    onDraft = vm::setDraft,
                    onSend = vm::send,
                    onStop = vm::stop,
                    onOpenModelPicker = { pickerOpen = true },
                    onAttach = { addToChatOpen = true },
                    onRemoveAttachment = vm::removeAttachment,
                    onToggleWebSearch = vm::toggleWebSearch,
                    onToggleImageGeneration = vm::toggleImageGeneration,
                    onToggleCodeInterpreter = vm::toggleCodeInterpreter,
                    onToggleTemp = vm::toggleTempMode,
                    onSetReasoningEffort = vm::setReasoningEffort,
                    onMicTap = {
                        if (vm.micPermissionGranted()) {
                            vm.startDictation()
                        } else {
                            micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    onMicStop = { vm.stopDictation() },
                    onCallTap = {
                        vm.startCall()
                        callOpen = true
                    },
                    onSendPrompt = vm::sendPrompt,
                    onPrompt = vm::setDraft,
                    onReadAloud = { id, text -> vm.readAloud(id, text) },
                    onRegenerate = { id -> vm.regenerate(id) },
                    onSetBranch = { holderId, index -> vm.setBranch(holderId, index) },
                    onRate = { id, rating -> vm.rate(id, rating) },
                    onShare = { _, text -> vm.share(text) },
                    onEditResend = { id, content -> vm.editAndResend(id, content) },
                    onShareChat = { mode -> vm.shareChatLink(mode) },
                    onShareCommunity = vm::shareCommunity,
                    onCopyMarkdown = vm::copyChatAsMarkdown,
                    onCopyJson = vm::copyChatAsJson,
                    onFlickRefetch = vm::flickRefetch,
                    onAppResume = vm::onAppResume,
                    onClearUpdatedPill = vm::clearUpdatedPill,
                    onOpenFile = { fileId, name, mime, terminalServer, terminalPath ->
                        dockOrNavFile(fileId, name, mime, terminalServer, terminalPath)
                    },
                    // B1: a subagent report's "Open thread" opens that chat.
                    onOpenChat = { chatId -> nav.navigate("chat/$chatId") },
                    onAnswerInput = vm::answerInput,
                    onCancelInput = vm::cancelInput,
                )
            },
            showModelPicker = pickerOpen,
            onDismissPicker = { pickerOpen = false },
            onPickModel = { id ->
                vm.chooseModel(id)
                pickerOpen = false
            },
            onSetDefault = { id -> vm.chooseModel(id) },
            onOpenComments = if (commentsGate) ({ commentsOpen = true }) else null,
        )
        // display_file auto-open (terminal:display_file, the web's
        // displayFileHandler parity): navigate to the native viewer once the
        // engine resolves the fold's File part.
        androidx.compose.runtime.LaunchedEffect(Unit) {
            vm.fileDisplays.collect { file ->
                if (canDock) {
                    // v4 §2.4: display_file docks into the companion pane in book ≥840dp.
                    dock(dev.beacon.feature.chat.DockedArtifact(
                        id = "file:${file.fileId.ifBlank { "-" }}:${file.name}",
                        kind = dev.beacon.feature.chat.DockedArtifact.Kind.File,
                        title = file.name,
                        fileId = file.fileId,
                        name = file.name,
                        mime = file.mime,
                        terminalServerId = file.terminalServerId,
                        terminalPath = file.terminalPath,
                    ))
                    return@collect
                }
                val id = file.fileId.ifBlank { "-" }
                val base = "file/${android.net.Uri.encode(id)}/${android.net.Uri.encode(file.name)}/${android.net.Uri.encode(file.mime)}"
                val suffix = buildString {
                    file.terminalServerId?.let { append("?server=${android.net.Uri.encode(it)}") }
                    file.terminalPath?.let {
                        append((if (file.terminalServerId == null) "?" else "&") + "path=${android.net.Uri.encode(it)}")
                    }
                }
                nav.navigate(base + suffix)
            }
        }
        if (addToChatOpen) {
            val chatUi = vm.ui.collectAsStateWithLifecycle().value
            val terminalServers by vm.terminalServers.collectAsStateWithLifecycle()
            val selectedTerminal by vm.selectedTerminalId.collectAsStateWithLifecycle()
            AddToChatSheet(
                toggles = chatUi.toggles,
                gate = chatUi.featuresGate,
                onCamera = { cameraPicker.launch(null) },
                onPhotos = { photoPicker.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onFiles = { docPicker.launch(arrayOf("*/*")) },
                onWebpage = {
                    addToChatOpen = false
                    webpageOpen = true
                },
                onGoogleDrive = {
                    addToChatOpen = false
                    drivePickerOpen = dev.beacon.feature.chat.DrivePickerKind.GoogleDrive
                },
                onOneDrive = {
                    addToChatOpen = false
                    drivePickerOpen = dev.beacon.feature.chat.DrivePickerKind.OneDrive
                },
                onToggleWeb = vm::toggleWebSearch,
                onToggleImage = vm::toggleImageGeneration,
                onToggleVideo = vm::toggleVideoGeneration,
                onToggleCode = vm::toggleCodeInterpreter,
                terminalServers = terminalServers,
                selectedTerminalId = selectedTerminal,
                onToggleTerminal = vm::toggleOpenTerminal,
                onSelectTerminal = vm::selectTerminal,
                onDismiss = { addToChatOpen = false },
            )
        }
        if (webpageOpen) {
            dev.beacon.feature.chat.WebpageAttachmentDialog(
                onDismiss = { webpageOpen = false },
                onSubmit = vm::attachWebpages,
            )
        }
        // B19 · drive connector picker (full-screen overlay, like the OAuth
        // sheet): Google Drive / OneDrive file sources gated by the server.
        drivePickerOpen?.let { kind ->
            val chatUi = vm.ui.collectAsStateWithLifecycle().value
            dev.beacon.feature.chat.DrivePickerSheet(
                kind = kind,
                googleDrive = chatUi.googleDrive,
                oneDrive = chatUi.oneDrive,
                instanceUrl = chatUi.instanceUrl,
                onAttach = vm::attach,
                onClose = { drivePickerOpen = null },
            )
        }
        // C1 · voice call overlay (full-screen, like the drive picker): the
        // hands-free realtime audio loop's status + transcripts + controls.
        if (callOpen) {
            val callPhase by vm.callPhase.collectAsStateWithLifecycle()
            val callAudio by vm.callAudio.collectAsStateWithLifecycle()
            val callTranscripts by vm.callTranscripts.collectAsStateWithLifecycle()
            dev.beacon.feature.chat.CallOverlay(
                phase = callPhase,
                audio = callAudio,
                transcripts = callTranscripts,
                onEnd = {
                    vm.endCall()
                    callOpen = false
                },
                onToggleMute = vm::toggleCallMute,
            )
        }
        if (authExpired) {
            SessionExpiredBanner(
                onSignInAgain = {
                    vm.signOutNow()
                    nav.navigate(ROUTE_ONBOARDING) { popUpTo(0) }
                },
                modifier = Modifier
                    .align(androidx.compose.ui.Alignment.TopCenter)
                    .statusBarsPadding(),
            )
        }
        // B8 comments overlay — full-screen Box child (material3 1.4 has no
        // Dialog); binds to the CURRENT chat on every resource change, so
        // navigating chats while open re-syncs instead of showing stale rows.
        if (commentsOpen) {
            val commentsChatId = chatUiState.engine.chatId
            androidx.compose.runtime.LaunchedEffect(commentsChatId) {
                if (commentsChatId != null) commentsVm.bind("chat", commentsChatId)
            }
            dev.beacon.feature.comments.CommentsPanel(
                ui = commentsUi,
                vm = commentsVm,
                onClose = { commentsOpen = false },
                modifier = Modifier.align(androidx.compose.ui.Alignment.TopStart),
            )
        }
    } // chat area Box
            } // thread pane Box
            // v4.1: stays composed while the close animation runs (animF → 0).
            if (dockedNow || animF > 0.01f) {
                dev.beacon.feature.chat.PaneDivider(
                    onDragDelta = { dx ->
                        // The pane sits RIGHT of the divider: a rightward drag
                        // (dx>0) must SHRINK the pane — adding dx inverted both sides.
                        val nf = paneFraction - dx / maxWidthPx
                        // §2.4: drag the divider fully right (past the min) → collapse inline.
                        if (nf < fMin) closeDock() else paneFraction = nf.coerceIn(fMin, fMax)
                    },
                    onDragEnd = { paneFraction = dev.beacon.feature.chat.snapPaneFraction(paneFraction, fMin, fMax) },
                    onDoubleTap = { paneFraction = 0.5f.coerceIn(fMin, fMax) },
                )
                androidx.compose.foundation.layout.Box(Modifier.width(paneWidth)) {
                    // Render-safe during the close animation: docked flips null a
                    // frame before the pane leaves composition — the remembered
                    // lastNonNull covers the exiting frames (no !!).
                    val paneArtifact = docked ?: lastDocked ?: return@BoxWithConstraints
                    dev.beacon.feature.chat.CompanionPane(
                        artifact = paneArtifact,
                        historyIndex = dockIndex,
                        historySize = dockHistory.size,
                        onPrev = { if (dockIndex > 0) dockIndex = dockIndex - 1 },
                        onNext = { if (dockIndex < dockHistory.lastIndex) dockIndex = dockIndex + 1 },
                        onClose = { closeDock() },
                        filesApi = fileVm.api,
                        terminalsApi = fileVm.terminals,
                        httpClient = chatUiState.httpClient,
                        instanceUrl = chatUiState.instanceUrl,
                        iframeCsp = chatUiState.iframeCsp,
                        onPrompt = vm::setDraft,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        } // Row
    } // BoxWithConstraints
}

/** ⊕ sheet source tile: a bordered box with a label — Camera / Photos / Files
 *  and the B19 drive connectors share this style. A RowScope extension so the
 *  tile fills its share of the row (weight). */
@Composable
private fun androidx.compose.foundation.layout.RowScope.AddToChatSourceTile(
    label: String,
    onClick: () -> Unit,
) {
    androidx.compose.material3.Surface(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.outline),
        modifier = Modifier.weight(1f),
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(vertical = 16.dp),
        ) {
            Text(label, style = androidx.compose.material3.MaterialTheme.typography.labelLarge)
        }
    }
}

/** ⊕ sheet feature chip: icon + label in a bordered box. ON = filled with the
 *  primary container (and ON-tinted icon/text), OFF = plain surface + outline. */
@Composable
private fun AddToChatFeatureChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    androidx.compose.material3.Surface(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = if (selected) {
            androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer
        } else {
            androidx.compose.material3.MaterialTheme.colorScheme.surface
        },
        border = androidx.compose.foundation.BorderStroke(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.outline),
    ) {
        androidx.compose.foundation.layout.Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (selected) {
                    androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(18.dp),
            )
            Text(
                label,
                maxLines = 1,
                style = androidx.compose.material3.MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

/**
 * Mockup 05 — the ⊕ "Add to chat" sheet: Camera / Photos / Files tiles, then
 * the Web / Image / Code / Terminal toggles (the chips' only home; server-gated
 * rows hide). Terminal adds a server selector under its row (feature-map §10.4).
 */
@androidx.compose.material3.ExperimentalMaterial3Api
@kotlin.OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AddToChatSheet(
    toggles: dev.beacon.feature.chat.ChatViewModel.Toggles,
    gate: dev.beacon.core.api.dto.Features?,
    onCamera: () -> Unit,
    onPhotos: () -> Unit,
    onFiles: () -> Unit,
    onWebpage: () -> Unit,
    /** B19 · drive connector file sources (gated by the server config). */
    onGoogleDrive: () -> Unit = {},
    onOneDrive: () -> Unit = {},
    onToggleWeb: () -> Unit,
    onToggleImage: () -> Unit,
    /** B14 · the generate_video builtin chip (gated by enable_video_generation). */
    onToggleVideo: () -> Unit = {},
    onToggleCode: () -> Unit,
    terminalServers: List<dev.beacon.core.api.Machine> = emptyList(),
    selectedTerminalId: String? = null,
    onToggleTerminal: () -> Unit = {},
    onSelectTerminal: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss) {
        androidx.compose.foundation.layout.Column(
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
        ) {
            Text("Add to chat", style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
            androidx.compose.foundation.layout.Row(
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                listOf("Camera" to onCamera, "Photos" to onPhotos, "Files" to onFiles, "Webpage" to onWebpage).forEach { (label, action) ->
                    androidx.compose.material3.Surface(
                        onClick = action,
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
                        border = androidx.compose.foundation.BorderStroke(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.outline),
                        modifier = Modifier.weight(1f),
                    ) {
                        androidx.compose.foundation.layout.Column(
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(vertical = 16.dp),
                        ) {
                            Text(label, style = androidx.compose.material3.MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            // B19 · drive connectors (gated): Google Drive / OneDrive file
            // sources. The web shows them as input-menu items
            // (InputMenu.svelte:596,640); on mobile they join the source tiles.
            val showGoogleDrive = gate?.enable_google_drive_integration == true
            val showOneDrive = gate?.enable_onedrive_integration == true &&
                (gate?.enable_onedrive_personal == true || gate?.enable_onedrive_business == true)
            if (showGoogleDrive || showOneDrive) {
                androidx.compose.foundation.layout.Row(
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (showGoogleDrive) {
                        AddToChatSourceTile("Google Drive", onGoogleDrive)
                    }
                    if (showOneDrive) {
                        AddToChatSourceTile("OneDrive", onOneDrive)
                    }
                }
            }
            androidx.compose.material3.HorizontalDivider()
            // Feature chips (icon + label in a box; the box highlights while
            // the feature rides the next send). Terminal's server chips hang
            // under it once the terminal toggle is on.
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            ) {
                if (gate?.enable_web_search == true) {
                    AddToChatFeatureChip(
                        icon = Icons.Outlined.Public,
                        label = "Web search",
                        selected = toggles.webSearch,
                        onClick = onToggleWeb,
                    )
                }
                if (gate?.enable_image_generation == true) {
                    AddToChatFeatureChip(
                        icon = Icons.Outlined.Image,
                        label = "Image gen",
                        selected = toggles.imageGeneration,
                        onClick = onToggleImage,
                    )
                }
                if (gate?.enable_video_generation == true) {
                    AddToChatFeatureChip(
                        icon = Icons.Outlined.Videocam,
                        label = "Video gen",
                        selected = toggles.videoGeneration,
                        onClick = onToggleVideo,
                    )
                }
                if (gate?.enable_code_interpreter == true && !toggles.openTerminal) {
                    AddToChatFeatureChip(
                        icon = Icons.Outlined.Code,
                        label = "Code interpreter",
                        selected = toggles.codeInterpreter,
                        onClick = onToggleCode,
                    )
                }
                if (gate?.machinesEnabled == true && !toggles.codeInterpreter) {
                    AddToChatFeatureChip(
                        icon = Icons.Outlined.Terminal,
                        label = "Open terminal",
                        selected = toggles.openTerminal,
                        onClick = onToggleTerminal,
                    )
                }
            }
            if (toggles.openTerminal && gate?.machinesEnabled == true) {
                if (terminalServers.isEmpty()) {
                    Text(
                        "No terminal servers available for this account.",
                        style = androidx.compose.material3.MaterialTheme.typography.labelMedium,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    // Server selector: one chip per terminal server; the filled
                    // chip is the one whose id rides the next send (terminal_id).
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                    ) {
                        terminalServers.forEach { server ->
                            val selected = server.id == selectedTerminalId
                            androidx.compose.material3.Surface(
                                onClick = { onSelectTerminal(server.id) },
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                                color = if (selected) {
                                    androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    androidx.compose.material3.MaterialTheme.colorScheme.surface
                                },
                                border = androidx.compose.foundation.BorderStroke(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.outline),
                            ) {
                                Text(
                                    server.name.ifBlank { server.id },
                                    maxLines = 1,
                                    style = androidx.compose.material3.MaterialTheme.typography.labelLarge,
                                    color = if (selected) {
                                        androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                }
            }
            Text(
                "Defaults pre-seeded from the server: user settings → model defaults → capabilities.",
                style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** M4: dead-credential banner — intercepts the empty-looking surfaces. */
@Composable
private fun SessionExpiredBanner(onSignInAgain: () -> Unit, modifier: Modifier = Modifier) {
    androidx.compose.material3.Surface(
        color = dev.beacon.ui.theme.CoralDeep,
        modifier = modifier.fillMaxWidth(),
    ) {
        androidx.compose.foundation.layout.Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                androidx.compose.material3.Text(
                    "Session expired",
                    color = androidx.compose.ui.graphics.Color.White,
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                )
                androidx.compose.material3.Text(
                    "Your login expired — sign in again to reconnect.",
                    color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f),
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                )
            }
            androidx.compose.material3.TextButton(onClick = onSignInAgain) {
                androidx.compose.material3.Text("Sign in", color = androidx.compose.ui.graphics.Color.White)
            }
        }
    }
}

/**
 * App lock (Settings → App lock, pure client-side): while enabled, the whole
 * window sits behind a device-credential check (biometric or PIN/pattern —
 * `AppLock`, the same gate class the TTS flow reaches for). The gate re-arms
 * on every activity recreation by design; posture changes are recompositions
 * (manifest configChanges opt-out), so they never re-lock.
 */
@Composable
private fun AppLockGate(
    activity: androidx.fragment.app.FragmentActivity,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    var unlocked by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val lock = remember {
        dev.beacon.core.speech.AppLock(activity, onUnlocked = { unlocked = true })
    }
    androidx.compose.runtime.LaunchedEffect(enabled) {
        if (!unlocked) lock.requireUnlock()
    }
    if (unlocked) {
        content()
        return
    }
    androidx.compose.foundation.layout.Box(
        androidx.compose.ui.Modifier
            .fillMaxSize()
            .background(androidx.compose.material3.MaterialTheme.colorScheme.background),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
        ) {
            androidx.compose.material3.Icon(
                androidx.compose.material.icons.Icons.Filled.Lock,
                contentDescription = null,
                tint = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(44.dp),
            )
            androidx.compose.material3.Text(
                "Beacon is locked",
                style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
            )
            androidx.compose.material3.Text(
                "Verify it's you to continue",
                style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )
            androidx.compose.material3.Button(onClick = { lock.requireUnlock() }) {
                androidx.compose.material3.Text("Unlock")
            }
        }
    }
}
