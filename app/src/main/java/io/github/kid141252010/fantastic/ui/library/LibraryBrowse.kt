package io.github.kid141252010.fantastic.ui.library
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import androidx.compose.foundation.layout.width
import io.github.kid141252010.fantastic.data.fillRelationCountriesFrom
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import io.github.kid141252010.fantastic.ui.AmSongMoreButton
import io.github.kid141252010.fantastic.ui.amLabelColor
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.amSecondaryLabelColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.ContentRating
import io.github.kid141252010.fantastic.ui.RatedTitle
import io.github.kid141252010.fantastic.data.LibraryEntry
import io.github.kid141252010.fantastic.data.LibraryKey
import io.github.kid141252010.fantastic.data.LibraryPlaylist
import io.github.kid141252010.fantastic.data.MusicLibrarySnapshot
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.compatibleLibraryCountries
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.isSongInAlbum
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3EmptyState
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaSectionHeader
import io.github.kid141252010.fantastic.ui.theme.FontWeightRole
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight

internal enum class LibraryCategory(@StringRes val titleRes: Int, val kind: String?, val icon: ImageVector) {
    Playlists(R.string.library_category_playlists, "playlist", Icons.AutoMirrored.Rounded.QueueMusic),
    Artists(R.string.library_category_artists, "artist", Icons.Rounded.Person),
    Albums(R.string.library_category_albums, "album", Icons.Rounded.Album),
    Songs(R.string.library_category_songs, "song", Icons.Rounded.MusicNote),
    Downloads(R.string.library_category_downloads, null, Icons.Rounded.Download),
    Videos(R.string.library_category_videos, "music-video", Icons.Rounded.VideoLibrary);

    val title: String get() = AppText.get(titleRes)
}

/** Album entries include saved songs with a known album ID. The projection never alters the snapshot. */
internal fun libraryAlbums(entries: List<LibraryEntry>): List<LibraryEntry> {
    val albums = LinkedHashMap<LibraryKey, LibraryEntry>()
    for (entry in entries) if (entry.hit.kind == "album") albums[entry.key] = entry
    val authoritativeArtists = HashSet<LibraryKey>()
    val memberCountries = entries.asSequence().filter { it.hit.kind == "song" }.mapNotNull { it.hit.track }
        .filter { it.source == Source.Apple && it.albumId.isNotBlank() && it.albumId != "0" }
        .groupBy { LibraryKey(it.source, "album", it.albumId) }
        .mapValues { (_, tracks) -> tracks.mapNotNull { it.country.normalizedAppleCountry() }.toSet().singleOrNull() }
    for (entry in entries) {
        if (entry.hit.kind != "song") continue
        val track = entry.hit.track ?: continue
        if (!entry.isSongInAlbum(track.source, track.albumId) || track.album.isBlank()) continue
        val key = LibraryKey(track.source, "album", track.albumId)
        val album = albums[key]
        val artwork = album?.hit?.artwork ?: track.artwork(500) ?: entry.hit.artwork
        val artist = if (track.albumArtist.isNotBlank() && authoritativeArtists.add(key)) track.albumArtist
            else album?.hit?.subtitle?.ifBlank { track.artist } ?: track.artist
        albums[key] = if (album == null) {
            LibraryEntry(CatalogHit(track.source, "album", track.albumId, track.album, artist, artwork,
                country = memberCountries[key], contentRating = track.albumContentRating),
                entry.addedAt, playlistOnly = entry.playlistOnly)
        } else {
            val addedAt = when {
                album.playlistOnly && !entry.playlistOnly -> entry.addedAt
                entry.playlistOnly && !album.playlistOnly -> album.addedAt
                else -> maxOf(album.addedAt, entry.addedAt)
            }
            album.copy(hit = album.hit.copy(subtitle = artist, artwork = artwork,
                contentRating = album.hit.contentRating ?: track.albumContentRating), addedAt = addedAt,
                playlistOnly = album.playlistOnly && entry.playlistOnly)
        }
    }
    return albums.values.map { entry ->
        if (entry.hit.source != Source.Apple || entry.hit.country != null) entry
        else entry.copy(hit = entry.hit.copy(country = memberCountries[entry.key]))
    }
}

