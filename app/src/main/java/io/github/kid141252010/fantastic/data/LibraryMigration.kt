package io.github.kid141252010.fantastic.data

import android.content.Context
import android.util.AtomicFile
import io.github.kid141252010.fantastic.BuildConfig
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class LocalLibraryMigrationMode { Keep, Replace, Merge }

@Serializable
internal enum class OnlineMigrationStage { Creating, Writing, Complete, NeedsReview, Abandoned }

@Serializable
internal enum class OnlineMigrationItemStatus { Confirmed, Skipped, Failed, Unconfirmed }

@Serializable
internal data class OnlineMigrationItem(
    val source: Source,
    val id: String,
    val title: String,
    val status: OnlineMigrationItemStatus,
    val reason: String = "",
)

@Serializable
internal data class OnlineMigrationOperation(
    val account: OnlineAccountKey,
    val playlistId: String?,
    val playlistName: String,
    val stage: OnlineMigrationStage,
    val items: List<OnlineMigrationItem>,
    val operationId: String = UUID.randomUUID().toString(),
    val targetKind: String = OnlineWriteTargetKind.Playlist.name,
    val tracks: List<Track> = emptyList(),
    val blocks: List<OnlineLibraryBlockRule> = emptyList(),
    val confirmedAtMs: Long = 0,
    val diagnostics: List<String> = emptyList(),
)

internal data class LibraryMigrationState(
    val mode: LocalLibraryMigrationMode = LocalLibraryMigrationMode.Keep,
    val backupAvailable: Boolean = false,
    val backupAtMs: Long = 0,
    val pending: List<OnlineMigrationOperation> = emptyList(),
    val loading: Boolean = true,
    val storageError: Boolean = false,
)

internal data class OnlineMigrationWriteReport(
    val account: OnlineAccountKey,
    val playlistId: String?,
    val items: List<OnlineMigrationItem>,
    val diagnostics: List<String> = emptyList(),
    val refreshDiagnostic: String? = null,
)

@Serializable
private data class MigrationBackupRef(val name: String, val atMs: Long, val version: String, val sha256: String)

@Serializable
private data class MigrationBackup(
    val schema: Int = 1,
    val atMs: Long,
    val version: String,
    val sha256: String,
    val library: String,
)

@Serializable
private data class MigrationDisk(
    val schema: Int = 1,
    val mode: LocalLibraryMigrationMode = LocalLibraryMigrationMode.Keep,
    val backups: List<MigrationBackupRef> = emptyList(),
    val operations: List<OnlineMigrationOperation> = emptyList(),
)

