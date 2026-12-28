package io.github.kid141252010.fantastic.ui.library

import androidx.activity.compose.BackHandler
import io.github.kid141252010.fantastic.ui.RatedTitle
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.LocalLibraryMigrationMode
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.OnlineLibraryResource
import io.github.kid141252010.fantastic.data.OnlineMigrationItemStatus
import io.github.kid141252010.fantastic.data.OnlineMigrationWriteReport
import io.github.kid141252010.fantastic.data.OnlineLibraryException
import io.github.kid141252010.fantastic.data.OnlineLibraryFailureReason
import io.github.kid141252010.fantastic.data.OnlineLibraryStage
import io.github.kid141252010.fantastic.data.savedOnlineLibraryDiagnostic
import io.github.kid141252010.fantastic.data.savedOnlineWriteDiagnostics
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.data.OnlineSyncPolicy
import io.github.kid141252010.fantastic.data.OnlineSyncStatus
import io.github.kid141252010.fantastic.data.OnlineWriteTargetKind
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.rememberOnlineLibraryCommandScope
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LibraryWriteIntent { WriteOnly, Merge }

internal fun onlineMigrationErrorText(error: Exception, stage: OnlineLibraryStage): String {
    val failure = error as? OnlineLibraryException
        ?: OnlineLibraryException(stage, OnlineLibraryFailureReason.Unexpected)
    val diagnostic = savedOnlineLibraryDiagnostic(failure.diagnostic)
        ?: OnlineLibraryException(stage, OnlineLibraryFailureReason.Unexpected).diagnostic
    val hint = when (failure.reason) {
        OnlineLibraryFailureReason.PendingOperation -> R.string.online_library_write_pending
        OnlineLibraryFailureReason.NoPendingOperation -> R.string.online_library_write_no_pending
        OnlineLibraryFailureReason.LocalNotReady -> R.string.online_library_write_local_not_ready
        OnlineLibraryFailureReason.SyncRequired -> R.string.online_library_write_sync_required
        OnlineLibraryFailureReason.BackupInvalid -> R.string.online_library_write_backup_invalid
        OnlineLibraryFailureReason.InvalidInput -> R.string.online_library_write_invalid_input
        OnlineLibraryFailureReason.AccountChanged -> R.string.online_library_screen_account_changed
        OnlineLibraryFailureReason.SessionMissing -> R.string.online_library_session_missing
        OnlineLibraryFailureReason.SessionInvalid -> R.string.online_library_session_invalid
        OnlineLibraryFailureReason.IdentityMissing -> R.string.online_library_identity_missing
        OnlineLibraryFailureReason.IdentityMalformed -> R.string.online_library_identity_malformed
        OnlineLibraryFailureReason.IdentityMismatch -> R.string.online_library_identity_mismatch
        OnlineLibraryFailureReason.VerificationRequired -> R.string.online_library_verification_required
        else -> null
    }
    return if (hint == null) AppText.get(R.string.online_library_screen_migration_error, diagnostic)
    else AppText.get(hint) + "\n" + AppText.get(R.string.online_library_screen_diagnostic, diagnostic)
}

internal fun onlineLibraryDiagnosticText(diagnostic: String): String {
    val hint = when (diagnostic.split(':').getOrNull(1)) {
        "session_missing" -> R.string.online_library_session_missing
        "session_invalid" -> R.string.online_library_session_invalid
        "identity_missing" -> R.string.online_library_identity_missing
        "identity_malformed" -> R.string.online_library_identity_malformed
        "identity_mismatch" -> R.string.online_library_identity_mismatch
        "verification_required" -> R.string.online_library_verification_required
        else -> null
    }
    val detail = AppText.get(R.string.online_library_screen_diagnostic, diagnostic)
    return hint?.let { AppText.get(it) + "\n" + detail } ?: detail
}

