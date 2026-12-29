package io.github.kid141252010.fantastic.ui.search
import io.github.kid141252010.fantastic.data.ContentRating
import io.github.kid141252010.fantastic.ui.RatedTitle

import android.text.Html
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import io.github.kid141252010.fantastic.data.providerRequest
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.alpha
import androidx.compose.runtime.derivedStateOf
import coil3.compose.AsyncImage
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.appendCatalogSubtitle
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleCatalogHttpException
import io.github.kid141252010.fantastic.data.AppleCatalogPage
import io.github.kid141252010.fantastic.data.AppleCatalogResource
import io.github.kid141252010.fantastic.data.AppleArtistArtwork
import io.github.kid141252010.fantastic.data.artistArtwork
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.LibraryAlbumMetadata
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.musicProvider
import io.github.kid141252010.fantastic.data.validCatalogId
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseAlbumList
import io.github.kid141252010.fantastic.data.NeteaseAlbum
import io.github.kid141252010.fantastic.data.NeteaseAlbumSummary
import io.github.kid141252010.fantastic.data.NeteaseArtistCredit
import io.github.kid141252010.fantastic.data.NeteaseArtistPage
import io.github.kid141252010.fantastic.data.NeteasePlaylistPage
import io.github.kid141252010.fantastic.data.NeteaseQuality
import io.github.kid141252010.fantastic.data.NeteaseSong
import io.github.kid141252010.fantastic.data.NeteaseSongInfo
import io.github.kid141252010.fantastic.data.NeteaseSongPage
import io.github.kid141252010.fantastic.data.NeteasePodcast
import io.github.kid141252010.fantastic.data.NeteasePodcastEpisode
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqSong
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.LibraryKey
import io.github.kid141252010.fantastic.data.catalogCountry
import io.github.kid141252010.fantastic.data.albumMetadataRevision
import io.github.kid141252010.fantastic.data.albumArtistHits
import io.github.kid141252010.fantastic.data.libraryTrackCount
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.CatalogRoute
import io.github.kid141252010.fantastic.data.catalogMessage
import io.github.kid141252010.fantastic.data.completeQqAlbumOrder
import io.github.kid141252010.fantastic.data.toTrack
import io.github.kid141252010.fantastic.data.toLibraryTracks
import io.github.kid141252010.fantastic.ui.rememberCollectionDownloads
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.Md3EmptyState
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaRow
import io.github.kid141252010.fantastic.ui.queueSwipeActions
import io.github.kid141252010.fantastic.ui.rememberAppleSourceIdentity
import io.github.kid141252010.fantastic.ui.Md3MediaSectionHeader
import io.github.kid141252010.fantastic.ui.formatTime
import io.github.kid141252010.fantastic.ui.AmCollectionHeader
import io.github.kid141252010.fantastic.ui.library.libraryName
import io.github.kid141252010.fantastic.ui.library.librarySubtitle
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.AmSongRow
import io.github.kid141252010.fantastic.ui.AmSongRowStyle
import io.github.kid141252010.fantastic.ui.amListDivider
import io.github.kid141252010.fantastic.ui.amLabelColor
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.amSecondaryLabelColor
import io.github.kid141252010.fantastic.ui.CollectionDownloads
import io.github.kid141252010.fantastic.ui.DownloadStatusMark
import io.github.kid141252010.fantastic.ui.player.PlayerMotionArtwork
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.playback.PlayerState
import io.github.kid141252010.fantastic.localization.AppText
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

