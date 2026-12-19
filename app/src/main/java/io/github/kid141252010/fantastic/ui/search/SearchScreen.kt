package io.github.kid141252010.fantastic.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.annotation.StringRes
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.ui.browse.AppleDiscoveryScreen
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.LibraryKey
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.ui.library.searchLibrary
import io.github.kid141252010.fantastic.ui.library.librarySubtitle
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.OfflineDownload
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.AmSongRow
import io.github.kid141252010.fantastic.ui.AmSongRowStyle
import io.github.kid141252010.fantastic.ui.amListDivider
import io.github.kid141252010.fantastic.ui.amSecondaryLabelColor
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.AppleRegionPicker
import io.github.kid141252010.fantastic.ui.rememberAppleAccountRegion
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.Md3EmptyState
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaRow
import io.github.kid141252010.fantastic.ui.Md3MediaSectionHeader
import io.github.kid141252010.fantastic.ui.queueSwipeActions
import io.github.kid141252010.fantastic.playback.PlayerState
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

private data class SearchTab(val kind: SearchCatalog.Kind?, @StringRes val labelRes: Int)
private val searchTabs = listOf(
    SearchTab(null, R.string.catalog_kind_all), SearchTab(SearchCatalog.Kind.Artist, R.string.catalog_kind_artist),
    SearchTab(SearchCatalog.Kind.Album, R.string.catalog_kind_album), SearchTab(SearchCatalog.Kind.Song, R.string.catalog_kind_song),
    SearchTab(SearchCatalog.Kind.Playlist, R.string.catalog_kind_playlist), SearchTab(SearchCatalog.Kind.Video, R.string.catalog_kind_video),
)
private data class SearchSource(val source: Source, @StringRes val labelRes: Int)
private val sources = listOf(
    SearchSource(Source.Apple, R.string.catalog_source_apple), SearchSource(Source.QQ, R.string.catalog_source_qq),
    SearchSource(Source.Netease, R.string.catalog_source_netease),
)

