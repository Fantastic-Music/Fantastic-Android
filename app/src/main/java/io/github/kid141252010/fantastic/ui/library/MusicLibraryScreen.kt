package io.github.kid141252010.fantastic.ui.library
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import androidx.compose.ui.res.stringResource

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.ImportExport
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.LibraryEntry
import io.github.kid141252010.fantastic.data.LibraryFolder
import io.github.kid141252010.fantastic.data.LibraryPlaylist
import io.github.kid141252010.fantastic.data.LibraryPlaylistTrack
import io.github.kid141252010.fantastic.data.MusicLibrarySnapshot
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.Md3EmptyState
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaRow
import io.github.kid141252010.fantastic.ui.Md3MediaSectionHeader
import io.github.kid141252010.fantastic.playback.QueueInsertion
import io.github.kid141252010.fantastic.ui.queueSwipeActions
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.ui.AmCollectionHeader
import io.github.kid141252010.fantastic.ui.CollectionDownloadRemoval
import io.github.kid141252010.fantastic.ui.CollectionDownloadRemovalDialog
import io.github.kid141252010.fantastic.ui.CollectionDownloads
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.AmSongRow
import io.github.kid141252010.fantastic.ui.AmSongRowStyle
import io.github.kid141252010.fantastic.ui.DownloadStatusMark
import io.github.kid141252010.fantastic.ui.amLabelColor
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.amSecondaryLabelColor
import io.github.kid141252010.fantastic.ui.rememberCollectionDownloads
import io.github.kid141252010.fantastic.ui.rememberAppleSourceIdentity
import io.github.kid141252010.fantastic.ui.rememberLocalLibrarySources
import io.github.kid141252010.fantastic.ui.theme.FontWeightRole
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import java.text.Collator
import androidx.compose.ui.res.pluralStringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicLibraryScreen(app: FantasticApp, showLibrarySources: Boolean, rootNavigationRequest: Int, backEnabled: Boolean,
    onOpen: (CatalogHit) -> Unit, onOpenAlbumArtist: (CatalogHit, Int) -> Unit) {
    val snapshot by app.libraryDisplay.snapshot.collectAsStateWithLifecycle()
    val localSources = rememberLocalLibrarySources(app)
    rememberAppleSourceIdentity(app)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var category by rememberSaveable { mutableStateOf<LibraryCategory?>(null) }
    var favoritesOnly by rememberSaveable(category) { mutableStateOf(false) }
    var newestFirst by rememberSaveable(category) {
        mutableStateOf(when (category) {
            LibraryCategory.Songs -> app.prefs.librarySongsNewestFirst
            LibraryCategory.Albums -> app.prefs.libraryAlbumsNewestFirst
            LibraryCategory.Artists -> app.prefs.libraryArtistsNewestFirst
            else -> false
        })
    }
    var favoriteSongs by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable(category, favoriteSongs, rootNavigationRequest) { mutableStateOf("") }
    var debouncedQuery by rememberSaveable(category, favoriteSongs, rootNavigationRequest) { mutableStateOf("") }
    var searchEditing by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val pageState = rememberSaveableStateHolder()
    var folderId by rememberSaveable { mutableStateOf("") }
    var playlistId by rememberSaveable { mutableStateOf("") }
    var libraryAlbum by rememberSaveable { mutableStateOf<String?>(null) }
    fun openLibraryHit(hit: CatalogHit) {
        if (hit.kind == "album") libraryAlbum = "${hit.source.name}:${hit.kind}:${hit.id}"
        else onOpen(hit)
    }
    var dialog by remember { mutableStateOf("") }
    var nameInput by remember { mutableStateOf("") }
    var importText by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var deletingFolder by remember { mutableStateOf(false) }
    var deletingPlaylist by remember { mutableStateOf(false) }
    var collectionRemoval by remember { mutableStateOf<CollectionDownloadRemoval?>(null) }
    var menuEntry by remember { mutableStateOf<LibraryEntry?>(null) }
    var menuPlaylistId by remember { mutableStateOf<String?>(null) }
    var overflowOpen by remember { mutableStateOf(false) }
    var handledRootNavigationRequest by rememberSaveable { mutableStateOf(rootNavigationRequest) }
    var onlinePage by rememberSaveable { mutableStateOf("") }
    val latestBackEnabled by rememberUpdatedState(backEnabled)
    val latestRootRequest by rememberUpdatedState(rootNavigationRequest)
    val latestOnOpen by rememberUpdatedState(onOpen)
    LaunchedEffect(rootNavigationRequest) {
        if (handledRootNavigationRequest != rootNavigationRequest) {
            category = null
            onlinePage = ""
            libraryAlbum = null
            favoriteSongs = false
            folderId = ""
            playlistId = ""
            overflowOpen = false
            dialog = ""
            nameInput = ""
            importText = null
            deletingFolder = false
            deletingPlaylist = false
            menuEntry = null
            menuPlaylistId = null
            collectionRemoval = null
            message = ""
            query = ""
            debouncedQuery = ""
            searchEditing = false
            focus.clearFocus()
            handledRootNavigationRequest = rootNavigationRequest
            query = ""
            debouncedQuery = ""
            searchEditing = false
            focus.clearFocus()
        }
    }
    if (onlinePage.isNotEmpty()) {
        LibraryMigrationScreen(app, backEnabled = backEnabled, onBack = { onlinePage = "" })
        return
    }
    val currentCategory = category
    if (currentCategory == LibraryCategory.Downloads) {
        DownloadedMusicScreen(app, showLibrarySources = showLibrarySources, backEnabled = backEnabled,
            onBack = { category = null }, onOpenCatalog = onOpen)
        return
    }
    val albums = remember(snapshot.items) { libraryAlbums(snapshot.items) }
    val albumEntry = libraryAlbum?.let { key -> albums.firstOrNull { it.stableKey == key } }
    if (albumEntry != null) {
        val savedTracks = remember(albumEntry, snapshot.items) { libraryAlbumTracks(albumEntry, snapshot.items) }
        val artistAlbumKey = albumEntry.stableKey
        val artistRootRequest = rootNavigationRequest
        pageState.SaveableStateProvider(albumEntry.stableKey) {
            LibraryAlbumScreen(app, albumEntry, savedTracks, showLibrarySources, backEnabled = backEnabled,
                onBack = { libraryAlbum = null }, onOpenCatalog = onOpen,
                onOpenArtist = { hit ->
                    if (libraryAlbum == artistAlbumKey) onOpenAlbumArtist(hit, artistRootRequest)
                })
        }
        return
    }
    LaunchedEffect(libraryAlbum, snapshot.loading) {
        if (!snapshot.loading) libraryAlbum = null
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val json = app.library.exportJson()
                    context.contentResolver.openOutputStream(uri, "wt")?.use { stream -> stream.write(json.toByteArray(Charsets.UTF_8)) }
                        ?: error(AppText.get(R.string.library_open_selected_file_error))
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            message = if (result.isSuccess) AppText.get(R.string.library_export_success) else
                AppText.get(R.string.library_export_failure, result.exceptionOrNull()?.message.orEmpty())
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input -> readBounded(input, MAX_IMPORT_BYTES).toString(Charsets.UTF_8) }
                        ?: error(AppText.get(R.string.library_open_selected_file_error))
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (result.isSuccess) {
                importText = result.getOrThrow()
                message = ""
            } else message = AppText.get(R.string.library_read_failure, result.exceptionOrNull()?.message.orEmpty())
        }
    }

    val currentFolder = snapshot.folders.firstOrNull { it.id == folderId }
    val selectedPlaylist = snapshot.playlists.firstOrNull { it.id == playlistId }
    val sheetOpen = overflowOpen || dialog.isNotEmpty() || importText != null || menuEntry != null || collectionRemoval != null ||
        (deletingFolder && currentFolder != null) || (deletingPlaylist && selectedPlaylist != null)
    LaunchedEffect(snapshot.loading, folderId, playlistId, snapshot.folders, snapshot.playlists) {
        if (!snapshot.loading && folderId.isNotEmpty() && snapshot.folders.none { it.id == folderId }) folderId = ""
        if (!snapshot.loading && playlistId.isNotEmpty() && snapshot.playlists.none { it.id == playlistId }) playlistId = ""
    }
    fun goBack() {
        when {
            selectedPlaylist != null -> playlistId = ""
            favoriteSongs -> favoriteSongs = false
            currentFolder != null -> folderId = currentFolder.parentId
            else -> category = null
        }
    }
    val isHome = currentCategory == null && selectedPlaylist == null
    BackHandler(enabled = backEnabled && !sheetOpen && !isHome && selectedPlaylist == null, onBack = ::goBack)

    fun applyImport(replace: Boolean) {
        val text = importText ?: return
        importText = null
        scope.launch {
            message = try {
                val report = withContext(Dispatchers.IO) { app.library.importJson(text, replace) }
                AppText.get(R.string.library_import_report,
                    AppText.quantity(R.plurals.library_count_items, report.items, report.items),
                    AppText.quantity(R.plurals.library_count_playlists, report.playlists, report.playlists),
                    AppText.quantity(R.plurals.library_count_folders, report.folders, report.folders),
                    AppText.quantity(R.plurals.library_count_skipped_items, report.skipped, report.skipped))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppText.get(R.string.library_import_failure, error.message.orEmpty())
            }
        }
    }
    fun dismissSheet() {
        when {
            overflowOpen -> overflowOpen = false
            importText != null -> importText = null
            collectionRemoval != null -> collectionRemoval = null
            deletingFolder -> deletingFolder = false
            deletingPlaylist -> deletingPlaylist = false
            dialog.isNotEmpty() -> { dialog = ""; nameInput = "" }
            else -> { menuEntry = null; menuPlaylistId = null }
        }
    }
    BackHandler(enabled = backEnabled && sheetOpen, onBack = ::dismissSheet)


    val title = selectedPlaylist?.name ?: currentFolder?.name ?: when {
        favoriteSongs -> stringResource(R.string.library_favorite_songs)
        currentCategory != null -> currentCategory.title
        else -> stringResource(R.string.library_title)
    }
    val playlistBrowser = currentCategory == LibraryCategory.Playlists && selectedPlaylist == null && !favoriteSongs
    val showSort = currentCategory != null && selectedPlaylist == null && !favoriteSongs
    val routeKey = when {
        selectedPlaylist != null -> "playlist:${selectedPlaylist.id}"
        currentFolder != null -> "folder:${currentFolder.id}"
        favoriteSongs -> "favorite-songs"
        else -> currentCategory?.name ?: "home"
    }
    val songsPage = currentCategory == LibraryCategory.Songs && selectedPlaylist == null && !favoriteSongs
    LaunchedEffect(category, folderId, playlistId, favoriteSongs) {
        overflowOpen = false
        searchEditing = false
        focus.clearFocus()
    }
    LaunchedEffect(songsPage, query) {
        if (!songsPage) {
            debouncedQuery = ""
            return@LaunchedEffect
        }
        delay(250)
        debouncedQuery = query.trim()
    }
    val notice: (@Composable () -> Unit)? = if (snapshot.persistenceError || message.isNotBlank()) {
        {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (snapshot.persistenceError) LibraryNotice(stringResource(R.string.library_persistence_error), isError = true)
                if (message.isNotBlank()) LibraryNotice(message)
            }
        }
    } else null
    val configuration = LocalConfiguration.current
    val pagePadding = if (configuration.screenWidthDp < 360) 16.dp else Dimens.Page
    val locale = configuration.locales[0]
    val collator = remember(locale) { Collator.getInstance(locale) }
    val visibleItems = remember(snapshot.items, albums, currentCategory, folderId, favoriteSongs, favoritesOnly, newestFirst, collator) {
        val entries = if (currentCategory == LibraryCategory.Albums) albums else snapshot.items
        val kind = if (favoriteSongs) "song" else currentCategory?.kind
        val filtered = entries.filter { entry ->
            entry.hit.kind == kind &&
                (!favoriteSongs && !favoritesOnly || entry.isFavorite) &&
                (kind != "playlist" || entry.folderId == folderId)
        }
        if (newestFirst || favoriteSongs) filtered.sortedByDescending { if (favoriteSongs) it.favoriteAt else it.addedAt }
        else filtered.sortedWith { left, right -> collator.compare(left.hit.title, right.hit.title) }
    }
    val matchedItems = remember(visibleItems, debouncedQuery, songsPage) {
        if (!songsPage || debouncedQuery.isBlank()) visibleItems else visibleItems.filter { entry ->
            val track = entry.hit.track
            entry.hit.title.contains(debouncedQuery, ignoreCase = true) ||
                (track?.artist ?: entry.hit.subtitle).contains(debouncedQuery, ignoreCase = true) ||
                track?.album?.contains(debouncedQuery, ignoreCase = true) == true
        }
    }
    val matchedTracks = remember(matchedItems, songsPage) {
        if (songsPage) matchedItems.map { asTrack(it.hit) } else emptyList()
    }
    val collectionTracks = remember(selectedPlaylist, visibleItems) {
        if (selectedPlaylist != null) selectedPlaylist.tracks.mapNotNull { if (it.hit.kind == "song") asTrack(it.hit) else null }
        else visibleItems.mapNotNull { if (it.hit.kind == "song") asTrack(it.hit) else null }
    }
    val collectionDownloads = rememberCollectionDownloads(app, collectionTracks)
    val playlistFavoriteByMediaId = remember(snapshot.items) {
        snapshot.items.asSequence().filter { it.hit.kind == "song" }
            .associate { asTrack(it.hit).mediaId to it.isFavorite }
    }

    val actions: @Composable RowScope.() -> Unit = {
        if (showSort) LibrarySortMenu(favoritesOnly, newestFirst,
            onFavorites = { favoritesOnly = !favoritesOnly }, onSort = {
                newestFirst = it
                when (currentCategory) {
                    LibraryCategory.Songs -> app.prefs.librarySongsNewestFirst = it
                    LibraryCategory.Albums -> app.prefs.libraryAlbumsNewestFirst = it
                    LibraryCategory.Artists -> app.prefs.libraryArtistsNewestFirst = it
                    else -> Unit
                }
            })
        if (isHome || playlistBrowser) {
            IconButton(onClick = { dialog = "playlist-target" }, enabled = !snapshot.loading) {
                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.library_action_create_playlist))
            }
        }
        if (selectedPlaylist != null || favoriteSongs) {
            IconButton(onClick = { overflowOpen = true },
                enabled = !snapshot.loading && (selectedPlaylist != null || collectionTracks.isNotEmpty())) {
                Icon(Icons.Rounded.MoreVert, contentDescription = "更多操作")
            }
        } else if (isHome || playlistBrowser) Box {
            IconButton(onClick = { overflowOpen = true }, enabled = !snapshot.loading) {
                Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.library_action_more))
            }
            DropdownMenu(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                if (isHome) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.online_library_screen_migration)) },
                        onClick = { overflowOpen = false; onlinePage = "migration" },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_menu_import)) },
                        leadingIcon = { Icon(Icons.Rounded.LibraryMusic, contentDescription = null) },
                        onClick = { overflowOpen = false; importLauncher.launch(arrayOf("application/json", "text/json", "text/plain")) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_menu_export)) },
                        leadingIcon = { Icon(Icons.Rounded.ImportExport, contentDescription = null) },
                        onClick = { overflowOpen = false; exportLauncher.launch("fantastic-library.json") },
                    )
                }
                if ((isHome || playlistBrowser) && localSources.isNotEmpty()) DropdownMenuItem(
                    text = { Text(stringResource(if (currentFolder == null) R.string.library_menu_new_folder else R.string.library_menu_new_subfolder)) },
                    leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                    onClick = { overflowOpen = false; dialog = "folder" },
                )
                if (currentFolder != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_menu_rename)) },
                        onClick = {
                            overflowOpen = false
                            dialog = "rename-folder"
                            nameInput = currentFolder.name
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_menu_move_to_folder)) },
                        onClick = {
                            overflowOpen = false
                            dialog = "move-folder"
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_menu_delete_folder)) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                        onClick = {
                            overflowOpen = false
                            deletingFolder = true
                        },
                    )
                }
            }
        }
    }
    Scaffold(
        containerColor = amPageBackground(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!isHome) TopAppBar(title = { if (!songsPage) Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { Md3BackButton(::goBack) }, actions = actions, windowInsets = WindowInsets(0, 0, 0, 0),
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = amPageBackground()))
        },
    ) { innerPadding ->
        pageState.SaveableStateProvider(routeKey) {
            val body = Modifier.fillMaxSize().background(amPageBackground()).padding(top = innerPadding.calculateTopPadding())
            when {
                isHome -> LibraryHome(
                    snapshot, albums, body, onCategory = { category = it }, onCatalog = ::openLibraryHit,
                    onCatalogOptions = { menuEntry = it },
                    onPlaylist = { playlistId = it.id }, notice = notice, actions = actions,
                    showLibrarySources = showLibrarySources,
                )
                currentCategory == LibraryCategory.Albums -> LibraryAlbumsGrid(
                    visibleItems, favoritesOnly, snapshot.loading, body, ::openLibraryHit,
                    onCatalogOptions = { menuEntry = it }, notice = notice,
                    showLibrarySources = showLibrarySources,
                )
                else -> {
                    val player by app.player.state.collectAsStateWithLifecycle()
                    LazyColumn(
                        modifier = body,
                        contentPadding = PaddingValues(bottom = LocalBarsPadding.current.calculateBottomPadding() + 16.dp),
                    ) {
                        if (notice != null) item("notice") {
                            Box(Modifier.padding(horizontal = pagePadding, vertical = 8.dp)) { notice() }
                        }
                        if (songsPage) {
                            item("songs-title") {
                                Text(stringResource(R.string.library_category_songs), Modifier.fillMaxWidth().padding(horizontal = pagePadding).padding(top = 20.dp, bottom = 8.dp),
                                    style = MaterialTheme.typography.headlineLarge.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold)
                                        .withUserFontWeight(FontWeightRole.Title), maxLines = 1)
                            }
                            item("songs-search") {
                                LibrarySongSearchField(query, searchEditing, onQueryChange = { query = it },
                                    onClear = { query = "" }, onSearch = { focus.clearFocus() },
                                    onEditingChanged = { searchEditing = it })
                            }
                            item("songs-actions") {
                                Row(Modifier.fillMaxWidth().padding(horizontal = pagePadding, vertical = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    val colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Button(onClick = { app.player.playQueue(matchedTracks, 0) },
                                        enabled = !snapshot.loading && matchedTracks.isNotEmpty(),
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = CircleShape, colors = colors) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, Modifier.size(22.dp))
                                        Text(stringResource(R.string.library_button_play), Modifier.padding(start = 8.dp), fontSize = 18.sp)
                                    }
                                    Button(onClick = { app.player.playQueue(matchedTracks, 0, shuffle = true) },
                                        enabled = !snapshot.loading && matchedTracks.isNotEmpty(),
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = CircleShape, colors = colors) {
                                        Icon(Icons.Rounded.Shuffle, contentDescription = null, Modifier.size(22.dp))
                                        Text(stringResource(R.string.library_button_shuffle_play), Modifier.padding(start = 8.dp), fontSize = 18.sp)
                                    }
                                }
                            }
                            if (snapshot.loading) item("songs-loading") { LibraryLoading() }
                            else if (matchedItems.isEmpty()) item("songs-empty") {
                                if (visibleItems.isEmpty()) LibraryEmptyCategory(LibraryCategory.Songs, favoritesOnly, onCreate = { dialog = "playlist" })
                                else Md3EmptyState(stringResource(R.string.library_empty_no_matching_songs), stringResource(R.string.library_empty_try_other), icon = LibraryCategory.Songs.icon)
                            }
                            else items(matchedItems, key = { it.stableKey }) { entry ->
                                LibraryItemRow(
                                    entry = entry,
                                    collection = false,
                                    downloadStatus = collectionDownloads.status(asTrack(entry.hit)),
                                    showLibrarySources = showLibrarySources,
                                    playing = player.mediaId == "${entry.hit.source.mediaPrefix}:${entry.hit.id}",
                                    queueSwipeActions = queueSwipeActions(player.canEditQueue, player.canAddToQueueSection),
                                    onQueueSwipe = { insertion -> app.player.insertQueueItems(listOf(asTrack(entry.hit)), insertion) },
                                    onClick = { playLibraryHit(app, entry, matchedItems) },
                                    onOptions = { menuPlaylistId = null; menuEntry = entry },
                                )
                            }
                        } else if (selectedPlaylist != null) {
                            if (snapshot.loading) item("loading") { LibraryLoading() }
                            else {
                            item("playlist-header") {
                                LibraryPlaylistHeader(app, selectedPlaylist, collectionTracks, snapshot.loading, collectionDownloads) { request ->
                                    collectionRemoval = request
                                }
                            }
                            if (selectedPlaylist.tracks.isEmpty()) item("empty") {
                                Md3EmptyState(stringResource(R.string.library_empty_playlist), stringResource(R.string.library_empty_playlist_detail))
                            }
                            itemsIndexed(selectedPlaylist.tracks, key = { _, track -> track.uid }) { index, track ->
                                PlaylistTrackRow(
                                    track = track,
                                    favorite = track.hit.kind == "song" && playlistFavoriteByMediaId[asTrack(track.hit).mediaId] == true,
                                    downloadStatus = if (track.hit.kind == "song") collectionDownloads.status(asTrack(track.hit)) else null,
                                    showLibrarySources = showLibrarySources,
                                    playing = track.hit.kind == "song" && player.mediaId == "${track.hit.source.mediaPrefix}:${track.hit.id}",
                                    queueSwipeActions = if (track.hit.kind == "song") queueSwipeActions(player.canEditQueue, player.canAddToQueueSection) else emptyList(),
                                    onQueueSwipe = if (track.hit.kind == "song") ({ insertion ->
                                        app.player.insertQueueItems(listOf(asTrack(track.hit)), insertion)
                                    }) else null,
                                    canMoveUp = selectedPlaylist.isOnline.not() && index > 0,
                                    canMoveDown = !selectedPlaylist.isOnline && index < selectedPlaylist.tracks.lastIndex,
                                    editable = !selectedPlaylist.isOnline,
                                    onPlay = { playPlaylistFrom(app, selectedPlaylist, track.uid) },
                                    onOpen = { onOpen(track.hit) },
                                    onUp = { selectedPlaylist.tracks.getOrNull(index - 1)?.let { app.library.movePlaylistTrack(selectedPlaylist.id, track.uid, it.uid) } },
                                    onDown = { selectedPlaylist.tracks.getOrNull(index + 1)?.let { app.library.movePlaylistTrack(selectedPlaylist.id, track.uid, it.uid) } },
                                    onRemove = { app.library.removeFromPlaylist(selectedPlaylist.id, track.uid) },
                                    onOptions = if (selectedPlaylist.isOnline) ({
                                        menuPlaylistId = selectedPlaylist.remoteId
                                        menuEntry = LibraryEntry(track.hit, track.addedAt)
                                    }) else null,
                                )
                            }
                            }
                        } else if (favoriteSongs) {
                            item("favorite-header") { LibraryFavoriteSongsHeader(app, collectionTracks, snapshot.loading, collectionDownloads) { request ->
                                collectionRemoval = request
                            } }
                            if (snapshot.loading) item("favorite-loading") { LibraryLoading() }
                            else if (collectionTracks.isEmpty()) item("empty") {
                                Md3EmptyState(stringResource(R.string.library_empty_favorite_songs), stringResource(R.string.library_empty_favorite_songs_detail), icon = LibraryCategory.Songs.icon)
                            }
                            items(visibleItems, key = { it.stableKey }) { entry ->
                                LibraryItemRow(
                                    entry = entry,
                                    collection = true,
                                    downloadStatus = collectionDownloads.status(asTrack(entry.hit)),
                                    showLibrarySources = showLibrarySources,
                                    playing = player.mediaId == "${entry.hit.source.mediaPrefix}:${entry.hit.id}",
                                    queueSwipeActions = queueSwipeActions(player.canEditQueue, player.canAddToQueueSection),
                                    onQueueSwipe = { insertion -> app.player.insertQueueItems(listOf(asTrack(entry.hit)), insertion) },
                                    onClick = { playLibraryHit(app, entry, visibleItems) },
                                    onOptions = { menuPlaylistId = null; menuEntry = entry },
                                )
                            }
                        } else {
                            if (snapshot.loading) item("loading") { LibraryLoading() }
                            val playlists = if (playlistBrowser) snapshot.playlists.filter {
                                it.folderId == folderId && (!favoritesOnly || it.favoriteAt > 0)
                            }.let { lists ->
                                if (newestFirst) lists.sortedByDescending { it.createdAt }
                                else lists.sortedWith { left, right -> collator.compare(left.name, right.name) }
                            } else emptyList()
                            val folders = if (playlistBrowser) snapshot.folders.filter { it.parentId == folderId }
                                .sortedWith { left, right -> collator.compare(left.name, right.name) } else emptyList()
                            val showFavoritePlaylist = playlistBrowser && folderId.isEmpty() && snapshot.items.any {
                                it.hit.kind == "song" && it.isFavorite
                            }
                            if (showFavoritePlaylist) item("favorite-songs") {
                                Md3MediaRow(
                                    stringResource(R.string.library_favorite_songs),
                                    onClick = { favoriteSongs = true },
                                    leading = { Icon(Icons.Rounded.Star, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface) },
                                    trailing = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) },
                                )
                            }
                            items(folders, key = { "folder:${it.id}" }) { folder ->
                                FolderRow(folder) { folderId = folder.id }
                            }
                            items(playlists, key = { "local:${it.id}" }) { playlist ->
                                PlaylistRow(playlist) { playlistId = playlist.id }
                            }
                            if (!showFavoritePlaylist && playlists.isEmpty() && folders.isEmpty() && visibleItems.isEmpty()) item("empty") {
                                LibraryEmptyCategory(currentCategory, favoritesOnly, onCreate = { dialog = "playlist" })
                            }
                            items(visibleItems, key = { it.stableKey }) { entry ->
                                LibraryItemRow(
                                    entry = entry,
                                    collection = false,
                                    downloadStatus = null,
                                    showLibrarySources = showLibrarySources,
                                    playing = entry.hit.kind == "song" && player.mediaId == "${entry.hit.source.mediaPrefix}:${entry.hit.id}",
                                    queueSwipeActions = if (entry.hit.kind == "song") queueSwipeActions(player.canEditQueue, player.canAddToQueueSection) else emptyList(),
                                    onQueueSwipe = if (entry.hit.kind == "song") ({ insertion ->
                                        app.player.insertQueueItems(listOf(asTrack(entry.hit)), insertion)
                                    }) else null,
                                    onClick = { openLibraryHit(entry.hit) },
                                    onOptions = { menuEntry = entry },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    when {
        overflowOpen && (selectedPlaylist != null || favoriteSongs) -> {
            GlassSheet(title, onDismissRequest = ::dismissSheet) {
                LibraryPlaylistActions(app, selectedPlaylist, collectionTracks,
                    onRename = {
                        overflowOpen = false
                        dialog = "rename-playlist"
                        nameInput = selectedPlaylist?.name.orEmpty()
                    },
                    onMove = { overflowOpen = false; dialog = "move-playlist" },
                    onDelete = { overflowOpen = false; deletingPlaylist = true },
                    onDismiss = ::dismissSheet)
            }
        }
        collectionRemoval != null -> {
            val request = collectionRemoval!!
            CollectionDownloadRemovalDialog(request, onDismiss = ::dismissSheet, onConfirm = {
                app.downloads.removeAll(request.records)
                collectionRemoval = null
            })
        }
        importText != null -> AlertDialog(
            onDismissRequest = ::dismissSheet,
            title = { Text(stringResource(R.string.library_import_confirm_title)) },
            text = { Text(stringResource(R.string.library_import_confirm_body)) },
            dismissButton = { TextButton(onClick = ::dismissSheet) { Text(stringResource(R.string.library_cancel)) } },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { applyImport(replace = false) }) { Text(stringResource(R.string.library_merge)) }
                    TextButton(
                        onClick = { applyImport(replace = true) },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(stringResource(R.string.library_replace)) }
                }
            },
        )
        deletingFolder && currentFolder != null -> AlertDialog(
            onDismissRequest = ::dismissSheet,
            title = { Text(stringResource(R.string.library_delete_folder_title)) },
            text = { Text(stringResource(R.string.library_delete_folder_body)) },
            dismissButton = { TextButton(onClick = ::dismissSheet) { Text(stringResource(R.string.library_cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    app.library.deleteFolder(currentFolder.id)
                    folderId = currentFolder.parentId
                    deletingFolder = false
                }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.library_delete)) }
            },
        )
        deletingPlaylist && selectedPlaylist != null -> AlertDialog(
            onDismissRequest = ::dismissSheet,
            title = { Text(stringResource(R.string.library_delete_playlist_title)) },
            text = { Text(stringResource(R.string.library_delete_playlist_body)) },
            dismissButton = { TextButton(onClick = ::dismissSheet) { Text(stringResource(R.string.library_cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    app.library.deletePlaylist(selectedPlaylist.id)
                    playlistId = ""
                    deletingPlaylist = false
                }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.library_delete)) }
            },
        )
        dialog == "playlist-target" -> LibraryPlaylistCreationDialog(app,
            onLocal = { dialog = "playlist" }, onDismiss = ::dismissSheet)
        dialog == "playlist" || dialog == "folder" || dialog == "rename-playlist" || dialog == "rename-folder" -> {
            val renaming = dialog.startsWith("rename-")
            val makingPlaylist = dialog == "playlist"
            AlertDialog(
                onDismissRequest = ::dismissSheet,
                title = { Text(stringResource(if (renaming) R.string.library_dialog_rename else if (makingPlaylist) R.string.library_dialog_new_playlist else R.string.library_dialog_new_folder)) },
                text = {
                    OutlinedTextField(value = nameInput, onValueChange = { nameInput = it.take(200) },
                        label = { Text(stringResource(R.string.library_field_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                },
                dismissButton = { TextButton(onClick = ::dismissSheet) { Text(stringResource(R.string.library_cancel)) } },
                confirmButton = {
                    TextButton(enabled = nameInput.isNotBlank() && (renaming || localSources.isNotEmpty()), onClick = {
                        when (dialog) {
                            "playlist" -> app.library.createPlaylist(nameInput, folderId)
                            "folder" -> app.library.createFolder(nameInput, folderId)
                            "rename-playlist" -> selectedPlaylist?.let { app.library.renamePlaylist(it.id, nameInput) }
                            "rename-folder" -> currentFolder?.let { app.library.renameFolder(it.id, nameInput) }
                        }
                        nameInput = ""
                        dialog = ""
                    }) { Text(stringResource(if (renaming) R.string.library_save else R.string.library_create)) }
                },
            )
        }
        dialog == "move-playlist" || dialog == "move-folder" -> {
            val movingFolder = dialog == "move-folder"
            val foldersById = remember(snapshot.folders) { snapshot.folders.associateBy { it.id } }
            val destinations = snapshot.folders.filter { !movingFolder || canMoveFolder(foldersById, folderId, it.id) }
                .sortedBy { it.name.lowercase() }
            fun moveTo(destination: String) {
                if (movingFolder) currentFolder?.let { app.library.moveFolder(it.id, destination) }
                else selectedPlaylist?.let { app.library.movePlaylist(it.id, destination) }
                dialog = ""
            }
            AlertDialog(
                onDismissRequest = ::dismissSheet,
                title = { Text(stringResource(R.string.library_move_folder_title)) },
                text = {
                    LazyColumn(Modifier.fillMaxWidth()) {
                        item(key = "root") { TextButton(onClick = { moveTo("") }) { Text(stringResource(R.string.library_top_level)) } }
                        items(destinations, key = { it.id }) { folder ->
                            TextButton(onClick = { moveTo(folder.id) }) { Text(folderLabel(foldersById, folder)) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = ::dismissSheet) { Text(stringResource(R.string.library_cancel)) } },
            )
        }
        menuEntry != null -> {
            val entry = menuEntry!!
            val menuRootRequest = remember(entry) { rootNavigationRequest }
            val songs = when (entry.hit.kind) {
                "song" -> listOf(asTrack(entry.hit))
                "album" -> remember(entry, snapshot.items) { libraryAlbumTracks(entry, snapshot.items) }
                else -> emptyList()
            }
            GlassSheet(entry.hit.title, onDismissRequest = ::dismissSheet, showHeader = false) {
                MediaActionContent(entry.hit, app.library, songs,
                    onlinePlaylistId = menuPlaylistId,
                    onPlay = if (songs.isNotEmpty()) ({ app.player.playQueue(songs, 0); dismissSheet() }) else null,
                    onView = { dismissSheet(); openLibraryHit(entry.hit) },
                    onOpenRelated = if (entry.hit.kind == "song") ({ related ->
                        if (menuEntry?.stableKey == entry.stableKey && latestBackEnabled && latestRootRequest == menuRootRequest) {
                            dismissSheet()
                            latestOnOpen(related)
                        }
                    }) else null,
                    onDismiss = ::dismissSheet)
            }
        }
    }
    BackHandler(enabled = backEnabled && !sheetOpen && selectedPlaylist != null) {
        playlistId = ""
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibrarySongSearchField(
    query: String,
    editing: Boolean,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
    onSearch: () -> Unit,
    onEditingChanged: (Boolean) -> Unit,
) {
    val horizontalPadding = if (LocalConfiguration.current.screenWidthDp < 360) 16.dp else Dimens.Page
    Box(Modifier.fillMaxWidth().padding(horizontal = horizontalPadding).padding(bottom = 14.dp).heightIn(min = 64.dp)) {
        Surface(
            Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp),
            shape = RoundedCornerShape(10.dp),
            color = if (isSystemInDarkTheme()) Color(0x3D767680) else Color(0x1F767680),
        ) {
            SearchBarDefaults.InputField(
                query = query,
                onQueryChange = onQueryChange,
                onSearch = { onSearch() },
                expanded = editing,
                onExpandedChange = { if (!it) onSearch() },
                modifier = Modifier.fillMaxSize().onFocusChanged { onEditingChanged(it.isFocused) },
                placeholder = { Text(stringResource(R.string.library_search_songs_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = if (query.isNotEmpty()) {
                    { IconButton(onClick = onClear) { Icon(Icons.Rounded.Close, stringResource(R.string.library_clear_search)) } }
                } else null,
            )
        }
    }
}

@Composable
private fun LibraryNotice(message: String, isError: Boolean = false) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Text(message, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun LibraryLoading() {
    Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(24.dp))
        Text(stringResource(R.string.library_loading), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun LibrarySortMenu(favoritesOnly: Boolean, newestFirst: Boolean, onFavorites: () -> Unit, onSort: (Boolean) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.AutoMirrored.Rounded.Sort, stringResource(R.string.library_sort_filter)) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_sort_title)) },
                modifier = Modifier.semantics { selected = !newestFirst },
                trailingIcon = if (!newestFirst) ({ Icon(Icons.Rounded.Check, contentDescription = null) }) else null,
                onClick = { expanded = false; onSort(false) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_sort_recent)) },
                modifier = Modifier.semantics { selected = newestFirst },
                trailingIcon = if (newestFirst) ({ Icon(Icons.Rounded.Check, contentDescription = null) }) else null,
                onClick = { expanded = false; onSort(true) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_filter_favorites)) },
                modifier = Modifier.semantics { selected = favoritesOnly },
                trailingIcon = if (favoritesOnly) ({ Icon(Icons.Rounded.Check, contentDescription = null) }) else null,
                onClick = { expanded = false; onFavorites() },
            )
        }
    }
}