/** Native catalogue details are stacked under the common mini-player and tabs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CatalogDetails(
    app: FantasticApp,
    source: Source,
    kind: String,
    id: String,
    country: String?,
    openRequest: Int,
    modifier: Modifier = Modifier,
    interactive: Boolean = true,
    onClose: () -> Unit,
) {
    val appleSourceIdentity = rememberAppleSourceIdentity(app)
    val catalogStorefront = io.github.kid141252010.fantastic.ui.rememberAppleCatalogStorefront(app)
    val account by app.appleRuntime.state.collectAsStateWithLifecycle()
    val accountScope = app.apple.accountRegionKey(account).takeIf { source == Source.Apple }
    val serverConfig by app.prefs.serverState.collectAsStateWithLifecycle()
    val providerAccounts by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val providerIdentity = remember(source, serverConfig, source.musicProvider?.let(providerAccounts::get)) {
        detailProviderIdentity(app, source)
    }
    val root = remember(source, kind, id, country, catalogStorefront, appleSourceIdentity.takeIf { source == Source.Apple }, providerIdentity) {
        DetailTarget(source, normalizedKind(kind), id,
            if (source == Source.Apple) country.normalizedAppleCountry() ?: catalogStorefront.normalizedAppleCountry() else null,
            appleSourceIdentity.takeIf { source == Source.Apple }, providerIdentity)
    }
    var history by remember(accountScope) { mutableStateOf(listOf(DetailDestination(root))) }
    var handledOpenRequest by remember { mutableStateOf(openRequest) }
    if (handledOpenRequest != openRequest) {
        handledOpenRequest = openRequest
        if (root != history.last().target) history = history + DetailDestination(root)
    }
    LaunchedEffect(appleSourceIdentity, catalogStorefront) {
        if (history.any { it.target.source == Source.Apple && it.target.sourceIdentity != appleSourceIdentity } ||
            source == Source.Apple && country.normalizedAppleCountry() == null && history.first().target != root) {
            history = listOf(DetailDestination(root))
        }
    }
    LaunchedEffect(serverConfig, providerAccounts) {
        history = history.map { destination ->
            val identity = detailProviderIdentity(app, destination.target.source)
            if (destination.target.providerIdentity == identity) destination
            else DetailDestination(destination.target.copy(providerIdentity = identity))
        }
    }
    val destination = history.last()
    val current = destination.target
    val currentSourceStale = if (current.source == Source.Apple) current.sourceIdentity != appleSourceIdentity
        else current.providerIdentity != detailProviderIdentity(app, current.source)
    fun currentSourceIdentity(): Boolean = if (current.source == Source.Apple) app.apple.originCacheKey() == current.sourceIdentity
        else current.providerIdentity == detailProviderIdentity(app, current.source)
    val player by app.player.state.collectAsStateWithLifecycle()
    val detailStates = rememberSaveableStateHolder()
    val changeSection: (String?) -> Unit = { section ->
        history = history.dropLast(1) + destination.copy(sectionKey = section)
    }
    var qualityTrack by remember(current, history.size) { mutableStateOf<Track?>(null) }
    var qualityExpanded by remember(current, history.size) { mutableStateOf(false) }
    var playbackError by remember(current, history.size) { mutableStateOf<String?>(null) }
    val moreActionState = remember(current, history.size) { mutableStateOf<(() -> Unit)?>(null) }
    val registerMore = remember(moreActionState) { { action: (() -> Unit)? -> moreActionState.value = action } }
    val play: (List<Track>, Int, String?) -> Unit = { tracks, index, quality ->
        if (index in tracks.indices && currentSourceIdentity()) {
            try {
                playbackError = null
                app.player.playQueue(tracks, index, quality)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                playbackError = AppText.get(R.string.catalog_playback_start_error)
            }
        }
    }
    val playOrdered: (List<Track>, Int, String?, Boolean) -> Unit = { tracks, index, quality, shuffle ->
        if (index in tracks.indices && currentSourceIdentity()) {
            try {
                playbackError = null
                app.player.playQueue(tracks, index, quality, shuffle)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                playbackError = AppText.get(R.string.catalog_playback_start_error)
            }
        }
    }
    val back: () -> Unit = {
        if (qualityExpanded) qualityExpanded = false
        else if (destination.sectionKey != null) changeSection(null)
        else if (history.size > 1) history = history.dropLast(1) else onClose()
    }
    BackHandler(enabled = interactive, onBack = back)
    Surface(modifier.then(if (!interactive) Modifier.clearAndSetSemantics {} else Modifier), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
            Column(Modifier.fillMaxSize().statusBarsPadding().nestedScroll(scrollBehavior.nestedScrollConnection)) {
                val appleCatalogPage = current.kind == "album" || current.kind == "artist"
                TopAppBar(
                    title = {
                        if (!appleCatalogPage) Text(kindLabel(current.kind), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    navigationIcon = { Md3BackButton(back) },
                    actions = {
                        IconButton(enabled = interactive && !currentSourceStale && moreActionState.value != null,
                            onClick = { if (interactive && !currentSourceStale) moreActionState.value?.invoke() }) {
                            Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.catalog_action_more, kindLabel(current.kind)))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = if (appleCatalogPage) amPageBackground() else MaterialTheme.colorScheme.surface,
                    ),
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    scrollBehavior = scrollBehavior,
                )
                val stateKey = current.providerIdentity?.let { identity ->
                    "${history.size}:${current.source}:${current.kind}:${current.id}:${identity.server.generation}:${identity.generation}"
                } ?: "${history.size}:$current"
                detailStates.SaveableStateProvider(stateKey) {
                    if (currentSourceStale) {
                        Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                    } else key(current, history.size) {
                        DetailBody(app, current, destination.state, play, playOrdered, playbackError, registerMore, player, interactive,
                            sectionKey = destination.sectionKey,
                            onSectionChange = changeSection,
                            onQualityOpen = { track -> qualityTrack = track; qualityExpanded = true },
                            navigate = { target ->
                                val scopedTarget = target.copy(sourceIdentity = appleSourceIdentity.takeIf { target.source == Source.Apple },
                                    providerIdentity = detailProviderIdentity(app, target.source))
                                val originCurrent = if (current.source == Source.Apple) app.apple.originCacheKey() == appleSourceIdentity
                                    else current.providerIdentity == detailProviderIdentity(app, current.source)
                                if (originCurrent && scopedTarget != current) {
                                    history = history + DetailDestination(scopedTarget)
                                }
                            })
                    }
                }
            }
            if (!currentSourceStale) qualityTrack?.let { track ->
                NeteaseSongControls(app, track, player.mediaId, play,
                    expanded = qualityExpanded, onDismiss = { qualityExpanded = false }, playbackError = playbackError)
            }
            BackHandler(enabled = interactive && qualityExpanded) { qualityExpanded = false }
        }
    }
}

private data class DetailProviderIdentity(val server: FantasticServerConfig, val account: OnlineAccountKey?, val generation: Long)
private fun detailProviderIdentity(app: FantasticApp, source: Source): DetailProviderIdentity? {
    val provider = source.musicProvider ?: return null
    return DetailProviderIdentity(app.prefs.serverState.value, app.onlineLibraryAdapter(source).currentAccount(),
        app.providerAccounts.generation(provider))
}
private data class DetailTarget(val source: Source, val kind: String, val id: String, val country: String? = null,
    val sourceIdentity: String? = null, val providerIdentity: DetailProviderIdentity? = null)
private data class DetailDestination(val target: DetailTarget, val sectionKey: String? = null, val state: DetailState = DetailState())
private class DetailState {
    val page = mutableStateOf<DetailPage?>(null)
    var repository: DetailRepository? = null
}
private data class DetailEntry(
    val target: DetailTarget,
    val title: String,
    val subtitle: String = "",
    val artwork: String? = null,
    val track: Track? = null,
    val durationMs: Long = track?.durationMs ?: 0L,
    val releaseDate: String? = null,
    val trackCount: Int? = null,
    val contentRating: ContentRating? = track?.contentRating,
)
private sealed interface DetailCursor {
    data class Apple(val next: String, val tracks: Boolean, val visited: Set<String> = emptySet()) : DetailCursor
    data class Adapter(val kind: String, val offset: Int, val limit: Int, val artistId: String? = null, val total: Long? = null) : DetailCursor
}
private data class DetailSection(
    val key: String,
    val title: String,
    val entries: List<DetailEntry>,
    val next: DetailCursor? = null,
    val notice: String? = null,
    val truncated: Boolean = false,
    val previewCount: Int = entries.size,
)
private data class DetailPage(
    val title: String,
    val subtitle: String = "",
    val artwork: String? = null,
    val description: String = "",
    val facts: List<Pair<String, String>> = emptyList(),
    val song: Track? = null,
    val sections: List<DetailSection> = emptyList(),
    val notice: String? = null,
    val country: String? = null,
    val artistArtwork: AppleArtistArtwork? = null,
    val artistProfilePending: Boolean = false,
    val contentRating: ContentRating? = song?.contentRating,
)
private class DetailUnavailable(message: String) : IOException(message)

@Composable
private fun DetailBody(
    app: FantasticApp,
    target: DetailTarget,
    detailState: DetailState,
    play: (List<Track>, Int, String?) -> Unit,
    playOrdered: (List<Track>, Int, String?, Boolean) -> Unit,
    playbackError: String?,
    onMoreActionChange: ((() -> Unit)?) -> Unit,
    player: PlayerState,
    interactive: Boolean,
    sectionKey: String?,
    onSectionChange: (String?) -> Unit,
    onQualityOpen: (Track) -> Unit,
    navigate: (DetailTarget) -> Unit,
) {
    val podcastPage = target.source == Source.Netease && target.kind in setOf("podcast", "episode")
    val downloadSelection by app.downloads.selection.collectAsStateWithLifecycle()
    val sourceDownloadAllowed = remember(downloadSelection, target.source) { app.downloads.canDownload(target.source) }
    val repository = remember(app, target, detailState) {
        detailState.repository ?: DetailRepository(app, target).also { detailState.repository = it }
    }
    fun sourceIdentityCurrent(): Boolean = if (target.source == Source.Apple) app.apple.originCacheKey() == target.sourceIdentity
        else target.providerIdentity == detailProviderIdentity(app, target.source)
    var frameActive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { frameActive = false } }
    var page by detailState.page
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableStateOf(0) }
    var busySections by remember { mutableStateOf(emptySet<String>()) }
    var sectionErrors by remember { mutableStateOf(emptyMap<String, String>()) }
    val scope = rememberCoroutineScope()
    var moreEntry by remember { mutableStateOf<DetailEntry?>(null) }
    var moreSection by remember { mutableStateOf<DetailSection?>(null) }
    var moreIndex by remember { mutableIntStateOf(-1) }
    val librarySnapshot by app.libraryDisplay.snapshot.collectAsStateWithLifecycle()
    val favoriteKeys = remember(librarySnapshot.items) {
        librarySnapshot.items.asSequence().filter { it.isFavorite }.mapTo(HashSet()) { it.key }
    }
    val selectedStorefront = io.github.kid141252010.fantastic.ui.rememberAppleCatalogStorefront(app)
    val attemptedArtists = remember(repository) { mutableSetOf<DetailTarget>() }
    LaunchedEffect(repository, retry) {
        if (page?.artistProfilePending == false) return@LaunchedEffect
        error = null
        attemptedArtists.clear()
        try {
            if (page == null) {
                val loadedPage = repository.load()
                ensureActive()
                if (!sourceIdentityCurrent()) return@LaunchedEffect
                page = loadedPage
            }
            if (page?.artistProfilePending == true) {
                val profile = repository.artistProfile()
                ensureActive()
                if (sourceIdentityCurrent()) page = page?.let { profile.copy(sections = it.sections) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (sourceIdentityCurrent()) error = detailError(e)
        }
    }
    val loaded = page
    DisposableEffect(target, loaded, onMoreActionChange) {
        onMoreActionChange(loaded?.takeUnless { it.artistProfilePending || podcastPage }?.let { model -> {
            moreSection = null
            moreIndex = -1
            moreEntry = DetailEntry(target, model.title, model.subtitle, model.artwork, model.song, contentRating = model.contentRating)
        } })
        onDispose { onMoreActionChange(null) }
    }
    if (loaded == null) {
        val message = error
        if (message == null) Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        else Md3EmptyState(stringResource(R.string.catalog_load_kind, kindLabel(target.kind)), message, icon = Icons.Rounded.ErrorOutline) {
            FilledTonalButton(onClick = { retry++ }) { Text(stringResource(R.string.catalog_reload)) }
        }
        return
    }
    val collectionPage = target.kind in setOf("album", "playlist", "podcast")
    val entityTracksKey = if (target.source == Source.Apple) "relationship:tracks" else "tracks"
    val entityTracksSection = remember(loaded, collectionPage, entityTracksKey) {
        loaded.sections.firstOrNull { collectionPage && it.key == entityTracksKey }
    }
    val playableSection = remember(loaded, entityTracksSection, collectionPage) {
        if (collectionPage) entityTracksSection
        else loaded.sections.firstOrNull { section -> section.entries.any { it.track != null } }
    }
    val playable = remember(loaded.song, playableSection) {
        loaded.song?.let(::listOf) ?: playableSection?.entries?.mapNotNull { it.track }.orEmpty()
    }
    val terminalCollectionTracks = playable.takeIf {
        entityTracksSection != null && entityTracksSection.next == null && !entityTracksSection.truncated
    }
    var resolvedCollectionTracks by remember(repository, entityTracksKey) { mutableStateOf<List<Track>?>(null) }
    if (target.source == Source.QQ && target.kind == "album") {
        LaunchedEffect(repository) {
            var processed = 0
            snapshotFlow { page?.sections?.firstOrNull { it.key == entityTracksKey }?.entries?.size ?: 0 }.collect { count ->
                if (count <= processed) return@collect
                val section = page?.sections?.firstOrNull { it.key == entityTracksKey } ?: return@collect
                val tracks = section.entries.subList(processed, count).map { it.track!! }
                val ordered = app.completeQqAlbumOrder(target.id, tracks)
                ensureActive()
                if (!sourceIdentityCurrent()) return@collect
                val current = page ?: return@collect
                val latest = current.sections.first { it.key == entityTracksKey }
                val updated = if (tracks == ordered) latest else latest.copy(entries = latest.entries.mapIndexed { index, entry ->
                    if (index in processed until count) entry.copy(track = ordered[index - processed]) else entry
                })
                if (updated !== latest) page = current.copy(sections = current.sections.map { if (it === latest) updated else it })
                processed = count
                if (count == updated.entries.size && updated.next == null && !updated.truncated) {
                    repository.recordQqAlbum(updated.entries.map { it.track!! })
                }
            }
        }
    }
    val collectionComplete = resolvedCollectionTracks != null || terminalCollectionTracks != null
    val rowTracks = remember(loaded, resolvedCollectionTracks) {
        buildList {
            loaded.song?.let(::add)
            loaded.sections.forEach { section -> addAll(section.entries.mapNotNull { it.track }) }
            resolvedCollectionTracks?.let(::addAll)
        }.distinctBy { it.mediaId }
    }
    val collectionDownloads: CollectionDownloads = rememberCollectionDownloads(
        app, rowTracks, target.country.normalizedAppleCountry() ?: selectedStorefront,
    )
    var collectionPlayBusy by remember { mutableStateOf<String?>(null) }
    var collectionPlayError by remember { mutableStateOf<String?>(null) }
    var collectionPlayRequest by remember { mutableIntStateOf(0) }
    suspend fun resolveCollectionTracks(section: DetailSection): List<Track> {
        val ownCollection = collectionPage && section.key == entityTracksKey
        val tracks = if (ownCollection) terminalCollectionTracks ?: resolvedCollectionTracks ?: repository.completeTracks(section)
            else repository.completeTracks(section)
        currentCoroutineContext().ensureActive()
        if (!sourceIdentityCurrent() || !frameActive || page?.sections?.none { it.key == section.key } != false) {
            throw CancellationException(AppText.get(R.string.catalog_page_left))
        }
        if (tracks.isEmpty()) throw DetailUnavailable(AppText.get(R.string.catalog_no_songs_from_server))
        if (ownCollection) resolvedCollectionTracks = tracks
        return tracks
    }
    suspend fun resolveCollectionRequest(
        section: DetailSection,
        action: (List<Track>) -> Unit = {},
    ): List<Track> {
        val request = collectionPlayRequest + 1
        collectionPlayRequest = request
        collectionPlayBusy = section.key
        collectionPlayError = null
        try {
            val tracks = resolveCollectionTracks(section)
            currentCoroutineContext().ensureActive()
            if (!sourceIdentityCurrent() || !frameActive || request != collectionPlayRequest) throw CancellationException(AppText.get(R.string.catalog_operation_invalidated))
            action(tracks)
            return tracks
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!sourceIdentityCurrent() || !frameActive || request != collectionPlayRequest) throw CancellationException(AppText.get(R.string.catalog_operation_invalidated))
            val message = AppText.get(R.string.catalog_collection_load_error, detailError(e))
            collectionPlayError = message
            throw DetailUnavailable(message)
        } finally {
            if (sourceIdentityCurrent() && frameActive && request == collectionPlayRequest) collectionPlayBusy = null
        }
    }
    fun loadCollection(section: DetailSection, action: (List<Track>) -> Unit) {
        scope.launch {
            try {
                resolveCollectionRequest(section, action)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The request publishes its error without submitting an incomplete collection.
            }
        }
    }
    val playCollection: (DetailSection, Int, Boolean) -> Unit = playCollection@{ section, entryIndex, shuffle ->
        if (!sourceIdentityCurrent() || !frameActive) return@playCollection
        val clickedTrack = section.entries.getOrNull(entryIndex)?.track ?: return@playCollection
        app.player.play(clickedTrack)
        val clickedIndex = section.entries.take(entryIndex).count { it.track != null }
        loadCollection(section) { songs ->
            if (songs.getOrNull(clickedIndex)?.mediaId != clickedTrack.mediaId) {
                throw DetailUnavailable(AppText.get(R.string.catalog_selected_song_missing))
            }
            playOrdered(songs, clickedIndex, null, shuffle)
        }
    }
    val artists = remember(loaded) { loaded.sections.flatMap { it.entries }.filter { it.target.kind == "artist" }.distinctBy { it.target } }
    val artistTargets = remember(artists) { artists.map { it.target } }
    LaunchedEffect(repository, artistTargets, retry) {
        if (target.kind != "album") return@LaunchedEffect
        for (entry in artists) {
            if (!entry.artwork.isNullOrBlank() || !attemptedArtists.add(entry.target)) continue
            try {
                val artwork = repository.artistArtwork(entry.target.id, entry.target.country)
                    ?.takeIf { it.isNotBlank() } ?: continue
                ensureActive()
                if (!sourceIdentityCurrent()) return@LaunchedEffect
                page = page?.let { latest -> latest.copy(sections = latest.sections.map { section ->
                    section.copy(entries = section.entries.map { current ->
                        if (current.target == entry.target) current.copy(artwork = artwork) else current
                    })
                }) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                Log.w("FantasticCatalog", "${entry.target.source} artist artwork failed: ${failure.javaClass.simpleName}")
            }
        }
    }
    val artistPage = target.kind == "artist"
    val firstPlayable = playableSection?.entries?.indexOfFirst { it.track != null } ?: -1
    val artistWide = LocalConfiguration.current.smallestScreenWidthDp >= 600
    val artistSongsSection = remember(loaded) {
        loaded.sections.firstOrNull { section -> section.key == "songs" || section.key.substringAfter(':') in setOf("songs", "top-songs") }
    }
    val latestReleaseSection = loaded.sections.firstOrNull {
        artistPage && it.key == "view:latest-release" && it.entries.isNotEmpty()
    }
    val selectedSection = loaded.sections.firstOrNull { it.key == sectionKey }
    val showSectionPage = selectedSection != null
    val collectionHeader = collectionPage && loaded.song == null
    val collectionTracks = terminalCollectionTracks ?: resolvedCollectionTracks ?: playable
    val collectionActionReady = collectionHeader && collectionComplete && collectionTracks.isNotEmpty() &&
        collectionTracks.all { collectionDownloads.status(it) == DownloadStatus.Ready }
    val canDownloadCollection = entityTracksSection != null && (if (collectionComplete) collectionTracks.isNotEmpty()
        else playable.isNotEmpty() || entityTracksSection.next != null)
    val profileListState = rememberLazyListState()
    val sectionStates = rememberSaveableStateHolder()
    suspend fun loadNext(section: DetailSection, cursor: DetailCursor) {
        if (section.key in busySections || page?.sections?.firstOrNull { it.key == section.key }?.next != cursor) return
        busySections = busySections + section.key
        try {
            val addition = repository.more(cursor)
            currentCoroutineContext().ensureActive()
            if (!sourceIdentityCurrent()) return
            page = page?.let { current -> current.copy(sections = current.sections.map { latest ->
                if (latest.key != section.key || latest.next != cursor) latest else {
                    val entries = if (latest.key == entityTracksKey && !podcastPage) latest.entries + addition.entries else {
                        val seen = latest.entries.mapTo(HashSet()) { it.target }
                        latest.entries + addition.entries.filter { seen.add(it.target) }
                    }
                    if (target.source != Source.Apple && (latest.key != entityTracksKey || podcastPage) && addition.next != null &&
                        addition.entries.isNotEmpty() && entries.size == latest.entries.size) {
                        throw DetailUnavailable(AppText.get(R.string.catalog_page_no_progress))
                    }
                    latest.copy(entries = entries, next = addition.next,
                        notice = addition.notice, truncated = addition.truncated,
                        previewCount = if (latest.previewCount == 0) entries.size else latest.previewCount)
                }
            }) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (sourceIdentityCurrent()) sectionErrors = sectionErrors + (section.key to detailError(e))
        } finally {
            if (sourceIdentityCurrent()) busySections = busySections - section.key
        }
    }
    Box(Modifier.fillMaxSize()) {
    sectionStates.SaveableStateProvider(sectionKey ?: "profile") {
    val listState = if (showSectionPage) rememberLazyListState() else profileListState
    val heroVisible by remember(listState) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == "header" } }
    }
    LaunchedEffect(repository, sectionKey, interactive, moreEntry) {
        if (!interactive || moreEntry != null) return@LaunchedEffect
        snapshotFlow {
            page?.sections?.firstOrNull { section ->
                val browsed = if (sectionKey != null) section.key == sectionKey
                    else (target.kind != "artist" && (target.kind != "album" || section.key == entityTracksKey)) || section.entries.isEmpty()
                browsed && section.next != null && section.key !in busySections && section.key !in sectionErrors &&
                    listState.layoutInfo.visibleItemsInfo.any { it.key == "${section.key}:footer" }
            }?.let { it to it.next!! }
        }.distinctUntilChanged().collect { request ->
            if (request != null) loadNext(request.first, request.second)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val gridColumns = ((maxWidth - Dimens.Page * 2 + 12.dp) / (152.dp + 12.dp)).toInt().coerceAtLeast(1)
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().background(
            if (artistPage || collectionHeader) amPageBackground() else MaterialTheme.colorScheme.background,
        ).then(if (moreEntry != null) Modifier.clearAndSetSemantics {} else Modifier),
        contentPadding = PaddingValues(bottom = LocalBarsPadding.current.calculateBottomPadding() + 24.dp),
    ) {
        if (selectedSection != null) {
            item("section-page-header") {
                Text(selectedSection.title, Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 8.dp)
                    .semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = amLabelColor())
                playbackError?.let { Text(it, Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error) }
                collectionPlayError?.let { Text(it, Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error) }
                if (player.error != null && player.mediaId?.startsWith("${target.source.mediaPrefix}:") == true) {
                    Text(stringResource(R.string.catalog_player_failed),
                        Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error)
                }
            }
        } else {
            item("header") {
                val onPlay: (() -> Unit)? = if (playable.isNotEmpty()) ({
                    if (loaded.song != null) play(playable, 0, null)
                    else if (playableSection != null) playCollection(playableSection, firstPlayable, false)
                }) else null
                val onShuffle: (() -> Unit)? = playableSection?.takeIf { playable.isNotEmpty() }
                    ?.takeUnless { artistPage || loaded.song != null }?.let { section ->
                    { playCollection(section, firstPlayable, true) }
                }
                val downloadAllowed = sourceDownloadAllowed && !podcastPage
                val onDownload: (() -> Unit)? = when {
                    interactive && downloadAllowed && collectionHeader && canDownloadCollection && !collectionActionReady -> ({
                         entityTracksSection?.let { section -> loadCollection(section) { app.downloads.enqueue(it) } }
                     })
                    interactive && downloadAllowed && !artistPage && !collectionHeader && playable.isNotEmpty() -> ({
                         if (playableSection != null && loaded.song == null) loadCollection(playableSection) { app.downloads.enqueue(it) }
                         else app.downloads.enqueue(playable)
                     })
                    else -> null
                }
                if (collectionHeader) {
                    val caption = remember(loaded.facts, target.kind) {
                        if (target.kind == "album") {
                            val facts = loaded.facts.toMap()
                            listOfNotNull(facts[AppText.get(R.string.catalog_fact_genre)],
                                facts[AppText.get(R.string.catalog_fact_release_date)]?.substringBefore('-'))
                                .filter(String::isNotBlank).joinToString(" · ")
                        } else loaded.facts.filter { it.first in heroFactNames() && it.second.isNotBlank() }.joinToString(" · ") { it.second }
                    }
                    val headerBusy = collectionPlayBusy != null || !interactive
                    val onAlbumArtist = if (interactive && target.kind == "album") {
                        artists.singleOrNull()?.let { entry -> { navigate(entry.target) } }
                    } else null
                    if (target.kind == "album") {
                        AlbumDetailHeader(
                            source = target.source,
                            page = loaded,
                            caption = caption,
                            busy = headerBusy,
                            onArtist = onAlbumArtist,
                            onPlay = onPlay,
                            onShuffle = onShuffle,
                            onDownload = onDownload,
                            actionReady = collectionActionReady,
                        )
                    } else {
                        AmCollectionHeader(
                            artworkUrl = loaded.artwork,
                            title = loaded.title,
                            contentRating = loaded.contentRating,
                            subtitle = loaded.subtitle,
                            subtitleSource = target.source.libraryName(),
                            caption = caption,
                            description = loaded.description,
                            busy = headerBusy,
                            onPlay = onPlay,
                            onShuffle = onShuffle,
                            onAction = onDownload,
                            actionLabel = stringResource(R.string.catalog_download),
                            actionReady = collectionActionReady,
                        )
                    }
                } else if (loaded.artistProfilePending) {
                    val message = error
                    if (message == null) {
                        Box(Modifier.fillMaxWidth().padding(Dimens.Page), Alignment.Center) { CircularProgressIndicator() }
                    } else {
                        Column(Modifier.padding(horizontal = Dimens.Page)) {
                            Text(message, color = MaterialTheme.colorScheme.error)
                            TextButton(enabled = interactive, onClick = { retry++ }) { Text(stringResource(R.string.catalog_reload)) }
                        }
                    }
                } else if (artistPage) {
                    ArtistDetailHero(
                        source = target.source,
                        page = loaded,
                        busy = collectionPlayBusy != null || !interactive,
                        motionEnabled = interactive && moreEntry == null && heroVisible,
                        onPlay = onPlay,
                        latestRelease = latestReleaseSection?.let { section -> {
                            ArtistLatestReleaseCard(section, interactive,
                                onOpen = { navigate(section.entries.first().target) },
                                onBrowse = { onSectionChange(section.key) })
                        } },
                    )
                } else {
                    DetailHero(
                        source = target.source,
                        page = loaded,
                        video = target.kind == "music-video",
                        busy = collectionPlayBusy != null || !interactive,
                        onArtist = if (interactive) artists.singleOrNull()?.let { entry -> { navigate(entry.target) } } else null,
                        onPlay = onPlay,
                        onShuffle = onShuffle,
                        onDownload = onDownload,
                    )
                }
                if (!artistPage && !collectionHeader && loaded.description.isNotBlank()) {
                    var expanded by remember { mutableStateOf(false) }
                    var clipped by remember { mutableStateOf(false) }
                    Column(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 8.dp)) {
                        Text(loaded.description, style = MaterialTheme.typography.bodyMedium,
                            maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded) clipped = it.hasVisualOverflow })
                        if (expanded || clipped) TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) stringResource(R.string.catalog_collapse) else stringResource(R.string.catalog_expand_description))
                        }
                    }
                }
                loaded.notice?.let { Text(it, Modifier.padding(horizontal = Dimens.Page, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                playbackError?.let { Text(it, Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error) }
                collectionPlayError?.let { Text(it, Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error) }
                if (player.error != null && player.mediaId?.startsWith("${target.source.mediaPrefix}:") == true) {
                    Text(stringResource(R.string.catalog_player_failed),
                        Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error)
                }
            }
            if (artistPage && loaded.sections.isNotEmpty()) {
                item("artist-identity-trailing") { Spacer(Modifier.height(if (artistWide) 20.dp else 12.dp)) }
            }
        }
        if (target.source == Source.Netease && loaded.song != null && !podcastPage) {
            item("qualities") {
                FilledTonalButton(enabled = interactive, onClick = { onQualityOpen(loaded.song) }, modifier = Modifier.padding(horizontal = Dimens.Page)) {
                    Text(stringResource(R.string.catalog_quality_download))
                }
            }
        }
        if (!showSectionPage && playable.isEmpty() && loaded.song == null && target.kind in setOf("album", "artist", "playlist", "podcast") &&
            loaded.sections.none { it.next != null || it.truncated || it.key in sectionErrors }) {
            item("no-songs") { Text(stringResource(R.string.catalog_no_playable_tracks),
                Modifier.padding(Dimens.Page), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (selectedSection != null && selectedSection.entries.isEmpty() && selectedSection.next == null) {
            item("section-empty") { Text(stringResource(R.string.catalog_no_content), Modifier.padding(Dimens.Page), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        val sectionsToRender = selectedSection?.let(::listOf) ?: loaded.sections.filterNot { it.key == latestReleaseSection?.key }
        sectionsToRender.forEach { section ->
            val multipleDiscs = section.key == entityTracksKey && target.kind == "album" &&
                section.entries.any { (it.track?.discNumber ?: 0) > 1 }
            val numberedAlbumSection = section.key == entityTracksKey && target.kind == "album"
            val isArtistSongSection = artistPage && section.key == artistSongsSection?.key
            val sectionPreview = !showSectionPage && (artistPage || (target.kind == "album" && !numberedAlbumSection))
            val visibleEntries = if (sectionPreview) section.entries.take(if (isArtistSongSection) 5 else section.previewCount) else section.entries
            val firstSong = visibleEntries.indexOfFirst { it.track != null }
            val cards = visibleEntries.isNotEmpty() && visibleEntries.none { it.track != null }
            val shelf = sectionPreview && cards
            val sectionIndex = loaded.sections.indexOfFirst { it.key == section.key }
            val hideHeading = (collectionHeader && section.key == entityTracksKey) || showSectionPage
            if (!hideHeading) {
                item("${section.key}:heading") {
                    if (sectionPreview) {
                        Row(Modifier.fillMaxWidth().padding(start = Dimens.Page, end = Dimens.Page,
                            top = if (sectionIndex <= 0) 0.dp else 18.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).clickable(
                                enabled = interactive, role = Role.Button, onClick = { onSectionChange(section.key) },
                            ).semantics { heading() }, verticalAlignment = Alignment.CenterVertically) {
                                Text(section.title, color = amLabelColor(), style = MaterialTheme.typography.titleLarge)
                                Icon(Icons.Rounded.ChevronRight, contentDescription = null)
                            }
                            if (firstSong >= 0) TextButton(enabled = interactive && collectionPlayBusy == null,
                                onClick = { playCollection(section, firstSong, false) }) { Text(stringResource(R.string.catalog_play)) }
                        }
                    } else {
                        Md3MediaSectionHeader(section.title)
                    }
                    if (section.entries.isEmpty() && section.next == null) Text(stringResource(R.string.catalog_no_content), Modifier.padding(horizontal = Dimens.Page),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (shelf) {
                item("${section.key}:shelf") {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = Dimens.Page),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        itemsIndexed(visibleEntries, key = { index, entry ->
                            "${section.key}:$index:${entry.target.kind}:${entry.target.id}"
                        }) { _, entry ->
                            DetailCard(entry, if (interactive) ({ navigate(entry.target) }) else null)
                        }
                    }
                }
            } else if (showSectionPage && cards) {
                items((visibleEntries.size + gridColumns - 1) / gridColumns,
                    key = { row -> "${section.key}:grid:$row" }) { row ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        repeat(gridColumns) { column ->
                            val entry = visibleEntries.getOrNull(row * gridColumns + column)
                            if (entry == null) Spacer(Modifier.weight(1f))
                            else DetailCard(entry, if (interactive) ({ navigate(entry.target) }) else null, Modifier.weight(1f))
                        }
                    }
                }
            } else {
                itemsIndexed(visibleEntries, key = { index, entry ->
                    "${section.key}:$index:${entry.target.kind}:${entry.target.id}"
                }) { index, entry ->
                    val track = entry.track
                    val rowStyle = if (numberedAlbumSection) AmSongRowStyle.AlbumNumbered else AmSongRowStyle.Collection
                    val rowModifier = Modifier.amListDivider(rowStyle)
                    if (track != null) {
                        val number = track.trackNumber.takeIf { numberedAlbumSection && it > 0 }?.let {
                            if (multipleDiscs && track.discNumber > 0) "${track.discNumber}-$it" else it.toString()
                        }
                        AmSongRow(
                            title = entry.title,
                            contentRating = entry.contentRating,
                            subtitle = if (numberedAlbumSection) "" else track.source.librarySubtitle(track.artist, showSource = true),
                            style = rowStyle,
                            artworkUrl = entry.artwork ?: track.artwork(120),
                            trackNumber = number,
                            favorite = !podcastPage && LibraryKey(track.source, "song", track.id) in favoriteKeys,
                            playing = player.mediaId == track.mediaId,
                            modifier = rowModifier,
                            showDivider = false,
                            onClick = { if (interactive) playCollection(section, index, false) },
                            queueSwipeActions = if (interactive) queueSwipeActions(player.canEditQueue, player.canAddToQueueSection) else emptyList(),
                            onQueueSwipe = { insertion -> if (interactive) app.player.insertQueueItems(listOf(track), insertion) },
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (podcastPage) {
                                        IconButton(enabled = interactive, onClick = { navigate(entry.target) }) {
                                            Icon(Icons.Rounded.Info, stringResource(R.string.catalog_kind_episode))
                                        }
                                    } else {
                                        DownloadStatusMark(collectionDownloads.status(track))
                                        AmSongMoreButton(onClick = {
                                            if (interactive) {
                                                moreEntry = entry
                                                moreSection = section
                                                moreIndex = index
                                            }
                                        }, enabled = interactive)
                                    }
                                }
                            },
                        )
                    } else {
                        DetailRelationRow(entry, rowModifier) { if (interactive) navigate(entry.target) }
                    }
                }
            }
            val autoPage = (!sectionPreview || section.entries.isEmpty()) && section.next != null
            if (section.notice != null || sectionErrors[section.key] != null || autoPage) item("${section.key}:footer") {
                Column(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    section.notice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall) }
                    sectionErrors[section.key]?.let { message ->
                        Text(message, color = MaterialTheme.colorScheme.error)
                        if (autoPage) TextButton(enabled = interactive,
                            onClick = { sectionErrors = sectionErrors - section.key }) { Text(stringResource(R.string.catalog_reload)) }
                    }
                    if (autoPage && section.key !in sectionErrors) {
                        Box(Modifier.fillMaxWidth().padding(8.dp), Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
            if (!showSectionPage && numberedAlbumSection) item("album-metadata") {
                AlbumDetailMetadata(loaded, section)
            }
        }
        val showBio = artistPage && loaded.description.isNotBlank()
        val hasFacts = loaded.facts.any { (label, value) -> value.isNotBlank() && (artistPage || label !in heroFactNames()) }
        if (!showSectionPage && target.kind != "album" && (showBio || hasFacts)) item("info") {
            Md3MediaSectionHeader(if (artistPage) stringResource(R.string.catalog_about_artist, loaded.title) else stringResource(R.string.catalog_details))
            Surface(
                Modifier.fillMaxWidth().padding(horizontal = Dimens.Page),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (showBio) Text(loaded.description, style = MaterialTheme.typography.bodyMedium)
                    loaded.facts.forEach { (label, value) ->
                        if (value.isNotBlank() && (artistPage || label !in heroFactNames())) Text(
                            if (label == AppText.get(R.string.catalog_fact_copyright)) value else stringResource(R.string.catalog_fact_value, label, value),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    }
    }
    moreEntry?.let { entry ->
        val hit = CatalogHit(entry.target.source, entry.target.kind, entry.target.id, entry.title, entry.subtitle, entry.artwork, entry.track,
            contentRating = entry.contentRating,
            country = if (entry.target == target) loaded.country else entry.track?.country ?: entry.target.country)
        val queue = if (entry.target == target) playable else listOfNotNull(entry.track)
        val resolverSection = (if (collectionPage) entityTracksSection?.takeIf {
            it.entries.any { trackEntry -> trackEntry.track != null } || it.next != null
        } else playableSection)?.takeIf { entry.target == target && loaded.song == null }
        val sectionForSong = moreSection
        val indexForSong = moreIndex
        val quality = entry.track?.takeIf { it.source == Source.Netease }
        val closeMore = { moreEntry = null; moreSection = null; moreIndex = -1 }
        BackHandler { closeMore() }
        GlassSheet(entry.title, onDismissRequest = closeMore, showHeader = false) {
            MediaActionContent(hit, app.library, queue,
                onlinePlaylistId = target.id.takeIf { target.kind == "playlist" && entry.target.kind == "song" },
                onOnlineChanged = {
                    if (target.kind == "playlist") {
                        closeMore()
                        page = null
                        retry++
                    }
                },
                onPlay = if (interactive && queue.isNotEmpty()) ({
                    closeMore()
                    when {
                        sectionForSong != null && indexForSong >= 0 -> playCollection(sectionForSong, indexForSong, false)
                        resolverSection != null -> playCollection(resolverSection, resolverSection.entries.indexOfFirst { it.track != null }, false)
                        else -> play(queue, 0, null)
                    }
                }) else null,
                onView = if (interactive && entry.target != target) ({ closeMore(); navigate(entry.target) }) else null,
                onQuality = if (interactive) quality?.let { song -> { closeMore(); onQualityOpen(song) } } else null,
                resolveTracks = if (interactive) resolverSection?.let { section -> { resolveCollectionRequest(section) } } else null,
                saveParentAlbum = if (interactive && target.source != Source.QQ) sectionForSong?.takeIf {
                    target.kind == "album" && it.key == entityTracksKey && entry.track?.albumId == target.id
                }?.let { section ->
                    {
                        val album = CatalogHit(target.source, "album", target.id, loaded.title, loaded.subtitle, loaded.artwork,
                            contentRating = loaded.contentRating,
                            country = loaded.country)
                        resolveCollectionRequest(section) { tracks -> app.library.add(album, tracks) }
                    }
                } else null,
                onOpenRelated = if (entry.target.kind == "song") ({ related ->
                    if (frameActive && interactive && moreEntry == entry) {
                        closeMore()
                        navigate(DetailTarget(related.source, related.kind, related.id, related.country))
                    }
                }) else null,
                onDismiss = closeMore)
        }
    }
    }
}

private fun heroFactNames(): Set<String> = setOf(
    AppText.get(R.string.catalog_fact_genre), AppText.get(R.string.catalog_fact_release_date),
    AppText.get(R.string.catalog_fact_audio_specs),
)

@Composable
private fun AlbumDetailMetadata(page: DetailPage, tracks: DetailSection) {
    val facts = page.facts.toMap()
    val releaseDate = facts[AppText.get(R.string.catalog_fact_release_date)]
    val expectedCount = facts[AppText.get(R.string.catalog_fact_track_count)]?.toIntOrNull()?.takeIf { it >= 0 }
    val complete = tracks.next == null && !tracks.truncated && (expectedCount == null || expectedCount == tracks.entries.size)
    val count = expectedCount ?: tracks.entries.size.takeIf { complete }
    val duration = remember(tracks, complete) {
        if (complete && tracks.entries.isNotEmpty() && tracks.entries.all { it.durationMs > 0 })
            tracks.entries.sumOf { it.durationMs } else null
    }
    val summary = listOfNotNull(
        count?.let { pluralStringResource(R.plurals.catalog_album_tracks, it, it) },
        duration?.let { (it / 60_000L).toInt().coerceAtLeast(1) }
            ?.let { pluralStringResource(R.plurals.catalog_album_minutes, it, it) },
    ).joinToString(" · ")
    Column(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!releaseDate.isNullOrBlank()) Text(releaseDate, style = MaterialTheme.typography.bodySmall, color = amSecondaryLabelColor())
        if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall, color = amSecondaryLabelColor())
        page.facts.forEach { (label, value) ->
            if (value.isNotBlank() && label != AppText.get(R.string.catalog_fact_genre) &&
                label != AppText.get(R.string.catalog_fact_release_date) && label != AppText.get(R.string.catalog_fact_track_count) &&
                label != AppText.get(R.string.catalog_fact_duration)) {
                Text(if (label == AppText.get(R.string.catalog_fact_copyright)) value else stringResource(R.string.catalog_fact_value, label, value),
                    style = MaterialTheme.typography.bodySmall, color = amSecondaryLabelColor())
            }
        }
    }
}

@Composable
private fun AlbumDetailHeader(
    page: DetailPage,
    source: Source,
    caption: String,
    busy: Boolean,
    onArtist: (() -> Unit)?,
    onPlay: (() -> Unit)?,
    onShuffle: (() -> Unit)?,
    onDownload: (() -> Unit)?,
    actionReady: Boolean,
) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
            AmCollectionHeader(
                artworkUrl = page.artwork,
                title = page.title,
                contentRating = page.contentRating,
                subtitle = page.subtitle,
                subtitleSource = source.libraryName(),
                caption = caption,
                description = page.description,
                busy = busy,
                onSubtitle = onArtist,
                onPlay = onPlay,
                onShuffle = onShuffle,
                onAction = onDownload,
                actionLabel = stringResource(R.string.catalog_download),
                actionReady = actionReady,
            )
        }
    }
}

@Composable
private fun ArtistDetailHero(
    page: DetailPage,
    source: Source,
    busy: Boolean,
    onPlay: (() -> Unit)?,
    motionEnabled: Boolean,
    latestRelease: (@Composable () -> Unit)?,
) {
    val wide = LocalConfiguration.current.smallestScreenWidthDp >= 600
    val media = page.artistArtwork
    val motion = if (wide) media?.wideMotion ?: media?.squareMotion else media?.squareMotion
    val aspectRatio = if (wide && (media?.wideMotion != null || (motion == null && media?.wideArtwork != null))) 16f / 9f else 1f
    val staticArtwork = if (wide && aspectRatio != 1f) media?.wideArtwork ?: media?.squareArtwork else media?.squareArtwork
    var motionFailed by remember(motion) { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val artworkShape = RoundedCornerShape(8.dp)
            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(aspectRatio).clip(artworkShape)) {
                val preview = motion?.previewArtworkUri ?: staticArtwork ?: page.artwork
                Md3MediaArtwork(preview, Modifier.fillMaxSize(), shape = artworkShape, icon = Icons.Rounded.Person)
                if (motion != null && !motionFailed && motionEnabled && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    PlayerMotionArtwork(
                        variant = motion, videoAspectRatio = aspectRatio,
                        videoBaseWidthPx = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceAtLeast(1),
                        playing = true, modifier = Modifier.fillMaxSize(), captureMotionFrame = false,
                        onMotionFrame = {}, onMotionError = { motionFailed = true },
                    )
                }
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(0.18f to Color.Transparent, 1f to Color.Black.copy(alpha = .78f)),
                    ),
                )
                Column(
                    Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val logo = media?.logo
                    var logoReady by remember(logo) { mutableStateOf(false) }
                    var logoFailed by remember(logo) { mutableStateOf(false) }
                    Box(Modifier.fillMaxWidth()) {
                        if (logo != null && !logoFailed) AsyncImage(
                            model = logo.url, contentDescription = if (logoReady) page.title else null,
                            contentScale = ContentScale.Fit, alignment = Alignment.CenterStart,
                            modifier = Modifier.fillMaxWidth().then(logo.aspectRatio?.let { Modifier.aspectRatio(it) } ?: Modifier)
                                .alpha(if (logoReady) 1f else 0f),
                            onSuccess = { logoReady = true }, onError = { logoFailed = true; logoReady = false },
                        )
                        if (!logoReady || logoFailed) Text(page.title, color = Color.White, style = MaterialTheme.typography.headlineLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Text(source.librarySubtitle(page.subtitle, showSource = true), color = Color.White.copy(alpha = .82f),
                        style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            latestRelease?.invoke()
            if (onPlay != null) Button(
                onClick = onPlay,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = amLabelColor(), contentColor = amPageBackground()),
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = amPageBackground(), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.catalog_play), Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun ArtistLatestReleaseCard(section: DetailSection, interactive: Boolean, onOpen: () -> Unit, onBrowse: () -> Unit) {
    val entry = section.entries.first()
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val browsable = section.entries.size > 1 || section.next != null
        Row(Modifier.fillMaxWidth().then(if (browsable) Modifier.clickable(enabled = interactive, role = Role.Button, onClick = onBrowse) else Modifier)
            .semantics { heading() }, verticalAlignment = Alignment.CenterVertically) {
            Text(section.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = amLabelColor())
            if (browsable) Icon(Icons.Rounded.ChevronRight, contentDescription = null)
        }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth().clickable(enabled = interactive, role = Role.Button, onClick = onOpen)) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Md3MediaArtwork(entry.artwork, Modifier.size(96.dp), shape = RoundedCornerShape(8.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    RatedTitle(entry.title, entry.contentRating, style = MaterialTheme.typography.titleMedium,
                        color = amLabelColor(), maxLines = 3)
                    entry.releaseDate?.takeIf(String::isNotBlank)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = amSecondaryLabelColor())
                    }
                    entry.trackCount?.let {
                        Text(pluralStringResource(R.plurals.catalog_album_tracks, it, it),
                            style = MaterialTheme.typography.bodySmall, color = amSecondaryLabelColor())
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailHero(
    page: DetailPage,
    source: Source,
    video: Boolean,
    busy: Boolean,
    onArtist: (() -> Unit)?,
    onPlay: (() -> Unit)?,
    onShuffle: (() -> Unit)?,
    onDownload: (() -> Unit)?,
) {
    Box(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 12.dp), Alignment.Center) {
        Surface(
            Modifier.widthIn(max = 480.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Md3MediaArtwork(
                    page.artwork,
                    Modifier.padding(top = 20.dp).widthIn(max = 260.dp).fillMaxWidth(.72f)
                        .aspectRatio(if (video) 16f / 9f else 1f),
                    shape = MaterialTheme.shapes.large,
                )
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    RatedTitle(page.title, page.contentRating, style = MaterialTheme.typography.headlineMedium, maxLines = Int.MAX_VALUE,
                        color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
                    val subtitleLinkStyles = TextLinkStyles(
                        style = SpanStyle(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textDecoration = TextDecoration.None,
                        ),
                    )
                    val subtitleText = remember(page.subtitle, source, busy, onArtist, subtitleLinkStyles) {
                        buildAnnotatedString {
                            append(source.libraryName())
                            if (page.subtitle.isNotBlank()) {
                                append(" · ")
                                if (onArtist != null && !busy) {
                                    withLink(LinkAnnotation.Clickable(
                                        tag = "artist",
                                        styles = subtitleLinkStyles,
                                        linkInteractionListener = { onArtist() },
                                    )) {
                                        append(page.subtitle)
                                    }
                                } else append(page.subtitle)
                            }
                        }
                    }
                    Text(subtitleText, style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val caption = remember(page.facts) {
                        page.facts.filter { it.first in heroFactNames() && it.second.isNotBlank() }.joinToString(" · ") { it.second }
                    }
                    if (caption.isNotBlank()) Text(caption, style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (onPlay != null) Row(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onShuffle != null) FilledTonalIconButton(onClick = onShuffle, enabled = !busy) {
                            Icon(Icons.Rounded.Shuffle, stringResource(R.string.catalog_shuffle))
                        }
                        Button(onClick = onPlay, enabled = !busy) {
                            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(stringResource(R.string.catalog_play), Modifier.padding(start = 8.dp))
                        }
                        if (onDownload != null) FilledTonalIconButton(onClick = onDownload, enabled = !busy) {
                            Icon(Icons.Rounded.Download, stringResource(R.string.catalog_download))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailCard(entry: DetailEntry, onClick: (() -> Unit)?, modifier: Modifier = Modifier.width(152.dp)) {
    val artist = entry.target.kind == "artist"
    val video = entry.target.kind == "music-video"
    val shape = if (artist) CircleShape else RoundedCornerShape(8.dp)
    Column(
        modifier.then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Md3MediaArtwork(
            entry.artwork,
            Modifier.fillMaxWidth().aspectRatio(if (video) 16f / 9f else 1f),
            shape = shape,
            icon = if (artist) Icons.Rounded.Person else Icons.Rounded.MusicNote,
        )
        RatedTitle(entry.title, entry.contentRating, color = amLabelColor(), style = MaterialTheme.typography.bodyLarge, maxLines = 2)
        Text(entry.target.source.librarySubtitle(entry.subtitle.ifBlank { kindLabel(entry.target.kind) }, showSource = true), color = amSecondaryLabelColor(),
            style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DetailRelationRow(entry: DetailEntry, modifier: Modifier, onClick: () -> Unit) {
    Md3MediaRow(
        title = entry.title,
        contentRating = entry.contentRating,
        subtitle = entry.target.source.librarySubtitle(
            listOf(kindLabel(entry.target.kind), entry.subtitle).filter { it.isNotBlank() }.distinct().joinToString(" · "), showSource = true),
        modifier = modifier,
        onClick = onClick,
        leading = {
            val artist = entry.target.kind == "artist"
            Md3MediaArtwork(entry.artwork, Modifier.size(48.dp),
                shape = if (artist) CircleShape else MaterialTheme.shapes.small,
                icon = if (artist) Icons.Rounded.Person else Icons.Rounded.MusicNote)
        },
        trailing = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) },
    )
}

private val neteaseQualityLabels = Prefs.NETEASE_QUALITIES.asReversed()

@Composable
private fun NeteaseSongControls(
    app: FantasticApp,
    track: Track,
    mediaId: String?,
    play: (List<Track>, Int, String?) -> Unit,
    expanded: Boolean,
    onDismiss: () -> Unit,
    playbackError: String?,
) {
    val downloads by app.downloads.entries.collectAsStateWithLifecycle()
    val download = app.downloads.preferred(downloads, track)
    var qualities by remember(track.id) { mutableStateOf<List<NeteaseQuality>?>(null) }
    var selected by remember(track.id) { mutableStateOf<String?>(null) }
    var qualityError by remember(track.id) { mutableStateOf<String?>(null) }
    var retry by remember(track.id) { mutableStateOf(0) }
    LaunchedEffect(app, track.id, retry) {
        qualityError = null
        try {
            val result = app.netease.qualities(track.id).qualities
            qualities = result
            val available = result.filter { it.available }.map { it.quality }
            selected = selected?.takeIf { it in available }
                ?: app.prefs.neteaseQuality.takeIf { it in available }
                ?: neteaseQualityLabels.firstOrNull { it.id in available }?.id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            qualityError = detailError(e)
        }
    }
    if (!expanded) return
    GlassSheet(stringResource(R.string.catalog_quality_download), onDismiss) {
        val rows = qualities?.associateBy { it.quality }.orEmpty()
        Column(Modifier.selectableGroup()) {
        neteaseQualityLabels.forEach { option ->
            val quality = option.id
            val label = option.label
            val info = rows[quality]
            val available = info?.available == true
            val select: () -> Unit = {
                selected = quality
                if (mediaId == track.mediaId) app.player.selectQuality(quality)
            }
            Row(Modifier.fillMaxWidth().selectable(selected = selected == quality, enabled = available,
                role = Role.RadioButton, onClick = select).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RadioButton(selected = selected == quality, enabled = available, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(label, color = if (available) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    val specs = when {
                        qualities == null && qualityError == null -> stringResource(R.string.catalog_quality_querying)
                        available -> info?.sizeBytes?.let(::formatBytes).orEmpty()
                        qualities != null -> stringResource(R.string.catalog_unavailable)
                        else -> ""
                    }
                    if (specs.isNotEmpty()) Text(specs, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        }
        playbackError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        qualityError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (qualityError != null) TextButton(onClick = { retry++ }) { Text(stringResource(R.string.catalog_retry_quality)) }
        if (qualities != null && selected == null) Text(stringResource(R.string.catalog_no_available_quality),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        val selectedInfo = rows[selected]?.takeIf { it.available }
        Button(enabled = selectedInfo != null, onClick = { play(listOf(track), 0, selectedInfo?.quality) }) {
            Text(stringResource(R.string.catalog_play_selected_quality))
        }
        val busy = download?.status in setOf(DownloadStatus.Downloading, DownloadStatus.Queued)
        OutlinedButton(enabled = selectedInfo != null && !busy && download?.status != DownloadStatus.Ready,
            onClick = { app.downloads.enqueue(listOf(track), selectedInfo?.quality) }) {
            Text(if (download?.status == DownloadStatus.Ready) download?.status?.label.orEmpty() else stringResource(R.string.catalog_download_selected_quality))
        }
        if (busy) Text(download?.percent?.let { stringResource(R.string.catalog_download_progress, it) } ?: stringResource(R.string.catalog_prepare_download),
            style = MaterialTheme.typography.bodySmall)
        if (download?.status == DownloadStatus.Failed) Text(download.error.orEmpty(), color = MaterialTheme.colorScheme.error)
    }
}


private class DetailRepository(private val app: FantasticApp, private val target: DetailTarget) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    // Keep a consistent storefront while navigating this resource's opaque pagination links.
    private val storefront = target.country.normalizedAppleCountry() ?: app.apple.catalogStorefront()
    private var resourceCountry: String? = storefront.normalizedAppleCountry()
    private var parentAlbum: AppleCatalogResource? = null
    private var adapterAlbum: NeteaseAlbum? = null
    private var adapterPodcast: NeteasePodcast? = null
    private var albumRevision = 0L
    private var playlistCursor: NeteaseApi.PlaylistCursor? = null
    private val adapterRoutes = mutableMapOf<String, CatalogRoute>()
    private fun adapterRoute(key: String): CatalogRoute = adapterRoutes.getOrPut(key) { CatalogRoute() }

    private fun requireCurrent() {
        val current = if (target.source == Source.Apple) app.apple.originCacheKey() == target.sourceIdentity
            else target.providerIdentity == detailProviderIdentity(app, target.source)
        if (!current) throw CancellationException(AppText.get(R.string.catalog_operation_invalidated))
    }

    suspend fun load(): DetailPage = providerRequest(chain = 4, source = target.source.ordinal + 1) {
        requireCurrent()
        if (!validCatalogId(target.source, target.kind, target.id) || target.id == "0") {
            throw DetailUnavailable(AppText.get(R.string.catalog_missing_resource_id))
        }
        adapterRoutes.clear()
        playlistCursor = null
        when (target.source) {
            Source.Apple -> apple()
            Source.Netease, Source.QQ -> adapter()
        }.also { requireCurrent() }
    }

    suspend fun more(cursor: DetailCursor): DetailSection = providerRequest(chain = 4, source = target.source.ordinal + 1) {
        requireCurrent()
        moreSource(cursor).also { requireCurrent() }
    }

    private suspend fun moreSource(cursor: DetailCursor): DetailSection = when (cursor) {
        is DetailCursor.Apple -> {
            if (cursor.next in cursor.visited) throw DetailUnavailable(AppText.get(R.string.catalog_repeated_page))
            val response = if (cursor.tracks) app.apple.trackPage(cursor.next) else app.apple.page(cursor.next)
            val next = response.next?.takeIf { it.isNotBlank() }
            if (next == cursor.next || next in cursor.visited) throw DetailUnavailable(AppText.get(R.string.catalog_page_no_progress))
            val entries = response.data.mapNotNull { appleEntry(it, parentAlbum.takeIf { cursor.tracks }, response.requestStorefront ?: resourceCountry) }
            DetailSection("", "", entries,
                next?.let { DetailCursor.Apple(it, cursor.tracks, cursor.visited + cursor.next) },
                if (response.data.any { !isSupportedKind(it.type) }) AppText.get(R.string.catalog_non_audio_unsupported) else null)
        }
        is DetailCursor.Adapter -> {
            require(cursor.offset in 0..10_000)
            when (cursor.kind) {
                "songs" -> {
                    val result = artistSongs(cursor.offset, cursor.limit)
                    val total = result.total.takeIf { it > 0 } ?: cursor.total.takeIf { result.songs.isEmpty() }
                    adapterContinuation(cursor.copy(total = total), songEntries(result.songs), result.songs.size, result.more)
                }
                "albums" -> {
                    val result = artistAlbums(cursor.offset, cursor.limit, cursor.artistId ?: target.id)
                    val entries = albumEntries(result.albums).filterNot { target.kind == "album" && it.target.id == target.id }
                    adapterContinuation(cursor.copy(total = cursor.total.takeIf { result.albums.isEmpty() }), entries, result.albums.size, result.more)
                }
                "album" -> {
                    val album = adapterAlbum ?: throw DetailUnavailable(AppText.get(R.string.catalog_invalid_detail_response))
                    val tracks = app.qq.albumTracksPage(album, cursor.offset, adapterRoute("album"))
                    adapterContinuation(cursor, tracks.map(::songEntry), tracks.size, more = false)
                }
                "playlist" -> {
                    val result = playlist(cursor.offset, cursor.limit)
                    val count = result.playlist?.trackCount?.takeIf { it > 0 }
                    if (count != null && cursor.total != null && count != cursor.total) {
                        throw DetailUnavailable(AppText.get(R.string.catalog_incomplete_tracks))
                    }
                    val total = cursor.total ?: count
                    val end = cursor.offset + result.songs.size
                    if (total != null && (end > total || end < total && !result.more)) {
                        throw DetailUnavailable(AppText.get(R.string.catalog_incomplete_tracks))
                    }
                    adapterContinuation(cursor.copy(total = total), songEntries(result.songs), result.songs.size,
                        result.more && total == null)
                }
                "podcast" -> {
                    val result = app.netease.podcastEpisodes(target.id, cursor.limit, cursor.offset, adapterPodcast)
                    adapterContinuation(cursor, result.episodes.map(::episodeEntry), result.episodes.size, result.more)
                }
                else -> throw DetailUnavailable(AppText.get(R.string.catalog_no_pagination))
            }
        }
    }

    suspend fun recordQqAlbum(tracks: List<Track>) {
        val album = adapterAlbum ?: return
        val count = album.size.libraryTrackCount(tracks.size) ?: return
        if (tracks.size != count) return
        requireCurrent()
        app.library.recordAlbumMetadata(LibraryAlbumMetadata(Source.QQ, album.mid,
            album.artists.joinToString(" / ") { it.name }, tracks, count,
            artists = albumArtistHits(Source.QQ, album.artists)), albumRevision)
    }

    suspend fun completeTracks(section: DetailSection): List<Track> {
        requireCurrent()
        if (section.truncated) throw DetailUnavailable(section.notice ?: AppText.get(R.string.catalog_incomplete_tracks))
        val entries = section.entries.toMutableList()
        var cursor = section.next
        while (cursor != null) {
            val addition = more(cursor)
            if (addition.truncated) throw DetailUnavailable(addition.notice ?: AppText.get(R.string.catalog_incomplete_tracks))
            if (target.kind == "podcast") {
                val seen = entries.mapTo(HashSet()) { it.target }
                if (addition.entries.any { !seen.add(it.target) }) {
                    throw DetailUnavailable(AppText.get(R.string.catalog_page_no_progress))
                }
            }
            entries += addition.entries
            cursor = addition.next
        }
        requireCurrent()
        return entries.mapNotNull { it.track }
    }

    private fun adapterContinuation(cursor: DetailCursor.Adapter, entries: List<DetailEntry>, count: Int,
        more: Boolean): DetailSection {
        val offset = cursor.offset + count
        val hasMore = more || cursor.total?.let { offset < it } == true
        if (hasMore && count == 0) throw DetailUnavailable(AppText.get(R.string.catalog_no_next_page))
        val capped = hasMore && offset > 10_000
        return DetailSection("", "", entries,
            if (hasMore && !capped) cursor.copy(offset = offset) else null,
            if (capped) AppText.get(R.string.catalog_pagination_limit) else null,
            truncated = capped)
    }

    private suspend fun apple(): DetailPage {
        val entity = when (target.kind) {
            "song" -> AppleCatalogApi.Entity.Song
            "album" -> AppleCatalogApi.Entity.Album
            "artist" -> AppleCatalogApi.Entity.Artist
            "playlist" -> AppleCatalogApi.Entity.Playlist
            "music-video" -> AppleCatalogApi.Entity.MusicVideo
            else -> throw DetailUnavailable(AppText.get(R.string.catalog_apple_unsupported_kind))
        }
        val resource = app.apple.entity(entity, target.id, storefront = storefront,
            params = if (entity == AppleCatalogApi.Entity.Album) mapOf("include" to "tracks,artists,record-labels") else emptyMap())
        if (resource.id != target.id || resource.type != entity.route) throw DetailUnavailable(AppText.get(R.string.catalog_other_resource))
        resourceCountry = resource.catalogCountry(storefront)
        parentAlbum = resource.takeIf { target.kind == "album" }
        val facts = buildList {
            val attrs = resource.attributes
            listOf("releaseDate" to R.string.catalog_fact_release_date, "recordLabel" to R.string.catalog_fact_record_label,
                "composerName" to R.string.catalog_fact_composer, "origin" to R.string.catalog_fact_origin,
                "bornOrFormed" to R.string.catalog_fact_born_formed, "copyright" to R.string.catalog_fact_copyright).forEach { (key, labelRes) ->
                attrs.detailString(key).takeIf { it.isNotBlank() }?.let { add(AppText.get(labelRes) to it) }
            }
            (attrs["genreNames"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.joinToString(" / ")?.takeIf { it.isNotBlank() }?.let { add(AppText.get(R.string.catalog_fact_genre) to it) }
            (attrs["audioTraits"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.joinToString(" · ")?.takeIf { it.isNotBlank() }?.let { add(AppText.get(R.string.catalog_fact_audio_specs) to it) }
            attrs.detailString("trackCount").takeIf { it.isNotBlank() }?.let { add(AppText.get(R.string.catalog_fact_track_count) to it) }
            if (resource.durationMs > 0) add(AppText.get(R.string.catalog_fact_duration) to formatTime(resource.durationMs))
        }
        val viewOrder = ((resource.meta["views"] as? JsonObject)?.get("order") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: listOf("featured-release", "featured-albums", "full-albums", "music-videos", "playlists", "singles",
                "live-albums", "compilation-albums", "appears-on-albums", "featured-on-albums", "more-to-see", "similar-artists")
        val sections = buildList {
            resource.relationships.forEach { (name, relation) -> appleSection("relationship:$name", name, relation, resource)?.let { add(it) } }
            resource.views.forEach { (name, view) -> appleSection("view:$name", name, view, resource)?.let { add(it) } }
        }.sortedBy {
            when {
                target.kind == "artist" && it.key == "view:latest-release" -> 0
                it.key == "relationship:tracks" || it.key == "view:top-songs" -> 1
                target.kind == "artist" -> viewOrder.indexOf(it.key.substringAfter(':')).takeIf { rank -> rank >= 0 }?.plus(2) ?: Int.MAX_VALUE
                else -> 2
            }
        }
        val description = listOf("description", "plainEditorialNotes", "editorialNotes", "artistBio")
            .firstNotNullOfOrNull { key -> detailPlainText(resource.attributes[key]).takeIf { it.isNotBlank() } }.orEmpty()
        return DetailPage(resource.name, listOf(resource.artist, resource.album).filter { it.isNotBlank() }.distinct().joinToString(" · "),
            resource.artworkUrl(600), description, facts, resource.toTrack(resourceCountry).takeIf { target.kind == "song" }, sections,
            if (target.kind == "music-video") AppText.get(R.string.catalog_music_video_notice) else null,
            country = resourceCountry, artistArtwork = resource.artistArtwork(), contentRating = resource.contentRating)
    }

    private fun appleSection(key: String, name: String, page: AppleCatalogPage, parent: AppleCatalogResource): DetailSection? {
        val entries = page.data.mapNotNull { appleEntry(it, parent.takeIf { name == "tracks" && target.kind == "album" }) }
        if (entries.isEmpty() && page.next.isNullOrBlank()) return null
        return DetailSection(key, page.attributes.detailString("title").takeIf { it.isNotBlank() }
            ?: page.name?.takeIf { it.isNotBlank() } ?: sectionLabel(name), entries,
            page.next?.takeIf { it.isNotBlank() }?.let { DetailCursor.Apple(it, name == "tracks" || name == "top-songs") },
            if (page.data.any { !isSupportedKind(it.type) }) AppText.get(R.string.catalog_non_audio_unsupported) else null)
    }

    private fun appleEntry(resource: AppleCatalogResource, album: AppleCatalogResource? = null, country: String? = resourceCountry): DetailEntry? {
        if (!isSupportedKind(resource.type)) return null
        val entryCountry = if (resource.type == "artists" || resource.type == "albums")
            resource.catalogCountry(null) ?: country.normalizedAppleCountry() else resource.catalogCountry(country)
        val track = resource.toTrack(entryCountry).takeIf { normalizedKind(resource.type) == "song" }?.let { song -> if (album == null) song else song.copy(
            album = song.album.ifBlank { album.name },
            artist = song.artist.ifBlank { album.artist },
            artworkTemplate = song.artworkTemplate ?: album.artwork?.detailString("url")?.replace("{c}", "bb"),
            albumId = album.id,
            albumCountry = if (song.albumId == album.id && song.albumId != "0") song.albumCountry ?: album.catalogCountry(null)
                else album.catalogCountry(null),
            albumArtist = song.albumArtist.ifBlank { album.artist },
            albumContentRating = album.contentRating ?: song.albumContentRating?.takeIf { song.albumId == album.id },
        ) }
        return DetailEntry(DetailTarget(Source.Apple, normalizedKind(resource.type), resource.id, entryCountry),
            resource.name, resource.artist, resource.artworkUrl(600) ?: track?.artwork(600), track, resource.durationMs,
            contentRating = resource.contentRating,
            releaseDate = resource.attributes.detailString("releaseDate").takeIf(String::isNotBlank),
            trackCount = resource.attributes.detailString("trackCount").toIntOrNull()?.takeIf { it >= 0 })
    }

    private suspend fun adapter(): DetailPage = when (target.kind) {
        "song" -> {
            val qqSong = if (target.source == Source.QQ) app.qq.song(target.id) else null
            val info = if (qqSong == null) app.netease.song(target.id)
                else NeteaseSongInfo(json.decodeFromJsonElement<NeteaseSong>(qqSong), qqSong["meta"])
            val song = info.song
            if (song.id != target.id) throw DetailUnavailable(AppText.get(R.string.catalog_wrong_song))
            val metadata = info.meta as? JsonObject
            val track = if (qqSong == null) song.toTrack() else json.decodeFromJsonElement<QqSong>(qqSong).toTrack()
            DetailPage(track.title, song.artists.joinToString(" / ") { it.name }, artwork(song.cover),
                detailPlainText(metadata?.get("intro")), buildList {
                    if (song.album.isNotBlank()) add(AppText.get(R.string.catalog_section_albums) to song.album)
                    if (song.durationMs > 0) add(AppText.get(R.string.catalog_fact_duration) to formatTime(song.durationMs))
                    if (song.vip) add(AppText.get(R.string.catalog_fact_account_requirement) to AppText.get(R.string.catalog_vip))
                    listOf("publishDate" to R.string.catalog_fact_release_date, "genre" to R.string.catalog_fact_genre,
                        "language" to R.string.catalog_fact_language, "company" to R.string.catalog_fact_record_label).forEach { (key, labelRes) ->
                        metadata?.detailString(key)?.takeIf { it.isNotBlank() }?.let { add(AppText.get(labelRes) to it) }
                    }
                }, track, buildList {
                    artistRelations(song.artists)?.let { add(it) }
                    if (song.albumMid.isNotBlank()) add(DetailSection("album", AppText.get(R.string.catalog_album_belongs), listOf(
                        DetailEntry(DetailTarget(target.source, "album", song.albumMid), song.album.ifBlank { AppText.get(R.string.catalog_kind_album) }, artwork = artwork(song.cover)))))
                }, if (song.mv.isNotBlank()) AppText.get(R.string.catalog_music_video_notice) else null)
        }
        "album" -> {
            albumRevision = app.library.snapshot.value.albumMetadataRevision(target.source, target.id)
            val qqAlbum = if (target.source == Source.QQ) app.qq.album(target.id, route = adapterRoute("album")) else null
            val neteaseAlbum = if (qqAlbum == null) app.netease.album(target.id) else null
            val album = neteaseAlbum?.album ?: qqAlbum!!.album
            val albumArtist = album.artists.joinToString(" / ") { it.name }
            if (album.mid != target.id) throw DetailUnavailable(AppText.get(R.string.catalog_wrong_album))
            adapterAlbum = album
            val albumTracks = neteaseAlbum?.toLibraryTracks(target.id) ?: qqAlbum!!.tracks
            val total = album.size
            val more = total != null && total > albumTracks.size
            val next = if (qqAlbum != null && more) DetailCursor.Adapter("album", albumTracks.size, 100, total = total) else null
            requireCurrent()
            if (neteaseAlbum != null && !more) total.libraryTrackCount(albumTracks.size)?.let { count ->
                app.library.recordAlbumMetadata(LibraryAlbumMetadata(target.source, target.id, albumArtist, albumTracks, count,
                    artists = albumArtistHits(target.source, album.artists)), albumRevision)
            }
            DetailPage(appendCatalogSubtitle(album.name, album.subtitle), albumArtist, artwork(album.cover), detailPlainText(JsonPrimitive(album.description)),
                buildList {
                    total?.takeIf { it >= 0 }?.let { add(AppText.get(R.string.catalog_fact_track_count) to it.toString()) }
                    detailDate(album.publishTime)?.let { add(AppText.get(R.string.catalog_fact_release_date) to it) }
                    if (album.language.isNotBlank()) add(AppText.get(R.string.catalog_fact_language) to album.language)
                    if (album.subType.isNotBlank()) add(AppText.get(R.string.catalog_fact_type) to album.subType)
                }, sections = buildList {
                    val incomplete = next == null && more
                    add(DetailSection("tracks", AppText.get(R.string.catalog_section_tracks), albumTracks.map(::songEntry), next,
                        notice = if (incomplete) AppText.get(R.string.catalog_incomplete_tracks) else null, truncated = incomplete))
                    artistRelations(album.artists)?.let { add(it) }
                    album.artists.filter { validCatalogId(target.source, "artist", it.mid) && it.mid != "0" }.distinctBy { it.mid }.forEach { artist ->
                        add(DetailSection("more-by:${artist.mid}", AppText.get(R.string.catalog_section_more_named_artist, artist.name),
                            emptyList(), DetailCursor.Adapter("albums", 0, 30, artist.mid), previewCount = 30))
                    }
                })
        }
        // Profile, songs and albums are independent requests. Keep each cursor on its own route.
        "artist" -> DetailPage("", artistProfilePending = true, sections = listOf(
            DetailSection("songs", AppText.get(R.string.catalog_section_tracks), emptyList(), DetailCursor.Adapter("songs", 0, 50)),
            DetailSection("albums", AppText.get(R.string.catalog_section_albums), emptyList(), DetailCursor.Adapter("albums", 0, 30)),
        ))
        "playlist" -> {
            val result = playlist(0, 100)
            val playlist = result.playlist
            val total = playlist?.trackCount?.takeIf { it > 0 }
            if ((result.more || total != null) && result.songs.isEmpty() ||
                total != null && (result.songs.size > total || !result.more && result.songs.size < total)) {
                throw DetailUnavailable(AppText.get(R.string.catalog_incomplete_tracks))
            }
            DetailPage(playlist?.name?.ifBlank { "${AppText.get(R.string.catalog_kind_playlist)} ${target.id}" } ?: "${AppText.get(R.string.catalog_kind_playlist)} ${target.id}",
                playlist?.creator.orEmpty(), artwork(playlist?.cover.orEmpty()),
                detailPlainText(playlist?.description?.let { JsonPrimitive(it) }),
                buildList {
                    playlist?.let {
                        add(AppText.get(R.string.catalog_fact_track_count) to it.trackCount.toString())
                        detailDate(it.updateTime)?.let { date -> add(AppText.get(R.string.catalog_fact_update_time) to date) }
                    }
                }, sections = listOf(DetailSection("tracks", AppText.get(R.string.catalog_section_tracks), songEntries(result.songs),
                    if (result.more && (total == null || result.songs.size < total))
                        DetailCursor.Adapter("playlist", result.songs.size, 100, total = total) else null)),
                notice = if (playlist == null) AppText.get(R.string.catalog_playlist_missing) else null)
        }
        "podcast" -> {
            if (target.source != Source.Netease) throw DetailUnavailable(AppText.get(R.string.catalog_unsupported_kind))
            val podcast = app.netease.podcast(target.id)
            adapterPodcast = podcast
            val result = app.netease.podcastEpisodes(target.id, podcast = podcast)
            DetailPage(podcast.name, podcast.creator, artwork(podcast.cover), podcast.description,
                buildList {
                    add(AppText.get(R.string.catalog_podcast_episode_count) to podcast.programCount.toString())
                    if (podcast.category.isNotBlank()) add(AppText.get(R.string.catalog_fact_genre) to podcast.category)
                }, sections = listOf(DetailSection("tracks", AppText.get(R.string.catalog_section_episodes),
                    result.episodes.map(::episodeEntry),
                    if (result.more) DetailCursor.Adapter("podcast", result.episodes.size, 100) else null)))
        }
        "episode" -> {
            if (target.source != Source.Netease) throw DetailUnavailable(AppText.get(R.string.catalog_unsupported_kind))
            val episode = app.netease.podcastEpisode(target.id)
            DetailPage(episode.name, episode.creator, artwork(episode.cover), episode.description,
                buildList {
                    if (episode.durationMs > 0) add(AppText.get(R.string.catalog_fact_duration) to formatTime(episode.durationMs))
                    detailDate(episode.createTime)?.let { add(AppText.get(R.string.catalog_fact_release_date) to it) }
                }, song = episode.toTrack(), sections = listOfNotNull(episode.podcast?.let { podcast ->
                    DetailSection("podcast", AppText.get(R.string.catalog_podcast_channel), listOf(
                        DetailEntry(DetailTarget(Source.Netease, "podcast", podcast.id), podcast.name, podcast.creator, artwork(podcast.cover))))
                }), notice = if (episode.mainSong == null) AppText.get(R.string.catalog_unavailable) else null)
        }
        "music-video" -> if (target.source == Source.QQ) qqVideo() else
            throw DetailUnavailable(AppText.get(R.string.catalog_netease_video_unavailable))
        else -> throw DetailUnavailable(AppText.get(R.string.catalog_unsupported_kind))
    }

    private fun episodeEntry(episode: NeteasePodcastEpisode) = DetailEntry(
        DetailTarget(Source.Netease, "episode", episode.id), episode.name, episode.creator,
        artwork(episode.cover), episode.toTrack(), episode.durationMs, detailDate(episode.createTime))

    private fun songEntries(songs: List<NeteaseSong>): List<DetailEntry> = songs.map { song ->
        if (!validCatalogId(target.source, "song", song.id) || song.id == "0" || song.name.isBlank()) {
            throw DetailUnavailable(AppText.get(R.string.catalog_invalid_detail_response))
        }
        val track = if (target.source == Source.QQ) QqSong(song.id, song.name,
            song.artists.map { io.github.kid141252010.fantastic.data.QqArtist(it.name, it.mid, it.avatar) },
            song.album, song.albumMid, song.durationMs, song.cover, subtitle = song.subtitle,
            albumArtist = song.albumArtist, discNumber = song.discNumber, trackNumber = song.trackNumber).toTrack() else song.toTrack()
        songEntry(track)
    }

    private fun songEntry(track: Track) = DetailEntry(DetailTarget(track.source, "song", track.id, track.country),
        track.title, track.artist, track.artwork(160), track)

    private fun albumEntries(albums: List<NeteaseAlbumSummary>): List<DetailEntry> = albums.map {
        if (!validCatalogId(target.source, "album", it.mid) || it.mid == "0" || it.name.isBlank()) {
            throw DetailUnavailable(AppText.get(R.string.catalog_invalid_detail_response))
        }
        DetailEntry(DetailTarget(target.source, "album", it.mid), appendCatalogSubtitle(it.name, it.subtitle),
            it.artists.joinToString(" / ") { artist -> artist.name }, artwork(it.cover))
    }

    private fun artistRelations(artists: List<NeteaseArtistCredit>): DetailSection? {
        val entries = artists.filter { validCatalogId(target.source, "artist", it.mid) && it.mid != "0" }.distinctBy { it.mid }.map {
            DetailEntry(DetailTarget(target.source, "artist", it.mid), it.name, artwork = artwork(it.avatar))
        }
        return entries.takeIf { it.isNotEmpty() }?.let { DetailSection("artists", AppText.get(R.string.catalog_section_artists), it) }
    }

    suspend fun artistArtwork(artistId: String, country: String?): String? {
        requireCurrent()
        if (artistId.isBlank() || artistId == "0") return null
        return when (target.source) {
            Source.Apple -> app.apple.entity(AppleCatalogApi.Entity.Artist, artistId,
                storefront = country.normalizedAppleCountry() ?: storefront)
                .takeIf { it.id == artistId && it.type == "artists" }?.artworkUrl(160)
            Source.Netease -> app.netease.artist(artistId).artist.takeIf { it.mid == artistId }
                ?.let { artwork(it.avatar.ifBlank { it.cover }) }
            Source.QQ -> json.decodeFromJsonElement<NeteaseArtistPage>(app.qq.artistInfo(artistId, route = adapterRoute("artist:$artistId"))).artist
                .takeIf { it.mid == artistId }?.let { artwork(it.avatar.ifBlank { it.cover }) }
        }.also { requireCurrent() }
    }

    suspend fun artistProfile(): DetailPage = providerRequest(chain = 4, source = target.source.ordinal + 1) {
        requireCurrent()
        val result = if (target.source == Source.Netease) app.netease.artist(target.id)
            else json.decodeFromJsonElement<NeteaseArtistPage>(app.qq.artistInfo(target.id, route = adapterRoute("artist:${target.id}")))
        requireCurrent()
        val artist = result.artist
        if (artist.mid != target.id) throw DetailUnavailable(AppText.get(R.string.catalog_wrong_artist))
        DetailPage(artist.name, artist.transNames.joinToString(" / "), artwork(artist.avatar.ifBlank { artist.cover }),
            listOf(artist.briefDesc, artist.description).filter { it.isNotBlank() }.distinct()
                .joinToString("\n\n").let { detailPlainText(JsonPrimitive(it)) },
            buildList {
                if (artist.musicSize > 0) add(AppText.get(R.string.catalog_kind_song) to artist.musicSize.toString())
                if (artist.albumSize > 0) add(AppText.get(R.string.catalog_kind_album) to artist.albumSize.toString())
            })
    }

    private suspend fun artistSongs(offset: Int, limit: Int): NeteaseSongPage = if (target.source == Source.Netease)
        app.netease.artistSongs(target.id, limit, offset, adapterRoute("songs")) else json.decodeFromJsonElement(
            app.qq.artistSongs(target.id, limit, offset, route = adapterRoute("songs")))
    private suspend fun artistAlbums(offset: Int, limit: Int, artistId: String = target.id): NeteaseAlbumList = if (target.source == Source.Netease)
        app.netease.artistAlbums(artistId, limit, offset, adapterRoute("albums:$artistId")) else json.decodeFromJsonElement(
            app.qq.artistAlbums(artistId, limit, offset, route = adapterRoute("albums:$artistId")))
    private suspend fun playlist(offset: Int, limit: Int): NeteasePlaylistPage {
        if (target.source == Source.QQ) return json.decodeFromJsonElement(
            app.qq.playlist(target.id, limit, offset, route = adapterRoute("playlist")))
        val cursor = playlistCursor ?: NeteaseApi.PlaylistCursor().also { playlistCursor = it }
        return app.netease.playlist(target.id, limit, offset, cursor)
    }

    private suspend fun qqVideo(): DetailPage {
        val body = app.qq.musicVideo(target.id)
        val artists = (body["artists"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .map { NeteaseArtistCredit(it.detailString("name"), it.detailString("mid")) }
        return DetailPage(body.detailString("name"), artists.joinToString(" / ") { it.name }, artwork(body.detailString("cover")),
            detailPlainText(body["description"]), listOf(AppText.get(R.string.catalog_fact_release_date) to body.detailString("publishDate")),
            sections = listOfNotNull(artistRelations(artists)),
            notice = AppText.get(R.string.catalog_music_video_metadata_notice))
    }
}

private fun normalizedKind(kind: String): String = when (val value = kind.lowercase(Locale.ROOT)) {
    "songs", "song", "track", "tracks" -> "song"
    "albums", "album" -> "album"
    "artists", "artist" -> "artist"
    "playlists", "playlist" -> "playlist"
    "podcasts", "podcast" -> "podcast"
    "episodes", "episode" -> "episode"
    "music-videos", "music-video", "mv", "mvs" -> "music-video"
    else -> value
}
private fun isSupportedKind(kind: String) = normalizedKind(kind) in setOf("song", "album", "artist", "playlist", "music-video")
private fun kindLabel(kind: String): String = when (normalizedKind(kind)) {
    "song" -> AppText.get(R.string.catalog_kind_song); "album" -> AppText.get(R.string.catalog_kind_album)
    "artist" -> AppText.get(R.string.catalog_kind_artist); "playlist" -> AppText.get(R.string.catalog_kind_playlist)
    "music-video" -> AppText.get(R.string.catalog_kind_video)
    "podcast" -> AppText.get(R.string.catalog_kind_podcast)
    "episode" -> AppText.get(R.string.catalog_kind_episode)
    else -> AppText.get(R.string.catalog_kind_details)
}
private fun sectionLabel(key: String): String = when (key) {
    "tracks" -> AppText.get(R.string.catalog_section_tracks); "top-songs" -> AppText.get(R.string.catalog_section_top_songs)
    "albums", "full-albums" -> AppText.get(R.string.catalog_section_albums)
    "artists", "featured-artists" -> AppText.get(R.string.catalog_section_artists)
    "playlists" -> AppText.get(R.string.catalog_section_playlists)
    "music-videos", "related-videos" -> AppText.get(R.string.catalog_section_videos)
    "more-by-artist" -> AppText.get(R.string.catalog_section_more_artist)
    "more-by-curator" -> AppText.get(R.string.catalog_section_more_curator)
    "similar-artists" -> AppText.get(R.string.catalog_section_similar_artists)
    "other-versions" -> AppText.get(R.string.catalog_section_other_versions)
    "you-might-also-like" -> AppText.get(R.string.catalog_section_recommendations)
    "appears-on", "appears-on-albums", "featured-on-albums" -> AppText.get(R.string.catalog_section_appears_on)
    "singles" -> AppText.get(R.string.catalog_section_singles)
    "latest-release", "featured-release" -> AppText.get(R.string.catalog_section_latest_release)
    "featured-albums" -> AppText.get(R.string.catalog_section_featured_albums)
    "live-albums" -> AppText.get(R.string.catalog_section_live_albums)
    "compilation-albums" -> AppText.get(R.string.catalog_section_compilations)
    "audio-extras" -> AppText.get(R.string.catalog_section_audio_extras)
    "video-extras" -> AppText.get(R.string.catalog_section_video_extras)
    else -> key.replace('-', ' ')
}
private fun JsonObject.detailString(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun detailPlainText(value: JsonElement?): String {
    val text = when (value) {
        is JsonPrimitive -> value.contentOrNull.orEmpty()
        is JsonObject -> listOf("standard", "short", "text").firstNotNullOfOrNull { key ->
            value.detailString(key).takeIf { it.isNotBlank() }
        }.orEmpty()
        else -> ""
    }
    return if ('<' in text) Html.fromHtml(text, Html.FROM_HTML_MODE_COMPACT).toString().trim() else text.trim()
}
private fun artwork(template: String?): String? = template?.takeIf { it.isNotBlank() }
    ?.replace("{w}", "500")?.replace("{h}", "500")?.replace("{c}", "bb")?.replace("{f}", "jpg")
private fun detailDate(value: Long): String? = if (value <= 0) null else try {
    val millis = if (value < 100_000_000_000L) value * 1000 else value
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toString()
} catch (_: Exception) { null }
private fun formatBytes(value: Long): String = if (value >= 1024 * 1024)
    String.format(Locale.getDefault(), "%.1f MB", value.toDouble() / (1024 * 1024)) else "${value / 1024} KB"
private fun detailError(error: Exception): String = when (error) {
    is DetailUnavailable -> error.message ?: AppText.get(R.string.catalog_unavailable_resource)
    is AppleCatalogHttpException -> when (error.statusCode) {
        401, 403 -> AppText.get(R.string.catalog_apple_forbidden)
        404 -> AppText.get(R.string.catalog_apple_not_found)
        else -> AppText.get(R.string.catalog_apple_http_error, error.statusCode)
    }
    is IOException -> error.catalogMessage()
    is kotlinx.serialization.SerializationException -> AppText.get(R.string.catalog_invalid_detail_response)
    is IllegalArgumentException -> AppText.get(R.string.catalog_invalid_config)
    else -> AppText.get(R.string.catalog_load_failed)
}