internal fun libraryAlbumTracks(album: LibraryEntry, entries: List<LibraryEntry>): List<Track> {
    val saved = entries.asSequence().filter { it.isSongInAlbum(album.hit.source, album.hit.id) }.mapNotNull { entry ->
        val track = entry.hit.track ?: return@mapNotNull null
        val rating = track.contentRating ?: entry.hit.contentRating
        val albumRating = track.albumContentRating ?: album.hit.contentRating?.takeIf {
            compatibleLibraryCountries(track.country, album.hit.country)
        }
        if (rating == track.contentRating && albumRating == track.albumContentRating) track
        else track.copy(contentRating = rating, albumContentRating = albumRating)
    }.toList()
    return orderLibraryAlbumTracks(saved, album.albumTracks)
}

internal fun orderLibraryAlbumTracks(savedTracks: List<Track>, referenceTracks: List<Track>): List<Track> {
    if (savedTracks.isEmpty()) return savedTracks
    val sourceOrder = HashMap<Triple<Source, String, String>, Int>(referenceTracks.size)
    referenceTracks.forEachIndexed { index, track -> sourceOrder.putIfAbsent(Triple(track.source, track.albumId, track.id), index) }
    val tracks = savedTracks.map { track ->
        val reference = sourceOrder[Triple(track.source, track.albumId, track.id)]?.let(referenceTracks::get)
            ?.takeIf { compatibleLibraryCountries(track.country, it.country) }
        if (reference == null) track else track.copy(
            albumArtist = track.albumArtist.ifBlank { reference.albumArtist },
            discNumber = track.discNumber.takeIf { it > 0 } ?: reference.discNumber,
            trackNumber = track.trackNumber.takeIf { it > 0 } ?: reference.trackNumber,
            contentRating = track.contentRating ?: reference.contentRating,
            albumContentRating = track.albumContentRating ?: reference.albumContentRating,
            country = track.country ?: reference.country,
        ).fillRelationCountriesFrom(reference)
    }
    val compatibleOrder = tracks.associate { track ->
        val key = Triple(track.source, track.albumId, track.id)
        key to sourceOrder[key]?.takeIf { compatibleLibraryCountries(track.country, referenceTracks[it].country) }
    }
    if (tracks.none { it.discNumber > 0 || it.trackNumber > 0 || compatibleOrder[Triple(it.source, it.albumId, it.id)] != null }) return tracks
    return tracks.sortedWith(compareBy<Track> { it.discNumber <= 0 }.thenBy { it.discNumber }
        .thenBy { it.trackNumber <= 0 }.thenBy { it.trackNumber }
        .thenBy { compatibleOrder[Triple(it.source, it.albumId, it.id)] ?: Int.MAX_VALUE })
}

internal val LibraryEntry.stableKey: String get() = "${hit.source.name}:${hit.kind}:${hit.id}"

internal fun LibraryPlaylist.coverUrl(): String? = tracks.firstNotNullOfOrNull { item ->
    item.hit.track?.artwork(480) ?: item.hit.artwork
}

internal fun LibraryPlaylist.caption(): String {
    val count = if (tracks.any { it.hit.kind != "song" })
        AppText.quantity(R.plurals.library_count_items, tracks.size, tracks.size)
    else AppText.quantity(R.plurals.library_count_songs, tracks.size, tracks.size)
    return source?.librarySubtitle(count, showSource = true) ?: count
}

private sealed interface RecentCollection {
    val time: Long
    val key: String

    data class Catalog(val entry: LibraryEntry) : RecentCollection {
        override val time get() = entry.addedAt
        override val key get() = entry.stableKey
    }

