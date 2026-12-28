package io.github.kid141252010.fantastic.ui
import androidx.compose.ui.res.stringResource
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.semantics.Role
import io.github.kid141252010.fantastic.data.SongRelations
import io.github.kid141252010.fantastic.data.songRelations
import io.github.kid141252010.fantastic.data.resolveSongRelations
import io.github.kid141252010.fantastic.data.validCatalogId
import kotlinx.coroutines.ensureActive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.MusicLibrary
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.data.OnlineLibraryAction
import io.github.kid141252010.fantastic.data.libraryAlbumForSave
import io.github.kid141252010.fantastic.data.librarySongHit
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.isSongInAlbum
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.playback.validSongId
import io.github.kid141252010.fantastic.playback.OfflineDownload
import io.github.kid141252010.fantastic.playback.QueueInsertion
import io.github.kid141252010.fantastic.ui.theme.FontWeightRole
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.kid141252010.fantastic.ui.rememberAppleSourceIdentity

/** Collection actions follow the account for this item’s source. */
@Composable
internal fun MediaActionContent(
    hit: CatalogHit,
    library: MusicLibrary,
    tracks: List<Track>,
    nowPlaying: Boolean = false,
    hasLyrics: Boolean = false,
    shareText: String? = catalogShareText(hit),
    onPlay: (() -> Unit)? = null,
    onView: (() -> Unit)? = null,
    onQuality: (() -> Unit)? = null,
    pronunciation: Boolean = false,
    onPronunciation: (() -> Unit)? = null,
    translation: Boolean = false,
    onTranslation: (() -> Unit)? = null,
    agentNames: Boolean = false,
    onAgentNames: (() -> Unit)? = null,
    resolveTracks: (suspend () -> List<Track>)? = null,
    saveParentAlbum: (suspend () -> Unit)? = null,
    onOpenRelated: ((CatalogHit) -> Unit)? = null,
    downloadRecord: OfflineDownload? = null,
    onlinePlaylistId: String? = null,
    onOnlineChanged: (OnlineLibraryAction) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as FantasticApp
    val downloads by app.downloads.entries.collectAsStateWithLifecycle()
    val downloadSelection by app.downloads.selection.collectAsStateWithLifecycle()
    val playerState by app.player.state.collectAsStateWithLifecycle()
    val appleSourceIdentity = rememberAppleSourceIdentity(app, active = hit.source == Source.Apple)
    val appleRuntime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val downloadAllowed = remember(downloadSelection, hit.source) { app.downloads.canDownload(hit.source) }
    val localSources = rememberLocalLibrarySources(app)
    val localActions = hit.source in localSources
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val account = remember(app, hit.source, appleRuntime, providers) { app.onlineLibraryAdapter(hit.source).currentAccount() }
    val serverConfig by app.prefs.serverState.collectAsStateWithLifecycle()
    val requestServer = serverConfig
    val requestIdentity = if (hit.source == Source.Apple) appleSourceIdentity else requestServer to account
    fun requestIdentityCurrent(): Boolean = if (hit.source == Source.Apple)
        app.apple.originCacheKey() == appleSourceIdentity else app.prefs.serverState.value == requestServer &&
            app.onlineLibraryAdapter(hit.source).currentAccount() == account
    val scope = rememberCoroutineScope()
    var resolving by remember(requestIdentity) { mutableStateOf(false) }
    var actionError by remember(requestIdentity) { mutableStateOf<String?>(null) }
    val playable = tracks.isNotEmpty() || resolveTracks != null
    val singleTrack = if (hit.kind == "song") tracks.singleOrNull() else null
    fun selectedDownloadRecord(): OfflineDownload? = downloadRecord?.let { selected ->
        app.downloads.recordById(selected.fileId)?.takeIf { it.track.mediaId == singleTrack?.mediaId }
    }
    fun runAction(dismiss: Boolean = true, action: suspend () -> Unit) {
        if (resolving || !requestIdentityCurrent()) return
        resolving = true
        actionError = null
        scope.launch {
            try {
                if (!requestIdentityCurrent()) return@launch
                action()
                if (requestIdentityCurrent() && dismiss) onDismiss()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (requestIdentityCurrent()) actionError = error.message ?: AppText.get(R.string.library_action_load_song_error)
            } finally {
                if (requestIdentityCurrent()) resolving = false
            }
        }
    }
    fun withSongs(action: (List<Track>) -> Unit) = runAction {
        val songs = resolveTracks?.invoke() ?: tracks
        if (!requestIdentityCurrent()) return@runAction
        if (songs.isEmpty()) error(AppText.get(R.string.library_no_available_songs))
        action(songs)
    }
    fun insertSongs(insertion: QueueInsertion) {
        if (downloadRecord == null) withSongs { app.player.insertQueueItems(it, insertion) }
        else selectedDownloadRecord()?.takeIf { it.status == DownloadStatus.Ready }?.let { record ->
            app.player.insertDownloadedQueueItems(listOf(record), insertion)
            onDismiss()
        }
    }
    fun saveWholeAlbum(toggleFavorite: Boolean = false) {
        val capturedAlbum = if (hit.source == Source.Apple) hit.copy(
            country = hit.country.normalizedAppleCountry() ?: app.apple.catalogStorefront().normalizedAppleCountry(),
        ) else hit
        val resolver = resolveTracks
        runAction {
            require(capturedAlbum.source != Source.Apple || capturedAlbum.country != null) { AppText.get(R.string.library_missing_apple_country) }
            val songs = resolver?.invoke() ?: app.libraryAlbumForSave(capturedAlbum).tracks
            if (!requestIdentityCurrent()) return@runAction
            library.addAlbum(capturedAlbum, songs, toggleFavorite)
        }
    }
    val snapshot by library.snapshot.collectAsStateWithLifecycle()
    val saved = snapshot.items.firstOrNull { it.key.source == hit.source && it.key.kind == hit.kind && it.key.id == hit.id }
    val inLibrary = if (hit.source == Source.QQ && hit.kind == "song") saved?.qqSavedDirectly == true
        else saved != null || (hit.source != Source.QQ && hit.kind == "album" && snapshot.items.any { it.isSongInAlbum(hit.source, hit.id) })
    var confirmingAlbumRemoval by remember(hit.source, hit.kind, hit.id, localActions) { mutableStateOf(false) }
    val media = hit.kind in setOf("song", "album", "playlist", "music-video")
    val favoriteEntity = media || hit.kind == "artist"
    var playlists by remember(hit.source, hit.kind, hit.id, requestIdentity, localActions) { mutableStateOf(false) }
    var playlistSongs by remember(hit.source, hit.kind, hit.id, requestIdentity, localActions) { mutableStateOf<List<Track>>(emptyList()) }
    var showCredits by remember(hit.source, hit.kind, hit.id, requestIdentity) { mutableStateOf(false) }
    val storefront = rememberAppleCatalogStorefront(app)
    val collectionDownloads = if (hit.kind == "album" || hit.kind == "playlist")
        rememberCollectionDownloads(app, tracks, storefront) else null
    val relationSeed = remember(hit, tracks, onOpenRelated != null) {
        if (onOpenRelated == null || hit.kind != "song") null else
            (hit.track ?: tracks.singleOrNull())?.takeIf { it.source == hit.source && it.id == hit.id }?.let { song ->
                if (song.source == Source.Apple && song.country.normalizedAppleCountry() == null && hit.country.normalizedAppleCountry() != null)
                    song.copy(country = hit.country.normalizedAppleCountry()) else song
            }
    }
    val relationCountry = if (relationSeed?.source == Source.Apple)
        relationSeed.country.normalizedAppleCountry() ?: storefront.normalizedAppleCountry() else null
    val relationIdentity = remember(relationSeed, requestIdentity, relationCountry) { Any() }
    var relationActive by remember(relationIdentity) { mutableStateOf(true) }
    var relationResult by remember(relationIdentity) { mutableStateOf<SongRelations?>(null) }
    var relationIntent by remember(relationIdentity) { mutableStateOf<String?>(null) }
    var relationPending by remember(relationIdentity) { mutableStateOf<Any?>(null) }
    var relationError by remember(relationIdentity) { mutableStateOf<String?>(null) }
    var relationAttempt by remember(relationIdentity) { mutableStateOf(0) }
    val latestSeed by rememberUpdatedState(relationSeed)
    val latestRelated by rememberUpdatedState(onOpenRelated)
    val seedRelations = remember(relationSeed, relationCountry) { relationSeed?.songRelations(relationCountry) ?: SongRelations() }
    val relations = relationResult ?: seedRelations
    val canQueryRelations = relationSeed?.let { it.id.isNotBlank() && it.id != "0" && validCatalogId(it.source, "song", it.id) } == true
    fun relationContextCurrent(): Boolean = relationActive && !playlists && !showCredits && latestSeed == relationSeed &&
        latestRelated != null &&
        requestIdentityCurrent() &&
        (relationSeed?.source != Source.Apple ||
            (relationSeed.country.normalizedAppleCountry() ?: app.apple.catalogStorefront().normalizedAppleCountry()) == relationCountry)
    fun targetFor(result: SongRelations, intent: String): CatalogHit? = if (intent == "artist") result.artist else result.album
    fun openRelation(intent: String) {
        if (!relationContextCurrent()) return
        val target = targetFor(relations, intent)
        if (target != null) {
            relationPending = null
            latestRelated?.invoke(target)
        } else if (relationPending == null || relationIntent != intent) {
            relationIntent = intent
            if (relationResult == null && relationError == null && canQueryRelations) relationPending = Any()
        }
    }
    DisposableEffect(relationIdentity, playlists, showCredits) {
        relationActive = true
        onDispose { relationActive = false; relationPending = null }
    }
    LaunchedEffect(relationIdentity, relationPending, relationAttempt, playlists, showCredits) {
        val token = relationPending ?: return@LaunchedEffect
        val intent = relationIntent ?: return@LaunchedEffect
        val seed = relationSeed ?: return@LaunchedEffect
        if (!relationContextCurrent()) return@LaunchedEffect
        try {
            val result = app.resolveSongRelations(seed, relationCountry)
            ensureActive()
            if (!relationContextCurrent() || relationPending !== token || relationIntent != intent) return@LaunchedEffect
            relationResult = result
            relationPending = null
            targetFor(result, intent)?.let { latestRelated?.invoke(it) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            ensureActive()
            if (relationContextCurrent() && relationPending === token && relationIntent == intent) {
                relationPending = null
                relationError = failure.message ?: AppText.get(R.string.library_relation_read_error)
            }
        }
    }
    val albumLink: (() -> Unit)? = if (relationSeed != null && (relations.album != null || canQueryRelations)) ({ openRelation("album") }) else null
    val artistLink: (() -> Unit)? = if (relationSeed != null && (relations.artist != null || canQueryRelations)) ({ openRelation("artist") }) else null
    if (localActions && playlists) {
        BackHandler { playlists = false }
        SheetAction(stringResource(R.string.library_action_back_to, hit.title), onClick = { playlists = false })
        snapshot.playlists.forEach { playlist ->
            SheetAction(playlist.name, Icons.AutoMirrored.Outlined.PlaylistAdd, detail = stringResource(R.string.library_local_playlist_detail), onClick = {
                if (!app.canSaveLocally(hit.source)) return@SheetAction
                if (hit.kind == "song" || hit.kind == "music-video") library.addToPlaylist(playlist.id, hit)
                else playlistSongs.forEach { track -> library.addToPlaylist(playlist.id, SearchCatalog.trackHit(track)) }
                onDismiss()
            })
        }
        return
    }
    val palette = actionSheetColors()
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(hit.artwork, 80.dp, 5.dp)
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            RatedTitle(hit.title, hit.contentRating, modifier = if (albumLink != null) Modifier.clickable(role = Role.Button,
                onClickLabel = stringResource(R.string.library_a11y_open_album), onClick = albumLink) else Modifier, color = palette.label,
                style = LocalTextStyle.current.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold).withUserFontWeight(FontWeightRole.Title),
                maxLines = 1)
            if (hit.subtitle.isNotBlank()) Text(hit.subtitle, Modifier.padding(top = 4.dp).then(
                if (artistLink != null) Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.library_a11y_open_artist), onClick = artistLink) else Modifier),
                color = palette.secondary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (resolving) Text(stringResource(R.string.library_action_loading_songs), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = palette.secondary)
    actionError?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error) }
    when {
        relationPending != null -> Text(stringResource(R.string.library_action_loading_relations), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = palette.secondary)
        relationError != null -> {
            Text(stringResource(R.string.library_relation_error, relationError.orEmpty()), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = palette.secondary)
            TextButton(onClick = {
                if (relationContextCurrent() && relationIntent != null && relationPending == null) {
                    relationError = null; relationAttempt++; relationPending = Any()
                }
            }) { Text(stringResource(R.string.library_retry), color = palette.label) }
        }
        relationResult != null && relationIntent != null && targetFor(relations, relationIntent!!) == null ->
            Text(if (relationIntent == "artist") stringResource(R.string.library_no_related_artist) else stringResource(R.string.library_no_related_album),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = palette.secondary)
    }
    if (account != null) {
        val resourceKind = when (hit.kind) {
            "song" -> OnlineResourceKind.Song
            "album" -> OnlineResourceKind.Album
            "artist" -> OnlineResourceKind.Artist
            "playlist" -> OnlineResourceKind.Playlist
            else -> null
        }
        val cloudTracks = if (hit.kind == "song") listOf(hit.track ?: tracks.firstOrNull {
            it.source == hit.source && it.id == hit.id
        } ?: Track(hit.id, hit.source, hit.title, hit.subtitle, "", hit.artwork, 0, country = hit.country)) else tracks
        if (resourceKind != null) androidx.compose.runtime.key(account, hit.kind, hit.id) {
            OnlineLibraryResourceActions(app, account, resourceKind, hit.id, cloudTracks, resolveTracks, onChanged = onOnlineChanged)
            if (onlinePlaylistId != null && hit.kind == "song") OnlineLibraryResourceActions(
                app, account, OnlineResourceKind.Playlist, onlinePlaylistId, cloudTracks, trackRemovalOnly = true, onChanged = onOnlineChanged)
        }
        if (hit.kind == "song" || hit.kind in setOf("album", "playlist") && playable) {
            OnlineLibrarySongActions(app, account, cloudTracks, resolveTracks, playlistOnly = true)
        }
    }
    if (localActions && media) {
        if (!inLibrary || hit.kind == "album") SheetAction(
            if (!inLibrary) stringResource(R.string.library_add_to_library) else stringResource(R.string.library_update_library_album), Icons.Outlined.LibraryAdd,
            detail = stringResource(R.string.library_only_save_locally), onClick = if (resolving) null else ({
                when {
                    hit.kind == "album" -> saveWholeAlbum()
                    hit.kind == "song" -> runAction {
                        val song = app.librarySongHit(hit)
                        if (!requestIdentityCurrent()) return@runAction
                        library.add(song)
                        saveParentAlbum?.invoke()
                    }
                    else -> { library.add(hit); onDismiss() }
                }
            }))
        if (inLibrary) {
            SheetAction(stringResource(R.string.library_remove_from_library), Icons.Outlined.Delete, detail = stringResource(R.string.library_only_remove_local), destructive = true,
                onClick = if (resolving) null else ({
                    if (hit.kind == "album") confirmingAlbumRemoval = true
                    else { library.remove(hit); onDismiss() }
                }))
        }
        val canAdd = !snapshot.loading && snapshot.playlists.isNotEmpty() &&
            (hit.kind in setOf("song", "music-video") || playable)
        if (canAdd) SheetAction(
            stringResource(R.string.library_add_to_playlist), Icons.AutoMirrored.Outlined.PlaylistAdd,
            detail = stringResource(R.string.library_local_playlist_no_sync),
            onClick = if (resolving) null else ({
                relationPending = null
                if (hit.kind == "song" || hit.kind == "music-video") playlists = true
                else runAction(dismiss = false) {
                    val songs = resolveTracks?.invoke() ?: tracks
                    if (!requestIdentityCurrent()) return@runAction
                    if (songs.isEmpty()) error(AppText.get(R.string.library_no_available_songs))
                    playlistSongs = songs
                    playlists = true
                }
            }))
    }
    if (playable && hit.kind != "music-video") {
        val download = singleTrack?.let { track ->
            if (downloadRecord == null) app.downloads.preferred(downloads, track) else selectedDownloadRecord()
        }
        when (download?.status) {
            DownloadStatus.Ready -> SheetAction(stringResource(R.string.library_action_remove_download), Icons.Outlined.Delete, onClick = {
                app.downloads.remove(download.key); onDismiss()
            })
            DownloadStatus.Downloading, DownloadStatus.Queued -> SheetAction(stringResource(R.string.library_action_cancel_download), Icons.Outlined.Download, onClick = {
                app.downloads.cancel(download.key); onDismiss()
            })
            DownloadStatus.Failed, DownloadStatus.Cancelled -> SheetAction(stringResource(R.string.library_action_redownload), Icons.Outlined.Download,
                detail = if (app.downloads.canRetry(download)) null else stringResource(R.string.backend_apple_cache_source_mismatch),
                onClick = if (!app.downloads.canRetry(download)) null else ({ app.downloads.retry(download.key); onDismiss() }))
            null -> {
                if (downloadRecord == null && (collectionDownloads == null || resolveTracks != null || collectionDownloads.pendingCount > 0))
                    SheetAction(stringResource(R.string.library_action_download), Icons.Outlined.Download,
                        detail = if (downloadAllowed) null else stringResource(R.string.backend_apple_playback_source_invalid),
                        onClick = if (resolving || !downloadAllowed) null else ({ withSongs { app.downloads.enqueue(it) } }))
            }
        }
        if (!nowPlaying && playerState.canEditQueue) {
            SheetDivider()
            SheetAction(stringResource(R.string.library_action_play_next), Icons.AutoMirrored.Outlined.PlaylistPlay,
                onClick = if (resolving || downloadRecord != null && download?.status != DownloadStatus.Ready) null
                    else ({ insertSongs(QueueInsertion.PlayNext) }))
            if (playerState.canAddToQueueSection) SheetAction(stringResource(R.string.library_action_add_to_queue), Icons.AutoMirrored.Outlined.PlaylistAdd,
                onClick = if (resolving || downloadRecord != null && download?.status != DownloadStatus.Ready) null
                    else ({ insertSongs(QueueInsertion.AddToQueue) }))
        }
    }
    SheetDivider()
    SheetAction(stringResource(R.string.library_action_share_kind, catalogKindLabel(hit.kind)), Icons.Outlined.Share,
        detail = if (shareText == null) stringResource(R.string.library_share_link_unavailable) else null,
        onClick = shareText?.let { text -> {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
            }, null))
            onDismiss()
        } })
    if (hit.kind == "song") {
        if (hasLyrics) SheetAction(stringResource(R.string.library_action_share_lyrics), Icons.Outlined.Lyrics)
        val validId = hit.source.validSongId(hit.id)
        SheetAction(
            stringResource(R.string.library_action_song_credits),
            Icons.Outlined.Info,
            detail = if (validId) null else stringResource(R.string.library_song_id_missing),
            onClick = if (validId) ({ relationPending = null; showCredits = true }) else null,
        )
        if (onPronunciation != null) SheetAction(stringResource(if (pronunciation) R.string.library_action_hide_transliteration else R.string.library_action_show_transliteration), Icons.Outlined.RecordVoiceOver, onClick = onPronunciation)
        if (onTranslation != null) SheetAction(stringResource(if (translation) R.string.library_action_hide_translation else R.string.library_action_show_translation), Icons.Outlined.Translate, onClick = onTranslation)
        if (onAgentNames != null) SheetAction(stringResource(if (agentNames) R.string.player_hide_agent_names else R.string.player_show_agent_names), Icons.Outlined.Translate, onClick = onAgentNames)
        if (nowPlaying) SheetAction(stringResource(R.string.library_action_sleep_timer), Icons.Outlined.Timer, detail = stringResource(R.string.library_sleep_timer_unavailable))
    }
    if (localActions && favoriteEntity) {
        SheetDivider()
        SheetAction(stringResource(if (saved?.isFavorite == true) R.string.library_action_unfavorite else R.string.library_action_favorite),
            if (saved?.isFavorite == true) Icons.Outlined.Star else Icons.Outlined.StarBorder,
            detail = stringResource(R.string.library_only_local_library), onClick = if (resolving) null else ({
                when {
                    hit.kind == "album" && saved?.isFavorite != true -> saveWholeAlbum(toggleFavorite = true)
                    hit.kind == "song" && saved?.isFavorite != true -> runAction {
                        val song = app.librarySongHit(hit)
                        if (!requestIdentityCurrent()) return@runAction
                        library.toggleFavorite(song)
                        saveParentAlbum?.invoke()
                    }
                    hit.kind == "song" && saved?.isFavorite == true -> { library.toggleFavorite(saved.hit); onDismiss() }
                    else -> { library.toggleFavorite(hit); onDismiss() }
                }
            }))
    }
    if (onPlay != null || onView != null || onQuality != null || localActions && hit.kind == "artist") {
        SheetDivider()
        if (onPlay != null) SheetAction(stringResource(R.string.library_action_play), Icons.Outlined.PlayArrow,
            onClick = if (downloadRecord == null) onPlay
                else if (selectedDownloadRecord()?.status != DownloadStatus.Ready) null
                else ({ selectedDownloadRecord()?.takeIf { it.status == DownloadStatus.Ready }?.let { record ->
                    app.player.playDownloadedQueue(listOf(record), 0)
                    onDismiss()
                } }))
        if (onView != null) SheetAction(stringResource(R.string.library_action_view_details), Icons.Outlined.Info, onClick = onView)
        if (onQuality != null) SheetAction(stringResource(R.string.library_action_playback_quality), Icons.Outlined.GraphicEq,
            onClick = onQuality.takeIf { downloadRecord == null })
        if (localActions && hit.kind == "artist") SheetAction(stringResource(if (saved == null) R.string.library_action_add_artist_local else R.string.library_action_remove_artist_local),
            Icons.Outlined.LibraryMusic, onClick = { if (saved == null) library.add(hit) else library.remove(hit); onDismiss() })
    }
    if (showCredits) SongCreditsDialog(app, hit) { showCredits = false }
    if (confirmingAlbumRemoval) AlertDialog(
        onDismissRequest = { confirmingAlbumRemoval = false },
        title = { Text(stringResource(R.string.library_remove_from_library)) },
        text = { Text(stringResource(if (hit.source == Source.QQ) R.string.library_remove_qq_album_confirm
            else R.string.library_remove_album_confirm, hit.title)) },
        dismissButton = { TextButton(onClick = { confirmingAlbumRemoval = false }) { Text(stringResource(R.string.library_cancel)) } },
        confirmButton = {
            TextButton(onClick = {
                library.remove(hit)
                confirmingAlbumRemoval = false
                onDismiss()
            }) { Text(stringResource(R.string.library_remove_from_library), color = MaterialTheme.colorScheme.error) }
        },
    )
}

