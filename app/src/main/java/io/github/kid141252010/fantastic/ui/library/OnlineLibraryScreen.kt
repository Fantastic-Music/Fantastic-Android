package io.github.kid141252010.fantastic.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.OnlineLibraryAccountSnapshot
import io.github.kid141252010.fantastic.data.OnlineLibraryBlockRule
import io.github.kid141252010.fantastic.data.OnlineLibraryResource
import io.github.kid141252010.fantastic.data.OnlineLibraryStage
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.data.OnlineResourceState
import io.github.kid141252010.fantastic.data.OnlineSyncScopeType
import io.github.kid141252010.fantastic.data.OnlineSyncStatus
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.onlineLibraryDiagnostic
import io.github.kid141252010.fantastic.data.blockedIds
import io.github.kid141252010.fantastic.data.withBlock
import io.github.kid141252010.fantastic.data.savedOnlineLibraryDiagnostic
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.amPageBackground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun onlineSourceLabel(source: Source): String = when (source) {
    Source.Apple -> "Apple Music"
    Source.QQ -> AppText.get(R.string.settings_provider_qq)
    Source.Netease -> AppText.get(R.string.settings_provider_netease)
}

internal fun onlineScopeLabel(type: OnlineSyncScopeType): String = AppText.get(when (type) {
    OnlineSyncScopeType.All -> R.string.online_library_screen_scope_all
    OnlineSyncScopeType.Playlists -> R.string.online_library_screen_scope_playlists
    OnlineSyncScopeType.Artists -> R.string.online_library_screen_scope_artists
    OnlineSyncScopeType.Albums -> R.string.online_library_screen_scope_albums
    OnlineSyncScopeType.Songs -> R.string.online_library_screen_scope_songs
    OnlineSyncScopeType.Favorites -> R.string.online_library_screen_scope_favorites
})

private fun OnlineSyncScopeType.resourceKind(): OnlineResourceKind? = when (this) {
    OnlineSyncScopeType.Playlists -> OnlineResourceKind.Playlist
    OnlineSyncScopeType.Artists -> OnlineResourceKind.Artist
    OnlineSyncScopeType.Albums -> OnlineResourceKind.Album
    OnlineSyncScopeType.Songs -> OnlineResourceKind.Song
    else -> null
}

private fun OnlineResourceKind.scopeType(): OnlineSyncScopeType = when (this) {
    OnlineResourceKind.Playlist -> OnlineSyncScopeType.Playlists
    OnlineResourceKind.Artist -> OnlineSyncScopeType.Artists
    OnlineResourceKind.Album -> OnlineSyncScopeType.Albums
    OnlineResourceKind.Song -> OnlineSyncScopeType.Songs
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnlineLibraryScreen(app: FantasticApp, onBack: () -> Unit) {
    var source by rememberSaveable { mutableStateOf(Source.Apple) }
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val summaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val disk by app.onlineLibraryStore.snapshot.collectAsStateWithLifecycle()
    val account = remember(source, runtime, summaries) { app.onlineLibraryAdapter(source).currentAccount() }
    val stored = account?.let { expected -> disk.accounts.firstOrNull { it.account.sameAccount(expected) } }
    DisposableEffect(app, source) {
        if (source == Source.Apple) app.appleRuntime.retainLease("online-library-screen")
        onDispose { if (source == Source.Apple) app.appleRuntime.releaseLease("online-library-screen") }
    }
    BackHandler(onBack = onBack)
    Scaffold(containerColor = amPageBackground(), topBar = {
        TopAppBar(title = { Text(AppText.get(R.string.online_library_screen_title)) }, navigationIcon = { Md3BackButton(onBack) })
    }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dimens.Page),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Source.entries.forEach { item ->
                    FilterChip(source == item, onClick = { source = item }, label = { Text(onlineSourceLabel(item)) })
                }
            }
            Text(if (account == null) AppText.get(R.string.online_library_screen_no_account)
                else AppText.get(R.string.online_library_screen_signed_in_as, account.accountId),
                Modifier.padding(horizontal = Dimens.Page, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            if (disk.storageError) Text(AppText.get(R.string.online_library_storage_error),
                Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error)
            key(source, account) { OnlineScopeEditor(app, source, account, stored, disk.storageError) }
        }
    }
}

@Composable
private fun ScopeChoices(selected: OnlineSyncScopeType, onSelect: (OnlineSyncScopeType) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dimens.Page),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OnlineSyncScopeType.entries.forEach { type ->
            FilterChip(selected == type, { onSelect(type) }, label = { Text(onlineScopeLabel(type)) })
        }
    }
}