private fun onlineMigrationDiagnosticLines(values: List<String>): List<String> =
    savedOnlineWriteDiagnostics(values).map(::onlineLibraryDiagnosticText)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryMigrationScreen(app: FantasticApp, backEnabled: Boolean = true, onBack: () -> Unit) {
    val local by app.library.snapshot.collectAsStateWithLifecycle()
    val state by app.libraryMigration.state.collectAsStateWithLifecycle()
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    var source by rememberSaveable { mutableStateOf(Source.Apple) }
    val account = remember(source, runtime, providers) { app.onlineLibraryAdapter(source).currentAccount() }
    val onlineDisk by app.onlineLibraryStore.snapshot.collectAsStateWithLifecycle()
    val cachedAccount = account?.let { expected -> onlineDisk.accounts.firstOrNull { it.account.sameAccount(expected) } }
    val sourceSyncReady = cachedAccount?.let {
        it.account == account && it.policy.enabled && it.hasCompleteMirror && it.sync.status == OnlineSyncStatus.Complete
    } == true
    val tracks = remember(local) { app.libraryMigration.localTracks() }
    val sourceTracks = remember(tracks, source) { tracks.filter { it.source == source } }
    val sourceEntryCount = local.items.count { it.hit.source == source } +
        local.playlists.sumOf { playlist -> playlist.tracks.count { it.hit.source == source } }
    val sourceOnlyPlaylistCount = local.playlists.count { playlist ->
        playlist.tracks.isNotEmpty() && playlist.tracks.all { it.hit.source == source }
    }
    val pending = state.pending.firstOrNull { account?.sameAccount(it.account) == true }
    val scope = rememberOnlineLibraryCommandScope(account)
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var mode by rememberSaveable(source, account?.accountId) { mutableStateOf(LocalLibraryMigrationMode.Merge) }
    var replace by remember(account) { mutableStateOf(false) }
    var writeIntent by remember(account) { mutableStateOf<LibraryWriteIntent?>(null) }
    var writePolicy by remember(account) { mutableStateOf<OnlineSyncPolicy?>(null) }
    var abandon by remember(account) { mutableStateOf(false) }
    var resume by remember(account) { mutableStateOf(false) }
    var candidates by remember(account) { mutableStateOf<List<OnlineLibraryResource>?>(null) }
    var resolve by remember(account) { mutableStateOf<OnlineLibraryResource?>(null) }
    var report by remember(account) { mutableStateOf<OnlineMigrationWriteReport?>(null) }
    val ready = !busy && !local.loading && !local.persistenceError && !state.loading && !state.storageError
    DisposableEffect(app, source) {
        if (source == Source.Apple) app.appleRuntime.retainLease("library-migration-screen")
        onDispose { if (source == Source.Apple) app.appleRuntime.releaseLease("library-migration-screen") }
    }
    fun command(stage: OnlineLibraryStage = OnlineLibraryStage.Recovery, merge: Boolean = false, action: suspend () -> Unit) {
        if (!ready) return
        busy = true; error = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val detail = onlineMigrationErrorText(failure, stage)
                error = if (merge) AppText.get(R.string.online_library_write_merge_incomplete, detail) else detail
            }
            finally { busy = false }
        }
    }
    fun beginWrite(intent: LibraryWriteIntent) {
        val expected = account
        error = when {
            expected == null -> AppText.get(R.string.online_library_screen_no_account)
            app.onlineLibraryAdapter(expected.source).currentAccount() != expected -> onlineMigrationErrorText(
                OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged), OnlineLibraryStage.Account)
            sourceTracks.isEmpty() -> AppText.get(R.string.online_library_screen_migration_empty)
            pending != null -> onlineMigrationErrorText(
                OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.PendingOperation), OnlineLibraryStage.WritePreflight)
            intent == LibraryWriteIntent.Merge && cachedAccount?.policy?.enabled != true -> onlineMigrationErrorText(
                OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired), OnlineLibraryStage.Refresh)
            else -> null
        }
        if (error == null) {
            writePolicy = if (intent == LibraryWriteIntent.Merge) cachedAccount?.policy else null
            writeIntent = intent
        }
    }
    BackHandler(enabled = backEnabled, onBack = onBack)
    Scaffold(containerColor = amPageBackground(), topBar = {
        TopAppBar(title = { Text(AppText.get(R.string.online_library_screen_migration_title)) }, navigationIcon = { Md3BackButton(onBack) })
    }) { insets ->
        LazyColumn(Modifier.fillMaxSize().padding(insets), contentPadding = PaddingValues(Dimens.Page),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(AppText.get(R.string.online_library_screen_migration_notice))
                if (state.storageError || local.persistenceError) Text(AppText.get(R.string.online_library_storage_error), color = MaterialTheme.colorScheme.error)
                if (busy || state.loading || local.loading) CircularProgressIndicator(Modifier.size(24.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            item {
                Text(if (state.backupAvailable) AppText.get(R.string.online_library_screen_migration_backup_available,
                    DateFormat.getDateTimeInstance().format(Date(state.backupAtMs))) else AppText.get(R.string.online_library_screen_migration_no_backup))
                TextButton(enabled = ready, onClick = { command(OnlineLibraryStage.Backup) { app.libraryMigration.backup() } }) {
                    Text(AppText.get(R.string.online_library_screen_migration_backup))
                }
                TextButton(enabled = ready && state.backupAvailable, onClick = { command(OnlineLibraryStage.Recovery) { app.libraryMigration.restore() } }) {
                    Text(AppText.get(R.string.online_library_screen_migration_restore))
                }
            }
            item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Source.entries.forEach { item -> FilterChip(source == item, { source = item }, label = { Text(onlineSourceLabel(item)) }) }
                }
                Text(if (account == null) AppText.get(R.string.online_library_screen_no_account)
                    else AppText.get(R.string.online_library_screen_signed_in_as, account.accountId))
                if (account != null && !sourceSyncReady) Text(AppText.get(R.string.online_library_screen_migration_replace_requires_sync),
                    color = MaterialTheme.colorScheme.error)
                Text(AppText.get(R.string.online_library_screen_migration_count, sourceTracks.size))
                if (account != null) {
                    LocalLibraryMigrationMode.entries.forEach { option ->
                        val label = AppText.get(when (option) {
                            LocalLibraryMigrationMode.Keep -> R.string.online_library_screen_migration_keep
                            LocalLibraryMigrationMode.Replace -> R.string.online_library_screen_migration_replace
                            LocalLibraryMigrationMode.Merge -> R.string.online_library_screen_migration_merge
                        })
                        FilterChip(selected = mode == option, enabled = ready, onClick = { mode = option }, label = { Text(label) })
                    }
                    Button(enabled = ready && when (mode) {
                        LocalLibraryMigrationMode.Keep -> true
                        LocalLibraryMigrationMode.Replace -> sourceSyncReady && sourceEntryCount > 0
                        LocalLibraryMigrationMode.Merge -> cachedAccount?.policy?.enabled == true && sourceTracks.isNotEmpty() && pending == null
                    }, onClick = {
                        when (mode) {
                            LocalLibraryMigrationMode.Keep -> command { app.libraryMigration.apply(mode) }
                            LocalLibraryMigrationMode.Replace -> replace = true
                            LocalLibraryMigrationMode.Merge -> beginWrite(LibraryWriteIntent.Merge)
                        }
                    }) { Text(AppText.get(R.string.online_library_screen_migration_apply)) }
                }
                Button(enabled = ready && account != null && sourceTracks.isNotEmpty() && pending == null,
                    onClick = { beginWrite(LibraryWriteIntent.WriteOnly) }) {
                    Text(AppText.get(R.string.online_library_screen_migration_writeback, onlineSourceLabel(source)))
                }
            }
            if (pending != null && account != null) item {
                Text(AppText.get(R.string.online_library_screen_migration_pending), style = MaterialTheme.typography.titleMedium)
                Text(pending.playlistName)
                Text(AppText.get(R.string.online_library_write_pending))
                onlineMigrationDiagnosticLines(pending.diagnostics).forEach { diagnostic ->
                    Text(diagnostic, color = MaterialTheme.colorScheme.error)
                }
                if (pending.targetKind == OnlineWriteTargetKind.Playlist.name && pending.playlistId == null) {
                    Text(AppText.get(R.string.online_library_screen_migration_no_retry_create))
                    TextButton(enabled = ready, onClick = {
                        val expected = account
                        command {
                            val adapter = app.onlineLibraryAdapter(expected.source)
                            val result = withContext(Dispatchers.IO) { adapter.read(OnlineSyncPolicy(expected)) }
                            if (adapter.currentAccount() != expected) {
                                throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                            }
                            if (!result.complete) throw OnlineLibraryException(OnlineLibraryStage.Recovery, OnlineLibraryFailureReason.Incomplete)
                            candidates = result.resources.filter { it.kind == OnlineResourceKind.Playlist }
                        }
                    }) { Text(AppText.get(R.string.online_library_screen_migration_discover_playlists)) }
                } else {
                    Text(AppText.get(R.string.online_library_recheck_detail))
                    TextButton(enabled = ready, onClick = {
                        val expected = account
                        command { report = app.libraryMigration.recheck(app.onlineLibraryAdapter(expected.source), expected) }
                    }) { Text(AppText.get(R.string.online_library_recheck)) }
                    TextButton(enabled = ready, onClick = { resume = true }) {
                        Text(AppText.get(R.string.online_library_screen_migration_resume))
                    }
                }
                TextButton(enabled = ready, onClick = { abandon = true }) { Text(AppText.get(R.string.online_library_migration_abandon)) }
            }
        }
    }
    if (replace) AlertDialog(onDismissRequest = { replace = false }, title = { Text(AppText.get(R.string.online_library_screen_migration_replace)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.online_library_screen_migration_replace_confirm,
                    sourceEntryCount, sourceOnlyPlaylistCount, local.folders.size))
                if (!sourceSyncReady) Text(AppText.get(R.string.online_library_screen_migration_replace_requires_sync),
                    color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { replace = false }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready && account != null && sourceSyncReady, onClick = {
            val expected = account ?: return@TextButton
            replace = false
            command(OnlineLibraryStage.Refresh) { app.libraryMigration.apply(LocalLibraryMigrationMode.Replace, expected.source, expected) }
        }) { Text(AppText.get(R.string.online_library_screen_migration_replace)) } })
    val intent = writeIntent
    if (intent != null && account != null) key(account) {
        val expected = account
        val submittedTracks = sourceTracks
        val submittedPolicy = writePolicy
        OnlineWriteDialog(app, expected, submittedTracks, onDismiss = { writeIntent = null; writePolicy = null }, onReport = { result ->
            writeIntent = null; writePolicy = null
            report = result
            if (intent == LibraryWriteIntent.WriteOnly) {
                app.onlineLibrarySync.refreshAfterWrite(expected)
            } else {
                val sourceIds = submittedTracks.mapTo(hashSetOf()) { it.source to it.id }
                val selectedAll = result.items.mapTo(hashSetOf()) { it.source to it.id } == sourceIds
                // Selecting only part of the source is a write report, never an implicit merge.
                if (selectedAll && result.items.isNotEmpty()) {
                    if (result.items.all { it.status == OnlineMigrationItemStatus.Confirmed } &&
                        savedOnlineWriteDiagnostics(result.diagnostics).isEmpty()) {
                        command(OnlineLibraryStage.Refresh, merge = true) {
                            val adapter = app.onlineLibraryAdapter(expected.source)
                            if (adapter.currentAccount() != expected) {
                                throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                            }
                            val cached = app.onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                            if (submittedPolicy == null || cached == null || !cached.policy.enabled) {
                                throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired)
                            }
                            val policy = submittedPolicy.copy(account = expected)
                            if (cached.policy.copy(account = expected) != policy) {
                                throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete)
                            }
                            val currentIds = app.libraryMigration.localTracks().asSequence().filter { it.source == expected.source }
                                .map { it.source to it.id }.toSet()
                            if (currentIds != sourceIds) throw OnlineLibraryException(OnlineLibraryStage.Merge, OnlineLibraryFailureReason.Incomplete)
                            val sync = app.librarySyncCoordinator.sync(adapter, policy)
                            if (sync.status != OnlineSyncStatus.Complete) {
                                val diagnostic = savedOnlineLibraryDiagnostic(sync.errorClass)
                                    ?: OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete).diagnostic
                                error = AppText.get(R.string.online_library_write_merge_incomplete,
                                    onlineLibraryDiagnosticText(diagnostic))
                                return@command
                            }
                            if (adapter.currentAccount() != expected) {
                                throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                            }
                            val refreshed = app.onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                            if (refreshed?.policy != policy) {
                                throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete)
                            }
                            app.libraryMigration.apply(LocalLibraryMigrationMode.Merge, expected.source, expected)
                        }
                    } else {
                        val diagnostics = onlineMigrationDiagnosticLines(result.diagnostics).ifEmpty {
                            listOf(onlineLibraryDiagnosticText(OnlineLibraryException(OnlineLibraryStage.Merge, OnlineLibraryFailureReason.Incomplete).diagnostic))
                        }
                        error = AppText.get(R.string.online_library_write_merge_incomplete,
                            diagnostics.joinToString("\n"))
                    }
                }
            }
        })
    }
    if (candidates != null) AlertDialog(onDismissRequest = { candidates = null },
        title = { Text(AppText.get(R.string.online_library_screen_migration_choose_playlist)) }, text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) { items(candidates.orEmpty(), key = { it.key }) { playlist ->
                TextButton(onClick = { resolve = playlist; candidates = null }) { Text(playlist.title + " · " + playlist.remoteId) }
            } }
        }, confirmButton = { TextButton(onClick = { candidates = null }) { Text(AppText.get(R.string.player_close)) } })
    val chosen = resolve
    if (chosen != null && account != null) AlertDialog(onDismissRequest = { resolve = null },
        title = { Text(AppText.get(R.string.online_library_screen_migration_choose_playlist)) },
        text = { Text(AppText.get(R.string.online_library_resolve_confirm, chosen.title, chosen.remoteId, account.accountId)) },
        dismissButton = { TextButton(onClick = { resolve = null }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready, onClick = {
            val expected = account
            resolve = null
            command {
                report = app.libraryMigration.resolvePlaylist(app.onlineLibraryAdapter(expected.source), expected, chosen.remoteId)
                // Resolving only reads the selected target; continuing a write requires another confirmation.
            }
        }) { Text(AppText.get(R.string.online_library_recheck)) } })
    if (resume && account != null && pending != null) AlertDialog(onDismissRequest = { resume = false },
        title = { Text(AppText.get(R.string.online_library_screen_migration_resume)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.online_library_screen_signed_in_as, account.accountId))
                Text(AppText.get(when (OnlineWriteTargetKind.valueOf(pending.targetKind)) {
                    OnlineWriteTargetKind.Library -> R.string.online_library_screen_migration_library
                    OnlineWriteTargetKind.Favorites -> R.string.online_library_screen_migration_favorites
                    OnlineWriteTargetKind.Playlist -> R.string.online_library_screen_migration_choose_playlist
                }))
                if (pending.playlistId != null) Text(pending.playlistName + " · " + pending.playlistId)
                Text(AppText.get(R.string.online_library_resume_confirm, pending.items.count {
                    it.status != OnlineMigrationItemStatus.Skipped
                }))
            }
        },
        dismissButton = { TextButton(onClick = { resume = false }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready, onClick = {
            val expected = account
            resume = false
            command {
                report = app.libraryMigration.resume(app.onlineLibraryAdapter(expected.source), expected)
                app.onlineLibrarySync.refreshAfterWrite(expected)
            }
        }) { Text(AppText.get(R.string.online_library_screen_migration_resume)) } })
    if (abandon && account != null) AlertDialog(onDismissRequest = { abandon = false },
        title = { Text(AppText.get(R.string.online_library_migration_abandon)) }, text = { Text(AppText.get(R.string.online_library_migration_abandon_detail)) },
        dismissButton = { TextButton(onClick = { abandon = false }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready, onClick = {
            val expected = account
            abandon = false
            command { app.libraryMigration.abandon(app.onlineLibraryAdapter(expected.source), expected) }
        }) { Text(AppText.get(R.string.online_library_migration_abandon)) } })
    report?.let { OnlineWriteReportDialog(it) { report = null } }
}

