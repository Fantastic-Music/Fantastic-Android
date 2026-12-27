package io.github.kid141252010.fantastic.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.lyrics.LyricsController
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.playback.QueueActionFeedback
import io.github.kid141252010.fantastic.ui.HomeScreen
import io.github.kid141252010.fantastic.ui.browse.AppleDiscoveryScreen
import io.github.kid141252010.fantastic.ui.library.LibraryAlbumScreen
import io.github.kid141252010.fantastic.ui.library.MusicLibraryScreen
import io.github.kid141252010.fantastic.ui.library.libraryAlbumTracks
import io.github.kid141252010.fantastic.ui.library.libraryAlbums
import io.github.kid141252010.fantastic.ui.player.AppleMediaScreen
import io.github.kid141252010.fantastic.ui.player.PlayerPane
import io.github.kid141252010.fantastic.ui.player.PlayerSheetHost
import io.github.kid141252010.fantastic.ui.search.CatalogDetails
import io.github.kid141252010.fantastic.ui.search.SearchScreen
import io.github.kid141252010.fantastic.ui.settings.SettingsScreen
import io.github.kid141252010.fantastic.ui.theme.appAccentColors
import kotlinx.coroutines.flow.collect
import kotlin.math.exp

enum class Tab(@androidx.annotation.StringRes private val labelRes: Int, val icon: ImageVector) {
    Home(R.string.player_home, Icons.Rounded.Home),
    New(R.string.player_new, Icons.Rounded.GridView),
    Radio(R.string.player_radio, Icons.Rounded.Radio),
    Library(R.string.player_library, Icons.Rounded.LibraryMusic),
    Search(R.string.player_search, Icons.Rounded.Search);

    val label: String get() = AppText.get(labelRes)
}

/**
 * 外壳：页面铺满全屏（内容一直延伸到屏幕底部），底部悬浮玻璃迷你播放条 + 玻璃标签栏，
 * 玻璃取样页面内容做模糊；迷你、全屏播放器与主底栏由同一 sheet progress 驱动。
 */
