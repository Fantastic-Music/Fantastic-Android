package io.github.kid141252010.fantastic.ui

import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.OnlineMigrationWriteReport
import io.github.kid141252010.fantastic.data.OnlineLibraryStage
import io.github.kid141252010.fantastic.data.OnlineWriteTargetKind
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.library.OnlineWriteDialog
import io.github.kid141252010.fantastic.ui.library.OnlineWriteReportDialog
import io.github.kid141252010.fantastic.ui.library.onlineSourceLabel
import io.github.kid141252010.fantastic.ui.library.onlineMigrationErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberOnlineLibraryCommandScope(account: OnlineAccountKey?): CoroutineScope {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, account) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) scope.coroutineContext.cancelChildren()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            scope.coroutineContext.cancelChildren()
        }
    }
    return scope
}

@Composable
internal fun rememberLocalLibrarySources(app: FantasticApp): Set<Source> {
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    return remember(app, runtime, providers) {
        Source.entries.filterTo(hashSetOf(), app::canSaveLocally)
    }
}

/** All writes use the account captured at the point the actions were shown. */
@Composable
internal fun OnlineLibrarySongActions(
    app: FantasticApp,
    account: OnlineAccountKey,
    tracks: List<Track>,
    resolveTracks: (suspend () -> List<Track>)? = null,
    playlistOnly: Boolean = false,
) {
    val migration by app.libraryMigration.state.collectAsStateWithLifecycle()
    val scope = rememberOnlineLibraryCommandScope(account)
    var busy by remember(account, tracks) { mutableStateOf(false) }
    var playlistTracks by remember(account, tracks) { mutableStateOf<List<Track>?>(null) }
    var error by remember(account, tracks) { mutableStateOf<String?>(null) }
    var report by remember(account, tracks) { mutableStateOf<OnlineMigrationWriteReport?>(null) }
    val pending = migration.pending.any { account.sameAccount(it.account) }
    val canWrite = !busy && !pending && !migration.loading && !migration.storageError
    fun start(target: OnlineWriteTargetKind?) {
        val adapter = app.onlineLibraryAdapter(account.source)
        if (!canWrite || adapter.currentAccount() != account) return
        busy = true
        error = null
        scope.launch {
            try {
                val songs = (resolveTracks?.invoke() ?: tracks).distinctBy { it.source to it.id }
                if (adapter.currentAccount() != account) return@launch
                if (songs.isEmpty()) {
                    error = AppText.get(R.string.library_no_available_songs)
                    return@launch
                }
                if (target == null) playlistTracks = songs
                else {
                    report = app.libraryMigration.write(adapter, account, songs, target)
                    app.onlineLibrarySync.refreshAfterWrite(account)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.WritePreflight) }
            finally { busy = false }
        }
    }
    SheetDivider()
    val detail = when {
        busy -> AppText.get(R.string.online_library_screen_migration_writing)
        pending -> AppText.get(R.string.online_library_write_pending)
        migration.storageError -> AppText.get(R.string.online_library_storage_error)
        else -> AppText.get(R.string.online_library_screen_signed_in_as, account.accountId)
    }
    if (!playlistOnly && account.source == Source.Apple) {
        SheetAction(AppText.get(R.string.online_library_song_add_library), Icons.Outlined.LibraryAdd, detail = detail,
            onClick = if (canWrite) ({ start(OnlineWriteTargetKind.Library) }) else null)
    }
    if (!playlistOnly) SheetAction(AppText.get(R.string.online_library_song_add_favorite, onlineSourceLabel(account.source)), Icons.Outlined.Star, detail = detail,
        onClick = if (canWrite) ({ start(OnlineWriteTargetKind.Favorites) }) else null)
    SheetAction(AppText.get(R.string.online_library_song_provider_target, onlineSourceLabel(account.source)),
        Icons.AutoMirrored.Outlined.PlaylistAdd, detail = detail,
        onClick = if (canWrite) ({ start(null) }) else null)
    error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
    playlistTracks?.let { songs -> key(account, songs) {
        OnlineWriteDialog(app, account, songs, playlistOnly = true, onDismiss = { playlistTracks = null }, onReport = { result ->
            playlistTracks = null
            report = result
            app.onlineLibrarySync.refreshAfterWrite(account)
        })
    } }
    report?.let { OnlineWriteReportDialog(it) { report = null } }
}