@Composable
internal fun OnlineWriteDialog(
    app: FantasticApp,
    account: OnlineAccountKey,
    tracks: List<Track>,
    playlistOnly: Boolean = false,
    onDismiss: () -> Unit,
    onReport: (OnlineMigrationWriteReport) -> Unit,
) {
    var target by remember { mutableStateOf(when {
        playlistOnly -> OnlineWriteTargetKind.Playlist
        account.source == Source.Apple -> OnlineWriteTargetKind.Library
        else -> OnlineWriteTargetKind.Favorites
    }) }
    var useExisting by remember { mutableStateOf(playlistOnly) }
    var destinations by remember { mutableStateOf<List<OnlineLibraryResource>?>(null) }
    var destination by remember { mutableStateOf<OnlineLibraryResource?>(null) }
    var loadingDestinations by remember { mutableStateOf(false) }
    var destinationError by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("Fantastic " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(Date())) }
    var selected by remember(tracks) { mutableStateOf<Set<String>>(tracks.mapTo(hashSetOf()) { it.id }) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberOnlineLibraryCommandScope(account)
    val migration by app.libraryMigration.state.collectAsStateWithLifecycle()
    val pending = migration.pending.any { it.account.sameAccount(account) }
    val adapter = app.onlineLibraryAdapter(account.source)
    fun loadDestinations() {
        if (loadingDestinations || destinations != null || adapter.currentAccount() != account) return
        loadingDestinations = true
        destinationError = null
        scope.launch {
            try { destinations = adapter.writablePlaylists(account) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { destinationError = onlineMigrationErrorText(failure, OnlineLibraryStage.ResolveTarget) }
            finally { loadingDestinations = false }
        }
    }
    LaunchedEffect(useExisting, target) {
        if (useExisting && target == OnlineWriteTargetKind.Playlist) loadDestinations()
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(AppText.get(R.string.online_library_screen_migration_writeback, onlineSourceLabel(account.source))) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(AppText.get(R.string.online_library_screen_signed_in_as, account.accountId))
            if (!playlistOnly) {
                if (account.source == Source.Apple) FilterChip(selected = target == OnlineWriteTargetKind.Library,
                    enabled = !busy, onClick = { target = OnlineWriteTargetKind.Library },
                    label = { Text(AppText.get(R.string.online_library_screen_migration_library)) })
                FilterChip(selected = target == OnlineWriteTargetKind.Favorites, enabled = !busy,
                    onClick = { target = OnlineWriteTargetKind.Favorites },
                    label = { Text(AppText.get(R.string.online_library_screen_migration_favorites)) })
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = target == OnlineWriteTargetKind.Playlist && useExisting, enabled = !busy, onClick = {
                    target = OnlineWriteTargetKind.Playlist
                    useExisting = true
                }, label = { Text(AppText.get(R.string.online_library_existing_playlist)) })
                FilterChip(selected = target == OnlineWriteTargetKind.Playlist && !useExisting, enabled = !busy, onClick = {
                    target = OnlineWriteTargetKind.Playlist
                    useExisting = false
                }, label = { Text(AppText.get(R.string.online_library_screen_migration_playlist)) })
            }
            if (target == OnlineWriteTargetKind.Playlist) {
                if (useExisting) {
                    if (loadingDestinations) CircularProgressIndicator(Modifier.size(24.dp))
                    destinationError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = ::loadDestinations) { Text(AppText.get(R.string.library_retry)) }
                    }
                    destinations?.let { playlists ->
                        if (playlists.isEmpty()) Text(AppText.get(R.string.online_library_no_writable_playlists))
                        else LazyColumn(Modifier.heightIn(max = 124.dp)) {
                            items(playlists, key = { it.remoteId }) { playlist ->
                                FilterChip(selected = destination?.remoteId == playlist.remoteId, enabled = !busy,
                                    onClick = { destination = playlist }, label = { Text(playlist.title) })
                            }
                        }
                    }
                } else OutlinedTextField(name, { name = it }, enabled = !busy, singleLine = true,
                    label = { Text(AppText.get(R.string.online_library_screen_migration_playlist_name)) })
            }
            Text(AppText.get(R.string.online_library_screen_migration_count, selected.size))
            LazyColumn(Modifier.heightIn(max = if (target == OnlineWriteTargetKind.Playlist && useExisting) 104.dp else 160.dp)) {
                items(tracks, key = { "${it.source}:${it.id}" }) { track ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(track.id in selected, enabled = !busy, onCheckedChange = { checked ->
                            selected = if (checked) selected + track.id else selected - track.id
                        })
                        RatedTitle(track.title, track.contentRating)
                    }
                }
            }
            if (busy) Text(AppText.get(R.string.online_library_screen_migration_writing))
            if (!busy && pending) Text(AppText.get(R.string.online_library_write_pending), color = MaterialTheme.colorScheme.error)
            if (migration.storageError) Text(AppText.get(R.string.online_library_storage_error), color = MaterialTheme.colorScheme.error)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.library_cancel)) } }, confirmButton = {
        TextButton(enabled = !busy && !migration.loading && !migration.storageError && !pending && selected.isNotEmpty() &&
            (target != OnlineWriteTargetKind.Playlist || if (useExisting) destination != null else name.isNotBlank()), onClick = {
            val selectedTarget = target
            val playlist = destination.takeIf { selectedTarget == OnlineWriteTargetKind.Playlist && useExisting }
            val playlistName = if (selectedTarget == OnlineWriteTargetKind.Playlist) playlist?.title ?: name else ""
            busy = true; error = null
            val chosen = tracks.filter { it.id in selected }
            scope.launch {
                try {
                    val report = app.libraryMigration.write(adapter, account, chosen, selectedTarget,
                        playlistName = playlistName, existingPlaylistId = playlist?.remoteId)
                    onReport(report)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.WritePreflight) }
                finally { busy = false }
            }
        }) { Text(AppText.get(R.string.online_library_screen_migration_write)) }
    })
}