@Composable
private fun LibraryEmptyCategory(category: LibraryCategory?, favoritesOnly: Boolean, onCreate: () -> Unit) {
    val label = category?.let { stringResource(it.titleRes) } ?: stringResource(R.string.library_generic_item)
    when {
        favoritesOnly -> Md3EmptyState(stringResource(R.string.library_empty_favorites_for_category, label),
            stringResource(R.string.library_empty_favorites_hint, label))
        category == LibraryCategory.Playlists -> Md3EmptyState(stringResource(R.string.library_empty_playlists), stringResource(R.string.library_empty_playlists_detail), icon = category.icon) {
            FilledTonalButton(onClick = onCreate) { Text(stringResource(R.string.library_action_create_playlist)) }
        }
        else -> Md3EmptyState(stringResource(R.string.library_empty_category, label),
            stringResource(R.string.library_empty_category_detail, label), icon = category?.icon ?: Icons.Rounded.LibraryMusic)
    }
}

@Composable
private fun LibraryItemRow(
    entry: LibraryEntry,
    collection: Boolean,
    downloadStatus: DownloadStatus?,
    playing: Boolean,
    queueSwipeActions: List<QueueInsertion>,
    onQueueSwipe: ((QueueInsertion) -> Unit)?,
    showLibrarySources: Boolean,
    onClick: () -> Unit,
    onOptions: () -> Unit,
) {
    val hit = entry.hit
    if (hit.kind == "song") {
        AmSongRow(
            title = hit.title,
            contentRating = hit.contentRating,
            subtitle = hit.source.librarySubtitle(hit.track?.artist ?: hit.subtitle, showSource = showLibrarySources),
            style = if (collection) AmSongRowStyle.Collection else AmSongRowStyle.Library,
            artworkUrl = hit.artwork ?: hit.track?.artwork(120),
            favorite = entry.isFavorite,
            playing = playing,
            onClick = onClick,
            queueSwipeActions = queueSwipeActions,
            onQueueSwipe = onQueueSwipe,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DownloadStatusMark(downloadStatus)
                    AmSongMoreButton(onClick = onOptions)
                }
            },
        )
    } else {
        Md3MediaRow(
            title = hit.title,
            contentRating = hit.contentRating,
            subtitle = hit.source.librarySubtitle(hit.subtitle, showSource = true),
            playing = playing,
            queueSwipeActions = queueSwipeActions,
            onQueueSwipe = onQueueSwipe,
            onClick = onClick,
            leading = {
                Md3MediaArtwork(hit.artwork ?: hit.track?.artwork(120), Modifier.size(48.dp),
                    shape = if (hit.kind == "artist") CircleShape else MaterialTheme.shapes.small)
            },
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (entry.isFavorite) Icon(Icons.Rounded.Favorite, contentDescription = stringResource(R.string.library_favorite_saved_accessibility), tint = MaterialTheme.colorScheme.primary)
                    IconButton(onClick = onOptions) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.library_playlist_row_more_actions, hit.title)) }
                }
            },
        )
    }
}

