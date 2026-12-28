package io.github.kid141252010.fantastic.ui.library
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.kid141252010.fantastic.R

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.DownloadSort
import io.github.kid141252010.fantastic.data.LibraryPlaylist
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.validCatalogId
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.OfflineDownload
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.ui.RatedTitle
import io.github.kid141252010.fantastic.ui.AmCollectionHeader
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.AmSongRow
import io.github.kid141252010.fantastic.ui.AmSongRowStyle
import io.github.kid141252010.fantastic.ui.DownloadStatusMark
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.Md3EmptyState
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaRow
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.amListDivider
import io.github.kid141252010.fantastic.playback.QueueInsertion
import io.github.kid141252010.fantastic.ui.queueSwipeActions
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadedMusicScreen(
    app: FantasticApp,
    showLibrarySources: Boolean,
    backEnabled: Boolean,
    onBack: () -> Unit,
    onOpenCatalog: (CatalogHit) -> Unit,
) {
    val records by app.downloads.entries.collectAsStateWithLifecycle()
    val currentRecords by app.downloads.currentEntries.collectAsStateWithLifecycle()
    val downloadSelection by app.downloads.selection.collectAsStateWithLifecycle()
    val completed = remember(records) { records.filter { it.status == DownloadStatus.Ready } }
    val ready = remember(completed) { completed.sortedByDescending { it.completedAt } }
    val tasks = remember(records) { records.filter { it.status != DownloadStatus.Ready } }
    val snapshot by app.library.snapshot.collectAsStateWithLifecycle()
    val localLibrary = snapshot
    LaunchedEffect(localLibrary, ready.isNotEmpty()) {
        if (localLibrary.loading || ready.isEmpty()) return@LaunchedEffect
        app.downloads.fillReadyMetadata(sequence {
            for (entry in localLibrary.items) {
                when (entry.hit.kind) {
                    "song" -> entry.hit.track?.let { yield(it) }
                    "album" -> yieldAll(entry.albumTracks)
                }
            }
            for (album in localLibrary.albumMetadata) yieldAll(album.tracks)
            for (playlist in localLibrary.playlists) {
                for (member in playlist.tracks) member.hit.track?.let { yield(it) }
            }
        }.asIterable())
    }
    val player by app.player.state.collectAsStateWithLifecycle()
    val favoriteMediaIds = remember(snapshot.items) {
        snapshot.items.asSequence().filter { it.hit.kind == "song" && it.isFavorite }
            .map { trackFromLibraryHit(it.hit).mediaId }.toSet()
    }
    val albums = remember(ready) {
        val groups = LinkedHashMap<DownloadedGroupKey, MutableList<OfflineDownload>>()
        ready.forEach { record ->
            val track = record.track
            val id = track.albumId.takeIf { it.isNotBlank() && it != "0" && validCatalogId(track.source, "album", it) }
                ?: return@forEach
            val country = if (track.source == Source.Apple)
                track.country.normalizedAppleCountry() ?: app.prefs.storefront.normalizedAppleCountry() ?: return@forEach else null
            groups.getOrPut(DownloadedGroupKey(track.source, id, country)) { mutableListOf() }.add(record)
        }
        groups.map { (key, members) ->
            val first = members.first().track
            val albumArtist = members.firstNotNullOfOrNull { it.track.albumArtist.takeIf(String::isNotBlank) }
            DownloadedAlbum(key.source, key.id, key.country, first.album.ifBlank { key.id }, albumArtist ?: first.artist,
                first.artwork(500), members)
        }
    }
    val artists = remember(ready) {
        val groups = LinkedHashMap<DownloadedGroupKey, MutableList<OfflineDownload>>()
        ready.forEach { record ->
            val track = record.track
            val id = track.artistId.takeIf { it.isNotBlank() && it != "0" && validCatalogId(track.source, "artist", it) }
                ?: return@forEach
            val country = if (track.source == Source.Apple)
                track.country.normalizedAppleCountry() ?: app.prefs.storefront.normalizedAppleCountry() ?: return@forEach else null
            groups.getOrPut(DownloadedGroupKey(track.source, id, country)) { mutableListOf() }.add(record)
        }
        groups.map { (key, members) ->
            val first = members.first().track
            DownloadedArtist(key.source, key.id, key.country, first.artist.ifBlank { key.id }, first.artistArtwork(500), members.toList())
        }
    }
    val readyByMediaId = remember(currentRecords) {
        currentRecords.filter { it.status == DownloadStatus.Ready }.associateBy { it.track.mediaId }
    }
    val playlists = remember(snapshot.playlists, readyByMediaId) {
        snapshot.playlists.mapNotNull { playlist ->
            val members = playlist.tracks.mapNotNull { member ->
                if (member.hit.kind != "song") return@mapNotNull null
                val track = trackFromLibraryHit(member.hit)
                val record = readyByMediaId[track.mediaId] ?: return@mapNotNull null
                DownloadedPlaylistMember(member.uid, record)
            }
            if (members.isEmpty()) null else {
                val allReady = playlist.tracks.asSequence().filter { it.hit.kind == "song" }.all { member ->
                    val track = trackFromLibraryHit(member.hit)
                    readyByMediaId[track.mediaId] != null
                }
                DownloadedPlaylist(playlist, members, allReady)
            }
        }.sortedByDescending { it.latestDownloadAt }
    }
    var page by rememberSaveable { mutableStateOf(DownloadPage.Home.name) }
    val sortable = page == DownloadPage.Songs.name || page == DownloadPage.Albums.name ||
        page == DownloadPage.Artists.name || page == DownloadPage.Artist.name
    var sort by remember(page) { mutableStateOf(if (sortable) app.prefs.downloadSort(page) else DownloadSort.Added) }
    var selectedSource by rememberSaveable { mutableStateOf("") }
    var selectedId by rememberSaveable { mutableStateOf("") }
    var selectedCountry by rememberSaveable { mutableStateOf("") }
    var selectedPlaylistId by rememberSaveable { mutableStateOf("") }
    val stateHolder = rememberSaveableStateHolder()
    var menuFileId by rememberSaveable { mutableStateOf<String?>(null) }
    val menuRecord = records.firstOrNull { it.fileId == menuFileId && it.status == DownloadStatus.Ready }
    val latestBackEnabled by rememberUpdatedState(backEnabled)
    val latestOnOpenCatalog by rememberUpdatedState(onOpenCatalog)
    LaunchedEffect(menuFileId, menuRecord) { if (menuRecord == null) menuFileId = null }
    val selectedAlbum = albums.firstOrNull {
        it.source.name == selectedSource && it.id == selectedId && it.country.orEmpty() == selectedCountry
    }
    val selectedArtist = artists.firstOrNull {
        it.source.name == selectedSource && it.id == selectedId && it.country.orEmpty() == selectedCountry
    }
    val selectedPlaylist = playlists.firstOrNull { it.playlist.id == selectedPlaylistId }
    LaunchedEffect(page, selectedAlbum, selectedArtist, selectedPlaylist) {
        when {
            page == DownloadPage.Album.name && selectedAlbum == null -> page = DownloadPage.Albums.name
            page == DownloadPage.Artist.name && selectedArtist == null -> page = DownloadPage.Artists.name
            page == DownloadPage.Playlist.name && selectedPlaylist == null -> page = DownloadPage.Playlists.name
        }
    }
    val hasActiveTasks = tasks.any { it.status == DownloadStatus.Queued || it.status == DownloadStatus.Downloading }
    val taskTitle = stringResource(if (hasActiveTasks) R.string.library_download_active else R.string.library_download_tasks)
    fun handleBack() {
        if (menuFileId != null) {
            menuFileId = null
            return
        }
        page = when (page) {
            DownloadPage.Home.name -> { onBack(); return }
            DownloadPage.Songs.name, DownloadPage.Albums.name, DownloadPage.Artists.name,
            DownloadPage.Playlists.name, DownloadPage.Tasks.name -> DownloadPage.Home.name
            DownloadPage.Album.name -> DownloadPage.Albums.name
            DownloadPage.Artist.name -> DownloadPage.Artists.name
            DownloadPage.Playlist.name -> DownloadPage.Playlists.name
            else -> DownloadPage.Home.name
        }
    }
    BackHandler(enabled = backEnabled, onBack = ::handleBack)
    val albumCategory = remember(albums) { albums }
    val artistCategory = remember(artists) { artists }
    val playlistCategory = remember(playlists) { playlists }
    val categories = remember(albumCategory, artistCategory, playlistCategory) {
        buildList {
            if (playlistCategory.isNotEmpty()) add(LibraryCategory.Playlists)
            if (artistCategory.isNotEmpty()) add(LibraryCategory.Artists)
            if (albumCategory.isNotEmpty()) add(LibraryCategory.Albums)
            add(LibraryCategory.Songs)
        }
    }
    val pageTitle = when (page) {
        DownloadPage.Home.name -> stringResource(R.string.library_category_downloads)
        DownloadPage.Songs.name -> stringResource(R.string.library_category_songs)
        DownloadPage.Albums.name -> stringResource(R.string.library_category_albums)
        DownloadPage.Artists.name -> stringResource(R.string.library_category_artists)
        DownloadPage.Playlists.name -> stringResource(R.string.library_category_playlists)
        DownloadPage.Tasks.name -> taskTitle
        DownloadPage.Album.name -> selectedAlbum?.title ?: stringResource(R.string.library_category_albums)
        DownloadPage.Artist.name -> selectedArtist?.title ?: stringResource(R.string.library_category_artists)
        DownloadPage.Playlist.name -> selectedPlaylist?.playlist?.name ?: stringResource(R.string.library_category_playlists)
        else -> stringResource(R.string.library_category_downloads)
    }
    val routeKey = when (page) {
        DownloadPage.Album.name -> "download-album:$selectedSource:$selectedId:$selectedCountry"
        DownloadPage.Artist.name -> "download-artist:$selectedSource:$selectedId:$selectedCountry"
        DownloadPage.Playlist.name -> "download-playlist:$selectedPlaylistId"
        else -> "download:$page"
    }
    val horizontalPadding = if (LocalConfiguration.current.screenWidthDp < 360) 16.dp else io.github.kid141252010.fantastic.ui.Dimens.Page
    Scaffold(
        containerColor = amPageBackground(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(title = {
                RatedTitle(pageTitle, if (page == DownloadPage.Album.name) selectedAlbum?.contentRating else null, maxLines = 1)
            }, navigationIcon = { Md3BackButton(::handleBack) },
                actions = {
                    if (sortable) DownloadSortMenu(sort) {
                        sort = it
                        app.prefs.setDownloadSort(page, it)
                    }
                },
                windowInsets = WindowInsets(0, 0, 0, 0),
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = amPageBackground()))
        },
    ) { inner ->
        stateHolder.SaveableStateProvider(routeKey) {
            val body = Modifier.fillMaxSize().background(amPageBackground()).padding(top = inner.calculateTopPadding())
            when (page) {
                DownloadPage.Home.name -> LibraryCoverGrid(body, topPadding = 8.dp, horizontalPadding = horizontalPadding) {
                    item(key = "download-categories", span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            categories.forEach { category ->
                                LibraryCategoryRow(category) {
                                    page = when (category) {
                                        LibraryCategory.Songs -> DownloadPage.Songs.name
                                        LibraryCategory.Albums -> DownloadPage.Albums.name
                                        LibraryCategory.Artists -> DownloadPage.Artists.name
                                        LibraryCategory.Playlists -> DownloadPage.Playlists.name
                                        else -> DownloadPage.Songs.name
                                    }
                                }
                            }
                            if (tasks.isNotEmpty()) LibraryCategoryRow(taskTitle, LibraryCategory.Downloads.icon) {
                                page = DownloadPage.Tasks.name
                            }
                        }
                    }
                    if (snapshot.persistenceError) item(key = "library-persistence-error", span = { GridItemSpan(maxLineSpan) }) {
                        Text(stringResource(R.string.library_persistence_error), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (albums.isNotEmpty()) item(key = "downloaded-albums-title", span = { GridItemSpan(maxLineSpan) }) {
                        Text(stringResource(R.string.library_downloaded_albums), Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
                            color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
                    }
                    items(albums, key = { it.stableKey }) { album ->
                        LibraryCoverCard(
                            title = album.title,
                            contentRating = album.contentRating,
                            subtitle = album.source.librarySubtitle(album.artist, showLibrarySources),
                            artwork = album.artwork,
                            icon = LibraryCategory.Albums.icon,
                            onClick = {
                                selectedSource = album.source.name
                                selectedId = album.id
                                selectedCountry = album.country.orEmpty()
                                page = DownloadPage.Album.name
                            },
                        )
                    }
                }
                DownloadPage.Albums.name -> {
                    val grid = key(sort) { rememberLazyGridState() }
                    DownloadBrowser(body, albums, sort, DownloadedAlbum::title, DownloadedAlbum::artist,
                        { grid.requestScrollToItem(it) }) { modifier, order ->
                        LibraryCoverGrid(modifier, state = grid) {
                            if (albums.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                                Md3EmptyState(stringResource(R.string.library_empty_downloaded_albums),
                                    stringResource(R.string.library_empty_downloaded_albums_detail), icon = LibraryCategory.Albums.icon)
                            }
                            fun covers(start: Int, count: Int) {
                                items(count, key = { order.items[start + it].stableKey }) { offset ->
                                    val album = order.items[start + offset]
                                    LibraryCoverCard(album.title, album.source.librarySubtitle(album.artist, showLibrarySources),
                                        album.artwork, LibraryCategory.Albums.icon, contentRating = album.contentRating) {
                                        selectedSource = album.source.name
                                        selectedId = album.id
                                        selectedCountry = album.country.orEmpty()
                                        page = DownloadPage.Album.name
                                    }
                                }
                            }
                            if (order.sections.isEmpty()) covers(0, order.items.size)
                            for (section in order.sections) {
                                item("section:${section.label}", span = { GridItemSpan(maxLineSpan) }) { DownloadHeading(section.label) }
                                covers(section.start, section.count)
                            }
                        }
                    }
                }
                DownloadPage.Artists.name -> DownloadList(body, artists, sort, DownloadedArtist::title, DownloadedArtist::title) { order ->
                    if (artists.isEmpty()) item(key = "empty") { Md3EmptyState(stringResource(R.string.library_empty_downloaded_artists), stringResource(R.string.library_empty_downloaded_artists_detail), icon = LibraryCategory.Artists.icon) }
                    downloadRows(order, { _, artist -> artist.stableKey }) { _, artist ->
                        Md3MediaRow(
                            title = artist.title,
                            subtitle = artist.source.librarySubtitle(pluralStringResource(R.plurals.library_count_downloaded_songs, artist.records.size, artist.records.size), showLibrarySources),
                            leading = { Md3MediaArtwork(artist.artwork, Modifier.size(48.dp), shape = androidx.compose.foundation.shape.CircleShape) },
                            onClick = {
                                selectedSource = artist.source.name
                                selectedId = artist.id
                                selectedCountry = artist.country.orEmpty()
                                page = DownloadPage.Artist.name
                            },
                        )
                    }
                }
                DownloadPage.Playlists.name -> LazyColumn(body, contentPadding = PaddingValues(
                    bottom = LocalBarsPadding.current.calculateBottomPadding() + 16.dp,
                )) {
                    if (playlists.isEmpty()) item(key = "empty") { Md3EmptyState(stringResource(R.string.library_empty_downloaded_playlists), stringResource(R.string.library_empty_downloaded_playlists_detail), icon = LibraryCategory.Playlists.icon) }
                    items(playlists, key = { it.playlist.id }) { downloadedPlaylist ->
                        Md3MediaRow(
                            title = downloadedPlaylist.playlist.name,
                            subtitle = pluralStringResource(R.plurals.library_count_downloaded_songs, downloadedPlaylist.members.size, downloadedPlaylist.members.size),
                            leading = { Md3MediaArtwork(downloadedPlaylist.playlist.coverUrl(), Modifier.size(48.dp), icon = LibraryCategory.Playlists.icon) },
                            onClick = {
                                selectedPlaylistId = downloadedPlaylist.playlist.id
                                page = DownloadPage.Playlist.name
                            },
                        )
                    }
                }
                DownloadPage.Tasks.name -> LazyColumn(body, contentPadding = PaddingValues(
                    bottom = LocalBarsPadding.current.calculateBottomPadding() + 16.dp,
                )) {
                    if (tasks.isEmpty()) item(key = "empty") { Md3EmptyState(stringResource(R.string.library_empty_download_tasks), stringResource(R.string.library_empty_download_tasks_detail)) }
                    items(tasks, key = { it.key }) { record ->
                        val source = record.track.source.libraryName()
                        val state = when (record.status) {
                            DownloadStatus.Queued -> stringResource(R.string.library_status_queued)
                            DownloadStatus.Downloading -> if (record.percent != null) stringResource(R.string.library_download_percent, record.percent) else record.status.label
                            DownloadStatus.Ready -> record.status.label
                            DownloadStatus.Failed -> record.error ?: record.status.label
                            DownloadStatus.Cancelled -> record.status.label
                        }
                        Md3MediaRow(
                            title = record.track.title,
                            contentRating = record.track.contentRating,
                            subtitle = listOf(source, record.track.artist, state).filter { it.isNotBlank() }.joinToString(" · "),
                            leading = { Md3MediaArtwork(record.track.artwork(120), Modifier.size(48.dp)) },
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    when (record.status) {
                                        DownloadStatus.Queued, DownloadStatus.Downloading -> IconButton(onClick = { app.downloads.cancel(record.key) }) {
                                            Icon(Icons.Rounded.Close, stringResource(R.string.library_a11y_cancel_download))
                                        }
                                        DownloadStatus.Failed, DownloadStatus.Cancelled -> {
                                            IconButton(onClick = { app.downloads.retry(record.key) },
                                                enabled = remember(record, downloadSelection) { app.downloads.canRetry(record) }) {
                                                Icon(Icons.Rounded.Refresh, stringResource(R.string.library_a11y_retry_download))
                                            }
                                            IconButton(onClick = { app.downloads.remove(record.key) }) { Icon(Icons.Rounded.Delete, stringResource(R.string.library_a11y_remove_record)) }
                                        }
                                        DownloadStatus.Ready -> Unit
                                    }
                                }
                            },
                        )
                    }
                }
                else -> {
                    val playlistMembers = if (page == DownloadPage.Playlist.name) selectedPlaylist?.members else null
                    val collectionRecords = when (page) {
                        DownloadPage.Album.name -> selectedAlbum?.records.orEmpty()
                        DownloadPage.Artist.name -> selectedArtist?.records.orEmpty()
                        DownloadPage.Playlist.name -> remember(playlistMembers) { playlistMembers?.map { it.record }.orEmpty() }
                        else -> ready
                    }
                    val recordsForPage = remember(page, collectionRecords) {
                        if (page == DownloadPage.Album.name) {
                            val order = orderLibraryAlbumTracks(collectionRecords.map { it.track }, emptyList())
                                .mapIndexed { index, track -> track.mediaId to index }.toMap()
                            collectionRecords.sortedBy { order[it.track.mediaId] ?: Int.MAX_VALUE }
                        } else collectionRecords
                    }
                    val hasMultipleDiscs = remember(recordsForPage) { recordsForPage.any { it.track.discNumber > 1 } }
                    DownloadList(body, recordsForPage, sort, { it.track.title }, { it.track.artist },
                        headerCount = if (page == DownloadPage.Artist.name) 1 else 0) { order ->
                        val orderedRecords = order.items
                        when (page) {
                            DownloadPage.Songs.name -> if (ready.isEmpty()) item(key = "empty") {
                                Md3EmptyState(stringResource(R.string.library_empty_no_downloaded_songs), stringResource(R.string.library_empty_no_downloaded_songs_detail), icon = LibraryCategory.Songs.icon)
                            }
                            DownloadPage.Album.name -> item(key = "collection-header") {
                                val album = selectedAlbum
                                if (album != null) AmCollectionHeader(
                                    artworkUrl = album.artwork,
                                    title = album.title,
                                    contentRating = album.contentRating,
                                    subtitle = album.artist,
                                    subtitleSource = if (showLibrarySources) album.source.libraryName() else "",
                                    caption = pluralStringResource(R.plurals.library_count_downloaded_songs, album.records.size, album.records.size),
                                    description = "",
                                    busy = false,
                                    onPlay = { if (orderedRecords.isNotEmpty()) app.player.playDownloadedQueue(orderedRecords, 0) },
                                    onShuffle = { if (orderedRecords.isNotEmpty()) app.player.playDownloadedQueue(orderedRecords, 0, shuffle = true) },
                                )
                            }
                            DownloadPage.Artist.name -> item(key = "collection-header") {
                                val artist = selectedArtist
                                if (artist != null) AmCollectionHeader(
                                    artworkUrl = artist.artwork,
                                    title = artist.title,
                                    subtitle = "",
                                    subtitleSource = if (showLibrarySources) artist.source.libraryName() else "",
                                    caption = pluralStringResource(R.plurals.library_count_downloaded_songs, artist.records.size, artist.records.size),
                                    description = "",
                                    busy = false,
                                    onPlay = { if (orderedRecords.isNotEmpty()) app.player.playDownloadedQueue(orderedRecords, 0) },
                                    onShuffle = { if (orderedRecords.isNotEmpty()) app.player.playDownloadedQueue(orderedRecords, 0, shuffle = true) },
                                )
                            }
                            DownloadPage.Playlist.name -> item(key = "collection-header") {
                                val downloadedPlaylist = selectedPlaylist
                                if (downloadedPlaylist != null) AmCollectionHeader(
                                    artworkUrl = downloadedPlaylist.playlist.coverUrl(),
                                    title = downloadedPlaylist.playlist.name,
                                    subtitle = "",
                                    caption = pluralStringResource(R.plurals.library_count_downloaded_songs, downloadedPlaylist.members.size, downloadedPlaylist.members.size),
                                    description = downloadedPlaylist.playlist.description,
                                    busy = false,
                                    onPlay = { if (orderedRecords.isNotEmpty()) app.player.playDownloadedQueue(orderedRecords, 0) },
                                    onShuffle = { if (orderedRecords.isNotEmpty()) app.player.playDownloadedQueue(orderedRecords, 0, shuffle = true) },
                                    actionReady = downloadedPlaylist.allReady,
                                )
                            }
                        }
                        if (orderedRecords.isEmpty() && page != DownloadPage.Songs.name) item(key = "empty") {
                            Md3EmptyState(stringResource(R.string.library_empty_downloaded_songs), stringResource(R.string.library_empty_downloaded_songs_detail))
                        }
                        downloadRows(order, { index, record ->
                            playlistMembers?.get(index)?.uid ?: record.fileId
                        }) { index, record ->
                            val number = record.track.trackNumber.takeIf { it > 0 }?.let {
                                if (hasMultipleDiscs && record.track.discNumber > 0) "${record.track.discNumber}-$it" else it.toString()
                            }
                            DownloadedTrackRow(
                                record = record,
                                style = when (page) {
                                    DownloadPage.Album.name -> AmSongRowStyle.AlbumNumbered
                                    DownloadPage.Songs.name -> AmSongRowStyle.Library
                                    else -> AmSongRowStyle.Collection
                                },
                                showLibrarySources = showLibrarySources,
                                favorite = record.track.mediaId in favoriteMediaIds,
                                playing = player.mediaId == record.track.mediaId,
                                queueSwipeActions = queueSwipeActions(player.canEditQueue, player.canAddToQueueSection),
                                onQueueSwipe = { insertion -> app.player.insertDownloadedQueueItems(listOf(record), insertion) },
                                onClick = { app.player.playDownloadedQueue(orderedRecords, index) },
                                onMore = { menuFileId = record.fileId },
                                trackNumber = number,
                            )
                        }
                    }
                }
            }
        }
    }
    menuRecord?.let { record -> key(record.fileId) {
        val song = record.track
        val hit = SearchCatalog.trackHit(song).let { original ->
            if (song.source == Source.Apple && song.country.normalizedAppleCountry() == null)
                original.copy(country = app.prefs.storefront.normalizedAppleCountry()) else original
        }
        fun openFromRecord(target: CatalogHit) {
            val current = app.downloads.entries.value.firstOrNull { it.fileId == record.fileId && it.status == DownloadStatus.Ready }
            if (menuFileId == record.fileId && current?.track == song && latestBackEnabled) {
                menuFileId = null
                latestOnOpenCatalog(target)
            }
        }
        GlassSheet(hit.title, onDismissRequest = { menuFileId = null }, showHeader = false) {
            MediaActionContent(hit, app.library, listOf(song), downloadRecord = record,
                onView = { openFromRecord(hit) }, onOpenRelated = ::openFromRecord,
                onDismiss = { menuFileId = null })
        }
    } }
}

