package io.github.kid141252010.fantastic.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.data.AppleHomeDiagnosticSnapshot
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleHomeDiagnostics
import io.github.kid141252010.fantastic.data.AppleHomeRecommendationException
import io.github.kid141252010.fantastic.data.AppleHomeRecommendationFailure
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.MusicProvider
import io.github.kid141252010.fantastic.data.PersonalizedPlaylist
import io.github.kid141252010.fantastic.data.ProviderRecommendations
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.providerRequest
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun HomeScreen(
    app: FantasticApp,
    rootNavigationRequest: Int,
    active: Boolean,
    backEnabled: Boolean,
    onSettings: () -> Unit,
    onOpenApple: (CatalogHit) -> Unit,
) {
    val summaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val owners = remember(summaries) { summaries.mapValues { it.value.sessionId } }
    val providerFeeds = remember { mutableStateMapOf<MusicProvider, ProviderHomeFeed>() }
    val providerRefreshes = remember { mutableStateMapOf<MusicProvider, Int>() }
    var selected by remember(rootNavigationRequest) { mutableStateOf<SelectedProviderPlaylist?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(active, owners, refresh, providerRefreshes.toMap()) {
        if (!active) return@LaunchedEffect
        val activeProviders = owners.keys
        providerFeeds.keys.toList().filterNot { it in activeProviders }.forEach(providerFeeds::remove)
        owners.forEach { (provider, sessionId) ->
            launch {
                val providerRefresh = providerRefreshes[provider] ?: 0
                val cached = providerFeeds[provider]?.takeIf { it.identity == sessionId }
                if (cached?.providerRefresh == providerRefresh && cached.homeRefresh == refresh && (cached.loaded || cached.failed)) return@launch
                providerFeeds[provider] = (cached ?: ProviderHomeFeed(sessionId)).copy(loading = true, failed = false)
                try {
                    val result = providerRequest(chain = 3, source = provider.ordinal + 2) {
                        app.providerClient(provider).recommendations()
                    }
                    if (app.providerAccounts.session(provider)?.sessionId == sessionId) {
                        providerFeeds[provider] = ProviderHomeFeed(sessionId, result, loaded = true, providerRefresh = providerRefresh, homeRefresh = refresh)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (app.providerAccounts.session(provider)?.sessionId == sessionId) {
                        val latest = providerFeeds[provider]?.takeIf { it.identity == sessionId } ?: ProviderHomeFeed(sessionId)
                        providerFeeds[provider] = latest.copy(loading = false, failed = true, providerRefresh = providerRefresh, homeRefresh = refresh)
                    }
                } finally {
                    providerFeeds[provider]?.takeIf { it.identity == sessionId && it.loading }?.let {
                        providerFeeds[provider] = it.copy(loading = false)
                    }
                }
            }
        }
    }
    val appleRuntime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val appleSignedIn = appleRuntime.login == AppleLoginState.SignedIn && !appleRuntime.accountKey.isNullOrBlank()
    val accountRegion = rememberAppleAccountRegion(app, appleRuntime)
    val appleIdentity = app.apple.accountRegionKey(appleRuntime)
    val accountStorefront = accountRegion.country
    var appleFeed by remember(appleIdentity) { mutableStateOf(AppleHomeFeed()) }
    LaunchedEffect(active, appleIdentity, accountStorefront, accountRegion.loading, refresh) {
        if (!active) return@LaunchedEffect
        if (appleIdentity == null) {
            appleFeed = AppleHomeFeed()
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot(signedOut = 1))
            return@LaunchedEffect
        }
        if (accountRegion.loading) {
            appleFeed = AppleHomeFeed(identity = appleIdentity, storefront = accountStorefront, loading = true)
            return@LaunchedEffect
        }
        if (appleFeed.identity != appleIdentity || appleFeed.storefront != accountStorefront) {
            appleFeed = AppleHomeFeed(identity = appleIdentity, storefront = accountStorefront, loading = true)
        } else if ((appleFeed.loaded || appleFeed.failure != null) && appleFeed.attemptedRefresh == refresh) {
            return@LaunchedEffect
        }
        val storefront = accountStorefront
        val cached = appleFeed.takeIf { it.identity == appleIdentity && it.storefront == storefront }
        appleFeed = (cached ?: AppleHomeFeed(identity = appleIdentity, storefront = storefront)).copy(loading = true, failure = null, httpStatus = null)
        try {
            val hits = providerRequest(chain = 3, source = 1) { app.apple.homeRecommendations(storefront) }
            if (app.apple.accountRegionKey() == appleIdentity && app.apple.accountRegionFor().country == storefront) {
                appleFeed = appleFeed.copy(hits = hits, loaded = true, loading = false, failure = null, attemptedRefresh = refresh)
                AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot(httpStatus = 200, successCount = hits.size))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: AppleHomeRecommendationException) {
            appleFeed = appleFeed.copy(loading = false, failure = error.failure, httpStatus = error.httpStatus, attemptedRefresh = refresh)
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot(
                noStorefront = if (error.failure == AppleHomeRecommendationFailure.MissingStorefront) 1 else 0,
                noToken = if (error.failure == AppleHomeRecommendationFailure.MissingToken) 1 else 0,
                httpStatus = error.httpStatus ?: 0,
            ))
        } catch (_: Exception) {
            appleFeed = appleFeed.copy(loading = false, failure = AppleHomeRecommendationFailure.Network, attemptedRefresh = refresh)
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot())
        } finally {
            appleFeed.takeIf { it.identity == appleIdentity && it.storefront == storefront && it.loading }
                ?.let { appleFeed = it.copy(loading = false) }
        }
    }
    LaunchedEffect(owners, selected) {
        val current = selected ?: return@LaunchedEffect
        if (owners[current.playlist.provider] != current.sessionId) selected = null
    }

    val anyAccount = owners.isNotEmpty() || appleSignedIn
    val anyLoading = appleFeed.loading || providerFeeds.values.any { it.loading }
    val playlist = selected?.takeIf { owners[it.playlist.provider] == it.sessionId }?.playlist
    if (playlist != null) {
        val accountId = summaries[playlist.provider]?.accountId ?: return
        RecommendationPlaylist(app, playlist, accountId, active = active, backEnabled = backEnabled, onBack = { selected = null })
        return
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            LargeTitle(AppText.get(R.string.player_home), Modifier.weight(1f))
            if (anyAccount) IconButton(onClick = { refresh++ }, enabled = !anyLoading) {
                Icon(Icons.Rounded.Refresh, AppText.get(R.string.provider_refresh))
            }
            CircularIconButton(onClick = onSettings, modifier = Modifier.padding(end = 8.dp)) {
                Icon(Icons.Rounded.AccountCircle, AppText.get(R.string.player_settings), tint = MaterialTheme.colorScheme.primary)
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = LocalBarsPadding.current,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!anyAccount) item(key = "home-sign-in") { FeedMessage(AppText.get(R.string.home_sign_in_hint)) }
            if (appleSignedIn) item(key = "apple-recommendations") {
                Column {
                    FeedHeading(AppText.get(R.string.home_apple_recommended))
                    val failure = appleFeed.failure?.let { AppleHomeState.Failed(it, appleFeed.httpStatus) }
                    when {
                        appleFeed.hits.isNotEmpty() -> {
                            if (appleFeed.loading) SmallFeedProgress()
                            LazyRow(contentPadding = PaddingValues(horizontal = Dimens.Page), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                items(appleFeed.hits, key = { "apple:${it.kind}:${it.id}" }) { hit ->
                                    RecommendationCard(hit.title, hit.subtitle, hit.artwork) { onOpenApple(hit) }
                                }
                            }
                            if (failure != null) FeedMessage(appleFailureText(failure), error = true)
                        }
                        appleFeed.loading -> RecommendationCardSkeletonRow()
                        failure != null -> FeedMessage(appleFailureText(failure), error = true)
                        appleFeed.loaded -> FeedMessage(AppText.get(R.string.home_apple_empty))
                    }
                }
            }
            MusicProvider.entries.forEach { provider ->
                val sessionId = owners[provider] ?: return@forEach
                val providerRefresh = providerRefreshes[provider] ?: 0
                val feed = providerFeeds[provider]?.takeIf { it.identity == sessionId }
                    ?: ProviderHomeFeed(sessionId, loading = true, providerRefresh = providerRefresh, homeRefresh = refresh)
                item(key = "provider-recommendations:${provider.storageKey}") {
                    ProviderRecommendationSection(
                        app = app,
                        provider = provider,
                        feed = feed,
                        onRefresh = { providerRefreshes[provider] = providerRefresh + 1 },
                        onPlaylist = { entry -> selected = SelectedProviderPlaylist(entry, sessionId) },
                        onRefreshEnabled = !anyLoading,
                    )
                }
            }
        }

    }
}

