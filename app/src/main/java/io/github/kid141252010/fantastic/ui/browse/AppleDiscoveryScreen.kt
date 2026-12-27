package io.github.kid141252010.fantastic.ui.browse

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.annotation.StringRes
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.AppleCatalogResource
import io.github.kid141252010.fantastic.data.AppleCatalogResponse
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.catalogCountry
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.Md3MediaSectionHeader
import io.github.kid141252010.fantastic.ui.theme.FontWeightRole
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.util.Locale
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material3.Icon
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.OfflineDownload
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.AmSongRow
import io.github.kid141252010.fantastic.ui.AmSongRowStyle
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.amLabelColor
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.amSecondaryLabelColor
import io.github.kid141252010.fantastic.playback.QueueInsertion
import io.github.kid141252010.fantastic.ui.queueSwipeActions
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.data.providerRequest
import io.github.kid141252010.fantastic.ui.rememberAppleCatalogStorefront
import io.github.kid141252010.fantastic.data.appleLegacyEditorialLink
/** Native Apple editorial catalogue through the signed-in account's device transport. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppleDiscoveryScreen(app: FantasticApp, radio: Boolean, rootNavigationRequest: Int, onOpen: (CatalogHit) -> Unit,
    searchLanding: Boolean = false, modifier: Modifier = Modifier, active: Boolean, interactive: Boolean, searchStorefront: String? = null) {
    val catalogStorefront = rememberAppleCatalogStorefront(app)
    val storefront = searchStorefront?.takeIf { searchLanding } ?: catalogStorefront
    val account by app.appleRuntime.state.collectAsStateWithLifecycle()
    val appleSourceIdentity = remember(account) { app.apple.originCacheKey() }
    val accountScope = app.apple.accountRegionKey(account)
    val librarySnapshot by app.library.snapshot.collectAsStateWithLifecycle()
    val downloads by app.downloads.currentEntries.collectAsStateWithLifecycle()
    val player by app.player.state.collectAsStateWithLifecycle()
    val favoriteSongIds = remember(librarySnapshot) {
        librarySnapshot.items.asSequence()
            .filter { it.key.source == Source.Apple && it.key.kind == "song" && it.isFavorite }
            .map { it.key.id }
            .toSet()
    }
    val downloadsByMediaId = remember(downloads) {
        downloads.associateBy { "${it.track.source.mediaPrefix}:${it.track.id}" }
    }
    val queueActions = queueSwipeActions(player.canEditQueue, player.canAddToQueueSection)
    val carouselColumns = when {
        LocalConfiguration.current.screenWidthDp >= 834 -> 3
        LocalConfiguration.current.screenWidthDp >= 460 -> 2
        else -> 1
    }
    val initialArea = if (searchLanding) AREA_CATEGORIES else if (radio) AREA_RADIO else AREA_NEW
    var area by rememberSaveable(initialArea) { mutableStateOf(initialArea) }
    var stack by remember(initialArea, accountScope) { mutableStateOf(emptyList<BrowseTarget>()) }
    var chartKind by remember(accountScope) { mutableStateOf<String?>(null) }
    var chartCountry by remember(accountScope) { mutableStateOf<String?>(null) }
    var genreId by rememberSaveable { mutableStateOf(ALL_GENRES) }
    var retry by remember { mutableIntStateOf(0) }
    var model by remember(accountScope, storefront) { mutableStateOf<DiscoveryModel?>(null) }
    var loading by remember(accountScope, storefront) { mutableStateOf(true) }
    var error by remember(accountScope, storefront) { mutableStateOf<String?>(null) }
    var loadingMore by remember(accountScope, storefront) { mutableStateOf(false) }
    var moreJob by remember { mutableStateOf<Job?>(null) }
    var settledRequest by remember(initialArea, accountScope) { mutableStateOf<DiscoveryLoadKey?>(null) }
    var settledRetry by remember(initialArea, accountScope) { mutableIntStateOf(-1) }
    var songOptionsEntry by remember(accountScope, storefront) { mutableStateOf<DiscoveryEntry?>(null) }
    val scope = rememberCoroutineScope()

    var handledRootNavigationRequest by rememberSaveable { mutableStateOf(rootNavigationRequest) }
    LaunchedEffect(rootNavigationRequest, active) {
        if (!active) return@LaunchedEffect
        if (handledRootNavigationRequest != rootNavigationRequest) {
            if (stack.isNotEmpty() || area != initialArea || chartKind != null || genreId != ALL_GENRES) {
                moreJob?.cancel()
                moreJob = null
                loadingMore = false
                stack = emptyList()
                area = initialArea
                chartKind = null
                chartCountry = null
                genreId = ALL_GENRES
            }
            handledRootNavigationRequest = rootNavigationRequest
        }
    }
    val target = stack.lastOrNull()

    BackHandler(enabled = interactive && (stack.isNotEmpty() || chartKind != null || area != initialArea)) {
        if (stack.isNotEmpty()) stack = stack.dropLast(1)
        else if (chartKind != null) {
            chartKind = null
            chartCountry = null
            genreId = ALL_GENRES
        } else {
            area = initialArea
            chartCountry = null
            genreId = ALL_GENRES
        }
    }

    val requestCountry = target?.country ?: chartCountry ?: storefront
    val songRowState = remember(favoriteSongIds, downloadsByMediaId, player.mediaId, requestCountry, queueActions) {
        DiscoverySongRowState(favoriteSongIds, downloadsByMediaId, player.mediaId, requestCountry, queueActions)
    }
    val requestKey = DiscoveryLoadKey(requestCountry, radio, area, target, chartKind, genreId, appleSourceIdentity, accountScope)
    LaunchedEffect(active, requestKey, retry) {
        if (!active) return@LaunchedEffect
        val requestIdentity = appleSourceIdentity
        val forceRefresh = settledRequest != requestKey || settledRetry != retry
        if (!forceRefresh) {
            loading = false
            return@LaunchedEffect
        }
        moreJob?.cancel()
        loading = true
        loadingMore = false
        error = null
        try {
            val loaded = providerRequest(chain = 5, source = 1) {
                loadDiscovery(app.apple, requestCountry, radio, area, target, chartKind, genreId)
            }
            currentCoroutineContext().ensureActive()
            if (active && app.apple.originCacheKey() == requestIdentity && app.apple.accountRegionKey() == accountScope) model = loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (active && app.apple.originCacheKey() == requestIdentity && app.apple.accountRegionKey() == accountScope) {
                error = failure.message?.takeIf { it.isNotBlank() } ?: AppText.get(R.string.catalog_discovery_load_failed)
            }
        } finally {
            if (currentCoroutineContext().isActive && active && app.apple.originCacheKey() == requestIdentity && app.apple.accountRegionKey() == accountScope) {
                settledRequest = requestKey
                settledRetry = retry
                loading = false
            }
        }
    }


    LaunchedEffect(active, requestKey, model?.country, chartKind, retry) {
        if (!active) return@LaunchedEffect
        val current = model ?: return@LaunchedEffect
        val kind = chartKind?.takeIf { it in GENRE_CHARTS } ?: return@LaunchedEffect
        val country = current.country ?: return@LaunchedEffect
        try {
            val genres = providerRequest(chain = 5, source = 1) { app.apple.genres(country).data.mapNotNull { resource ->
                resource.attributes.text("name").takeIf(String::isNotBlank)?.let { DiscoveryGenre(resource.id, it) }
            } }
            if (model?.country == country && chartKind == kind) model = model?.copy(
                genres = listOf(DiscoveryGenre(ALL_GENRES, AppText.get(R.string.catalog_discovery_all_genres))) + genres.filterNot { it.id == ALL_GENRES })
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { /* The optional genre picker never clears a successful chart. */ }
    }
    LaunchedEffect(active) {
        if (!active) moreJob?.cancel()
    }




    fun openTarget(destination: BrowseTarget, artwork: String? = null) {
        if (destination.kind == "charts") {
            area = AREA_CHARTS
            chartKind = null
            chartCountry = destination.country
            genreId = ALL_GENRES
            return
        }
        if (destination.kind in CATALOG_TARGETS) {
            onOpen(CatalogHit(
                source = Source.Apple,
                kind = destination.kind,
                id = destination.id,
                title = destination.title,
                artwork = artwork,
                detailOnly = true,
                country = destination.country,
            ))
        } else {
            stack = stack + destination
            chartKind = null
            chartCountry = null
        }
    }

    fun openResource(resource: AppleCatalogResource, country: String?) {
        val editorialTarget = resource.toDiscoveryTarget(country)
        if (editorialTarget != null) {
            openTarget(editorialTarget, resource.artworkUrl(500))
            return
        }
        onOpen(SearchCatalog.appleHit(resource, country))
    }

    fun playSong(entry: DiscoveryEntry) {
        if (app.apple.originCacheKey() == appleSourceIdentity && app.apple.accountRegionKey() == accountScope) appleSongHitForCurrentCountry(entry, requestCountry)?.track?.let(app.player::play)
    }

    fun queueSong(entry: DiscoveryEntry, insertion: QueueInsertion) {
        if (app.apple.originCacheKey() == appleSourceIdentity && app.apple.accountRegionKey() == accountScope) appleSongHitForCurrentCountry(entry, requestCountry)?.track?.let { app.player.insertQueueItems(listOf(it), insertion) }
    }

    fun showSongOptions(entry: DiscoveryEntry) {
        if (app.apple.originCacheKey() == appleSourceIdentity && app.apple.accountRegionKey() == accountScope && appleSongHitForCurrentCountry(entry, requestCountry)?.track != null) songOptionsEntry = entry
    }


    val title = when {
        target != null -> target.title
        radio -> stringResource(R.string.catalog_discovery_radio)
        area == AREA_CHARTS && chartKind != null -> chartLabel(chartKind!!)
        area == AREA_CHARTS -> stringResource(R.string.catalog_discovery_charts)
        area == AREA_CATEGORIES -> stringResource(R.string.catalog_discovery_categories)
        else -> stringResource(R.string.catalog_discovery_new)
    }
    val showBricks = searchLanding && area == AREA_CATEGORIES && target == null
    val bricks = remember(model, showBricks) {
        if (showBricks) model?.sections.orEmpty().flatMap { section -> section.entries.mapNotNull(::categoryBrick) }
        else emptyList()
    }
    val bottom = if (searchLanding) LocalBarsPadding.current.calculateBottomPadding() + 20.dp else 20.dp

    LazyColumn(
        modifier = modifier.fillMaxSize().background(amPageBackground()),
        contentPadding = PaddingValues(bottom = bottom),
    ) {
        if (target != null) item(key = "discovery-detail-heading") {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { Md3BackButton { stack = stack.dropLast(1) } },
                windowInsets = WindowInsets(0, 0, 0, 0),
            )
        } else if (!showBricks) item(key = "discovery-heading") {
            Column(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 10.dp)) {
                Text(title, style = LocalTextStyle.current.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    .withUserFontWeight(FontWeightRole.Title))
                if (!radio && !searchLanding) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DiscoveryTab(R.string.catalog_discovery_tab_new, area == AREA_NEW) {
                            area = AREA_NEW; chartKind = null; chartCountry = null; genreId = ALL_GENRES
                        }
                        DiscoveryTab(R.string.catalog_discovery_tab_charts, area == AREA_CHARTS) {
                            area = AREA_CHARTS; chartKind = null; chartCountry = null; genreId = ALL_GENRES
                        }
                        DiscoveryTab(R.string.catalog_discovery_tab_categories, area == AREA_CATEGORIES) {
                            area = AREA_CATEGORIES; chartKind = null; chartCountry = null; genreId = ALL_GENRES
                        }
                    }
                }
            }
        }

        if (loading && model == null) {
            if (showBricks) {
                item(key = "category-heading") { Md3MediaSectionHeader(stringResource(R.string.catalog_discovery_category_heading)) }
                items(3, key = { "category-skeleton:$it" }) { CategoryBrickSkeletonRow() }
            } else if (area == AREA_CHARTS && chartKind == "songs") {
                items(8, key = { "chart-song-skeleton:$it" }) { DiscoveryChartSongSkeleton() }
            } else {
                items(3, key = { "discovery-shelf-skeleton:$it" }) { DiscoveryShelfSkeleton() }
            }
        } else if (error != null && model == null) {
            item(key = "error") {
                Column(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.catalog_discovery_unable_load), style = LocalTextStyle.current.copy(fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        .withUserFontWeight(FontWeightRole.Title))
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { retry++ }) { Text(stringResource(R.string.catalog_retry)) }
                }
            }
        } else {
            if (model != null && loading) item(key = "refresh-indicator") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                }
            }
            if (model != null && error != null) item(key = "refresh-error") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(error.orEmpty(), Modifier.weight(1f), color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { retry++ }) { Text(stringResource(R.string.catalog_retry)) }
                }
            }
            val current = model
            if (current == null || current.sections.isEmpty() || (showBricks && bricks.isEmpty())) {
                item(key = "empty") {
                    Text(
                        if (radio) stringResource(R.string.catalog_discovery_empty_radio) else stringResource(R.string.catalog_discovery_empty),
                        Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 32.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (showBricks) {
                item(key = "category-heading") { Md3MediaSectionHeader(stringResource(R.string.catalog_discovery_category_heading)) }
                items((bricks.size + 1) / 2, key = { "category-row:$it" }) { row ->
                    Row(Modifier.fillMaxWidth().padding(start = Dimens.Page, end = Dimens.Page, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val first = bricks[row * 2]
                        CategoryBrick(first, Modifier.weight(1f)) { openTarget(first.target) }
                        val second = bricks.getOrNull(row * 2 + 1)
                        if (second == null) Spacer(Modifier.weight(1f))
                        else CategoryBrick(second, Modifier.weight(1f)) { openTarget(second.target) }
                    }
                }
            } else {
                if (chartKind != null && area == AREA_CHARTS && current.genres.isNotEmpty()) {
                    item(key = "genres") {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                .padding(start = Dimens.Page, end = Dimens.Page, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            current.genres.forEach { genre ->
                                FilterChip(
                                    selected = genre.id == genreId,
                                    onClick = { genreId = genre.id },
                                    label = { Text(genre.name, maxLines = 1) },
                                )
                            }
                        }
                    }
                }
                itemsIndexed(current.sections, key = { index, section -> "${section.key}-$index" }) { _, section ->
                    val fullSongChart = area == AREA_CHARTS && chartKind == "songs" && section.hasOnlySongEntries()
                    if (fullSongChart) {
                        Column(Modifier.fillMaxWidth()) {
                            section.entries.forEach { entry ->
                                key(entry.key) {
                                    DiscoverySongRow(
                                        entry = entry,
                                        style = AmSongRowStyle.Chart,
                                        state = songRowState,
                                        modifier = Modifier.fillMaxWidth().padding(end = 16.dp),
                                        onPlaySong = ::playSong,
                                        onSongOptions = ::showSongOptions,
                                        onQueueSong = ::queueSong,
                                    )
                                }
                            }
                        }
                    } else {
                        DiscoveryShelf(
                            section = section,
                            onSelect = { entry ->
                                entry.resource?.let { openResource(it, entry.country) } ?: entry.target?.let(::openTarget)
                            },
                            onPlaySong = ::playSong,
                            onSongOptions = ::showSongOptions,
                            onQueueSong = ::queueSong,
                            onSeeAll = { section.seeAll?.let(::openTarget) },
                            onChart = { kind ->
                                area = AREA_CHARTS
                                chartKind = kind
                                chartCountry = section.country ?: current.country
                                genreId = ALL_GENRES
                            },
                            songRowState = songRowState,
                            carouselColumns = carouselColumns,
                        )
                    }
                }
                if (!current.next.isNullOrBlank()) {
                    item(key = "load-more") {
                        TextButton(
                            onClick = {
                                if (active && !loadingMore) {
                                    loadingMore = true
                                    moreJob = scope.launch {
                                        val pageModel = model
                                        val cursor = pageModel?.next
                                        if (pageModel == null || cursor == null) {
                                            loadingMore = false
                                            return@launch
                                        }
                                        try {
                                            val response = app.apple.page(cursor, params = pageModel.nextParams)
                                            currentCoroutineContext().ensureActive()
                                            if (!active || app.apple.originCacheKey() != appleSourceIdentity || app.apple.accountRegionKey() != accountScope) return@launch
                                            val chart = pageModel.nextChartKind
                                            val page = if (chart != null) response.charts(chart).firstOrNull() else null
                                            val more = page?.data ?: response.data
                                            val first = pageModel.sections.firstOrNull()
                                            val next = page?.next ?: response.next
                                            if (next == cursor) error(AppText.get(R.string.catalog_repeated_page))
                                            if (first == null) model = pageModel.copy(next = next, country = response.requestStorefront ?: pageModel.country)
                                            else {
                                                val appended = (first.entries + more.mapIndexed { index, resource ->
                                                    resource.toEntry(index + first.entries.size, response.requestStorefront ?: pageModel.country)
                                                }).distinctBy { it.key }
                                                if (!next.isNullOrBlank() && appended.size == first.entries.size) {
                                                    error(AppText.get(R.string.catalog_page_no_progress))
                                                }
                                                model = pageModel.copy(
                                                    sections = pageModel.sections.toMutableList().also { sections ->
                                                        sections[0] = first.copy(entries = appended)
                                                    },
                                                    next = next,
                                                    country = response.requestStorefront ?: pageModel.country,
                                                )
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            if (active && app.apple.originCacheKey() == appleSourceIdentity) {
                                                error = failure.message?.takeIf { it.isNotBlank() } ?: AppText.get(R.string.catalog_discovery_next_page_failed)
                                            }
                                        } finally {
                                            if (active && currentCoroutineContext().isActive && app.apple.originCacheKey() == appleSourceIdentity) loadingMore = false
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        ) { Text(if (loadingMore) stringResource(R.string.catalog_discovery_loading_more) else stringResource(R.string.catalog_load_more)) }
                    }
                }
            }
        }
    }

    val menuEntry = songOptionsEntry
    val menuHit = menuEntry?.let { appleSongHitForCurrentCountry(it, requestCountry) }
    val menuTrack = menuHit?.track
    LaunchedEffect(active, menuEntry, requestCountry, appleSourceIdentity, accountScope) {
        if (!active) return@LaunchedEffect
        if (menuEntry != null && menuHit == null) songOptionsEntry = null
    }
    BackHandler(enabled = interactive && menuEntry != null) { songOptionsEntry = null }
    if (active && menuEntry != null && menuHit != null && menuTrack != null) {
        val dismissMenu = { songOptionsEntry = null }
        GlassSheet(menuHit.title, onDismissRequest = dismissMenu, showHeader = false) {
            MediaActionContent(
                hit = menuHit,
                library = app.library,
                tracks = listOf(menuTrack),
                onPlay = {
                    dismissMenu()
                    if (app.apple.accountRegionKey() == accountScope && appleSongHitForCurrentCountry(menuEntry, requestCountry)?.track == menuTrack) {
                        app.player.play(menuTrack)
                    }
                },
                onView = {
                    dismissMenu()
                    if (app.apple.accountRegionKey() == accountScope) appleSongHitForCurrentCountry(menuEntry, requestCountry)?.let(onOpen)
                },
                onOpenRelated = { related ->
                    if (songOptionsEntry == menuEntry &&
                        app.apple.accountRegionKey() == accountScope && appleSongHitForCurrentCountry(menuEntry, requestCountry)?.track != null) {
                        dismissMenu()
                        onOpen(related)
                    }
                },
                onDismiss = dismissMenu,
            )
        }
    }
}

@Composable
private fun CategoryBrickSkeletonRow() {
    Row(
        Modifier.fillMaxWidth().padding(start = Dimens.Page, end = Dimens.Page, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(2) {
            Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                    .background(MaterialTheme.colorScheme.surfaceVariant))
                Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp).fillMaxWidth(0.72f).height(14.dp)
                    .clip(RoundedCornerShape(7.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
            }
        }
    }
}

@Composable
private fun DiscoveryShelfSkeleton() {
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
        Box(Modifier.fillMaxWidth().padding(start = Dimens.Page, end = Dimens.Page, bottom = 8.dp)
            .height(24.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
        LazyRow(contentPadding = PaddingValues(horizontal = Dimens.Page), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(3) {
                Column(Modifier.width(152.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(152.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
                    Box(Modifier.fillMaxWidth(0.72f).height(16.dp).clip(RoundedCornerShape(7.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant))
                    Box(Modifier.fillMaxWidth(0.5f).height(16.dp).clip(RoundedCornerShape(7.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant))
                    Box(Modifier.fillMaxWidth(0.8f).height(12.dp).clip(RoundedCornerShape(7.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant))
                    Box(Modifier.fillMaxWidth(0.46f).height(12.dp).clip(RoundedCornerShape(7.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant))
                }
            }
        }
    }
}

@Composable
private fun DiscoveryChartSongSkeleton() {
    Row(Modifier.fillMaxWidth().height(58.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(16.dp))
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.width(32.dp).height(16.dp).clip(RoundedCornerShape(7.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f).padding(end = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.fillMaxWidth(0.72f).height(16.dp).clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant))
            Box(Modifier.fillMaxWidth(0.48f).height(12.dp).clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant))
        }
        Spacer(Modifier.size(28.dp))
    }
}

@Composable
private fun DiscoveryTab(@StringRes labelRes: Int, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(stringResource(labelRes)) })
}

@Composable
private fun DiscoveryShelf(
    section: DiscoverySection,
    onSelect: (DiscoveryEntry) -> Unit,
    onPlaySong: (DiscoveryEntry) -> Unit,
    onSongOptions: (DiscoveryEntry) -> Unit,
    onQueueSong: (DiscoveryEntry, QueueInsertion) -> Unit,
    onSeeAll: () -> Unit,
    onChart: (String) -> Unit,
    songRowState: DiscoverySongRowState,
    carouselColumns: Int,
) {
    val isFourRowSongShelf = section.editorialKind == "327" && section.hasOnlySongEntries()
    val linkedRoomTitle = isFourRowSongShelf && section.seeAll != null &&
        section.entries.size > carouselColumns * 4
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = Dimens.Page, end = Dimens.Page, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (linkedRoomTitle) {
                Row(
                    Modifier.weight(1f).clickable(role = Role.Button, onClick = onSeeAll),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        section.title,
                        Modifier.weight(1f),
                        color = amLabelColor(),
                        style = LocalTextStyle.current.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            .withUserFontWeight(FontWeightRole.Title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = amLabelColor())
                }
            } else {
                Text(
                    section.title,
                    Modifier.weight(1f),
                    color = amLabelColor(),
                    style = LocalTextStyle.current.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        .withUserFontWeight(FontWeightRole.Title),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isFourRowSongShelf) section.seeAll?.let { TextButton(onClick = onSeeAll) { Text(stringResource(R.string.catalog_see_all)) } }
            }
            section.chartKind?.let { TextButton(onClick = { onChart(it) }) { Text(stringResource(R.string.catalog_see_all)) } }
        }
        section.description?.let {
            Text(it, Modifier.padding(horizontal = Dimens.Page, vertical = 6.dp), color = amSecondaryLabelColor())
        }
        if (section.entries.isNotEmpty()) {
            when {
                isFourRowSongShelf -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val density = LocalDensity.current
                    val viewportPx = with(density) { maxWidth.roundToPx() }
                    val peekPx = with(density) { 52.dp.roundToPx() }
                    val columnWidthPx = (viewportPx - peekPx) / carouselColumns
                    if (columnWidthPx > 0) {
                        val columnWidth = with(density) { columnWidthPx.toDp() }
                        val songColumns = section.entries.chunked(4)
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(start = 0.dp, end = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(0.dp),
                        ) {
                            itemsIndexed(songColumns, key = { _, column -> "song-column:${column.first().key}" }) { _, column ->
                                Column(Modifier.width(columnWidth)) {
                                    column.forEach { entry ->
                                        key(entry.key) {
                                            DiscoverySongRow(
                                                entry = entry,
                                                style = AmSongRowStyle.Shelf,
                                                state = songRowState,
                                                onPlaySong = onPlaySong,
                                                onSongOptions = onSongOptions,
                                                onQueueSong = onQueueSong,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = Dimens.Page),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(section.entries, key = { index, entry -> "${entry.key}-$index" }) { index, entry ->
                                DiscoveryCard(entry, index, onClick = {
                                    if (isSongEntry(entry)) onPlaySong(entry) else onSelect(entry)
                                })
                            }
                        }
                    }
                }
                section.entries.any(::isSongEntry) && !section.hasOnlySongEntries() -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val songRowWidth = maxWidth - Dimens.Page - Dimens.Page
                    if (songRowWidth > 0.dp) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = Dimens.Page),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(section.entries, key = { index, entry -> "${entry.key}-$index" }) { index, entry ->
                                if (isSongEntry(entry)) {
                                    DiscoverySongRow(
                                        entry = entry,
                                        style = AmSongRowStyle.Shelf,
                                        state = songRowState,
                                        modifier = Modifier.width(songRowWidth),
                                        onPlaySong = onPlaySong,
                                        onSongOptions = onSongOptions,
                                        onQueueSong = onQueueSong,
                                    )
                                } else DiscoveryCard(entry, index, onClick = { onSelect(entry) })
                            }
                        }
                    } else {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = Dimens.Page),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(section.entries, key = { index, entry -> "${entry.key}-$index" }) { index, entry ->
                                DiscoveryCard(entry, index, onClick = {
                                    if (isSongEntry(entry)) onPlaySong(entry) else onSelect(entry)
                                })
                            }
                        }
                    }
                }
                section.hasOnlySongEntries() -> Column(Modifier.fillMaxWidth()) {
                    section.entries.forEach { entry ->
                        key(entry.key) {
                            DiscoverySongRow(
                                entry = entry,
                                style = AmSongRowStyle.Shelf,
                                state = songRowState,
                                onPlaySong = onPlaySong,
                                onSongOptions = onSongOptions,
                                onQueueSong = onQueueSong,
                            )
                        }
                    }
                }
                else -> LazyRow(
                    contentPadding = PaddingValues(horizontal = Dimens.Page),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    itemsIndexed(section.entries, key = { index, entry -> "${entry.key}-$index" }) { index, entry ->
                        DiscoveryCard(entry, index, onClick = { onSelect(entry) })
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoverySongRow(
    entry: DiscoveryEntry,
    style: AmSongRowStyle,
    state: DiscoverySongRowState,
    modifier: Modifier = Modifier,
    onPlaySong: (DiscoveryEntry) -> Unit,
    onSongOptions: (DiscoveryEntry) -> Unit,
    onQueueSong: (DiscoveryEntry, QueueInsertion) -> Unit,
) {
    val hit = remember(entry.resource, entry.country, state.storefront) {
        appleSongHitForCurrentCountry(entry, state.storefront)
    }
    val track = hit?.track
    val mediaId = track?.let { "${it.source.mediaPrefix}:${it.id}" }
    val download = mediaId?.let(state.downloadsByMediaId::get)?.takeIf { record ->
        record.track.source == Source.Apple &&
            (record.track.country.normalizedAppleCountry() ?: record.storefront.normalizedAppleCountry()) ==
            track?.country.normalizedAppleCountry()
    }
    val canPlay = track != null
    AmSongRow(
        title = entry.title,
        subtitle = entry.subtitle,
        style = style,
        artworkUrl = entry.artwork,
        rank = entry.rank,
        favorite = entry.resource?.id?.let { it in state.favoriteSongIds } == true,
        playing = mediaId != null && mediaId == state.playerMediaId,
        modifier = modifier,
        onClick = if (canPlay) ({ onPlaySong(entry) }) else null,
        trailing = if (track != null) ({
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                when (download?.status) {
                    DownloadStatus.Ready -> Icon(
                        Icons.Rounded.DownloadDone,
                        contentDescription = stringResource(R.string.catalog_download_status_ready),
                        modifier = Modifier.size(16.dp),
                        tint = amSecondaryLabelColor(),
                    )
                    DownloadStatus.Queued -> CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = amSecondaryLabelColor(),
                    )
                    DownloadStatus.Downloading -> {
                        val percent = download?.percent?.coerceIn(0, 100)
                        if (percent == null) CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = amSecondaryLabelColor(),
                        ) else Text("$percent%", color = amSecondaryLabelColor(), fontSize = 11.sp)
                    }
                    else -> Unit
                }
                AmSongMoreButton(onClick = { onSongOptions(entry) }, enabled = canPlay)
            }
        }) else null,
        queueSwipeActions = if (canPlay) state.queueSwipeActions else emptyList(),
        onQueueSwipe = if (canPlay) ({ insertion -> onQueueSong(entry, insertion) }) else null,
    )
}

@Composable
private fun DiscoveryCard(entry: DiscoveryEntry, index: Int, onClick: () -> Unit) {
    Column(
        Modifier.width(152.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box {
            AsyncImage(
                model = entry.artwork,
                contentDescription = entry.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(152.dp).clip(RoundedCornerShape(8.dp)),
            )
            if (entry.rank > 0) {
                Text(
                    entry.rank.toString(),
                    Modifier.align(Alignment.TopStart).padding(8.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold).withUserFontWeight(FontWeightRole.Title),
                )
            }
        }
        Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = LocalTextStyle.current.copy(fontWeight = FontWeight.Medium).withUserFontWeight(FontWeightRole.Title))
        if (entry.subtitle.isNotBlank()) {
            Text(entry.subtitle, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
    }
}

private data class CategoryBrick(val target: BrowseTarget, val art: String, val color: Color?)

/** Apple SearchLandingPageIntent: real 16:9 subscriptionHero thumbnails, never generic genre placeholders. */
private fun categoryBrick(entry: DiscoveryEntry): CategoryBrick? {
    val target = entry.target ?: return null
    val resource = entry.resource ?: return null
    val attrs = resource.attributes
    val hero = attrs.obj("editorialArtwork")?.obj("subscriptionHero") ?: return null
    val slug = hero.text("url").takeIf { it.startsWith("https://") } ?: return null
    val art = slug.replace("{w}", "520").replace("{h}", "293").replace("{c}", "sr").replace("{f}", "webp")
    val title = when (resource.type) {
        "apple-curators" -> attrs.text("shortName")
        "editorial-items" -> attrs.obj("editorialNotes")?.text("name").orEmpty()
        else -> entry.title
    }.ifBlank { entry.title }.ifBlank { return null }
    val tint = hero.text("bgColor").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { Color((it or 0xff000000).toInt()) }
    return CategoryBrick(target.copy(title = title), art, tint)
}

@Composable
private fun CategoryBrick(brick: CategoryBrick, modifier: Modifier, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = modifier, colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    )) {
        AsyncImage(brick.art, null, Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .background(brick.color ?: MaterialTheme.colorScheme.surfaceContainerHigh), contentScale = ContentScale.Crop)
        Text(
            brick.target.title,
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
private data class DiscoveryLoadKey(
    val country: String,
    val radio: Boolean,
    val area: String,
    val target: BrowseTarget?,
    val chartKind: String?,
    val genreId: String,
    val sourceIdentity: String?,
    val accountScope: AppleCatalogApi.AccountRegionKey?,
)

private data class BrowseTarget(val kind: String, val id: String, val title: String, val country: String? = null)
private data class DiscoveryEntry(
    val key: String,
    val title: String,
    val subtitle: String = "",
    val artwork: String? = null,
    val resource: AppleCatalogResource? = null,
    val target: BrowseTarget? = null,
    val rank: Int = 0,
    val country: String? = null,
)
private data class DiscoverySection(
    val key: String,
    val title: String,
    val entries: List<DiscoveryEntry> = emptyList(),
    val description: String? = null,
    val seeAll: BrowseTarget? = null,
    val chartKind: String? = null,
    val country: String? = null,
    val editorialKind: String? = null,
)
private data class DiscoverySongRowState(
    val favoriteSongIds: Set<String>,
    val downloadsByMediaId: Map<String, OfflineDownload>,
    val playerMediaId: String?,
    val storefront: String,
    val queueSwipeActions: List<QueueInsertion>,
)

private fun DiscoverySection.hasOnlySongEntries(): Boolean = entries.isNotEmpty() && entries.all(::isSongEntry)

private fun isSongEntry(entry: DiscoveryEntry): Boolean = entry.resource?.type == "songs"

private fun appleSongHitForCurrentCountry(entry: DiscoveryEntry, storefront: String): CatalogHit? {
    val resource = entry.resource?.takeIf { it.type == "songs" } ?: return null
    val entryCountry = entry.country.normalizedAppleCountry() ?: return null
    val currentCountry = storefront.normalizedAppleCountry() ?: return null
    if (entryCountry != currentCountry) return null
    val hit = SearchCatalog.appleHit(resource, entryCountry)
    val track = hit.track ?: return null
    if (hit.source != Source.Apple || hit.kind != "song" || hit.id != resource.id ||
        hit.country.normalizedAppleCountry() != currentCountry || track.source != Source.Apple ||
        track.id != resource.id || track.country.normalizedAppleCountry() != currentCountry) return null
    return hit
}
private data class DiscoveryModel(
    val sections: List<DiscoverySection>,
    val next: String? = null,
    val nextChartKind: String? = null,
    val genres: List<DiscoveryGenre> = emptyList(),
    val country: String? = null,
    val nextParams: Map<String, String> = emptyMap(),
)
private data class DiscoveryGenre(val id: String, val name: String)

private suspend fun loadDiscovery(
    api: AppleCatalogApi,
    storefront: String,
    radio: Boolean,
    area: String,
    target: BrowseTarget?,
    chartKind: String?,
    genreId: String,
): DiscoveryModel {
    if (target != null) return loadEditorialTarget(api, storefront, target)
    if (radio) return loadGrouping(api.radio(storefront), AppText.get(R.string.catalog_discovery_radio), storefront)
    return when (area) {
        AREA_CHARTS -> {
            if (chartKind == null) loadChartShelves(api.charts(storefront = storefront), storefront)
            else {
                val response = api.charts(genre = genreId, limit = 25, storefront = storefront)
                val country = response.requestStorefront ?: storefront
                val page = response.charts(chartKind).firstOrNull() ?: return DiscoveryModel(emptyList(), country = country)
                val genres = if (chartKind in GENRE_CHARTS)
                    listOf(DiscoveryGenre(ALL_GENRES, AppText.get(R.string.catalog_discovery_all_genres))) else emptyList()
                DiscoveryModel(
                    sections = listOf(DiscoverySection(
                        key = "chart-$chartKind", title = page.name ?: chartLabel(chartKind),
                        entries = page.data.mapIndexed { index, resource -> resource.toEntry(index + 1, country) },
                        country = country,
                    )), next = page.next, nextChartKind = chartKind, genres = genres, country = country,
                    nextParams = TRACK_PAGE_PARAMS,
                )
            }
        }
        AREA_CATEGORIES -> loadCategories(api.categories(storefront), storefront)
        else -> loadGrouping(api.browse(storefront), AppText.get(R.string.catalog_discovery_new), storefront)
    }
}

private fun loadGrouping(response: AppleCatalogResponse, fallbackTitle: String, requestCountry: String): DiscoveryModel {
    val grouping = response.data.firstOrNull() ?: return DiscoveryModel(emptyList(), country = response.requestStorefront ?: requestCountry)
    val country = grouping.catalogCountry(response.requestStorefront ?: requestCountry)
    val title = grouping.attributes.text("name").ifBlank { fallbackTitle }
    val tab = grouping.relationships["tabs"]?.data?.firstOrNull()
    val elements = tab?.relationships?.get("children")?.data.orEmpty()
    return DiscoveryModel(elements.mapIndexedNotNull { index, element -> editorialSection(element, index, country) }, country = country)
}

private fun editorialSection(element: AppleCatalogResource, index: Int, fallbackCountry: String?): DiscoverySection? {
    val country = element.catalogCountry(fallbackCountry)
    val attrs = element.attributes
    val kind = attrs.text("editorialElementKind")
    val sectionTitle = attrs.text("name").ifBlank { attrs.text("title") }
    val sectionKey = "editorial-$index-${element.id}"
    val entries = when (kind) {
        "316", "385" -> element.relationships["children"]?.data.orEmpty().mapNotNull { child ->
            val content = child.relationships["contents"]?.data?.firstOrNull()
            if (content != null) content.toEntry(0, country)
            else child.toEntry(fallbackCountry = country, attrs = child.attributes, target = child.attributes.obj("link")?.text("url")?.toDiscoveryTarget(), fallbackTitle = child.attributes.text("designTag").ifBlank { child.attributes.text("name") })
        }
        "326", "327", "345", "387" -> element.relationships["contents"]?.data.orEmpty().mapIndexed { i, res -> res.toEntry(i + 1, country) }
        "488" -> element.relationships["children"]?.data.orEmpty().mapNotNull { child ->
            child.relationships["contents"]?.data?.firstOrNull()?.toEntry(0, country)
        }
        else -> emptyList()
    }
    val links = when (kind) {
        "391", "405" -> (attrs["links"] as? JsonArray).orEmpty().mapNotNull { link ->
            val value = link as? JsonObject ?: return@mapNotNull null
            val label = value.text("label")
            val destination = value.text("url").toDiscoveryTarget() ?: return@mapNotNull null
            DiscoveryEntry("link-${destination.kind}-${destination.id}", label.ifBlank { destination.title }, target = destination, country = destination.country)
        }
        else -> emptyList()
    }
    val allEntries = entries + links
    val room = element.relationships["room"]?.data?.firstOrNull()?.let {
        BrowseTarget("room", it.id, it.attributes.text("title").ifBlank { it.attributes.text("name") }.ifBlank { sectionTitle }, it.catalogCountry(country))
    }?.takeIf { allEntries.size >= 6 }
    val description = if (kind == "404") attrs.text("description").plainText() else null
    if (allEntries.isEmpty() && description.isNullOrBlank()) return null
    return DiscoverySection(
        key = sectionKey,
        title = sectionTitle.ifBlank { if (kind == "488") AppText.get(R.string.catalog_discovery_live_radio) else "" },
        entries = allEntries,
        description = description,
        seeAll = room,
        country = country,
        editorialKind = kind,
    )
}

private suspend fun loadCategories(response: AppleCatalogResponse, requestCountry: String): DiscoveryModel {
    val country = response.requestStorefront ?: requestCountry
    val seen = HashSet<String>()
    val sections = response.data.mapIndexedNotNull { index, recommendation ->
        val attrs = recommendation.attributes
        val title = attrs.obj("title")?.text("stringForDisplay").orEmpty()
        val entries = recommendation.relationships["contents"]?.data.orEmpty().mapNotNull { resource ->
            if (!seen.add("${resource.type}:${resource.id}")) return@mapNotNull null
            resource.toEntry(0, recommendation.catalogCountry(country))
        }
        if (entries.isEmpty()) null else DiscoverySection("category-$index-${recommendation.id}", title.ifBlank { AppText.get(R.string.catalog_discovery_recommended) }, entries)
    }
    return DiscoveryModel(sections, country = country)
}

private suspend fun loadEditorialTarget(api: AppleCatalogApi, storefront: String, target: BrowseTarget): DiscoveryModel {
    return when (target.kind) {
        "charts" -> loadChartShelves(api.charts(storefront = storefront), storefront)
        "grouping" -> loadGrouping(api.editorial(AppleCatalogApi.Editorial.Grouping, target.id, storefront), target.title, storefront)
        "room" -> {
            val response = api.editorial(AppleCatalogApi.Editorial.Room, target.id, storefront)
            val room = response.data.firstOrNull()
                ?: return DiscoveryModel(emptyList())
            val country = room.catalogCountry(response.requestStorefront ?: storefront)
            val contents = room.relationships["contents"]
            DiscoveryModel(listOf(DiscoverySection(
                "room-${target.id}", target.title.ifBlank { room.attributes.text("title").ifBlank { room.attributes.text("name") } },
                contents?.data.orEmpty().mapIndexed { index, resource -> resource.toEntry(index + 1, country) },
            )), contents?.next, country = country, nextParams = TRACK_PAGE_PARAMS)
        }
        "multi-room" -> {
            val response = api.editorial(AppleCatalogApi.Editorial.MultiRoom, target.id, storefront)
            val multi = response.data.firstOrNull()
                ?: return DiscoveryModel(emptyList())
            val country = multi.catalogCountry(response.requestStorefront ?: storefront)
            DiscoveryModel(multi.relationships["children"]?.data.orEmpty().mapIndexedNotNull { index, element -> editorialSection(element, index, country) }, country = country)
        }
        "curator" -> {
            val response = api.curator(target.id, storefront)
            val curator = response.data.firstOrNull() ?: return DiscoveryModel(emptyList())
            val country = curator.catalogCountry(response.requestStorefront ?: storefront)
            val grouping = curator.relationships["grouping"]?.data?.firstOrNull()
            if (grouping != null) {
                val tab = grouping.relationships["tabs"]?.data?.firstOrNull()
                val sections = tab?.relationships?.get("children")?.data.orEmpty().mapIndexedNotNull { index, element -> editorialSection(element, index, country) }
                if (sections.isNotEmpty()) DiscoveryModel(sections, country = country) else curatorPlaylists(curator, target, country)
            } else curatorPlaylists(curator, target, country)
        }
        else -> DiscoveryModel(emptyList())
    }
}

private fun curatorPlaylists(curator: AppleCatalogResource, target: BrowseTarget, country: String?): DiscoveryModel {
    val page = curator.relationships["playlists"]
    return DiscoveryModel(
        listOf(DiscoverySection("curator-${target.id}", target.title.ifBlank { curator.name }, page?.data.orEmpty().map { it.toEntry(0, country) })),
        next = page?.next,
        country = country,
    )
}

private fun loadChartShelves(response: AppleCatalogResponse, requestCountry: String): DiscoveryModel {
    val country = response.requestStorefront ?: requestCountry
    val order = listOf("songs", "cityCharts", "dailyGlobalTopCharts", "playlists", "albums", "music-videos")
    val sections = order.mapNotNull { kind ->
        val page = response.charts(kind).firstOrNull() ?: return@mapNotNull null
        if (page.data.isEmpty()) return@mapNotNull null
        DiscoverySection(
            key = "chart-$kind", title = page.name ?: chartLabel(kind),
            entries = page.data.mapIndexed { index, resource -> resource.toEntry(if (kind in RANKED_CHARTS) index + 1 else 0, country) },
            chartKind = kind.takeIf { kind in RANKED_CHARTS }, country = country,
        )
    }
    return DiscoveryModel(sections, country = country)
}

private fun AppleCatalogResource.toEntry(
    rank: Int = 0,
    fallbackCountry: String? = null,
    attrs: JsonObject = attributes,
    target: BrowseTarget? = toDiscoveryTarget(fallbackCountry),
    fallbackTitle: String = "",
): DiscoveryEntry {
    val art = artworkUrl(500) ?: attrs.obj("editorialArtwork")?.let { editorial ->
        sequenceOf("subscriptionHero", "subscriptionCover", "brandLogo").mapNotNull { editorial.obj(it) }
            .firstNotNullOfOrNull { it.artUrl(500, 500) }
    } ?: attrs.obj("artwork")?.artUrl(500, 500)
    return DiscoveryEntry(
        key = "$type:$id",
        title = attrs.text("name").ifBlank { attrs.text("title") }.ifBlank { fallbackTitle }.ifBlank { name },
        subtitle = attrs.text("artistName").ifBlank { attrs.text("curatorName") }.ifBlank {
            attrs.obj("plainEditorialNotes")?.text("short")?.plainText().orEmpty()
        },
        artwork = art,
        resource = takeIf { type != "editorial-elements" },
        target = target,
        rank = rank,
        country = catalogCountry(fallbackCountry),
    )
}


private fun AppleCatalogResource.toDiscoveryTarget(fallbackCountry: String?): BrowseTarget? = when (type) {
    "groupings" -> BrowseTarget("grouping", id, name, catalogCountry(fallbackCountry))
    "rooms" -> BrowseTarget("room", id, name, catalogCountry(fallbackCountry))
    "multirooms" -> BrowseTarget("multi-room", id, name, catalogCountry(fallbackCountry))
    "apple-curators", "curators" -> BrowseTarget("curator", id, name, catalogCountry(fallbackCountry))
    "editorial-items", "activities" -> attributes.text("url").ifBlank {
        attributes.obj("link")?.text("url").orEmpty()
    }.toDiscoveryTarget(fallbackCountry)
    else -> null
}

private fun String.toDiscoveryTarget(fallbackCountry: String? = null): BrowseTarget? {
    if (isBlank()) return null
    val uri = try {
        URI(if (startsWith("/")) "https://music.apple.com$this" else this)
    } catch (_: Exception) {
        return null
    }
    if (uri.scheme != "https" || uri.host?.lowercase(Locale.ROOT) !in setOf("music.apple.com", "itunes.apple.com") || uri.userInfo != null) return null
    appleLegacyEditorialLink(uri, fallbackCountry)?.let { link ->
        val title = if (link.kind == "charts") AppText.get(R.string.catalog_discovery_target_charts)
            else AppText.get(R.string.catalog_discovery_target_grouping)
        return BrowseTarget(link.kind, link.id, title, link.country)
    }
    val parts = uri.path.split('/').filter(String::isNotBlank)
    val cc = parts.firstOrNull()?.takeIf { it.matches(Regex("[a-zA-Z]{2}")) }?.lowercase(Locale.ROOT) ?: return null
    if (cc.length != 2) return null
    val route = parts.drop(1)
    if (route.size < 2) return null
    val (kind, id) = when (route[0].lowercase(Locale.ROOT)) {
        "grouping" -> "grouping" to route.getOrNull(1)
        "room" -> "room" to route.getOrNull(1)
        "multi-room" -> "multi-room" to route.getOrNull(1)
        "curator" -> "curator" to route.lastOrNull()
        "song", "album", "artist", "playlist", "music-video", "station", "post" -> route[0].lowercase(Locale.ROOT) to route.lastOrNull()
        "new" -> if (route.getOrNull(1) == "top-charts") "charts" to "" else return null
        else -> return null
    }
    val validId = id.orEmpty()
    if (kind != "charts" && !validId.matches(Regex("[A-Za-z0-9._-]+"))) return null
    return BrowseTarget(kind, validId, when (kind) {
        "charts" -> AppText.get(R.string.catalog_discovery_target_charts)
        "room", "multi-room" -> AppText.get(R.string.catalog_discovery_target_room)
        "grouping" -> AppText.get(R.string.catalog_discovery_target_grouping)
        else -> AppText.get(R.string.catalog_discovery_target_curator)
    }, cc)
}

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.artUrl(width: Int, height: Int): String? = text("url").takeIf { it.isNotBlank() }
    ?.replace("{w}", width.toString())?.replace("{h}", height.toString())?.replace("{c}", "bb")?.replace("{f}", "jpg")
private fun String.plainText(): String = replace(Regex("<[^>]*>"), " ").replace("&amp;", "&").replace("&quot;", "\"").trim()

private fun chartLabel(kind: String): String = when (kind) {
    "songs" -> AppText.get(R.string.catalog_chart_songs)
    "cityCharts" -> AppText.get(R.string.catalog_chart_city)
    "dailyGlobalTopCharts" -> AppText.get(R.string.catalog_chart_global)
    "playlists" -> AppText.get(R.string.catalog_chart_playlists)
    "albums" -> AppText.get(R.string.catalog_chart_albums)
    "music-videos" -> AppText.get(R.string.catalog_chart_videos)
    else -> kind
}

private const val AREA_NEW = "new"
private const val AREA_CHARTS = "charts"
private const val AREA_CATEGORIES = "categories"
private const val AREA_RADIO = "radio"
private const val ALL_GENRES = "34"
private val GENRE_CHARTS = setOf("songs", "albums", "music-videos")
private val RANKED_CHARTS = setOf("songs", "playlists", "albums", "music-videos")
private val CATALOG_TARGETS = setOf("song", "album", "artist", "playlist", "music-video", "station", "post")
private val TRACK_PAGE_PARAMS = mapOf("include[songs]" to "artists", "relate[songs]" to "albums")