@Composable
private fun OnlineScopeEditor(app: FantasticApp, source: Source, account: OnlineAccountKey?,
    stored: OnlineLibraryAccountSnapshot?, storageError: Boolean) {
    val scope = rememberCoroutineScope()
    var type by remember { mutableStateOf(OnlineSyncScopeType.All) }
    var edits by remember { mutableStateOf<Map<String, OnlineLibraryBlockRule>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    val current = account != null && stored?.account == account &&
        app.onlineLibraryAdapter(source).currentAccount() == account && !storageError
    val editable = current && stored?.hasCompleteMirror == true && !busy
    val draft = remember(stored?.resources, stored?.blocks, edits) {
        var next = stored
        edits.values.forEach { rule -> next = next?.withBlock(rule) }
        next?.blockedIds().orEmpty()
    }
    // Keep previously blocked QQ albums removable even after their inferred cards disappear.
    val blockedAlbums = remember(source, stored?.blocks, stored?.resources) {
        if (source != Source.QQ) return@remember emptyList<OnlineLibraryResource>()
        val missing = stored?.blocks.orEmpty().asSequence().filter { it.enabled && it.kind == OnlineResourceKind.Album }
            .mapTo(hashSetOf()) { it.remoteId }
        if (missing.isEmpty()) return@remember emptyList()
        val resources = stored?.resources.orEmpty()
        for (item in resources) if (item.kind == OnlineResourceKind.Album && item.favorite) missing.remove(item.remoteId)
        buildList {
            for (song in resources) {
                if (missing.isEmpty()) break
                if (song.kind == OnlineResourceKind.Song && missing.remove(song.albumId)) {
                    add(OnlineLibraryResource(OnlineResourceKind.Album, song.albumId,
                        title = song.album.ifBlank { song.albumId }, artist = song.artist))
                }
            }
        }
    }
    val options = remember(source, stored?.resources, blockedAlbums, type, query) {
        val resources = stored?.resources.orEmpty().asSequence().filterNot {
            source == Source.QQ && it.kind == OnlineResourceKind.Album && !it.favorite
        }
        (resources + blockedAlbums.asSequence()).filter {
            it.state == OnlineResourceState.Present && when (type) {
                OnlineSyncScopeType.All -> true
                OnlineSyncScopeType.Favorites -> it.favorite
                else -> it.kind == type.resourceKind()
            } && (query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true))
        }.distinctBy { it.key }
            .sortedWith(compareBy<OnlineLibraryResource>({ it.kind.ordinal }, { it.title.lowercase() })).toList()
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Column(Modifier.padding(horizontal = Dimens.Page), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.online_library_screen_read_only), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(AppText.get(R.string.online_library_screen_enabled), Modifier.weight(1f))
                    Switch(stored?.policy?.enabled == true, enabled = current && !busy, onCheckedChange = { enabled ->
                        val policy = stored?.policy ?: return@Switch
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { app.onlineLibrarySync.setEnabled(policy, enabled) }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.Commit) }
                            finally { busy = false }
                        }
                    })
                }
                Text(syncStatus(stored), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = current && !busy, onClick = {
                    val policy = stored?.policy ?: return@OutlinedButton
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { app.onlineLibrarySync.discover(policy) }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            error = AppText.get(R.string.online_library_screen_discovery_failed,
                                onlineLibraryDiagnosticText(onlineLibraryDiagnostic(failure)))
                        }
                        finally { busy = false }
                    }
                }) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(AppText.get(R.string.online_library_screen_discover))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text(AppText.get(R.string.online_library_screen_scope), style = MaterialTheme.typography.titleMedium)
                Text(AppText.get(R.string.online_library_screen_scope_help), style = MaterialTheme.typography.bodySmall)
            }
            ScopeChoices(type) { type = it }
            Column(Modifier.padding(horizontal = Dimens.Page), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(AppText.get(R.string.online_library_screen_search)) })
                if (stored?.hasCompleteMirror != true) Text(AppText.get(R.string.online_library_screen_scope_empty))
                if (options.isEmpty()) Text(AppText.get(R.string.online_library_screen_blocked_empty))
                Button(enabled = editable, onClick = {
                    val policy = stored?.policy ?: return@Button
                    val changes = edits.values.toList()
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { app.onlineLibrarySync.saveBlocks(policy, changes) }
                            edits = emptyMap()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.Commit) }
                        finally { busy = false }
                    }
                }) { Text(AppText.get(R.string.online_library_screen_save_scope)) }
                OutlinedButton(onClick = { account?.let(app.onlineLibrarySync::refresh) }, enabled = current && !busy) {
                    Text(AppText.get(R.string.online_library_screen_refresh))
                }
            }
        }
        items(options, key = { it.key }) { resource ->
            val ids = draft[resource.kind].orEmpty()
            val checked = resource.remoteId in ids || resource.catalogId in ids
            Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = checked, enabled = editable, onCheckedChange = { enabled ->
                    val expected = account ?: return@Checkbox
                    val aliases = stored?.resources.orEmpty().asSequence().filter {
                        it.kind == resource.kind && (it.remoteId == resource.remoteId ||
                            it.catalogId == resource.remoteId ||
                            (resource.catalogId != null && it.catalogId == resource.catalogId) || it.remoteId == resource.catalogId)
                    }.mapTo(hashSetOf()) { it.key }
                    edits = edits.filterKeys { it !in aliases } + (resource.key to OnlineLibraryBlockRule(
                        account = expected, kind = resource.kind, remoteId = resource.remoteId,
                        enabled = enabled, updatedAtMs = System.currentTimeMillis(),
                    ))
                })
                Column(Modifier.weight(1f)) {
                    Text(resource.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val detail = onlineScopeLabel(resource.kind.scopeType()) +
                        resource.artist.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private fun syncStatus(snapshot: OnlineLibraryAccountSnapshot?): String {
    val status = AppText.get(when (snapshot?.sync?.status) {
        null, OnlineSyncStatus.Never -> R.string.online_library_screen_sync_never
        OnlineSyncStatus.Running -> R.string.online_library_screen_sync_running
        OnlineSyncStatus.Complete -> R.string.online_library_screen_sync_count
        OnlineSyncStatus.Partial -> R.string.online_library_screen_sync_partial
        OnlineSyncStatus.Failed -> R.string.online_library_screen_sync_failed
        OnlineSyncStatus.AccountChanged -> R.string.online_library_screen_account_changed
    }, snapshot?.resources?.size ?: 0)
    val diagnostic = savedOnlineLibraryDiagnostic(snapshot?.sync?.errorClass) ?: return status
    return status + "\n" + onlineLibraryDiagnosticText(diagnostic)
}