@Composable
private fun PlaylistRow(playlist: LibraryPlaylist, onClick: () -> Unit) {
    Md3MediaRow(
        title = playlist.name,
        subtitle = playlist.caption(),
        onClick = onClick,
        leading = {
            Md3MediaArtwork(playlist.coverUrl(), Modifier.size(48.dp), shape = MaterialTheme.shapes.small,
                icon = Icons.AutoMirrored.Rounded.QueueMusic)
        },
        trailing = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) },
    )
}

@Composable
private fun FolderRow(folder: LibraryFolder, onClick: () -> Unit) {
    Md3MediaRow(
        title = folder.name,
        onClick = onClick,
        leading = { Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailing = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) },
    )
}

@Composable
private fun LibraryPlaylistHeader(
    app: FantasticApp,
    playlist: LibraryPlaylist,
    tracks: List<Track>,
    busy: Boolean,
    downloads: CollectionDownloads,
    onRemoveDownloads: (CollectionDownloadRemoval) -> Unit,
) {
    val allReady = downloads.tracks.isNotEmpty() && downloads.unavailableCount == 0 && downloads.readyCount == downloads.tracks.size
    AmCollectionHeader(
        artworkUrl = playlist.coverUrl(),
        title = playlist.name,
        subtitle = "",
        caption = playlist.caption(),
        description = playlist.description,
        busy = busy,
        onPlay = if (tracks.isNotEmpty()) ({ app.player.playQueue(tracks, 0) }) else null,
        onShuffle = if (tracks.isNotEmpty()) ({ app.player.playQueue(tracks, 0, shuffle = true) }) else null,
        onAction = if (downloads.downloadAllowed && downloads.tracks.isNotEmpty() && !allReady) ({ app.downloads.enqueue(downloads.tracks) }) else null,
        actionReady = allReady,
        onActionReady = if (allReady) ({ onRemoveDownloads(downloads.removalRequest(playlist.name)) }) else null,
        readyActionLabel = stringResource(R.string.library_remove_all_downloads_accessibility),
    )
}