@Composable
private fun DownloadedTrackRow(
    record: OfflineDownload,
    style: AmSongRowStyle,
    showLibrarySources: Boolean,
    favorite: Boolean,
    playing: Boolean,
    queueSwipeActions: List<QueueInsertion>,
    onQueueSwipe: (QueueInsertion) -> Unit,
    onClick: () -> Unit,
    onMore: () -> Unit,
    trackNumber: String?,
) {
    val track = record.track
    val numbered = style == AmSongRowStyle.AlbumNumbered
    AmSongRow(
        title = track.title,
        contentRating = track.contentRating,
        subtitle = track.source.librarySubtitle(track.artist, showLibrarySources),
        style = style,
        artworkUrl = if (numbered) null else track.artwork(120),
        trackNumber = trackNumber,
        favorite = favorite,
        playing = playing,
        modifier = Modifier.amListDivider(style, enabled = numbered),
        showDivider = !numbered,
        onClick = onClick,
        queueSwipeActions = queueSwipeActions,
        onQueueSwipe = onQueueSwipe,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DownloadStatusMark(record.status)
                AmSongMoreButton(onClick = onMore)
            }
        },
    )
}

private enum class DownloadPage { Home, Songs, Albums, Artists, Playlists, Album, Artist, Playlist, Tasks }