    data class Local(val playlist: LibraryPlaylist) : RecentCollection {
        override val time get() = playlist.createdAt
        override val key get() = "local:${playlist.id}"
    }
}

@Composable
internal fun LibraryHome(
    snapshot: MusicLibrarySnapshot,
    albums: List<LibraryEntry>,
    modifier: Modifier,
    onCategory: (LibraryCategory) -> Unit,
    onCatalog: (CatalogHit) -> Unit,
    onCatalogOptions: (LibraryEntry) -> Unit,
    onPlaylist: (LibraryPlaylist) -> Unit,
    notice: (@Composable () -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    showLibrarySources: Boolean,
) {
    val showVideos = remember(snapshot.items) { snapshot.items.any { it.hit.kind == "music-video" } }
    val categories = remember(showVideos) {
        LibraryCategory.entries.filter { it != LibraryCategory.Videos || showVideos }
    }
    val recent = remember(albums, snapshot.items, snapshot.playlists) {
        buildList<RecentCollection> {
            albums.forEach { if (!it.playlistOnly) add(RecentCollection.Catalog(it)) }
            snapshot.items.forEach { if (it.hit.kind == "playlist") add(RecentCollection.Catalog(it)) }
            snapshot.playlists.forEach { add(RecentCollection.Local(it)) }
        }.sortedByDescending { it.time }
    }
    val gridState = rememberLazyGridState()
    val floatingActions by remember(gridState) { derivedStateOf { gridState.firstVisibleItemIndex > 0 } }
    val configuration = LocalConfiguration.current
    val horizontalPadding = if (configuration.screenWidthDp < 360) 16.dp else Dimens.Page
    Box(modifier.fillMaxSize()) {
        LibraryCoverGrid(Modifier, state = gridState, topPadding = 0.dp, horizontalPadding = horizontalPadding) {
            item(key = "library_title_key", span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.library_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge.copy(
                        fontSize = 34.sp, lineHeight = 41.sp, fontWeight = FontWeight.Bold).withUserFontWeight(FontWeightRole.Title))
                    if (!floatingActions) actions()
                }
            }
            item(key = "library-categories", span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
                    categories.forEach { category -> LibraryCategoryRow(category) { onCategory(category) } }
                }
            }
            if (notice != null) item(key = "notice", span = { GridItemSpan(maxLineSpan) }) { notice() }
            item(key = "recent-title", span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(R.string.library_recently_added), Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 14.dp)
                    .semantics { heading() }, color = amLabelColor(), style = MaterialTheme.typography.titleLarge)
            }
            if (snapshot.loading) item(key = "loading", span = { GridItemSpan(maxLineSpan) }) { LibraryLoading() }
            else if (recent.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                Md3EmptyState(stringResource(R.string.library_empty_recent), stringResource(R.string.library_empty_recent_detail))
            }
            items(recent, key = { it.key }) { collection ->
                when (collection) {
                    is RecentCollection.Catalog -> CatalogCoverCard(collection.entry, onCatalog, onCatalogOptions, showLibrarySources)
                    is RecentCollection.Local -> {
                        val playlist = collection.playlist
                        LibraryCoverCard(playlist.name, playlist.caption(), playlist.coverUrl(), Icons.AutoMirrored.Rounded.QueueMusic) {
                            onPlaylist(playlist)
                        }
                    }
                }
            }
        }
        if (floatingActions) Row(Modifier.align(Alignment.TopEnd).padding(top = 16.dp, end = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically, content = actions)
    }


}
@Composable
internal fun LibraryCategoryRow(category: LibraryCategory, onClick: () -> Unit) {
    LibraryCategoryRow(category.title, category.icon, onClick)
}