@Composable
private fun LibraryFavoriteSongsHeader(
    app: FantasticApp,
    tracks: List<Track>,
    busy: Boolean,
    downloads: CollectionDownloads,
    onRemoveDownloads: (CollectionDownloadRemoval) -> Unit,
) {
    val allReady = downloads.tracks.isNotEmpty() && downloads.unavailableCount == 0 && downloads.readyCount == downloads.tracks.size
    val favoriteTitle = stringResource(R.string.library_favorite_songs)
    AmCollectionHeader(
        artworkUrl = "android.resource://${LocalContext.current.packageName}/drawable/am_favorite_songs",
        title = favoriteTitle,
        subtitle = "",
        caption = pluralStringResource(R.plurals.library_count_songs, tracks.size, tracks.size),
        description = "",
        busy = busy,
        onPlay = if (tracks.isNotEmpty()) ({ app.player.playQueue(tracks, 0) }) else null,
        onShuffle = if (tracks.isNotEmpty()) ({ app.player.playQueue(tracks, 0, shuffle = true) }) else null,
        onAction = if (downloads.downloadAllowed && downloads.tracks.isNotEmpty() && !allReady) ({ app.downloads.enqueue(downloads.tracks) }) else null,
        actionReady = allReady,
        onActionReady = if (allReady) ({ onRemoveDownloads(downloads.removalRequest(favoriteTitle)) }) else null,
        readyActionLabel = stringResource(R.string.library_remove_all_downloads_accessibility),
    )
}