internal fun catalogKindLabel(kind: String): String = AppText.get(when (kind) {
    "song" -> R.string.library_kind_song
    "album" -> R.string.library_kind_album
    "artist" -> R.string.library_kind_artist
    "playlist" -> R.string.library_kind_playlist
    "music-video" -> R.string.library_kind_video
    "station" -> R.string.library_kind_station
    "post" -> R.string.library_kind_post
    else -> R.string.library_kind_content
})

internal fun catalogShareText(hit: CatalogHit): String {
    val id = Uri.encode(hit.id)
    val link = when (hit.source) {
        Source.Apple -> "https://music.apple.com/${hit.country.normalizedAppleCountry()?.let { "$it/" }.orEmpty()}${hit.kind}/$id"
        Source.QQ -> "https://y.qq.com/n/ryqq/${when (hit.kind) {
            "song" -> "songDetail"; "artist" -> "singer"; "music-video" -> "mv"; else -> hit.kind
        }}/$id"
        Source.Netease -> "https://music.163.com/${hit.kind}?id=$id"
    }
    val title = hit.subtitle.takeIf { it.isNotBlank() }?.let { AppText.get(R.string.library_source_subtitle, hit.title, it) } ?: hit.title
    return AppText.get(R.string.library_share_text, title, "", link)
}