private data class DownloadedGroupKey(val source: Source, val id: String, val country: String?)

private data class DownloadedAlbum(
    val source: Source,
    val id: String,
    val country: String?,
    val title: String,
    val artist: String,
    val artwork: String?,
    val records: List<OfflineDownload>,
) {
    val contentRating = records.firstNotNullOfOrNull { it.track.albumContentRating }
    val stableKey: String get() = "${source.name}:$id:${country.orEmpty()}"
}

private data class DownloadedArtist(
    val source: Source,
    val id: String,
    val country: String?,
    val title: String,
    val artwork: String?,
    val records: List<OfflineDownload>,
) {
    val stableKey: String get() = "${source.name}:$id:${country.orEmpty()}"
}

private data class DownloadedPlaylistMember(val uid: String, val record: OfflineDownload)

private data class DownloadedPlaylist(
    val playlist: LibraryPlaylist,
    val members: List<DownloadedPlaylistMember>,
    val allReady: Boolean,
) {
    val latestDownloadAt = members.maxOf { it.record.completedAt }
}

private fun trackFromLibraryHit(hit: CatalogHit): Track {
    val track = hit.track?.takeIf { it.source == hit.source && it.id == hit.id }
    return if (track != null) track.copy(country = track.country ?: hit.country)
    else Track(hit.id, hit.source, hit.title, hit.subtitle, "", hit.artwork, 0, country = hit.country, contentRating = hit.contentRating)
}