@Composable
private fun PlaylistTrackRow(
    track: LibraryPlaylistTrack,
    favorite: Boolean,
    downloadStatus: DownloadStatus?,
    showLibrarySources: Boolean,
    playing: Boolean,
    canMoveUp: Boolean,
    queueSwipeActions: List<QueueInsertion>,
    onQueueSwipe: ((QueueInsertion) -> Unit)?,
    canMoveDown: Boolean,
    editable: Boolean,
    onPlay: () -> Unit,
    onOpen: () -> Unit,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onRemove: () -> Unit,
    onOptions: (() -> Unit)? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val trailing: @Composable () -> Unit = {
        Box {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (track.hit.kind == "song") DownloadStatusMark(downloadStatus)
                AmSongMoreButton(onClick = { if (onOptions != null) onOptions() else menuOpen = true })
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.library_row_view_details)) }, onClick = { menuOpen = false; onOpen() })
                if (editable) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.library_row_move_up)) }, enabled = canMoveUp, onClick = { menuOpen = false; onUp() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.library_row_move_down)) }, enabled = canMoveDown, onClick = { menuOpen = false; onDown() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.library_row_remove_from_playlist)) }, onClick = { menuOpen = false; onRemove() })
                }
            }
        }
    }
    if (track.hit.kind == "song") {
        AmSongRow(
            title = track.hit.title,
            contentRating = track.hit.contentRating,
            subtitle = track.hit.source.librarySubtitle(track.hit.track?.artist ?: track.hit.subtitle, showLibrarySources),
            style = AmSongRowStyle.Collection,
            artworkUrl = track.hit.artwork ?: track.hit.track?.artwork(120),
            favorite = favorite,
            playing = playing,
            onClick = onPlay,
            queueSwipeActions = queueSwipeActions,
            onQueueSwipe = onQueueSwipe,
            trailing = trailing,
        )
    } else {
        Md3MediaRow(
            title = track.hit.title,
            contentRating = track.hit.contentRating,
            subtitle = track.hit.source.librarySubtitle(track.hit.subtitle, showSource = true),
            playing = playing,
            onClick = onOpen,
            leading = { Md3MediaArtwork(track.hit.artwork ?: track.hit.track?.artwork(120), Modifier.size(48.dp), shape = MaterialTheme.shapes.small) },
            trailing = trailing,
        )
    }
}