private data class AppleHomeFeed(
    val identity: AppleCatalogApi.AccountRegionKey? = null,
    val storefront: String? = null,
    val hits: List<CatalogHit> = emptyList(),
    val loaded: Boolean = false,
    val attemptedRefresh: Int = 0,
    val loading: Boolean = false,
    val failure: AppleHomeRecommendationFailure? = null,
    val httpStatus: Int? = null,
)
private data class SelectedProviderPlaylist(val playlist: PersonalizedPlaylist, val sessionId: String)
private data class ProviderHomeFeed(
    val identity: String,
    val recommendations: ProviderRecommendations = ProviderRecommendations(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val failed: Boolean = false,
    val providerRefresh: Int = 0,
    val homeRefresh: Int = 0,
)

private sealed interface AppleHomeState {
    data object Idle : AppleHomeState
    data object Loading : AppleHomeState
    data class Ready(val hits: List<CatalogHit>) : AppleHomeState
    data class Failed(
        val failure: AppleHomeRecommendationFailure,
        val httpStatus: Int? = null,
    ) : AppleHomeState
}

private fun appleFailureText(failed: AppleHomeState.Failed): String = when (failed.failure) {
    AppleHomeRecommendationFailure.MissingStorefront -> AppText.get(R.string.home_apple_storefront_missing)
    AppleHomeRecommendationFailure.MissingToken -> AppText.get(R.string.home_apple_token_missing)
    AppleHomeRecommendationFailure.Http -> failed.httpStatus?.let {
        AppText.get(R.string.home_apple_failed_http, it)
    } ?: AppText.get(R.string.home_apple_failed)
    else -> AppText.get(R.string.home_apple_failed)
}


@Composable
private fun ProviderRecommendationSection(
    app: FantasticApp,
    provider: MusicProvider,
    feed: ProviderHomeFeed,
    onRefresh: () -> Unit,
    onPlaylist: (PersonalizedPlaylist) -> Unit,
    onRefreshEnabled: Boolean,
) {
    val heading = AppText.get(when (provider) {
        MusicProvider.QQ -> R.string.home_qq_recommended
        MusicProvider.Netease -> R.string.home_netease_recommended
    })
    val recommendations = feed.recommendations
    val songs = recommendations.songs
    val songColumns = remember(songs) { songs.chunked(4) }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FeedHeading(heading, Modifier.weight(1f))
            if (feed.loading && feed.loaded) SmallFeedProgress()
        }
        FeedHeading(AppText.get(R.string.home_recommended_playlists))
        when {
            feed.loading && !feed.loaded -> RecommendationCardSkeletonRow()
            feed.failed && !feed.loaded -> {
                FeedMessage(AppText.get(R.string.home_recommendations_failed), error = true)
                TextButton(onClick = onRefresh, enabled = onRefreshEnabled, modifier = Modifier.padding(horizontal = Dimens.Page)) {
                    Text(AppText.get(R.string.provider_refresh))
                }
            }
            recommendations.playlists.isNotEmpty() -> {
                LazyRow(contentPadding = PaddingValues(horizontal = Dimens.Page), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(recommendations.playlists, key = { "playlist:${it.provider}:${it.id}" }) { entry ->
                        RecommendationPlaylistCard(entry) { onPlaylist(entry) }
                    }
                }
            }
            feed.loaded && songs.isEmpty() -> FeedMessage(AppText.get(R.string.provider_no_recommendations))
        }

        FeedHeading(AppText.get(R.string.home_recommended_songs))
        when {
            feed.loading && !feed.loaded -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columnWidth = (maxWidth - Dimens.Page * 2 - 52.dp).coerceIn(224.dp, 360.dp)
                RecommendationSongSkeletonRow(columnWidth)
            }
            songs.isNotEmpty() -> {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columnWidth = (maxWidth - Dimens.Page * 2 - 52.dp).coerceIn(224.dp, 360.dp)
                    LazyRow(contentPadding = PaddingValues(horizontal = Dimens.Page), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        itemsIndexed(songColumns, key = { _, column -> "song-group:${column.first().source}:${column.first().id}" }) { columnIndex, column ->
                            Column(Modifier.width(columnWidth)) {
                                column.forEachIndexed { rowIndex, track ->
                                    key(track.source, track.id) {
                                        RecommendationSongRow(track, showDivider = rowIndex > 0) {
                                            app.player.playQueue(songs, columnIndex * 4 + rowIndex)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (feed.failed && feed.loaded) FeedMessage(AppText.get(R.string.home_recommendations_failed), error = true)
    }
}

@Composable
private fun SmallFeedProgress() {
    CircularProgressIndicator(Modifier.padding(horizontal = Dimens.Page).size(18.dp), strokeWidth = 2.dp)
}

@Composable
private fun RecommendationCardSkeletonRow() {
    LazyRow(contentPadding = PaddingValues(horizontal = Dimens.Page), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items(3, key = { "recommendation-card-skeleton:$it" }) {
            Column(Modifier.width(168.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)))
                Box(Modifier.fillMaxWidth(0.72f).padding(top = 8.dp).height(16.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp)))
                Box(Modifier.fillMaxWidth(0.48f).padding(top = 2.dp).height(13.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp)))
            }
        }
    }
}

@Composable
private fun RecommendationSongSkeletonRow(columnWidth: Dp) {
    LazyRow(contentPadding = PaddingValues(horizontal = Dimens.Page), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items(3, key = { "recommendation-song-skeleton:$it" }) {
            Column(Modifier.width(columnWidth)) {
                repeat(4) { index ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .amListDivider(AmSongRowStyle.Shelf, enabled = index > 0), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(48.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(5.dp)))
                        Column(Modifier.weight(1f).padding(start = 16.dp, end = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Box(Modifier.fillMaxWidth(if (index % 2 == 0) 0.78f else 0.62f).height(16.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp)))
                            Box(Modifier.fillMaxWidth(0.46f).height(12.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp)))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecommendationCard(title: String, subtitle: String, artworkUrl: String?, onClick: () -> Unit) {
    Column(Modifier.width(168.dp).clickable(role = Role.Button, onClick = onClick)) {
        Md3MediaArtwork(artworkUrl, Modifier.fillMaxWidth().aspectRatio(1f), RoundedCornerShape(8.dp))
        Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (subtitle.isNotBlank()) {
            Text(subtitle, Modifier.padding(top = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RecommendationPlaylistCard(playlist: PersonalizedPlaylist, onClick: () -> Unit) {
    RecommendationCard(playlist.title, playlist.creator, playlist.artworkUrl, onClick)
}

@Composable
private fun RecommendationSongRow(track: Track, showDivider: Boolean = true, onPlay: () -> Unit) {
    AmSongRow(title = track.title, subtitle = track.artist, style = AmSongRowStyle.Shelf,
        contentRating = track.contentRating,
        artworkUrl = track.artwork(300), onClick = onPlay, showDivider = showDivider,
        reserveFavoriteSlot = false)
}

@Composable
private fun RecommendationPlaylist(
    app: FantasticApp,
    playlist: PersonalizedPlaylist,
    accountId: String,
    active: Boolean,
    backEnabled: Boolean,
    onBack: () -> Unit,
) {
    var tracks by remember(playlist, accountId) { mutableStateOf<List<Track>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var moreOpen by remember(playlist, accountId) { mutableStateOf(false) }
    var menuTrack by remember(playlist, accountId) { mutableStateOf<Track?>(null) }
    var collectionRemoval by remember(playlist, accountId) { mutableStateOf<CollectionDownloadRemoval?>(null) }
    LaunchedEffect(active, playlist, accountId, refresh) {
        if (!active) return@LaunchedEffect
        loading = true
        error = false
        try {
            tracks = providerRequest(chain = 4, source = playlist.provider.ordinal + 2) {
                app.providerClient(playlist.provider).playlistTracks(playlist.id, accountId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            loading = false
        }
    }
    val downloads = rememberCollectionDownloads(app, tracks)
    val allReady = downloads.tracks.isNotEmpty() && downloads.unavailableCount == 0 &&
        downloads.readyCount == downloads.tracks.size
    val source = when (playlist.provider) {
        MusicProvider.QQ -> Source.QQ
        MusicProvider.Netease -> Source.Netease
    }
    val hit = remember(playlist, source) {
        CatalogHit(source, "playlist", playlist.id, playlist.title, playlist.creator, playlist.artworkUrl)
    }
    BackHandler(enabled = backEnabled && moreOpen) { moreOpen = false }
    BackHandler(enabled = backEnabled && menuTrack != null) { menuTrack = null }
    BackHandler(enabled = backEnabled && collectionRemoval != null) { collectionRemoval = null }
    BackHandler(enabled = backEnabled && !moreOpen && menuTrack == null && collectionRemoval == null, onBack = onBack)

    val count = (if (loading || error) playlist.trackCount else tracks.size.toLong())
        .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    val countLabel = if (count > 0) pluralStringResource(R.plurals.library_count_songs, count, count) else ""
    val caption = listOf(playlist.provider.label(), countLabel).filter { it.isNotBlank() }.joinToString(" · ")
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Md3BackButton(onBack)
            Text(playlist.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            IconButton(onClick = { moreOpen = true }) {
                Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.catalog_action_more, playlist.title))
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = LocalBarsPadding.current) {
            item(key = "playlist-header") {
                AmCollectionHeader(
                    artworkUrl = playlist.artworkUrl,
                    title = playlist.title,
                    subtitle = playlist.creator,
                    caption = caption,
                    description = "",
                    busy = loading,
                    onPlay = tracks.takeIf { it.isNotEmpty() }?.let { queue -> { app.player.playQueue(queue, 0) } },
                    onShuffle = tracks.takeIf { it.isNotEmpty() }?.let { queue -> { app.player.playQueue(queue, 0, shuffle = true) } },
                    onAction = if (downloads.downloadAllowed && downloads.tracks.isNotEmpty() && !allReady) ({ app.downloads.enqueue(downloads.tracks) }) else null,
                    actionLabel = stringResource(R.string.catalog_download),
                    actionReady = allReady,
                    onActionReady = if (allReady) ({ collectionRemoval = downloads.removalRequest(playlist.title) }) else null,
                    readyActionLabel = stringResource(R.string.library_remove_all_downloads_accessibility),
                )
            }
            if (loading) item(key = "playlist-loading") {
                CircularProgressIndicator(Modifier.padding(Dimens.Page))
            }
            if (error) item(key = "playlist-error") {
                FeedMessage(AppText.get(R.string.provider_playlist_failed), error = true)
                TextButton(onClick = { refresh++ }, modifier = Modifier.padding(horizontal = Dimens.Page)) {
                    Text(AppText.get(R.string.provider_refresh))
                }
            }
            if (!loading && !error && tracks.isEmpty()) item(key = "playlist-empty") {
                FeedMessage(AppText.get(R.string.provider_playlist_empty))
            }
            itemsIndexed(tracks, key = { index, _ -> index }) { index, track ->
                AmSongRow(
                    title = track.title,
                    contentRating = track.contentRating,
                    subtitle = track.artist,
                    style = AmSongRowStyle.Collection,
                    artworkUrl = track.artwork(120),
                    onClick = { app.player.playQueue(tracks, index) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DownloadStatusMark(downloads.status(track))
                            AmSongMoreButton(onClick = { menuTrack = track })
                        }
                    },
                )
            }
        }
    }
    if (moreOpen) {
        val dismiss = { moreOpen = false }
        GlassSheet(playlist.title, onDismissRequest = dismiss, showHeader = false) {
            MediaActionContent(
                hit = hit,
                library = app.library,
                tracks = tracks,
                onOnlineChanged = { dismiss(); refresh++ },
                onPlay = if (tracks.isNotEmpty()) ({ dismiss(); app.player.playQueue(tracks, 0) }) else null,
                resolveTracks = {
                    if (tracks.isNotEmpty()) tracks
                    else app.providerClient(playlist.provider).playlistTracks(playlist.id, accountId)
                },
                onDismiss = dismiss,
            )
        }
    }
    menuTrack?.let { track ->
        GlassSheet(track.title, onDismissRequest = { menuTrack = null }, showHeader = false) {
            MediaActionContent(SearchCatalog.trackHit(track), app.library, listOf(track),
                onlinePlaylistId = playlist.id, onPlay = { menuTrack = null; app.player.playQueue(listOf(track), 0) },
                onOnlineChanged = { menuTrack = null; refresh++ },
                onDismiss = { menuTrack = null })
        }
    }
    collectionRemoval?.let { request ->
        CollectionDownloadRemovalDialog(request, onDismiss = { collectionRemoval = null }, onConfirm = {
            app.downloads.removeAll(request.records)
            collectionRemoval = null
        })
    }
}


@Composable
private fun FeedHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(horizontal = Dimens.Page, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun FeedMessage(text: String, error: Boolean = false) {
    Text(text, Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp),
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}
