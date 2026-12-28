package io.github.kid141252010.fantastic.ui.library
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import androidx.compose.foundation.background

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.LibraryEntry
import io.github.kid141252010.fantastic.data.LibraryAlbumMetadata
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.libraryAlbumMetadata
import io.github.kid141252010.fantastic.data.librarySongHit
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.albumMetadataRevision
import io.github.kid141252010.fantastic.data.matchesAlbum
import io.github.kid141252010.fantastic.data.LibraryKey
import io.github.kid141252010.fantastic.data.libraryAlbumArtists
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.DownloadStatusMark
import io.github.kid141252010.fantastic.ui.rememberCollectionDownloads
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.Md3EmptyState
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaRow
import io.github.kid141252010.fantastic.ui.queueSwipeActions
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight
import io.github.kid141252010.fantastic.ui.AmCollectionHeader
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.AmSongRow
import io.github.kid141252010.fantastic.ui.AmSongRowStyle
import io.github.kid141252010.fantastic.ui.amListDivider
import io.github.kid141252010.fantastic.ui.CollectionDownloads
import io.github.kid141252010.fantastic.ui.CollectionDownloadRemoval
import io.github.kid141252010.fantastic.ui.CollectionDownloadRemovalDialog
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.rememberAppleSourceIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryAlbumScreen(
    app: FantasticApp,
    albumEntry: LibraryEntry,
    savedTracks: List<Track>,
    showLibrarySources: Boolean,
    backEnabled: Boolean,
    onBack: () -> Unit,
    onOpenCatalog: (CatalogHit) -> Unit,
    onOpenArtist: (CatalogHit) -> Unit,
) {
    val album = albumEntry.hit
    val server = app.prefs.baseUrl
    val appleSourceIdentity = rememberAppleSourceIdentity(app, active = album.source == Source.Apple)
    val requestIdentity = if (album.source == Source.Apple) appleSourceIdentity else server
    fun requestIdentityCurrent(): Boolean = if (album.source == Source.Apple)
        app.apple.originCacheKey() == appleSourceIdentity else app.prefs.baseUrl == server
    val selectedStorefront = io.github.kid141252010.fantastic.ui.rememberAppleCatalogStorefront(app)
    val storefront = if (album.source == Source.Apple) album.country.normalizedAppleCountry() ?: selectedStorefront.normalizedAppleCountry() else null
    val snapshot by app.library.snapshot.collectAsStateWithLifecycle()
    val revision = snapshot.albumMetadataRevision(album.source, album.id)
    val cachedMetadata = snapshot.albumMetadata.firstOrNull { it.matchesAlbum(album.source, album.id, storefront) }
    var retry by rememberSaveable(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf(0) }
    var metadata by remember(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf(cachedMetadata) }
    var loadingMetadata by remember(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf(cachedMetadata == null) }
    var metadataError by remember(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf<Exception?>(null) }
    var artistOpenCommit by remember(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf<((CatalogHit) -> Unit)?>(null) }
    var artistOpenError by remember(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf<String?>(null) }
    var resolvedArtists by remember(album.source, album.id, requestIdentity, storefront, revision) { mutableStateOf<List<CatalogHit>?>(null) }
    val artistOpening = artistOpenCommit != null
    LaunchedEffect(album.source, album.id, requestIdentity, storefront, revision, retry) {
        metadataError = null
        app.library.updateSongMetadata(albumEntry.albumTracks.map(SearchCatalog::trackHit))
        loadingMetadata = true
        try {
            val loaded = app.libraryAlbumMetadata(album.source, album.id, storefront)
            if (!requestIdentityCurrent()) return@LaunchedEffect
            metadata = loaded
            if (album.source == Source.Apple) {
                loaded.country?.let { app.library.updateAppleCountry("album", album.id, it) }
                val savedIds = savedTracks.filter { it.source == Source.Apple && it.albumId == album.id }.mapTo(HashSet()) { it.id }
                loaded.tracks.filter { it.id in savedIds && it.albumId == album.id }.forEach { track ->
                    track.country?.let { app.library.updateAppleCountry("song", track.id, it) }
                }
            }
            val patches = app.library.snapshot.value.items.asSequence()
                .filter { it.hit.kind == "song" && it.hit.source == album.source }
                .mapNotNull { it.hit.track }
                .filter { it.albumId == album.id && (it.trackNumber <= 0 || (it.source != Source.Netease && it.discNumber <= 0)) }
                .toList().map { app.librarySongHit(SearchCatalog.trackHit(it), loaded) }
            if (requestIdentityCurrent()) app.library.updateSongMetadata(patches)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (requestIdentityCurrent()) metadataError = error
        } finally {
            if (requestIdentityCurrent()) loadingMetadata = false
        }
    }
    val displayTracks = remember(savedTracks, metadata?.tracks, albumEntry.albumTracks) {
        orderLibraryAlbumTracks(savedTracks, metadata?.tracks ?: albumEntry.albumTracks)
    }
    val player by app.player.state.collectAsStateWithLifecycle()
    val downloads = rememberCollectionDownloads(app, displayTracks, selectedStorefront)
    val favoriteItems = if (album.source == Source.QQ) {
        val projected by app.libraryDisplay.snapshot.collectAsStateWithLifecycle()
        projected.items
    } else snapshot.items
    val favoriteKeys = remember(favoriteItems) {
        favoriteItems.asSequence().filter { it.hit.kind == "song" && it.isFavorite }.map { it.key }.toSet()
    }
    val hasMultipleDiscs = remember(displayTracks) { displayTracks.any { it.discNumber > 1 } }
    var menuTrackId by remember(albumEntry.stableKey) { mutableStateOf<String?>(null) }
    var collectionMenuOpen by remember(albumEntry.stableKey) { mutableStateOf(false) }
    var collectionRemoval by remember(albumEntry.stableKey) { mutableStateOf<CollectionDownloadRemoval?>(null) }
    val menuTrack = displayTracks.firstOrNull { it.id == menuTrackId }
    val latestBackEnabled by rememberUpdatedState(backEnabled)
    val latestAlbum by rememberUpdatedState(album)
    val latestMenuTrackId by rememberUpdatedState(menuTrackId)
    val latestCollectionMenuOpen by rememberUpdatedState(collectionMenuOpen)
    val latestMenuTrack by rememberUpdatedState(menuTrack)
    val latestAlbumKey by rememberUpdatedState(albumEntry.stableKey)
    val latestOnOpenCatalog by rememberUpdatedState(onOpenCatalog)
    LaunchedEffect(album.source, album.id, requestIdentity, storefront, revision, artistOpenCommit, loadingMetadata, backEnabled, menuTrackId, collectionMenuOpen) {
        if (artistOpenCommit == null) return@LaunchedEffect
        if (!backEnabled || menuTrackId != null || collectionMenuOpen) {
            artistOpenCommit = null
            return@LaunchedEffect
        }
        if (loadingMetadata) return@LaunchedEffect
        try {
            val artists = resolvedArtists ?: metadata?.artists ?: app.libraryAlbumArtists(album.source, album.id, storefront)
            ensureActive()
            val currentAlbum = latestAlbum
            val currentCountry = if (currentAlbum.source == Source.Apple)
                currentAlbum.country.normalizedAppleCountry() ?: app.prefs.storefront.normalizedAppleCountry() else null
            if (!latestBackEnabled || latestMenuTrackId != null || latestCollectionMenuOpen || currentAlbum.source != album.source || currentAlbum.id != album.id ||
                !requestIdentityCurrent() || currentCountry != storefront ||
                app.library.snapshot.value.albumMetadataRevision(album.source, album.id) != revision) {
                artistOpenCommit = null
                return@LaunchedEffect
            }
            resolvedArtists = artists
            val target = artists.firstOrNull()
            val commit = artistOpenCommit
            artistOpenCommit = null
            if (target == null) artistOpenError = AppText.get(R.string.library_album_artist_missing) else commit?.invoke(target)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (requestIdentityCurrent()) {
                artistOpenCommit = null
                artistOpenError = AppText.get(R.string.library_album_artist_error, error.message.orEmpty())
            }
        }
    }
    val showCompleteAlbum = !loadingMetadata && metadataError == null && album.id.isNotBlank() && album.id != "0" &&
        metadata?.trackCount?.let { it > savedTracks.size } == true
    BackHandler(enabled = backEnabled && menuTrack == null && !collectionMenuOpen && collectionRemoval == null, onBack = onBack)
    Column(Modifier.fillMaxSize().background(amPageBackground())) {
        TopAppBar(title = { Text(stringResource(R.string.library_category_albums)) }, navigationIcon = { Md3BackButton(onBack) }, windowInsets = WindowInsets(0, 0, 0, 0),
            actions = {
                IconButton(enabled = backEnabled && !snapshot.loading, onClick = {
                    artistOpenCommit = null
                    collectionMenuOpen = true
                }) { Icon(Icons.Rounded.MoreHoriz, contentDescription = stringResource(R.string.library_action_more)) }
            },
            colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(containerColor = amPageBackground()))
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).background(amPageBackground()),
            contentPadding = PaddingValues(bottom = LocalBarsPadding.current.calculateBottomPadding() + 16.dp),
        ) {
            item("header") {
                val artistName = album.subtitle.ifBlank { metadata?.albumArtist.orEmpty() }
                val artistStatus = if (artistOpening) stringResource(R.string.library_album_artist_loading) else artistOpenError
                val allReady = downloads.tracks.isNotEmpty() && downloads.unavailableCount == 0 && downloads.readyCount == downloads.tracks.size
                val countCaption = stringResource(R.string.library_album_caption,
                    pluralStringResource(R.plurals.library_count_saved_songs, savedTracks.size, savedTracks.size),
                    pluralStringResource(R.plurals.library_count_downloaded_songs, downloads.readyCount, downloads.readyCount))
                AmCollectionHeader(
                    artworkUrl = album.artwork,
                    title = album.title,
                    contentRating = album.contentRating ?: displayTracks.firstNotNullOfOrNull { it.albumContentRating },
                    subtitle = artistName,
                    subtitleSource = if (showLibrarySources) album.source.libraryName() else "",
                    caption = if (album.source == Source.QQ && albumEntry.isFavorite)
                        "${stringResource(R.string.library_favorite_saved_accessibility)} · $countCaption" else countCaption,
                    description = artistStatus.orEmpty(),
                    busy = artistOpening,
                    onSubtitle = if (artistName.isNotBlank() && backEnabled && menuTrackId == null && !collectionMenuOpen) ({
                        artistOpenError = null
                        artistOpenCommit = onOpenArtist
                    }) else null,
                    onPlay = if (displayTracks.isNotEmpty()) ({ app.player.playQueue(displayTracks, 0) }) else null,
                    onShuffle = if (displayTracks.isNotEmpty()) ({ app.player.playQueue(displayTracks, 0, shuffle = true) }) else null,
                    onAction = if (downloads.tracks.isNotEmpty() && !allReady) ({ app.downloads.enqueue(downloads.tracks) }) else null,
                    actionLabel = stringResource(R.string.library_download_saved_tracks),
                    actionReady = allReady,
                    onActionReady = if (allReady) ({ collectionRemoval = downloads.removalRequest(album.title) }) else null,
                    readyActionLabel = stringResource(R.string.library_remove_all_downloads_accessibility),
                )
            }
            if (snapshot.persistenceError) item("library_persistence_error") {
                Text(stringResource(R.string.library_album_persistence_error), Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            if (savedTracks.isEmpty()) item("empty") { Md3EmptyState(stringResource(R.string.library_no_saved_tracks), "", icon = Icons.Rounded.Album) }
            itemsIndexed(displayTracks, key = { _, track -> track.mediaId }) { index, track ->
                val number = track.trackNumber.takeIf { it > 0 }?.let {
                    if (hasMultipleDiscs && track.discNumber > 0) "${track.discNumber}-$it" else it.toString()
                }
                AmSongRow(
                    title = track.title,
                    contentRating = track.contentRating,
                    subtitle = track.source.librarySubtitle(track.artist, showLibrarySources),
                    style = AmSongRowStyle.AlbumNumbered,
                    artworkUrl = null,
                    trackNumber = number,
                    favorite = LibraryKey(track.source, "song", track.id) in favoriteKeys,
                    playing = player.mediaId == track.mediaId,
                    modifier = Modifier.amListDivider(AmSongRowStyle.AlbumNumbered,
                        enabled = !showCompleteAlbum || index < displayTracks.lastIndex),
                    showDivider = false,
                    queueSwipeActions = queueSwipeActions(player.canEditQueue, player.canAddToQueueSection),
                    onQueueSwipe = { insertion -> app.player.insertQueueItems(listOf(track), insertion) },
                    onClick = { app.player.playQueue(displayTracks, index) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DownloadStatusMark(downloads.status(track))
                            AmSongMoreButton(onClick = { menuTrackId = track.id })
                        }
                    },
                )
            }
            when {
                loadingMetadata -> item("complete_album_loading") {
                    Text(stringResource(R.string.library_loading_complete_album), Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                metadataError != null -> item("complete_album_error") {
                    Column(Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp)) {
                        Text(stringResource(R.string.library_complete_album_error, metadataError?.message.orEmpty()), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { retry++ }) { Text(stringResource(R.string.library_retry)) }
                    }
                }
                metadata?.trackCount == null -> item("complete_album_unknown") {
                    Column(Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp)) {
                        Text(stringResource(R.string.library_album_track_count_unknown), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { retry++ }) { Text(stringResource(R.string.library_retry)) }
                    }
                }
                showCompleteAlbum -> item("show_complete_album") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page)) {
                        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                        Text(stringResource(R.string.library_show_complete_album), Modifier.fillMaxWidth().clickable { onOpenCatalog(album.copy(country = metadata?.country ?: album.country)) }.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal).withUserFontWeight())
                    }
                }
            }
        }
    }
    if (collectionMenuOpen) {
        val dismiss = { collectionMenuOpen = false }
        GlassSheet(album.title, onDismissRequest = dismiss, showHeader = false) {
            MediaActionContent(album, app.library, displayTracks,
                onPlay = if (displayTracks.isNotEmpty()) ({ dismiss(); app.player.playQueue(displayTracks, 0) }) else null,
                onView = { dismiss(); onOpenCatalog(album.copy(country = metadata?.country ?: album.country)) },
                onDismiss = dismiss)
        }
    }
    if (collectionRemoval != null) {
        val request = collectionRemoval!!
        CollectionDownloadRemovalDialog(request, onDismiss = { collectionRemoval = null }, onConfirm = {
            app.downloads.removeAll(request.records)
            collectionRemoval = null
        })
    }
    if (menuTrack != null) {
        val hit = SearchCatalog.trackHit(menuTrack)
        val dismiss = { menuTrackId = null }
        val menuAlbumKey = remember(menuTrack) { albumEntry.stableKey }
        GlassSheet(hit.title, onDismissRequest = dismiss, showHeader = false) {
            MediaActionContent(hit, app.library, listOf(menuTrack),
                onView = { dismiss(); onOpenCatalog(hit) },
                onOpenRelated = { related ->
                    if (menuTrackId == menuTrack.id && latestMenuTrack == menuTrack && latestAlbumKey == menuAlbumKey && latestBackEnabled) {
                        dismiss()
                        latestOnOpenCatalog(related)
                    }
                }, onDismiss = dismiss)
        }
    }
}