private fun playLibraryHit(app: FantasticApp, entry: LibraryEntry, visibleItems: List<LibraryEntry>) {
    val songs = visibleItems.filter { it.hit.kind == "song" }
    val index = songs.indexOf(entry)
    if (index >= 0) app.player.playQueue(songs.map { asTrack(it.hit) }, index)
}


private fun playPlaylistFrom(app: FantasticApp, playlist: LibraryPlaylist, uid: String) {
    val songs = playlist.tracks.filter { it.hit.kind == "song" }
    val selected = songs.indexOfFirst { it.uid == uid }
    if (selected >= 0) app.player.playQueue(songs.map { asTrack(it.hit) }, selected)
}

private fun asTrack(hit: CatalogHit): Track {
    val existing = hit.track?.takeIf { it.source == hit.source && it.id == hit.id }
    if (existing != null) {
        val country = if (existing.source == Source.Apple && existing.country.normalizedAppleCountry() == null)
            hit.country.normalizedAppleCountry() ?: existing.country else existing.country
        val rating = existing.contentRating ?: hit.contentRating
        return if (country == existing.country && rating == existing.contentRating) existing
        else existing.copy(country = country, contentRating = rating)
    }
    return Track(hit.id, hit.source, hit.title, hit.subtitle, "", hit.artwork, 0,
        contentRating = hit.contentRating,
        country = if (hit.source == Source.Apple) hit.country.normalizedAppleCountry() else hit.country)
}