/** Explicit, foreground-only commands; neither construction nor account observation performs writes. */
internal class LibraryMigrationCoordinator(
    context: Context,
    private val library: MusicLibrary,
    private val onlineLibraryStore: OnlineLibraryStore,
    private val syncCoordinator: LibrarySyncCoordinator,
    private val isCurrentAccount: (OnlineAccountKey) -> Boolean,
    private val currentBlocks: ((OnlineAccountKey) -> List<OnlineLibraryBlockRule>)? = null,
) {
    private val directory = File(context.applicationContext.noBackupFilesDir, "library-migration")
    private val journal = AtomicFile(File(directory, "journal.json"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loaded = false
    private var loadFailure: Exception? = null
    private var disk = MigrationDisk()
    private val mutableState = MutableStateFlow(project())
    val state: StateFlow<LibraryMigrationState> = mutableState.asStateFlow()

    init {
        ioScope.launch { mutex.withLock { ensureLoaded() } }
    }

    suspend fun apply(
        mode: LocalLibraryMigrationMode,
        source: Source? = null,
        account: OnlineAccountKey? = null,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal()
            when (mode) {
                LocalLibraryMigrationMode.Keep -> Unit
                LocalLibraryMigrationMode.Replace -> {
                    val selectedSource = source
                        ?: throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
                    val expected = account
                        ?: throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                    if (expected.source != selectedSource || !isCurrentAccount(expected)) {
                        throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                    }
                    val stored = onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account == expected }
                    if (stored == null || !stored.policy.enabled) {
                        throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired)
                    }
                    if (!stored.hasCompleteMirror || stored.sync.status != OnlineSyncStatus.Complete || stored.sync.completedAtMs <= 0) {
                        throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete)
                    }
                    backupLocked(clear = true, source = selectedSource)
                }
                LocalLibraryMigrationMode.Merge -> {
                    val selectedSource = source
                        ?: throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
                    val expected = account
                        ?: throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                    if (expected.source != selectedSource || !isCurrentAccount(expected)) {
                        throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                    }
                    val stored = onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                    if (stored == null || !stored.policy.enabled) {
                        throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired)
                    }
                    val tracks = localTracks().filter { it.source == selectedSource }.mapTo(hashSetOf()) { it.source to it.id }
                    val operation = disk.operations.filter { it.account.sameAccount(expected) && it.confirmedAtMs > 0 }
                        .maxByOrNull { it.confirmedAtMs }
                        ?: throw OnlineLibraryException(OnlineLibraryStage.Merge, OnlineLibraryFailureReason.Incomplete)
                    val confirmed = operation.items.asSequence().filter { it.status == OnlineMigrationItemStatus.Confirmed }
                        .mapTo(hashSetOf()) { it.source to it.id }
                    if (tracks.isEmpty() || !tracks.all { it in confirmed }) {
                        throw OnlineLibraryException(OnlineLibraryStage.Merge, OnlineLibraryFailureReason.Incomplete)
                    }
                    if (stored.sync.status != OnlineSyncStatus.Complete || stored.sync.completedAtMs <= 0 ||
                        stored.sync.completedAtMs < operation.confirmedAtMs) {
                        throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete)
                    }
                }
            }
            save(disk.copy(mode = mode))
        }
    }

    suspend fun backup() = withContext(Dispatchers.IO) {
        mutex.withLock { ensureLoaded(); requireJournal(); backupLocked(clear = false) }
    }

    suspend fun restore() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal()
            if (disk.backups.isEmpty()) throw OnlineLibraryException(OnlineLibraryStage.Backup, OnlineLibraryFailureReason.BackupInvalid)
            val backups = disk.backups.sortedByDescending { it.atMs }.map { readBackup(it).library }
            library.migrationRestore(backups)
            save(disk.copy(mode = LocalLibraryMigrationMode.Keep))
        }
    }

    fun localTracks(): List<Track> {
        val snapshot = library.snapshot.value
        val tracks = LinkedHashMap<Pair<Source, String>, Track>()
        fun add(track: Track?) { if (track != null) tracks.putIfAbsent(track.source to track.id, track) }
        fun addHit(hit: CatalogHit) {
            if (hit.kind != "song") return
            add(hit.track ?: Track(hit.id, hit.source, hit.title, hit.subtitle, "", hit.artwork, 0, country = hit.country))
        }
        snapshot.items.forEach { entry ->
            addHit(entry.hit)
            // Explicit QQ album saves already include each member as a song. Old references can span the whole catalog album.
            if (entry.hit.source != Source.QQ) entry.albumTracks.forEach(::add)
        }
        snapshot.playlists.forEach { playlist -> playlist.tracks.forEach { addHit(it.hit) } }
        return tracks.values.toList()
    }

    /** Uses the same command mutex as add/resume; destructive edits cannot race a writeback. */
    suspend fun manage(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        kind: OnlineResourceKind,
        id: String,
        mutation: OnlineLibraryMutation,
    ): OnlineLibraryMutationResult = withContext(Dispatchers.IO) { mutex.withLock {
        ensureLoaded(); requireJournal()
        requireAccount(adapter, account)
        if (disk.operations.any { it.account.sameAccount(account) &&
            it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned }) {
            throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.PendingOperation)
        }
        syncCoordinator.manage(adapter, account, kind, id, mutation)
    } }

    suspend fun createPlaylist(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        name: String,
        isPrivate: Boolean,
    ): OnlinePlaylistCreationResult = withContext(Dispatchers.IO) { mutex.withLock {
        ensureLoaded(); requireJournal()
        requireAccount(adapter, account)
        if (disk.operations.any { it.account.sameAccount(account) &&
            it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned }) {
            throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.PendingOperation)
        }
        adapter.validatePlaylistName(name)
        if (isPrivate && !adapter.supportsPrivatePlaylistCreation) throw OnlineLibraryException(
            OnlineLibraryStage.CreatePlaylist, OnlineLibraryFailureReason.TargetRejected)
        syncCoordinator.createPlaylist(adapter, account, name, isPrivate)
    } }



    suspend fun write(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        tracks: List<Track>,
        target: OnlineWriteTargetKind,
        playlistName: String = "",
        blocks: List<OnlineLibraryBlockRule> = emptyList(),
        existingPlaylistId: String? = null,
    ): OnlineMigrationWriteReport = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal()
            requireAccount(adapter, account)
            if (disk.operations.any { it.account.sameAccount(account) && it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned }) {
                throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.PendingOperation)
            }
            if (target == OnlineWriteTargetKind.Library && account.source != Source.Apple) {
                throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
            }
            val name = playlistName.trim()
            if (existingPlaylistId != null && (target != OnlineWriteTargetKind.Playlist ||
                existingPlaylistId.isBlank() || existingPlaylistId.length > 256 || existingPlaylistId.any { it.isISOControl() })) {
                throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
            }
            val creating = target == OnlineWriteTargetKind.Playlist && existingPlaylistId == null
            if (creating) adapter.validatePlaylistName(name)
            val clean = tracks.distinctBy { it.source to it.id }.map(::journalTrack)
            if (clean.size > MAX_TRACKS) throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
            val rules = blocks.filter { it.account.sameAccount(account) && it.enabled }
            val activeRules = currentBlocks?.invoke(account) ?: rules
            val items = clean.map { track ->
                val reason = skipReason(track, account, activeRules)
                OnlineMigrationItem(track.source, track.id, track.title,
                    if (reason == null) OnlineMigrationItemStatus.Unconfirmed else OnlineMigrationItemStatus.Skipped,
                    reason ?: "not_started")
            }
            backupLocked(clear = false)
            requireAccount(adapter, account)
            var operation = OnlineMigrationOperation(account, existingPlaylistId, name,
                if (creating) OnlineMigrationStage.Creating else OnlineMigrationStage.Writing,
                items, targetKind = target.name, tracks = clean, blocks = rules)
            // Intent is durable before create. A crash after this point must NEVER re-create by name.
            put(operation)
            if (items.none { it.status != OnlineMigrationItemStatus.Skipped }) {
                operation = operation.copy(stage = OnlineMigrationStage.Complete)
                put(operation)
                return@withLock report(operation)
            }
            if (creating) {
                try {
                    requireAccount(adapter, account)
                    val playlist = adapter.createPlaylist(account, name)
                    if (playlist.kind != OnlineResourceKind.Playlist || playlist.remoteId.isBlank()) {
                        throw OnlineLibraryException(OnlineLibraryStage.CreatePlaylist, OnlineLibraryFailureReason.Malformed)
                    }
                    operation = operation.copy(playlistId = playlist.remoteId, stage = OnlineMigrationStage.Writing)
                    // Persist the exact provider ID before the first addTracks call.
                    put(operation)
                    requireAccount(adapter, account)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error is OnlineLibraryException && error.stage == OnlineLibraryStage.Journal) throw error
                    val createdId = (error as? OnlineLibraryException)?.createdPlaylistId ?: operation.playlistId
                    val changed = adapter.currentAccount() != account ||
                        (error as? OnlineLibraryException)?.reason == OnlineLibraryFailureReason.AccountChanged
                    val failure = if (changed) OnlineLibraryException(OnlineLibraryStage.Account,
                        OnlineLibraryFailureReason.AccountChanged) else error
                    if (changed && createdId == null) throw failure
                    if (!changed) requireAccount(adapter, account)
                    // A known ID belongs to the original intent even if its session just changed.
                    // Save that checkpoint without issuing any compensating provider request.
                    operation = operation.copy(stage = OnlineMigrationStage.NeedsReview,
                        playlistId = createdId,
                        diagnostics = savedOnlineWriteDiagnostics(operation.diagnostics +
                            onlineLibraryDiagnostic(failure, OnlineLibraryStage.CreatePlaylist)),
                        items = operation.items.map { if (it.status == OnlineMigrationItemStatus.Skipped) it else
                            it.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "creation_needs_review") })
                    put(operation)
                    return@withLock report(operation)
                }
            }
            execute(adapter, operation)
        }
    }

    suspend fun recheck(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey): OnlineMigrationWriteReport =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureLoaded(); requireJournal(); requireAccount(adapter, account)
                val operation = pendingForRecovery(account).copy(account = account)
                finishWrite(adapter, recheckOperation(adapter, operation))
            }
        }

    suspend fun resume(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey): OnlineMigrationWriteReport =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureLoaded(); requireJournal(); requireAccount(adapter, account)
                var operation = pendingForRecovery(account)
                if (operation.account != account) {
                    operation = operation.copy(account = account)
                    put(operation)
                }
                if (operation.targetKind == OnlineWriteTargetKind.Playlist.name && operation.playlistId == null) {
                    return@withLock report(operation)
                }
                operation = recheckOperation(adapter, operation)
                if (operation.diagnostics.isNotEmpty() || operation.stage == OnlineMigrationStage.Complete) {
                    return@withLock finishWrite(adapter, operation)
                }
                backupLocked(clear = false)
                requireAccount(adapter, account)
                execute(adapter, operation)
            }
        }

    suspend fun resolvePlaylist(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        playlistId: String,
    ): OnlineMigrationWriteReport = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal(); requireAccount(adapter, account)
            if (playlistId.isBlank() || playlistId.length > 256 || playlistId.any { it.isISOControl() }) {
                throw OnlineLibraryException(OnlineLibraryStage.Recovery, OnlineLibraryFailureReason.InvalidInput)
            }
            var operation = pendingForRecovery(account)
            if (operation.targetKind != OnlineWriteTargetKind.Playlist.name || operation.playlistId != null) {
                throw OnlineLibraryException(OnlineLibraryStage.Recovery, OnlineLibraryFailureReason.TargetRejected)
            }
            if (operation.account != account) operation = operation.copy(account = account)
            requireAccount(adapter, account)
            val resolved = operation.copy(playlistId = playlistId)
            // Do not bind a user-selected ID until its ownership and complete membership are read.
            val receipt = verifyOperation(adapter, resolved)
            if (receipt.diagnostics.isNotEmpty()) {
                throw OnlineLibraryException(OnlineLibraryStage.VerifyTracks, OnlineLibraryFailureReason.Incomplete)
            }
            val checked = verifiedOperation(resolved, receipt)
            put(checked)
            finishWrite(adapter, checked)
        }
    }
    suspend fun abandon(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal(); requireAccount(adapter, account)
            put(pendingForRecovery(account).copy(stage = OnlineMigrationStage.Abandoned))
        }
    }

    private suspend fun verifyOperation(adapter: ProviderOnlineLibraryAdapter, operation: OnlineMigrationOperation): OnlineWriteReceipt {
        requireAccount(adapter, operation.account)
        val tracks = operation.items.indices.filter { operation.items[it].status != OnlineMigrationItemStatus.Skipped }
            .map { operation.tracks[it] }
        val receipt = adapter.verifyTracks(operation.account,
            OnlineWriteTarget(OnlineWriteTargetKind.valueOf(operation.targetKind), operation.playlistId.orEmpty()), tracks)
        requireAccount(adapter, operation.account)
        val requested = tracks.mapTo(hashSetOf()) { it.id }
        val confirmed = receipt.confirmedIds.toHashSet()
        val unconfirmed = receipt.unconfirmedIds.toHashSet()
        if (confirmed.any { it in unconfirmed } || confirmed + unconfirmed != requested) {
            throw OnlineLibraryException(OnlineLibraryStage.VerifyTracks, OnlineLibraryFailureReason.Incomplete)
        }
        return receipt
    }

    private fun verifiedOperation(operation: OnlineMigrationOperation, receipt: OnlineWriteReceipt): OnlineMigrationOperation {
        val confirmed = receipt.confirmedIds.toHashSet()
        val items = operation.items.map { item ->
            if (item.status == OnlineMigrationItemStatus.Skipped) item
            else if (item.id in confirmed) item.copy(status = OnlineMigrationItemStatus.Confirmed, reason = "")
            else item.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "target_membership_not_confirmed")
        }
        val diagnostics = savedOnlineWriteDiagnostics(receipt.diagnostics)
        val complete = diagnostics.isEmpty() && items.all {
            it.status == OnlineMigrationItemStatus.Confirmed || it.status == OnlineMigrationItemStatus.Skipped
        }
        return operation.copy(items = items, diagnostics = diagnostics,
            stage = if (complete) OnlineMigrationStage.Complete else OnlineMigrationStage.NeedsReview,
            confirmedAtMs = if (complete && items.isNotEmpty() && items.all {
                it.status == OnlineMigrationItemStatus.Confirmed
            }) System.currentTimeMillis() else 0)
    }

    private suspend fun recheckOperation(adapter: ProviderOnlineLibraryAdapter, initial: OnlineMigrationOperation): OnlineMigrationOperation {
        if (initial.targetKind == OnlineWriteTargetKind.Playlist.name && initial.playlistId == null) return initial
        // Invalidate old confirmation before I/O, including cancellation or process death mid-read.
        val reading = initial.copy(stage = OnlineMigrationStage.NeedsReview, confirmedAtMs = 0,
            items = initial.items.map { item -> if (item.status == OnlineMigrationItemStatus.Skipped) item else
                item.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "target_membership_not_confirmed") })
        put(reading)
        val checked = try {
            verifiedOperation(reading, verifyOperation(adapter, reading))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is OnlineLibraryException && error.reason == OnlineLibraryFailureReason.AccountChanged) throw error
            requireAccount(adapter, reading.account)
            reading.copy(diagnostics = savedOnlineWriteDiagnostics(
                listOf(onlineLibraryDiagnostic(error, OnlineLibraryStage.VerifyTracks)) + reading.diagnostics))
        }
        put(checked)
        return checked
    }


    private suspend fun execute(adapter: ProviderOnlineLibraryAdapter, initial: OnlineMigrationOperation): OnlineMigrationWriteReport {
        var operation = initial
        val target = OnlineWriteTarget(OnlineWriteTargetKind.valueOf(operation.targetKind), operation.playlistId.orEmpty())
        val pending = operation.items.indices.filter { operation.items[it].status != OnlineMigrationItemStatus.Confirmed &&
            operation.items[it].status != OnlineMigrationItemStatus.Skipped }
        for (indices in pending.chunked(100)) {
            currentCoroutineContext().ensureActive()
            requireAccount(adapter, operation.account)
            val rules = currentBlocks?.invoke(operation.account) ?: operation.blocks
            val items = operation.items.toMutableList()
            val batch = indices.filter { index ->
                val reason = skipReason(operation.tracks[index], operation.account, rules, operation.playlistId)
                items[index] = items[index].copy(status = if (reason == null) OnlineMigrationItemStatus.Unconfirmed else OnlineMigrationItemStatus.Skipped,
                    reason = reason ?: "write_in_flight")
                reason == null
            }
            operation = operation.copy(items = items, stage = OnlineMigrationStage.Writing)
            // Persist every in-flight item before a batch can change the provider account.
            put(operation)
            if (batch.isEmpty()) continue
            var diagnostics = emptyList<String>()
            val receipt = try {
                requireAccount(adapter, operation.account)
                adapter.addTracks(operation.account, target, batch.map { operation.tracks[it] }).also {
                    requireAccount(adapter, operation.account)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (error is OnlineLibraryException && error.reason == OnlineLibraryFailureReason.AccountChanged) throw error
                requireAccount(adapter, operation.account)
                diagnostics = listOf(onlineLibraryDiagnostic(error, OnlineLibraryStage.WriteTracks))
                null
            }
            diagnostics = savedOnlineWriteDiagnostics(diagnostics + receipt?.diagnostics.orEmpty())
            val confirmed = receipt?.confirmedIds.orEmpty().toHashSet()
            val unconfirmed = receipt?.unconfirmedIds.orEmpty().toHashSet()
            val results = operation.items.toMutableList()
            batch.forEach { index ->
                val item = results[index]
                results[index] = if (item.id in confirmed && item.id !in unconfirmed) {
                    item.copy(status = OnlineMigrationItemStatus.Confirmed, reason = "")
                } else {
                    item.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "target_membership_not_confirmed")
                }
            }
            val needsReview = diagnostics.isNotEmpty() || batch.any { results[it].status != OnlineMigrationItemStatus.Confirmed }
            operation = operation.copy(items = results,
                diagnostics = savedOnlineWriteDiagnostics(operation.diagnostics + diagnostics),
                stage = if (needsReview) OnlineMigrationStage.NeedsReview else OnlineMigrationStage.Writing)
            put(operation)
            if (needsReview) return finishWrite(adapter, operation)
        }
        val allConfirmed = operation.items.isNotEmpty() && operation.items.all { it.status == OnlineMigrationItemStatus.Confirmed }
        val diagnostics = if (allConfirmed) emptyList() else operation.diagnostics
        operation = operation.copy(
            stage = if (diagnostics.isEmpty() && operation.items.all {
                it.status == OnlineMigrationItemStatus.Confirmed || it.status == OnlineMigrationItemStatus.Skipped
            }) OnlineMigrationStage.Complete else OnlineMigrationStage.NeedsReview,
            confirmedAtMs = if (allConfirmed) System.currentTimeMillis() else 0,
            diagnostics = diagnostics,
        )
        put(operation)
        return finishWrite(adapter, operation)
    }

    private fun skipReason(
        track: Track,
        account: OnlineAccountKey,
        blocks: List<OnlineLibraryBlockRule>,
        playlistId: String? = null,
    ): String? {
        if (track.source != account.source) return "cross_source"
        if (!validCatalogId(track.source, "song", track.id) || track.id == "0") return "unmappable_id"
        if (track.providerAccountId != null && track.providerAccountId != account.accountId) return "cross_account"
        if (blocks.any { rule -> rule.enabled && rule.account.sameAccount(account) && when (rule.kind) {
            OnlineResourceKind.Song -> rule.remoteId == track.id
            OnlineResourceKind.Album -> rule.remoteId == track.albumId
            OnlineResourceKind.Artist -> rule.remoteId == track.artistId
            OnlineResourceKind.Playlist -> playlistId != null && rule.remoteId == playlistId
        } }) return "blocked"
        return null
    }

    private fun journalTrack(track: Track): Track = Track(
        id = track.id, source = track.source, title = track.title.take(300), artist = track.artist.take(300),
        album = track.album.take(300), artworkTemplate = null, durationMs = track.durationMs,
        artistId = track.artistId, albumId = track.albumId, country = track.country,
        providerAccountId = track.providerAccountId,
    )

    private fun pendingForRecovery(account: OnlineAccountKey): OnlineMigrationOperation =
        disk.operations.firstOrNull { it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned && it.account.sameAccount(account) }
            ?: throw OnlineLibraryException(OnlineLibraryStage.Recovery, OnlineLibraryFailureReason.NoPendingOperation)

    private fun isCurrentAccount(current: OnlineAccountKey?, expected: OnlineAccountKey): Boolean =
        current == expected

    private fun requireAccount(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey) {
        if (adapter.source != account.source || !isCurrentAccount(adapter.currentAccount(), account)) {
            throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
        }
    }


    /** The journal is already durable. A mirror failure must never re-open a confirmed write. */
    private suspend fun finishWrite(
        adapter: ProviderOnlineLibraryAdapter, operation: OnlineMigrationOperation,
    ): OnlineMigrationWriteReport {
        val result = report(operation)
        if (adapter !is QqAccountClient || operation.items.none { it.status == OnlineMigrationItemStatus.Confirmed }) {
            return result
        }
        val target = OnlineWriteTarget(OnlineWriteTargetKind.valueOf(operation.targetKind), operation.playlistId.orEmpty())
        val refresh = syncCoordinator.refreshQqTracks(adapter, operation.account, target, operation.items)
        return if (refresh.refreshDiagnostic == null) result else result.copy(refreshDiagnostic = refresh.refreshDiagnostic)
    }

    private fun report(operation: OnlineMigrationOperation) =
        OnlineMigrationWriteReport(operation.account, operation.playlistId, operation.items,
            savedOnlineWriteDiagnostics(operation.diagnostics))

    private fun put(operation: OnlineMigrationOperation) {
        val index = disk.operations.indexOfFirst { it.operationId == operation.operationId }
        val next = if (index < 0) disk.operations + operation else disk.operations.toMutableList().also { it[index] = operation }
        save(disk.copy(operations = next))
    }

    private suspend fun backupLocked(clear: Boolean, source: Source? = null) {
        try {
            library.migrationBackup(clear, source) { text ->
                try {
                    library.validateMigrationBackup(text)
                } catch (_: Exception) {
                    throw OnlineLibraryException(OnlineLibraryStage.Backup, OnlineLibraryFailureReason.BackupInvalid)
                }
                val backup = MigrationBackup(atMs = System.currentTimeMillis(), version = BuildConfig.VERSION_NAME,
                    sha256 = sha256(text), library = text)
                val ref = MigrationBackupRef("backup-${backup.atMs}-${UUID.randomUUID()}.json", backup.atMs, backup.version, backup.sha256)
                writeFile(AtomicFile(File(directory, ref.name)), json.encodeToString(backup), stage = OnlineLibraryStage.Backup)
                if (readBackup(ref) != backup) {
                    throw OnlineLibraryException(OnlineLibraryStage.Backup, OnlineLibraryFailureReason.BackupInvalid)
                }
                save(disk.copy(backups = disk.backups + ref))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OnlineLibraryException) {
            throw error
        } catch (_: Exception) {
            throw OnlineLibraryException(OnlineLibraryStage.Backup, OnlineLibraryFailureReason.Storage)
        }
    }

    private fun readBackup(ref: MigrationBackupRef): MigrationBackup = try {
        require(ref.name.matches(Regex("backup-[0-9]+-[a-f0-9-]+\\.json")))
        val backup = json.decodeFromString<MigrationBackup>(readFile(AtomicFile(File(directory, ref.name)), MAX_BACKUP_BYTES))
        check(backup.schema == 1 && backup.atMs == ref.atMs && backup.version == ref.version &&
            backup.sha256 == ref.sha256 && sha256(backup.library) == ref.sha256)
        library.validateMigrationBackup(backup.library)
        backup
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw OnlineLibraryException(OnlineLibraryStage.Backup,
            if (error is IOException) OnlineLibraryFailureReason.Storage else OnlineLibraryFailureReason.BackupInvalid)
    }

    private fun load(): MigrationDisk = try {
        if (!journal.baseFile.exists() && !File(journal.baseFile.path + ".bak").exists()) MigrationDisk()
        else json.decodeFromString<MigrationDisk>(readFile(journal, MAX_JOURNAL_BYTES)).let { stored ->
            require(stored.schema == 1)
            stored.backups.forEach { readBackup(it) }
            stored.operations.forEach { operation ->
                require(operation.items.size == operation.tracks.size && operation.items.size <= MAX_TRACKS)
                require(operation.targetKind in OnlineWriteTargetKind.entries.map { it.name })
                require(operation.items.indices.all { index -> operation.items[index].let {
                    it.source == operation.tracks[index].source && it.id == operation.tracks[index].id
                } })
            }
            stored.copy(operations = stored.operations.map { operation ->
                operation.copy(diagnostics = savedOnlineWriteDiagnostics(operation.diagnostics))
            })
        }
    } catch (error: Exception) {
        loadFailure = error as? OnlineLibraryException
            ?: OnlineLibraryException(OnlineLibraryStage.Journal, OnlineLibraryFailureReason.Storage)
        MigrationDisk()
    }

    private fun ensureLoaded() {
        if (loaded) return
        try {
            disk = load()
        } catch (error: Exception) {
            loadFailure = error
            disk = MigrationDisk()
        } finally {
            loaded = true
            mutableState.value = project()
        }
    }

    private fun requireJournal() {
        loadFailure?.let { throw it }
    }

    private fun project() = LibraryMigrationState(disk.mode, disk.backups.isNotEmpty(),
        disk.backups.maxOfOrNull { it.atMs } ?: 0, disk.operations.filter {
            it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned
        }, loading = !loaded, storageError = loadFailure != null)

    private fun save(next: MigrationDisk) {
        writeFile(journal, json.encodeToString(next), MAX_JOURNAL_BYTES)
        disk = next
        // Backup callbacks run on MusicLibrary's IO actor, sequentially while the migration mutex is held.
        mutableState.value = project()
    }

    private fun writeFile(
        file: AtomicFile,
        text: String,
        limit: Int = MAX_BACKUP_BYTES,
        stage: OnlineLibraryStage = OnlineLibraryStage.Journal,
    ) {
        try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= limit)
            check(directory.isDirectory || directory.mkdirs())
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw OnlineLibraryException(stage, OnlineLibraryFailureReason.Storage)
        }
    }

    private fun readFile(file: AtomicFile, limit: Int): String = file.openRead().use { stream ->
        require(stream.channel.size() <= limit) { "Migration file exceeds storage limit" }
        stream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val MAX_TRACKS = 10_000
        const val MAX_JOURNAL_BYTES = 32 * 1024 * 1024
        const val MAX_BACKUP_BYTES = 64 * 1024 * 1024
    }
}