@Composable
internal fun LibraryCategoryRow(title: String, icon: ImageVector, onClick: () -> Unit) {
    val categoryTextPadding = if (LocalConfiguration.current.screenWidthDp >= 600) 12.dp else 10.dp
    val dividerColor = if (amPageBackground() == Color.Black) Color(0xA6545458) else Color(0x4A3C3C43)
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(40.dp).padding(6.dp), tint = amLabelColor())
        Spacer(Modifier.width(5.dp))
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.padding(vertical = categoryTextPadding), color = amLabelColor(),
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 22.sp).withUserFontWeight())
            HorizontalDivider(thickness = .5.dp, color = dividerColor)
        }
    }
}

@Composable
internal fun LibraryAlbumsGrid(
    albums: List<LibraryEntry>,
    favoritesOnly: Boolean,
    loading: Boolean,
    modifier: Modifier,
    onCatalog: (CatalogHit) -> Unit,
    onCatalogOptions: (LibraryEntry) -> Unit,
    notice: (@Composable () -> Unit)?,
    showLibrarySources: Boolean,
) {
    LibraryCoverGrid(modifier) {
        if (notice != null) item(key = "notice", span = { GridItemSpan(maxLineSpan) }) { notice() }
        if (loading) item(key = "loading", span = { GridItemSpan(maxLineSpan) }) { LibraryLoading() }
        else if (albums.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
            if (favoritesOnly) Md3EmptyState(stringResource(R.string.library_empty_favorites_for_category, stringResource(R.string.library_category_albums)),
                stringResource(R.string.library_empty_favorites_hint, stringResource(R.string.library_category_albums)), icon = Icons.Rounded.Album)
            else Md3EmptyState(stringResource(R.string.library_empty_category, stringResource(R.string.library_category_albums)),
                stringResource(R.string.library_empty_category_detail, stringResource(R.string.library_category_albums)), icon = Icons.Rounded.Album)
        }
        items(albums, key = { it.stableKey }) { CatalogCoverCard(it, onCatalog, onCatalogOptions, showLibrarySources) }
    }
}

@Composable
internal fun LibraryCoverGrid(
    modifier: Modifier,
    state: LazyGridState = rememberLazyGridState(),
    topPadding: Dp = 8.dp,
    horizontalPadding: Dp = Dimens.Page,
    content: LazyGridScope.() -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(128.dp),
        modifier = modifier.fillMaxSize().background(amPageBackground()),
        state = state,
        contentPadding = PaddingValues(start = horizontalPadding, end = horizontalPadding, top = topPadding,
            bottom = LocalBarsPadding.current.calculateBottomPadding() + 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun CatalogCoverCard(
    entry: LibraryEntry,
    onCatalog: (CatalogHit) -> Unit,
    onOptions: (LibraryEntry) -> Unit,
    showLibrarySources: Boolean,
) {
    val hit = entry.hit
    val icon = if (hit.kind == "album") Icons.Rounded.Album else Icons.AutoMirrored.Rounded.QueueMusic
    val subtitle = hit.source.librarySubtitle(hit.subtitle, showLibrarySources)
    LibraryCoverCard(hit.title, subtitle, hit.artwork, icon, onOptions = { onOptions(entry) },
        contentRating = hit.contentRating) { onCatalog(hit) }
}

@Composable
internal fun LibraryCoverCard(
    title: String,
    subtitle: String,
    artwork: String?,
    icon: ImageVector,
    onOptions: (() -> Unit)? = null,
    artworkShape: Shape = RoundedCornerShape(5.dp),
    contentRating: ContentRating? = null,
    onClick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Md3MediaArtwork(artwork, Modifier.fillMaxWidth().aspectRatio(1f), shape = artworkShape, icon = icon)
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = if (onOptions == null) 12.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RatedTitle(title, contentRating, style = MaterialTheme.typography.titleSmall, color = amLabelColor(), maxLines = 1)
                if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = amSecondaryLabelColor(),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onOptions != null) AmSongMoreButton(onClick = onOptions)
        }
    }
}