internal fun Source.librarySubtitle(subtitle: String, showSource: Boolean): String = when {
    !showSource -> subtitle
    subtitle.isBlank() -> libraryName()
    else -> AppText.get(R.string.library_source_subtitle, libraryName(), subtitle)
}

internal fun Source.libraryName(): String = AppText.get(when (this) {
    Source.Apple -> R.string.library_source_apple
    Source.Netease -> R.string.library_source_netease
    Source.QQ -> R.string.library_source_qq
})

private fun canMoveFolder(folders: Map<String, LibraryFolder>, id: String, target: String): Boolean {
    val seen = mutableSetOf<String>()
    var folder = folders[target]
    while (folder != null && seen.add(folder.id)) {
        if (folder.id == id) return false
        folder = folders[folder.parentId]
    }
    return true
}

private fun folderLabel(folders: Map<String, LibraryFolder>, folder: LibraryFolder): String {
    val path = mutableListOf(folder.name)
    val seen = mutableSetOf(folder.id)
    var ancestor = folders[folder.parentId]
    while (ancestor != null && seen.add(ancestor.id)) {
        path.add(ancestor.name)
        ancestor = folders[ancestor.parentId]
    }
    return path.asReversed().joinToString(" / ")
}

private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= maxBytes) { AppText.get(R.string.library_file_too_large) }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private const val MAX_IMPORT_BYTES = 32 * 1024 * 1024
