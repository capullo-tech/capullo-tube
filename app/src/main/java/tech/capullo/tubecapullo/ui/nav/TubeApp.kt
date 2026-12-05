package tech.capullo.tubecapullo.ui.nav

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.flow.Flow
import tech.capullo.tubecapullo.links.LinksViewModel
import tech.capullo.tubecapullo.ui.debug.StationDebugScreen
import tech.capullo.tubecapullo.ui.home.HomeScreen
import tech.capullo.tubecapullo.ui.library.LibraryScreen
import tech.capullo.tubecapullo.ui.player.PlayerScreen
import tech.capullo.tubecapullo.ui.search.SearchScreen
import tech.capullo.tubecapullo.ui.settings.SettingsScreen
import tech.capullo.tubecapullo.ui.shared.MultiroomSheet
import tech.capullo.tubecapullo.ui.theme.Dimens

private val MULTIROOM_BACKDROP_BLUR = 12.dp

@Composable
fun TubeApp(
    navRequests: Flow<Route>,
    links: LinksViewModel,
    shell: ShellViewModel = hiltViewModel(),
) {
    val navigator = rememberTubeNavigator()
    LaunchedEffect(navigator, navRequests) { navRequests.collect { navigator.open(it) } }

    val snackbarHostState = remember { SnackbarHostState() }
    val resolvingLink by links.resolving.collectAsStateWithLifecycle()

    var multiroomOpen by rememberSaveable { mutableStateOf(false) }
    val openMultiroom = { multiroomOpen = true }
    LinkEffects(links, navigator, snackbarHostState, onOpenMultiroom = openMultiroom)
    val backdropBlur by animateDpAsState(
        if (multiroomOpen) MULTIROOM_BACKDROP_BLUR else 0.dp,
        label = "multiroomBackdropBlur",
    )
    if (multiroomOpen) MultiroomSheet(onDismiss = { multiroomOpen = false })

    val openPlayer = { navigator.open(Route.Player) }
    val provider = entryProvider<NavKey> {
        entry<Route.Home> {
            HomeScreen(
                onOpenPlayer = openPlayer,
                onOpenSettings = { navigator.open(Route.Settings) },
            )
        }
        entry<Route.Search> { SearchScreen(onOpenPlayer = openPlayer) }
        entry<Route.Library> { LibraryScreen(onOpenPlayer = openPlayer) }
        entry<Route.Player> {
            PlayerScreen(
                onBack = { navigator.back() },
                onOpenMultiroom = openMultiroom,
                onOpenSettings = { navigator.openOnTop(Route.Settings) },
            )
        }
        entry<Route.Settings> {
            SettingsScreen(
                onBack = { navigator.back() },
                onOpenStationDebug = { navigator.open(Route.StationDebug) },
            )
        }
        entry<Route.StationDebug> { StationDebugScreen(onBack = { navigator.back() }) }
    }
    val entries = rememberTabEntries(navigator, provider)

    Scaffold(
        modifier = Modifier.blur(backdropBlur),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (navigator.top is Route.TabRoot) {
                ShellBottomBar(
                    shell = shell,
                    currentTab = navigator.currentTab,
                    onSelectTab = navigator::selectTab,
                    onOpenPlayer = openPlayer,
                    onOpenMultiroom = openMultiroom,
                )
            }
        },
        snackbarHost = {
            val lift = if (navigator.top is Route.TabRoot) {
                Modifier
            } else {
                Modifier.navigationBarsPadding()
            }
            Column(lift) {
                if (resolvingLink) LinkProgress()
                SnackbarHost(snackbarHostState)
            }
        },
    ) { padding ->
        NavDisplay(
            entries = entries,
            onBack = { navigator.back() },
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding),
        )
    }
}

@Composable
private fun rememberTabEntries(
    navigator: TubeNavigator,
    provider: (NavKey) -> NavEntry<NavKey>,
): List<NavEntry<NavKey>> {
    val perTab = Tab.entries.associateWith { tab ->
        key(tab) {
            val saveableState = rememberSaveableStateHolderNavEntryDecorator<NavKey>()
            val viewModels = rememberViewModelStoreNavEntryDecorator<NavKey>()
            val decorators = remember(saveableState, viewModels) {
                listOf<NavEntryDecorator<NavKey>>(saveableState, viewModels)
            }
            rememberDecoratedNavEntries(navigator.stack(tab), decorators, provider)
        }
    }
    return navigator.visibleTabs.flatMap { perTab.getValue(it) }
}

@Composable
private fun ShellBottomBar(
    shell: ShellViewModel,
    currentTab: Tab,
    onSelectTab: (Tab) -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenMultiroom: () -> Unit,
) {
    val playerState by shell.playerState.collectAsStateWithLifecycle()
    val snapcast by shell.snapcastState.collectAsStateWithLifecycle()
    val likedIds by shell.likedIds.collectAsStateWithLifecycle()
    val likedAlbumIds by shell.likedAlbumIds.collectAsStateWithLifecycle()
    val station by shell.station.collectAsStateWithLifecycle()
    Column {
        snapcast.listeningTo?.let { host ->
            ListeningBar(
                host,
                snapcast.clientConnection,
                snapcast.silence,
                onOpen = onOpenMultiroom,
                onPlay = shell::playHere,
                onLeave = shell::leaveStation,
            )
        }
        playerState.video?.let { video ->
            NowPlayingBar(
                video = video,
                state = playerState,
                silence = snapcast.silence,
                isLiked = video.videoId in (if (station.albumMode) likedAlbumIds else likedIds),
                likeEffects = shell.likeEffects,
                rollOvers = shell.rollOvers,
                onToggleLike = shell::toggleLike,
                onTogglePlayPause = shell::togglePlayPause,
                onNext = shell::next,
                onOpen = onOpenPlayer,
            )
        }
        val insets = NavigationBarDefaults.windowInsets
        val inset = insets.asPaddingValues().calculateBottomPadding()
        NavigationBar(
            windowInsets = insets,
            modifier = Modifier.height(Dimens.NAV_BAR_HEIGHT + inset),
        ) {
            Tab.entries.forEach { tab ->
                NavigationBarItem(
                    selected = tab == currentTab,
                    onClick = { onSelectTab(tab) },
                    icon = {
                        Icon(
                            tab.icon,
                            contentDescription = null,
                            modifier = Modifier.size(Dimens.NAV_BAR_ICON_SIZE),
                        )
                    },
                    label = { Text(tab.label) },
                )
            }
        }
    }
}

private val Tab.label: String
    get() = when (this) {
        Tab.HOME -> "Home"
        Tab.SEARCH -> "Search"
        Tab.LIBRARY -> "Library"
    }

private val Tab.icon: ImageVector
    get() = when (this) {
        Tab.HOME -> Icons.Default.Home
        Tab.SEARCH -> Icons.Default.Search
        Tab.LIBRARY -> Icons.Default.LibraryMusic
    }
