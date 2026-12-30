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
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.focus.focusProperties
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
import io.github.kid141252010.fantastic.data.catalogMessage
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.LibraryKey
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.musicProvider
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
    var retryKind by mutableStateOf<SearchCatalog.Kind?>(null)
    var next by mutableStateOf(initialNext)
    var trending by mutableStateOf<List<SearchCatalog.TrendingSearch>>(emptyList())
    var trendingLoaded by mutableStateOf(false)
    var trendingBusy by mutableStateOf(false)
    var trendingError by mutableStateOf<String?>(null)
    var trendingRequest by mutableIntStateOf(0)
    var suggestions by mutableStateOf<List<SearchCatalog.Suggestion>>(emptyList())
    var suggestionError by mutableStateOf<String?>(null)
    var suggestionRequest by mutableIntStateOf(0)
    var busy by mutableStateOf(false)
    var loaded by mutableStateOf(initiallyLoaded)
    var error by mutableStateOf<String?>(null)
    var pageRequest by mutableIntStateOf(0)
    var handledPageRequest = 0
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(app: FantasticApp, rootNavigationRequest: Int, active: Boolean, interactive: Boolean, onOpen: (CatalogHit) -> Unit,
    onOpenLibraryAlbum: (CatalogHit) -> Unit = onOpen,
    showLibrarySources: Boolean = app.prefs.showLibrarySources) {
    var query by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf(Source.Apple) }
    var librarySelected by rememberSaveable { mutableStateOf(false) }
    var kind by rememberSaveable { mutableStateOf<SearchCatalog.Kind?>(null) }
    var editing by remember { mutableStateOf(false) }
    val term = query.trim()
    val selectedKind = kind
    val onlineOverview = !librarySelected && selectedKind == null
    val appleTopResults = onlineOverview && source == Source.Apple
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
    val serverConfig by app.prefs.serverState.collectAsStateWithLifecycle()
    val requestServerConfig = serverConfig
    val providerSummaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val provider = source.musicProvider
    val providerAccount = remember(source, provider?.let(providerSummaries::get)) {
        provider?.let { app.onlineLibraryAdapter(source).currentAccount() }
    }
    val requestIdentity = when {
        librarySelected -> null
        source == Source.Apple -> appleAccount
        else -> requestServerConfig to providerAccount
    }
    fun requireCurrentSource() {
        if (!librarySelected && provider != null &&
            (app.prefs.serverState.value != requestServerConfig ||
                app.onlineLibraryAdapter(source).currentAccount() != providerAccount)) {
            throw CancellationException("Search source changed")
        }
    }
    val overview = remember(term, source, librarySelected, requestIdentity, requestStorefront) { SearchResults() }
    val category = remember(term, source, librarySelected, selectedKind, requestIdentity, requestStorefront) {
        val seed = selectedKind?.let { selected -> overview.groups.firstOrNull { it.kind == selected } }
        SearchResults(seed?.items.orEmpty(), seed?.next, seed != null)
    }
    val result = if (selectedKind == null) overview else category
    val listState = key(result) { rememberLazyListState() }
    // 异步插入建议或排在前面的分组时，只在用户仍停在顶部时取消旧首项锚定。
    fun keepOverviewAtTop() {
        if (onlineOverview && !listState.canScrollBackward && !listState.isScrollInProgress) {
            listState.requestScrollToItem(0)
        }
    }

    fun updateOverviewGroups(groups: List<SearchCatalog.Group>) {
        if (groups.firstOrNull()?.key != result.groups.firstOrNull()?.key) keepOverviewAtTop()
        result.groups = groups
    }

    val player by app.player.state.collectAsStateWithLifecycle()
    val downloadRecords by app.downloads.currentEntries.collectAsStateWithLifecycle()
    val favoriteKeys = remember(librarySnapshot.items) {
        librarySnapshot.items.asSequence().filter { it.isFavorite }.mapTo(HashSet()) { it.key }
    }
    val downloadsByTrack = remember(downloadRecords) { downloadRecords.associateBy { it.track.mediaId } }
    val focus = LocalFocusManager.current
    fun submitSearch(targetKind: SearchCatalog.Kind? = selectedKind) {
        // 同一关键词提交后会移除列表头部的建议，不能沿用建议列表的首项位置。
        if (onlineOverview && targetKind == null) listState.requestScrollToItem(0)
        kind = targetKind
        focus.clearFocus()
    }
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
        requireCurrentSource()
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
                val retryKind = result.retryKind
                if (retryKind != null) {
                    try {
                        val page = search.search(source, retryKind, term, requestStorefront)
                        requireCurrentSource()
                        val groups = result.groups.filterNot { it.kind == retryKind }
                        val updated = if (page.items.isNotEmpty() || page.next != null) {
                            (groups + SearchCatalog.Group(retryKind.id, retryKind.title, retryKind,
                                page.items.distinctBy { "${it.kind}:${it.id}" }, page.next))
                                .sortedBy { it.kind?.ordinal }
                        } else groups
                        updateOverviewGroups(updated)
                        result.failures = result.failures.filterNot { it.kind == retryKind }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        requireCurrentSource()
                        result.failures = (result.failures.filterNot { it.kind == retryKind } +
                            SearchCatalog.GroupFailure(retryKind, e.catalogMessage()))
                            .sortedBy { it.kind.ordinal }
                    } finally {
                        result.retryKind = null
                    }
                } else {
                    val grouped = search.searchAll(source, term, requestStorefront) { partial ->
                        requireCurrentSource()
                        updateOverviewGroups(partial.groups)
                        result.failures = partial.failures
                    }
                    requireCurrentSource()
                    updateOverviewGroups(grouped.groups)
                    result.failures = grouped.failures
                }
                result.loaded = true
            } else if (!result.loaded) {
                val page = search.search(source, selectedKind, term, requestStorefront)
                requireCurrentSource()
                result.items = page.items.distinctBy { "${it.kind}:${it.id}" }
                result.next = page.next
                result.loaded = true
            } else {
                val cursor = result.next ?: return@LaunchedEffect
                val page = search.more(cursor)
                requireCurrentSource()
                val items = (result.items + page.items).distinctBy { "${it.kind}:${it.id}" }
                if ((appleTopResults || source != Source.Apple) && page.next != null && items.size == result.items.size) {
                    throw IOException(AppText.get(R.string.catalog_page_no_progress))
                }
                result.items = items
                result.next = page.next
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            requireCurrentSource()
            result.error = if (source == Source.Apple || librarySelected) e.message ?: AppText.get(R.string.catalog_server_connection)
                else e.catalogMessage()
        } finally {
            result.busy = false
        }
    }

    LaunchedEffect(active, result, editing, librarySelected, result.suggestionRequest, appleSearchBlocked) {
        if (!active || librarySelected || !editing || term.isEmpty() || appleSearchBlocked) {
            result.suggestions = emptyList()
            result.suggestionError = null
            return@LaunchedEffect
        }
        delay(220)
        requireCurrentSource()
        try {
            val suggestions = search.suggestions(source, term, requestStorefront)
            requireCurrentSource()
            if (suggestions.isNotEmpty()) keepOverviewAtTop()
            result.suggestions = suggestions
            result.suggestionError = null
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            requireCurrentSource()
            keepOverviewAtTop()
            result.suggestions = emptyList()
            result.suggestionError = if (source == Source.Apple) AppText.get(R.string.catalog_search_suggestions_failed)
                else failure.catalogMessage()
        }
    }

    LaunchedEffect(active, result, term, librarySelected, source, result.trendingRequest) {
        if (!active || librarySelected || term.isNotEmpty() || source == Source.Apple || result.trendingLoaded) return@LaunchedEffect
        requireCurrentSource()
        result.trendingBusy = true
        result.trendingError = null
        try {
            val trending = search.trendingSearches(source)
            requireCurrentSource()
            result.trending = trending
            result.trendingLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            requireCurrentSource()
            result.trendingError = failure.catalogMessage()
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
                onSearch = { submitSearch() },
                expanded = editing,
                onExpandedChange = { if (!it) focus.clearFocus() },
                modifier = Modifier.fillMaxWidth().focusProperties { canFocus = interactive }.onFocusChanged { editing = it.isFocused }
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
                        onClick = { submitSearch(tab.kind) },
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
                        onOpen = onOpen, searchLanding = true, active = active, interactive = interactive,
                        searchStorefront = requestStorefront.ifEmpty { null })
                }
            }
            return@Column
        }
        key(result) {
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
                    } else if (result.trendingError != null) item("trending-error") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                            Text(result.trendingError ?: stringResource(R.string.catalog_search_hot_rankings_failed), Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { result.trendingRequest++ }) { Text(stringResource(R.string.catalog_retry)) }
                        }
                    } else if (result.trendingLoaded && result.trending.isEmpty()) item("trending-empty") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 24.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.catalog_search_hot_rankings_empty), Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = {
                                result.trendingLoaded = false
                                result.trendingRequest++
                            }) { Text(stringResource(R.string.catalog_retry)) }
                        }
                    } else {
                        itemsIndexed(result.trending, key = { _, entry -> "trending:$source:${entry.query}" }) { index, trending ->
                            Md3MediaRow(
                                title = trending.query,
                                modifier = Modifier.amListDivider(AmSongRowStyle.Search),
                                leading = {
                                    Text((index + 1).toString(),
                                        color = MaterialTheme.colorScheme.tertiary,
                                        style = MaterialTheme.typography.titleMedium)
                                },
                                onClick = { query = trending.query },
                            )
                        }
                    }
                }
                if (librarySelected && librarySnapshot.loading) item("library-loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator() }
                } else if (librarySelected && term.isEmpty()) item("library-prompt") {
                    Md3EmptyState(stringResource(R.string.catalog_library_search_title), stringResource(R.string.catalog_library_search_message), icon = Icons.Rounded.Search)
                }
                if (!librarySelected && editing && result.suggestionError != null) {
                    item("suggestions-error") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                            Text(result.suggestionError ?: stringResource(R.string.catalog_search_suggestions_failed), Modifier.weight(1f),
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
                                contentRating = hit?.contentRating,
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
                                    if (hit != null) {
                                        focus.clearFocus()
                                        onOpen(hit)
                                    } else {
                                        suggestion.query?.let { query = it }
                                        submitSearch()
                                    }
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
                            TextButton(enabled = !result.busy, onClick = {
                                result.retryKind = failure.kind
                                result.pageRequest++
                            }) { Text(stringResource(R.string.catalog_retry)) }
                        }
                    }
                } else {
                    items(result.items, key = { "${it.source}:${it.kind}:${it.id}" }) { hit ->
                        SearchHitRow(app, hit, player, requestStorefront, focus, onOpen, favoriteKeys, downloadsByTrack,
                            librarySelected = librarySelected, onOpenLibraryAlbum = onOpenLibraryAlbum,
                            showLibrarySources = showLibrarySources)
                    }
                }
                val noResults = if (kind == null && !appleTopResults) result.groups.isEmpty() && result.failures.isEmpty()
                    else result.items.isEmpty() && result.next == null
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
        val download = downloadsByTrack[track.mediaId]
        val downloadLabel = when (download?.status) {
            DownloadStatus.Downloading -> download?.percent?.let { stringResource(R.string.catalog_downloading_percent, it) } ?: download?.status?.label.orEmpty()
            null -> null
            else -> download?.status?.label
        }
        AmSongRow(
            title = hit.title,
            contentRating = hit.contentRating ?: track.contentRating,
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
            contentRating = hit.contentRating,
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