@Composable
fun AppShell(app: FantasticApp) {
    val rootNavigationRequests = remember {
        mutableStateMapOf<Tab, Int>().apply { Tab.entries.forEach { this[it] = 0 } }
    }
    var visitedTabs by remember { mutableStateOf(setOf(Tab.Home)) }
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    var nowPlaying by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var preferredPlayerPane by remember(app.prefs) {
        mutableStateOf(PlayerPane.entries.firstOrNull { it.name == app.prefs.lastPlayerPane } ?: PlayerPane.Cover)
    }
    var lyricTranslation by rememberSaveable { mutableStateOf(app.prefs.lyricTranslation) }
    var lyricPronunciation by rememberSaveable { mutableStateOf(app.prefs.lyricPronunciation) }
    var lyricAgentNames by rememberSaveable { mutableStateOf(app.prefs.lyricAgentNames) }
    var showLibrarySources by rememberSaveable { mutableStateOf(app.prefs.showLibrarySources) }
    val playerConnection = app.player
    val queueSnackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(playerConnection) {
        playerConnection.queueFeedback.collect { feedback ->
            queueSnackbarHostState.showSnackbar(when (feedback) {
                QueueActionFeedback.PlayNext -> AppText.get(R.string.player_playing_next)
                QueueActionFeedback.AddToQueue -> AppText.get(R.string.player_added_queue)
            })
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, app.prefs, playerConnection) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> playerConnection.connectIfNeeded()
                Lifecycle.Event.ON_STOP -> playerConnection.disconnectIfIdle()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val storefront = rememberAppleCatalogStorefront(app)
    val librarySnapshot by app.libraryDisplay.snapshot.collectAsStateWithLifecycle()
    val libraryAlbumEntries = remember(librarySnapshot.items) { libraryAlbums(librarySnapshot.items) }
    var librarySearchAlbum by remember { mutableStateOf<CatalogHit?>(null) }
    var catalog by remember { mutableStateOf<CatalogHit?>(null) }
    var catalogStorefront by remember { mutableStateOf<String?>(null) }
    var catalogOpenRequest by remember { mutableStateOf(0) }
    val glassSheetState = remember { mutableStateOf(false) }
    val playerBackOwnership = remember { mutableStateOf(false) }
    val player by playerConnection.state.collectAsStateWithLifecycle()
    val playerExpanded = player.mediaId != null && nowPlaying
    fun openCatalog(hit: CatalogHit) {
        catalogStorefront = if (hit.source == Source.Apple) hit.country.normalizedAppleCountry() ?: app.apple.catalogStorefront() else null
        catalog = hit
        catalogOpenRequest++
    }
    fun openLibrarySearchAlbum(hit: CatalogHit) {
        if (tab == Tab.Search && hit.kind == "album" && libraryAlbumEntries.any {
                it.hit.source == hit.source && it.hit.id == hit.id
            } && catalog == null && !settings && !playerExpanded && !glassSheetState.value && !playerBackOwnership.value) {
            librarySearchAlbum = hit
        }
    }
    fun closeLibrarySearchAlbum() { librarySearchAlbum = null }
    LaunchedEffect(librarySearchAlbum, librarySnapshot.items, librarySnapshot.loading, tab) {
        val target = librarySearchAlbum ?: return@LaunchedEffect
        if (tab != Tab.Search || (!librarySnapshot.loading && libraryAlbumEntries.none {
                it.hit.source == target.source && it.hit.id == target.id
            })) closeLibrarySearchAlbum()
    }
    fun closeCatalog() {
        catalog = null
        catalogStorefront = null
    }
    val visibleCatalog = catalog?.takeIf { it.source != Source.Apple || it.country.normalizedAppleCountry() != null || catalogStorefront == storefront }
    LaunchedEffect(storefront, catalog, catalogStorefront) {
        if (catalog?.source == Source.Apple && catalog?.country.normalizedAppleCountry() == null && catalogStorefront != storefront) closeCatalog()
    }
    val appleMedia = visibleCatalog?.takeIf { it.source == Source.Apple && it.kind in setOf("music-video", "station", "post") }
    val glassSheetVisibility = remember { { visible: Boolean -> glassSheetState.value = visible } }
    val onPlayerBackOwnershipChange = remember { { ownsBack: Boolean -> playerBackOwnership.value = ownsBack } }
    val playerCoversPages = playerExpanded || playerBackOwnership.value
    val tabsInForeground = !playerCoversPages && catalog == null && librarySearchAlbum == null && !settings
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(playerCoversPages) {
        if (playerCoversPages) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
        }
    }
    val lyrics = app.lyrics
    val lyricMediaId by lyrics.currentLyricMediaId.collectAsStateWithLifecycle()
    val lyricsStatus by lyrics.status.collectAsStateWithLifecycle()
    // A song's availability changes the surface, never the user's saved selection.
    val playerPane = if (preferredPlayerPane == PlayerPane.Lyrics && player.mediaId != null &&
        lyricMediaId == player.mediaId && lyricsStatus == LyricsController.Status.Missing) {
        PlayerPane.Cover
    } else preferredPlayerPane
    val haze = remember { HazeState() }
    val hasTrack = player.mediaId != null
    if (playerExpanded && playerPane == PlayerPane.Lyrics && !settings && appleMedia == null && !glassSheetState.value) {
        val view = LocalView.current
        LifecycleResumeEffect(view) {
            val previouslyKeptOn = view.keepScreenOn
            view.keepScreenOn = true
            onPauseOrDispose { view.keepScreenOn = previouslyKeptOn }
        }
    }
    val nav = WindowInsets.navigationBars.asPaddingValues()
    val navBottomPx = with(LocalDensity.current) { nav.calculateBottomPadding().toPx() }
    val barsHeight = Dimens.BarBottom + Dimens.TabBarHeight +
        (if (hasTrack) Dimens.BarGap + Dimens.MiniPlayerHeight else 0.dp) + Dimens.BarGap
    val barsPadding = PaddingValues(bottom = nav.calculateBottomPadding() + barsHeight)

    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(
            LocalHaze provides haze,
            LocalBarsPadding provides barsPadding,
            LocalGlassSheetVisibility provides glassSheetVisibility,
            LocalQueueSwipeCoordinator provides remember { QueueSwipeCoordinator() },
        ) {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.fillMaxSize().haze(haze).statusBarsPadding()
                        .then(if (tabsInForeground) Modifier else Modifier.clearAndSetSemantics {}),
                ) {
                    Tab.entries.forEach { page ->
                        val pageActive = tab == page
                        val pageInteractive = pageActive && tabsInForeground
                        if (pageActive || page in visitedTabs) {
                            Box(
                                Modifier.fillMaxSize()
                                    .graphicsLayer { alpha = if (pageActive) 1f else 0f }
                                    .then(if (pageActive) Modifier else Modifier.clearAndSetSemantics {})
                                    .zIndex(if (pageActive) 1f else 0f)
                                    .then(if (pageActive) Modifier else Modifier.blockPageTouches()),
                            ) {
                                when (page) {
                                    Tab.Search -> SearchScreen(app, rootNavigationRequest = rootNavigationRequests.getValue(page),
                                        active = pageActive, interactive = pageInteractive, onOpen = ::openCatalog, onOpenLibraryAlbum = ::openLibrarySearchAlbum,
                                        showLibrarySources = showLibrarySources)
                                    Tab.Library -> MusicLibraryScreen(app, showLibrarySources,
                                        rootNavigationRequests.getValue(page), backEnabled = pageInteractive,
                                        onOpen = ::openCatalog,
                                        onOpenAlbumArtist = { hit, expectedRequest ->
                                            if (tab == Tab.Library && rootNavigationRequests[page] == expectedRequest && catalog == null && !settings &&
                                                !(player.mediaId != null && nowPlaying) && !playerBackOwnership.value && !glassSheetState.value) {
                                                openCatalog(hit)
                                            }
                                        })
                                    Tab.New -> AppleDiscoveryScreen(app, radio = false,
                                        rootNavigationRequest = rootNavigationRequests.getValue(page), active = pageActive,
                                        interactive = pageInteractive, onOpen = ::openCatalog)
                                    Tab.Radio -> AppleDiscoveryScreen(app, radio = true,
                                        rootNavigationRequest = rootNavigationRequests.getValue(page), active = pageActive,
                                        interactive = pageInteractive, onOpen = ::openCatalog)
                                    Tab.Home -> HomeScreen(app, rootNavigationRequest = rootNavigationRequests.getValue(page),
                                        active = pageActive, backEnabled = pageInteractive, onSettings = { settings = true }, onOpenApple = ::openCatalog)
                                }
                            }
                        }
                    }
                }
                val albumEntry = librarySearchAlbum?.let { target -> libraryAlbumEntries.firstOrNull {
                    it.hit.source == target.source && it.hit.id == target.id
                } }
                if (albumEntry != null && tab == Tab.Search) {
                    LibraryAlbumScreen(app, albumEntry, libraryAlbumTracks(albumEntry, librarySnapshot.items), showLibrarySources,
                        backEnabled = !playerCoversPages && catalog == null && !settings && !glassSheetState.value,
                        onBack = ::closeLibrarySearchAlbum, onOpenCatalog = ::openCatalog,
                        onOpenArtist = { hit ->
                            if (tab == Tab.Search && librarySearchAlbum?.let { it.source == albumEntry.hit.source && it.id == albumEntry.hit.id } == true &&
                                catalog == null && !settings && !playerExpanded && !playerBackOwnership.value && !glassSheetState.value) openCatalog(hit)
                        })
                }
                visibleCatalog?.takeIf { appleMedia == null }?.let { hit ->
                    CatalogDetails(app, hit.source, hit.kind, hit.id, hit.country ?: catalogStorefront,
                        openRequest = catalogOpenRequest,
                        modifier = Modifier.fillMaxSize().haze(haze),
                        interactive = !playerCoversPages && !settings && !glassSheetState.value,
                        onClose = ::closeCatalog)
                }

                if (playerCoversPages) Spacer(Modifier.fillMaxSize().blockPageTouches())
                PlayerSheetHost(
                    state = player,
                    player = playerConnection,
                    lyrics = lyrics,
                    library = app.library,
                    apple = app.apple,
                    pane = playerPane,
                    preferredPane = preferredPlayerPane,
                    onPaneChange = {
                        preferredPlayerPane = it
                        app.prefs.lastPlayerPane = it.name
                    },
                    translation = lyricTranslation,
                    pronunciation = lyricPronunciation,
                    agentNames = lyricAgentNames,
                    onTranslationChange = { lyricTranslation = it; app.prefs.lyricTranslation = it },
                    onPronunciationChange = { lyricPronunciation = it; app.prefs.lyricPronunciation = it },
                    onAgentNamesChange = { lyricAgentNames = it; app.prefs.lyricAgentNames = it },
                    onOpenCatalog = ::openCatalog,
                    relationNavigationAllowed = {
                        !settings && !(catalog?.let { it.source == Source.Apple &&
                            (it.kind == "music-video" || it.kind == "station" || it.kind == "post") } ?: false)
                    },
                    onOpenSettings = { settings = true },
                    initiallyExpanded = nowPlaying,
                    onExpandedChange = { nowPlaying = it },
                    chromeVisible = !glassSheetState.value,
                    playerInForeground = !settings && appleMedia == null,
                    onBackOwnershipChange = onPlayerBackOwnershipChange,
                    bottomBar = { frame, chromeInteractive ->
                        Box(
                            Modifier.fillMaxWidth().graphicsLayer {
                                translationY = (1f - exp(-20f * frame.progress)) * (size.height + navBottomPx)
                            },
                        ) {
                            TabBar(
                                selected = tab,
                                onSelect = { selected ->
                                    closeCatalog()
                                    closeLibrarySearchAlbum()
                                    settings = false
                                    if (selected != tab) {
                                        visitedTabs = visitedTabs + selected
                                        tab = selected
                                    }
                                },
                                enabled = !glassSheetState.value && chromeInteractive,
                            )
                        }
                    },
                )

                if (settings) {
                    if (!glassSheetState.value) BackHandler { settings = false }
                    SettingsScreen(app, app.lyrics, showLibrarySources,
                        onShowLibrarySourcesChange = { showLibrarySources = it; app.prefs.showLibrarySources = it },
                        onClose = { settings = false })
                }
                appleMedia?.let { hit -> AppleMediaScreen(app, hit, onClose = ::closeCatalog) }
                SnackbarHost(
                    hostState = queueSnackbarHostState,
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = barsPadding.calculateBottomPadding() + 16.dp),
                )
            }
        }
    }
}

private fun Modifier.blockPageTouches() = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }
}

/** 悬浮玻璃标签栏：选中项用系统强调色（Material You 动态取色） */
@Composable
private fun TabBar(selected: Tab, onSelect: (Tab) -> Unit, enabled: Boolean = true) {
    val accent = appAccentColors().primary
    Glass(CircleShape, Modifier.fillMaxWidth().height(Dimens.TabBarHeight)) {
        Row(Modifier.fillMaxSize().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            Tab.entries.forEach { t ->
                val color = if (t == selected) accent else MaterialTheme.colorScheme.onSurface
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            enabled = enabled,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(bounded = false, radius = 32.dp),
                        ) { onSelect(t) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(t.icon, contentDescription = t.label, tint = color, modifier = Modifier.size(26.dp))
                    Text(t.label, color = color, fontSize = 10.sp, lineHeight = 12.sp)
                }
            }
        }
    }
}