@Composable
internal fun OnlineWriteReportDialog(report: OnlineMigrationWriteReport, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(AppText.get(R.string.online_library_screen_migration_done)) }, text = {
        LazyColumn(Modifier.heightIn(max = 400.dp)) {
            report.refreshDiagnostic?.let { diagnostic ->
                item {
                    val message = if (report.items.any { it.status == OnlineMigrationItemStatus.Unconfirmed }) {
                        onlineLibraryDiagnosticText(diagnostic)
                    } else AppText.get(R.string.online_manage_refresh_failed, diagnostic)
                    Text(message, color = MaterialTheme.colorScheme.error)
                }
            }
            items(onlineMigrationDiagnosticLines(report.diagnostics), key = { "diagnostic:$it" }) { diagnostic ->
                Text(diagnostic, color = MaterialTheme.colorScheme.error)
            }
            items(report.items, key = { "${it.source}:${it.id}" }) { item ->
                val reason = when (item.reason) {
                    "accepted_not_read_back", "target_membership_not_confirmed" -> AppText.get(R.string.online_library_write_membership_unconfirmed)
                    else -> item.reason
                }
                Text(AppText.get(when (item.status) {
                    OnlineMigrationItemStatus.Confirmed -> R.string.online_library_screen_migration_report_confirmed
                    OnlineMigrationItemStatus.Skipped -> R.string.online_library_screen_migration_report_skipped
                    OnlineMigrationItemStatus.Failed -> R.string.online_library_screen_migration_report_failed
                    OnlineMigrationItemStatus.Unconfirmed -> R.string.online_library_screen_migration_report_unconfirmed
                }, item.title, reason), Modifier.padding(vertical = 4.dp))
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.player_close)) } })
}