private class SearchResults(
    initialItems: List<CatalogHit> = emptyList(),
    initialNext: SearchCatalog.Cursor? = null,
    initiallyLoaded: Boolean = false,
) {
    var items by mutableStateOf(initialItems)
    var groups by mutableStateOf<List<SearchCatalog.Group>>(emptyList())
    var failures by mutableStateOf<List<SearchCatalog.GroupFailure>>(emptyList())
    var next by mutableStateOf(initialNext)
    var trending by mutableStateOf<List<SearchCatalog.TrendingSearch>>(emptyList())
    var trendingLoaded by mutableStateOf(false)
    var trendingBusy by mutableStateOf(false)
    var trendingError by mutableStateOf(false)
    var trendingRequest by mutableIntStateOf(0)
    var suggestions by mutableStateOf<List<SearchCatalog.Suggestion>>(emptyList())
    var suggestionError by mutableStateOf(false)
    var suggestionRequest by mutableIntStateOf(0)
    var busy by mutableStateOf(false)
    var loaded by mutableStateOf(initiallyLoaded)
    var error by mutableStateOf<String?>(null)
    var pageRequest by mutableIntStateOf(0)
    var handledPageRequest = 0
    var playlistBusy by mutableStateOf(false)
    var playlistLoaded by mutableStateOf(false)
    var playlistError by mutableStateOf<String?>(null)
    var playlistRequest by mutableIntStateOf(0)
    var handledPlaylistRequest = 0
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(app: FantasticApp, rootNavigationRequest: Int, active: Boolean, onOpen: (CatalogHit) -> Unit,
    onOpenLibraryAlbum: (CatalogHit) -> Unit = onOpen,
    showLibrarySources: Boolean = app.prefs.showLibrarySources) {
    var query by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf(Source.Apple) }
    var librarySelected by rememberSaveable { mutableStateOf(false) }
    var kind by rememberSaveable { mutableStateOf<SearchCatalog.Kind?>(null) }
    var editing by remember { mutableStateOf(false) }
    val term = query.trim()
    val selectedKind = kind
    val appleTopResults = !librarySelected && source == Source.Apple && selectedKind == null
    val runtime = app.appleRuntime
    val appleAccount by runtime.state.collectAsStateWithLifecycle()
    val appleSearchActive = source == Source.Apple && !librarySelected
    val accountRegionActive = active && appleSearchActive && appleAccount.login == AppleLoginState.SignedIn
    val accountRegion = rememberAppleAccountRegion(app, appleAccount, accountRegionActive)
    val regionOverride by app.prefs.appleSearchRegionOverrideState.collectAsStateWithLifecycle()
    var regionPickerOpen by remember { mutableStateOf(false) }
    val librarySnapshot by app.libraryDisplay.snapshot.collectAsStateWithLifecycle()
    val requestStorefront = if (source == Source.Apple) regionOverride ?: accountRegion.country.orEmpty() else ""
    val appleSearchBlocked = appleSearchActive && requestStorefront.isEmpty()
    val regionLoading = appleSearchBlocked && regionOverride == null &&
        appleAccount.login == AppleLoginState.SignedIn && accountRegion.loading
    val regionError = if (appleSearchBlocked && appleAccount.login == AppleLoginState.SignedIn) accountRegion.error else null
    val regionRequired = AppText.get(R.string.catalog_search_region_required)
    val search = remember(app) { SearchCatalog(app.apple, app.netease, app.qq) }
    val requestIdentity = when {
        librarySelected -> null
        source == Source.Apple -> appleAccount
        else -> app.prefs.baseUrl
    }
    val overview = remember(term, source, librarySelected, requestIdentity, requestStorefront) { SearchResults() }
    val category = remember(term, source, librarySelected, selectedKind, requestIdentity, requestStorefront) {
        val seed = selectedKind?.let { selected -> overview.groups.firstOrNull { it.kind == selected } }
        SearchResults(seed?.items.orEmpty(), seed?.next, seed != null)
    }
    val result = if (selectedKind == null) overview else category
    val player by app.player.state.collectAsStateWithLifecycle()
    val downloadRecords by app.downloads.currentEntries.collectAsStateWithLifecycle()
    val favoriteKeys = remember(librarySnapshot.items) {
        librarySnapshot.items.asSequence().filter { it.isFavorite }.mapTo(HashSet()) { it.key }
    }
    val downloadsByTrack = remember(downloadRecords) { downloadRecords.associateBy { it.track.mediaId } }
    val focus = LocalFocusManager.current
    val searchQueryDescription = stringResource(R.string.catalog_search_query_description)
    val regionDescription = stringResource(R.string.catalog_search_region,
        requestStorefront.uppercase().ifEmpty { regionRequired })
    var handledRootNavigationRequest by rememberSaveable { mutableStateOf(rootNavigationRequest) }
    LaunchedEffect(rootNavigationRequest, active) {
        if (!active) return@LaunchedEffect
        if (handledRootNavigationRequest != rootNavigationRequest) {
            kind = null
            editing = false
            focus.clearFocus()
            handledRootNavigationRequest = rootNavigationRequest
        }
    }

    LaunchedEffect(active, result, result.pageRequest, selectedKind, librarySelected, appleSearchBlocked,
        regionError, regionLoading,
        if (librarySelected) librarySnapshot.items else null, librarySelected && librarySnapshot.loading) {
        if (!active) return@LaunchedEffect
        if (term.isEmpty()) return@LaunchedEffect
        if (appleSearchBlocked) {
            result.busy = regionLoading
            result.loaded = false
            result.error = regionError ?: if (regionLoading) null else regionRequired
            return@LaunchedEffect
        }
        if (!librarySelected && result.loaded && result.pageRequest == result.handledPageRequest) return@LaunchedEffect
        if (!librarySelected && result.loaded && (selectedKind != null || appleTopResults) && result.next == null) return@LaunchedEffect
        if (librarySelected && librarySnapshot.loading) return@LaunchedEffect
        if (result.pageRequest == 0) delay(if (librarySelected) 250 else 330)
        result.busy = true
        result.error = null
        result.handledPageRequest = result.pageRequest
        try {
            if (librarySelected) {
                val groups = withContext(Dispatchers.Default) { searchLibrary(librarySnapshot, term) }.mapNotNull { group ->
                    val kind = when (group.kind) {
                        "artist" -> SearchCatalog.Kind.Artist
                        "album" -> SearchCatalog.Kind.Album
                        "song" -> SearchCatalog.Kind.Song
                        else -> null
                    } ?: return@mapNotNull null
                    SearchCatalog.Group(group.kind, kind.title, kind, group.items)
                }
                result.groups = groups
                result.failures = emptyList()
                if (selectedKind != null) {
                    result.items = groups.firstOrNull { it.kind == selectedKind }?.items.orEmpty()
                    result.next = null
                }
                result.loaded = true
            } else if (selectedKind == null && !appleTopResults) {
                val grouped = search.searchAll(source, term, requestStorefront) { partial ->
                    result.groups = partial.groups
                    result.failures = partial.failures
                }
                result.groups = grouped.groups
                result.failures = grouped.failures
                result.loaded = true
            } else if (!result.loaded) {
                val page = search.search(source, selectedKind, term, requestStorefront)
                result.items = page.items.distinctBy { "${it.kind}:${it.id}" }
                result.next = page.next
                result.loaded = true
            } else {
                val cursor = result.next ?: return@LaunchedEffect
                val page = search.more(cursor)
                val items = (result.items + page.items).distinctBy { "${it.kind}:${it.id}" }
                if (appleTopResults && page.next != null && items.size == result.items.size) {
                    throw IOException(AppText.get(R.string.catalog_page_no_progress))
                }
                result.items = items
                result.next = page.next
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result.error = e.message ?: AppText.get(R.string.catalog_server_connection)
        } finally {
            result.busy = false
        }
    }
    LaunchedEffect(active, overview, appleTopResults, appleSearchBlocked, overview.playlistRequest) {
        if (!active || !appleTopResults || appleSearchBlocked || term.isEmpty()) return@LaunchedEffect
        if (overview.playlistLoaded && overview.playlistRequest == overview.handledPlaylistRequest) return@LaunchedEffect
        if (overview.playlistRequest == 0) delay(330)
        overview.playlistBusy = true
        overview.playlistError = null
        overview.handledPlaylistRequest = overview.playlistRequest
        try {
            val page = search.search(source, SearchCatalog.Kind.Playlist, term, requestStorefront)
            val playlistGroup = SearchCatalog.Group(
                SearchCatalog.Kind.Playlist.id,
                SearchCatalog.Kind.Playlist.title,
                SearchCatalog.Kind.Playlist,
                page.items,
                page.next,
            )
            overview.groups = overview.groups.filterNot { it.kind == SearchCatalog.Kind.Playlist } +
                listOfNotNull(playlistGroup.takeIf { it.items.isNotEmpty() })
            overview.playlistLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            overview.playlistError = e.message ?: AppText.get(R.string.catalog_server_connection)
        } finally {
            overview.playlistBusy = false
        }
    }

    LaunchedEffect(active, result, editing, librarySelected, result.suggestionRequest, appleSearchBlocked) {
        if (!active || librarySelected || !editing || term.isEmpty() || appleSearchBlocked) {
            result.suggestions = emptyList()
            result.suggestionError = false
            return@LaunchedEffect
        }
        delay(220)
        try {
            result.suggestions = search.suggestions(source, term, requestStorefront)
            result.suggestionError = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            result.suggestionError = true
        }
    }

    LaunchedEffect(active, result, term, librarySelected, source, result.trendingRequest) {
        if (!active || librarySelected || term.isNotEmpty() || source == Source.Apple || result.trendingLoaded) return@LaunchedEffect
        result.trendingBusy = true
        result.trendingError = false
        try {
            result.trending = search.trendingSearches(source)
            result.trendingLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            result.trendingError = true
        } finally {
            result.trendingBusy = false
        }
    }

    if (regionPickerOpen && appleSearchActive) {
        AppleRegionPicker(app, accountRegion.country, appleAccount.login == AppleLoginState.SignedIn,
            onDismiss = { regionPickerOpen = false })
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        if (!editing && term.isEmpty()) {
            Text(
                stringResource(R.string.catalog_search_title),
                Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp),
                style = MaterialTheme.typography.headlineLarge,
            )
        }
        Surface(
            Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 8.dp),
            shape = SearchBarDefaults.inputFieldShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            SearchBarDefaults.InputField(
                query = query,
                onQueryChange = { query = it },
                onSearch = { focus.clearFocus() },
                expanded = editing,
                onExpandedChange = { if (!it) focus.clearFocus() },
                modifier = Modifier.fillMaxWidth().onFocusChanged { editing = it.isFocused }
                    .semantics { contentDescription = searchQueryDescription },
                placeholder = { Text(stringResource(R.string.catalog_search_placeholder), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = {
                    if (editing || query.isNotEmpty()) {
                        IconButton(onClick = { query = ""; kind = null; focus.clearFocus() }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.catalog_search_back))
                        }
                    } else Icon(Icons.Rounded.Search, contentDescription = null)
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = ""; kind = null }) {
                                Icon(Icons.Rounded.Close, stringResource(R.string.catalog_search_clear))
                            }
                        }
                        if (active && appleSearchActive) {
                            TextButton(onClick = { focus.clearFocus(); regionPickerOpen = true },
                                modifier = Modifier.semantics { contentDescription = regionDescription }) {
                                Text(requestStorefront.uppercase().ifEmpty { stringResource(R.string.settings_apple_region_short) },
                                    style = MaterialTheme.typography.labelLarge)
                                Icon(Icons.Rounded.ExpandMore, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                },
            )
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = Dimens.Page, vertical = 4.dp)) {
            sources.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = !librarySelected && source == option.source,
                    onClick = {
                        if (option.source == Source.Netease && kind == SearchCatalog.Kind.Video) kind = null
                        librarySelected = false
                        source = option.source
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, sources.size + 1),
                    icon = {},
                ) { Text(stringResource(option.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            SegmentedButton(
                selected = librarySelected,
                onClick = {
                    if (kind in setOf(SearchCatalog.Kind.Playlist, SearchCatalog.Kind.Video)) kind = null
                    librarySelected = true
                },
                shape = SegmentedButtonDefaults.itemShape(sources.size, sources.size + 1),
                icon = {},
            ) { Text(stringResource(R.string.catalog_library_tab), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        if (term.isNotEmpty()) {
            val tabs = remember(source, librarySelected) {
                searchTabs.filter { (librarySelected || source != Source.Netease || it.kind != SearchCatalog.Kind.Video) &&
                    (!librarySelected || it.kind in setOf(null, SearchCatalog.Kind.Artist, SearchCatalog.Kind.Album, SearchCatalog.Kind.Song)) }
            }
            val selected = tabs.indexOfFirst { it.kind == kind }.coerceAtLeast(0)
            SecondaryScrollableTabRow(selectedTabIndex = selected, edgePadding = Dimens.Page) {
                tabs.forEach { tab ->
                    Tab(
                        selected = tab.kind == kind,
                        onClick = { kind = tab.kind; focus.clearFocus() },
                        text = { Text(stringResource(if (tab.kind == null && source == Source.Apple && !librarySelected)
                            R.string.catalog_search_top_results else tab.labelRes), maxLines = 1) },
                    )
                }
            }
        }
        if (term.isEmpty() && !editing && source == Source.Apple && !librarySelected) {
            Box(Modifier.weight(1f)) {
                key(requestStorefront) {
                    AppleDiscoveryScreen(app, radio = false, rootNavigationRequest = rootNavigationRequest,
                        onOpen = onOpen, searchLanding = true, active = active, searchStorefront = requestStorefront.ifEmpty { null })
                }
            }
            return@Column
        }
        key(result) {
            val listState = rememberLazyListState()
            LaunchedEffect(active, result, appleTopResults) {
                if (!active) return@LaunchedEffect
                snapshotFlow {
                    val cursor = result.next
                    val last = result.items.lastOrNull()
                    if (result.loaded && !result.busy && result.error == null && cursor != null && last != null) {
                        val lastKey = "${last.source}:${last.kind}:${last.id}"
                        cursor.takeIf { listState.layoutInfo.visibleItemsInfo.any { it.key == lastKey } }
                    } else null
                }.distinctUntilChanged().collect { cursor ->
                    if (cursor != null) result.pageRequest++
                }
            }
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = LocalBarsPadding.current) {
                if (!librarySelected && term.isEmpty() && source != Source.Apple) {
                    item("trending-title") { Md3MediaSectionHeader(stringResource(R.string.catalog_search_hot_rankings)) }
                    if (result.trendingBusy) item("trending-loading") {
                        Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator() }
                    } else if (result.trendingError) item("trending-error") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.catalog_search_hot_rankings_failed), Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { result.trendingRequest++ }) { Text(stringResource(R.string.catalog_retry)) }
                        }
                    } else {
                        items(result.trending, key = { "trending:${source}:${it.query}" }) { trending ->
                            Md3MediaRow(
                                title = trending.query,
                                modifier = Modifier.amListDivider(AmSongRowStyle.Search),
                                leading = {
                                    Text((result.trending.indexOf(trending) + 1).toString(),
                                        color = MaterialTheme.colorScheme.tertiary,
                                        style = MaterialTheme.typography.titleMedium)
                                },
                                onClick = { kind = null; query = trending.query; focus.clearFocus() },
                            )
                        }
                    }
                }
                if (librarySelected && librarySnapshot.loading) item("library-loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator() }
                } else if (librarySelected && term.isEmpty()) item("library-prompt") {
                    Md3EmptyState(stringResource(R.string.catalog_library_search_title), stringResource(R.string.catalog_library_search_message), icon = Icons.Rounded.Search)
                }
                if (!librarySelected && editing && result.suggestionError) {
                    item("suggestions-error") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.catalog_search_suggestions_failed), Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { result.suggestionRequest++ }) { Text(stringResource(R.string.catalog_retry)) }
                        }
                    }
                }
                if (!librarySelected && editing && result.suggestions.isNotEmpty()) {
                    item("suggestions") { Md3MediaSectionHeader(stringResource(R.string.catalog_search_suggestions)) }
                    items(result.suggestions, key = { "suggestion:${it.hit?.source}:${it.hit?.kind}:${it.hit?.id}:${it.query}" }) { suggestion ->
                        val hit = suggestion.hit
                        if (hit?.track != null) {
                            SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                                librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                            showLibrarySources = showLibrarySources)
                        } else {
                            Md3MediaRow(
                                title = suggestion.title,
                                subtitle = hit?.let {
                                    listOf(stringResource(searchKindLabelRes(it.kind)), it.subtitle).filter(String::isNotBlank).distinct().joinToString(" · ")
                                }.orEmpty(),
                                modifier = Modifier.amListDivider(AmSongRowStyle.Search),
                                leading = {
                                    if (hit == null) Icon(Icons.Rounded.Search, contentDescription = null)
                                    else Md3MediaArtwork(hit.artwork, Modifier.size(48.dp),
                                        shape = if (hit.kind == "artist") CircleShape else MaterialTheme.shapes.small)
                                },
                                trailing = if (hit == null) null else ({ Icon(Icons.Rounded.ChevronRight, contentDescription = null) }),
                                onClick = {
                                    if (appleSearchBlocked) return@Md3MediaRow
                                    focus.clearFocus()
                                    if (hit != null) onOpen(hit) else suggestion.query?.let { query = it }
                                },
                            )
                        }
                    }
                }
                if (kind == null && !appleTopResults) {
                    result.groups.forEach { group ->
                        val previewLimit = when (group.kind) {
                            SearchCatalog.Kind.Song -> 9
                            SearchCatalog.Kind.Video -> 4
                            else -> 6
                        }
                        item(key = "group-title:${group.key}") {
                            Md3MediaSectionHeader(group.title) {
                                if (group.kind != null && (group.items.size > previewLimit || group.next != null)) {
                                    TextButton(onClick = { kind = group.kind; focus.clearFocus() }) { Text(stringResource(R.string.catalog_see_all)) }
                                }
                            }
                        }
                        items(group.items.take(previewLimit), key = { "${group.key}:${it.source}:${it.kind}:${it.id}" }) { hit ->
                            SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                                librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                            showLibrarySources = showLibrarySources)
                        }
                    }
                    items(result.failures, key = { "failure:${it.kind.id}" }) { failure ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.catalog_source_search_failed, failure.kind.title, failure.message), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                            TextButton(enabled = !result.busy, onClick = { result.pageRequest++ }) { Text(stringResource(R.string.catalog_retry)) }
                        }
                    }
                } else if (appleTopResults) {
                    val previewCount = minOf(result.items.size, 6)
                    items(previewCount, key = { index ->
                        val hit = result.items[index]
                        "${hit.source}:${hit.kind}:${hit.id}"
                    }) { index ->
                        val hit = result.items[index]
                        SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                            librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                            showLibrarySources = showLibrarySources)
                    }
                } else {
                    items(result.items, key = { "${it.source}:${it.kind}:${it.id}" }) { hit ->
                        SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                            librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                            showLibrarySources = showLibrarySources)
                    }
                }
                if (appleTopResults) {
                    val playlistGroup = overview.groups.firstOrNull { it.kind == SearchCatalog.Kind.Playlist }
                    if (overview.playlistBusy && !overview.playlistLoaded) item("apple-playlists-loading") {
                        Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator() }
                    }
                    if (playlistGroup != null) {
                        item(key = "group-title:${playlistGroup.key}") {
                            Md3MediaSectionHeader(playlistGroup.title) {
                                if (playlistGroup.items.size > 6 || playlistGroup.next != null) {
                                    TextButton(onClick = { kind = SearchCatalog.Kind.Playlist; focus.clearFocus() }) {
                                        Text(stringResource(R.string.catalog_see_all))
                                    }
                                }
                            }
                        }
                        items(playlistGroup.items.take(6), key = { "${playlistGroup.key}:${it.source}:${it.kind}:${it.id}" }) { hit ->
                            SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                                librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                                showLibrarySources = showLibrarySources)
                        }
                    }
                    if (overview.playlistError != null) item("apple-playlists-error") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.catalog_source_search_failed,
                                SearchCatalog.Kind.Playlist.title, overview.playlistError.orEmpty()),
                                Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                            TextButton(enabled = !overview.playlistBusy, onClick = { overview.playlistRequest++ }) {
                                Text(stringResource(R.string.catalog_retry))
                            }
                        }
                    }
                }
                if (appleTopResults) {
                    val remainingStart = minOf(result.items.size, 6)
                    items(result.items.size - remainingStart, key = { index ->
                        val hit = result.items[remainingStart + index]
                        "${hit.source}:${hit.kind}:${hit.id}"
                    }) { index ->
                        val hit = result.items[remainingStart + index]
                        SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                            librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                            showLibrarySources = showLibrarySources)
                    }
                }
                val hasApplePlaylistResults = appleTopResults && overview.groups.any {
                    it.kind == SearchCatalog.Kind.Playlist && it.items.isNotEmpty()
                }
                val applePlaylistPending = appleTopResults && !overview.playlistLoaded && overview.playlistError == null
                val noResults = if (kind == null && !appleTopResults) result.groups.isEmpty() && result.failures.isEmpty()
                    else result.items.isEmpty() && !hasApplePlaylistResults && !applePlaylistPending &&
                        (!appleTopResults || overview.playlistError == null)
                if (librarySelected && librarySnapshot.persistenceError && result.loaded && result.groups.isEmpty()) item("library-error") {
                    Md3EmptyState(stringResource(R.string.catalog_library_unavailable_title), stringResource(R.string.catalog_library_unavailable_message), icon = Icons.Rounded.ErrorOutline)
                }
                val error = result.error
                if (result.busy) item("loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator() }
                } else if (error != null) item("error") {
                    Md3EmptyState(stringResource(R.string.catalog_search_failed_title), error, icon = Icons.Rounded.ErrorOutline) {
                        FilledTonalButton(onClick = {
                            if (appleSearchBlocked) {
                                if (appleAccount.login == AppleLoginState.SignedIn && regionError != null) accountRegion.retry()
                                else regionPickerOpen = true
                            } else result.pageRequest++
                        }) { Text(stringResource(R.string.catalog_retry)) }
                    }
                } else if (result.loaded && noResults && !(librarySelected && librarySnapshot.persistenceError)) item("empty") {
                    Md3EmptyState(stringResource(R.string.catalog_no_search_results_title), stringResource(R.string.catalog_no_search_results_message), icon = Icons.Rounded.Search)
                } else if (kind != null && result.next != null) item("more") {
                    FilledTonalButton(onClick = { result.pageRequest++ }, modifier = Modifier.padding(Dimens.Page)) {
                        Text(stringResource(R.string.catalog_load_more))
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchHitRow(
    app: FantasticApp,
    hit: CatalogHit,
    player: PlayerState,
    storefront: String,
    focus: FocusManager,
    onOpen: (CatalogHit) -> Unit,
    favoriteKeys: Set<LibraryKey>,
    downloadsByTrack: Map<String, OfflineDownload>,
    librarySelected: Boolean = false,
    onOpenLibraryAlbum: (CatalogHit) -> Unit = onOpen,
    showLibrarySources: Boolean = false,
) {
    val rowModifier = Modifier.amListDivider(AmSongRowStyle.Search)
    val track = hit.track
    var actionsOpen by remember(hit.source, hit.kind, hit.id) { mutableStateOf(false) }
    val latestHit by rememberUpdatedState(hit)
    val latestStorefront by rememberUpdatedState(storefront)
    val queueActions = if (track != null) queueSwipeActions(player.canEditQueue, player.canAddToQueueSection) else emptyList()
    val latestOnOpen by rememberUpdatedState(onOpen)
    val subtitle = if (track != null) {
        if (librarySelected) track.source.librarySubtitle(track.artist, showLibrarySources) else track.artist
    } else {
        val type = stringResource(searchKindLabelRes(hit.kind))
        val details = if (librarySelected) hit.source.librarySubtitle(hit.subtitle, showLibrarySources) else hit.subtitle
        listOf(type, details).filter { it.isNotBlank() }.distinct().joinToString(" · ")
    }
    if (track != null) {
        val libraryKey = LibraryKey(hit.source, "song", hit.id)
        val country = if (track.source == Source.Apple)
            track.country.normalizedAppleCountry() ?: storefront.normalizedAppleCountry() else null
        val download = downloadsByTrack[track.mediaId]?.takeIf { country == null || it.storefront == country }
        val downloadLabel = when (download?.status) {
            DownloadStatus.Downloading -> download?.percent?.let { stringResource(R.string.catalog_downloading_percent, it) } ?: download?.status?.label.orEmpty()
            null -> null
            else -> download?.status?.label
        }
        AmSongRow(
            title = hit.title,
            subtitle = subtitle,
            style = AmSongRowStyle.Search,
            artworkUrl = hit.artwork ?: track.artwork(120),
            favorite = libraryKey in favoriteKeys,
            playing = player.mediaId == track.mediaId,
            modifier = rowModifier,
            showDivider = false,
            onClick = {
                if (!librarySelected && hit.source == Source.Apple && storefront.isEmpty()) return@AmSongRow
                focus.clearFocus()
                app.player.play(track)
            },
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    downloadLabel?.let { Text(it, color = amSecondaryLabelColor(), style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    AmSongMoreButton(onClick = {
                        if (!librarySelected && hit.source == Source.Apple && storefront.isEmpty()) return@AmSongMoreButton
                        focus.clearFocus(); actionsOpen = true
                    }, enabled = librarySelected || hit.source != Source.Apple || storefront.isNotEmpty())
                }
            },
            queueSwipeActions = queueActions,
            onQueueSwipe = { insertion ->
                val latest = latestHit
                if (librarySelected || latest.source != Source.Apple || latestStorefront.isNotEmpty()) {
                    latest.track?.let { app.player.insertQueueItems(listOf(it), insertion) }
                }
            },
        )
    } else {
        Md3MediaRow(
            title = hit.title,
            subtitle = subtitle,
            modifier = rowModifier,
            onClick = {
                if (!librarySelected && hit.source == Source.Apple && storefront.isEmpty()) return@Md3MediaRow
                focus.clearFocus()
                if (librarySelected && hit.kind == "album") onOpenLibraryAlbum(hit) else onOpen(hit)
            },
            leading = {
                Md3MediaArtwork(hit.artwork, Modifier.size(48.dp),
                    shape = if (hit.kind == "artist") CircleShape else MaterialTheme.shapes.small)
            },
            trailing = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) },
        )
    }
    if (track != null && actionsOpen && (librarySelected || hit.source != Source.Apple || storefront.isNotEmpty())) {
        GlassSheet(hit.title, onDismissRequest = { actionsOpen = false }, showHeader = false) {
            MediaActionContent(hit, app.library, listOf(track),
                onPlay = {
                    actionsOpen = false
                    if (hit.source != Source.Apple || librarySelected || storefront.isNotEmpty()) app.player.play(track)
                },
                onView = {
                    actionsOpen = false
                    if (hit.source != Source.Apple || librarySelected || storefront.isNotEmpty()) onOpen(hit)
                },
                onOpenRelated = { related ->
                    if (actionsOpen && latestHit == hit && hit.kind == "song" &&
                        (librarySelected || hit.source != Source.Apple || storefront.isNotEmpty())) {
                        actionsOpen = false
                        latestOnOpen(related)
                    }
                },
                onDismiss = { actionsOpen = false })
        }
    }
}

@StringRes
private fun searchKindLabelRes(kind: String): Int = when (kind.lowercase()) {
    "song", "songs" -> R.string.catalog_kind_song
    "album", "albums" -> R.string.catalog_kind_album
    "artist", "artists" -> R.string.catalog_kind_artist
    "playlist", "playlists" -> R.string.catalog_kind_playlist
    "music-video", "music-videos", "mv" -> R.string.catalog_kind_video
    else -> R.string.catalog_kind_details
}


