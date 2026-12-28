package io.github.kid141252010.fantastic.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Account identity for an online library. The account id is provider-owned and non-secret. */
@Serializable
internal data class OnlineAccountKey(
    val source: Source,
    val accountId: String,
    val generation: Long,
    val storefront: String = "",
    val sessionId: String = "",
    val runtimeEpoch: Long = 0,
) {
    init {
        require(accountId.isNotBlank() && accountId.length <= MAX_ID_LENGTH)
        require(generation >= 0)
        require(storefront.length <= MAX_TEXT_LENGTH)
        require(sessionId.length <= 256 && runtimeEpoch >= 0)
    }

    fun sameAccount(other: OnlineAccountKey): Boolean =
        source == other.source && accountId == other.accountId && storefront == other.storefront

    private companion object {
        const val MAX_ID_LENGTH = 256
        const val MAX_TEXT_LENGTH = 32
    }
}

@Serializable
internal enum class OnlineResourceKind { Song, Album, Artist, Playlist }

@Serializable
internal enum class OnlineResourceState { Present, Removed, Incomplete }

@Serializable
internal enum class OnlineSyncScopeType { All, Playlists, Artists, Albums, Songs, Favorites }

@Serializable
internal data class OnlineSyncScope(
    val type: OnlineSyncScopeType = OnlineSyncScopeType.All,
    val ids: List<String> = emptyList(),
) {
    init {
        require(ids.size <= MAX_SCOPE_IDS)
        require(ids.all { it.isNotBlank() && it.length <= MAX_ID_LENGTH })
    }

    fun contains(kind: OnlineResourceKind, id: String, favorite: Boolean): Boolean = when {
        type == OnlineSyncScopeType.All -> true
        type == OnlineSyncScopeType.Favorites -> favorite
        kind.scopeType == type && id in ids -> true
        else -> false
    }

    private companion object {
        const val MAX_SCOPE_IDS = 10_000
        const val MAX_ID_LENGTH = 256
    }
}

private val OnlineResourceKind.scopeType: OnlineSyncScopeType
    get() = when (this) {
        OnlineResourceKind.Song -> OnlineSyncScopeType.Songs
        OnlineResourceKind.Album -> OnlineSyncScopeType.Albums
        OnlineResourceKind.Artist -> OnlineSyncScopeType.Artists
        OnlineResourceKind.Playlist -> OnlineSyncScopeType.Playlists
    }

@Serializable
internal data class OnlineSyncPolicy(
    val account: OnlineAccountKey,
    val scope: OnlineSyncScope = OnlineSyncScope(),
    val revision: Long = 0,
    val enabled: Boolean = true,
) {
    init {
        require(revision >= 0)
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class OnlineLibraryResource(
    val kind: OnlineResourceKind,
    val remoteId: String,
    val catalogId: String? = null,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val artwork: String? = null,
    val durationMs: Long = 0,
    val artistId: String = "",
    val albumId: String = "",
    val favorite: Boolean = false,
    val providerType: String = "",
    val state: OnlineResourceState = OnlineResourceState.Present,
    val observedAtMs: Long = 0,
    val libraryMember: Boolean = false,
    val artistIds: List<String> = emptyList(),
    val artistNames: List<String> = emptyList(),
    val writeId: String? = null,
    val catalogArtistId: String = "",
    val catalogAlbumId: String = "",
    val country: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val albumArtist: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val discNumber: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val trackNumber: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val contentRating: ContentRating? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val albumContentRating: ContentRating? = null,
) {
    init {
        require(remoteId.isNotBlank() && remoteId.length <= MAX_ID_LENGTH)
        require(catalogId == null || catalogId.length <= MAX_ID_LENGTH)
        require(title.isNotBlank() && title.length <= MAX_TEXT_LENGTH)
        require(artist.length <= MAX_TEXT_LENGTH && album.length <= MAX_TEXT_LENGTH)
        require(albumArtist.length <= MAX_TEXT_LENGTH && discNumber >= 0 && trackNumber >= 0)
        require(artwork == null || artwork.length <= MAX_URL_LENGTH)
        require(durationMs in 0..MAX_DURATION_MS)
        require(artistId.length <= MAX_ID_LENGTH && albumId.length <= MAX_ID_LENGTH)
        require(providerType.length <= MAX_TEXT_LENGTH)
        require(observedAtMs >= 0)
        require(artistIds.size <= 100 && artistIds.all { it.isNotBlank() && it.length <= MAX_ID_LENGTH })
        require(artistNames.size <= 100 && artistNames.all { it.length <= MAX_TEXT_LENGTH })
        require(writeId == null || writeId.length <= MAX_ID_LENGTH)
        require(catalogArtistId.length <= MAX_ID_LENGTH && catalogAlbumId.length <= MAX_ID_LENGTH)
        require(country == null || country.normalizedAppleCountry() != null)
    }

    val key: String get() = "${kind.name}:$remoteId"

    private companion object {
        const val MAX_ID_LENGTH = 256
        const val MAX_TEXT_LENGTH = 300
        const val MAX_URL_LENGTH = 2_000
        const val MAX_DURATION_MS = 24L * 60 * 60 * 1_000
    }
}

@Serializable
internal data class OnlinePlaylistOccurrence(
    val playlistId: String,
    val occurrenceId: String,
    val songId: String,
    val position: Int,
    val addedAtMs: Long = 0,
) {
    init {
        require(playlistId.isNotBlank() && playlistId.length <= MAX_ID_LENGTH)
        require(occurrenceId.isNotBlank() && occurrenceId.length <= MAX_ID_LENGTH)
        require(songId.isNotBlank() && songId.length <= MAX_ID_LENGTH)
        require(position >= 0)
        require(addedAtMs >= 0)
    }

    private companion object { const val MAX_ID_LENGTH = 256 }
}

@Serializable
internal data class OnlineLibraryBlockRule(
    val account: OnlineAccountKey,
    val kind: OnlineResourceKind,
    val remoteId: String,
    val enabled: Boolean = true,
    val updatedAtMs: Long = 0,
) {
    init {
        require(remoteId.isNotBlank() && remoteId.length <= 256)
        require(updatedAtMs >= 0)
    }
}

@Serializable
internal enum class OnlineSyncStatus { Never, Running, Complete, Partial, Failed, AccountChanged }

@Serializable
internal data class OnlineSyncState(
    val status: OnlineSyncStatus = OnlineSyncStatus.Never,
    val startedAtMs: Long = 0,
    val completedAtMs: Long = 0,
    val errorClass: String? = null,
    val remoteSnapshotHash: String? = null,
) {
    init {
        require(startedAtMs >= 0 && completedAtMs >= 0)
        require(errorClass == null || errorClass.length <= 64)
        require(remoteSnapshotHash == null || remoteSnapshotHash.length <= 128)
    }
}

@Serializable
internal data class OnlineLibraryAccountSnapshot(
    val account: OnlineAccountKey,
    val policy: OnlineSyncPolicy = OnlineSyncPolicy(account),
    val resources: List<OnlineLibraryResource> = emptyList(),
    val occurrences: List<OnlinePlaylistOccurrence> = emptyList(),
    val blocks: List<OnlineLibraryBlockRule> = emptyList(),
    val sync: OnlineSyncState = OnlineSyncState(),
    val mirrorComplete: Boolean = false,
) {
    init {
        require(policy.account == account)
        require(resources.size <= MAX_RESOURCES)
        require(occurrences.size <= MAX_OCCURRENCES)
        require(blocks.size <= MAX_BLOCKS)
    }

    val hasCompleteMirror: Boolean get() = mirrorComplete ||
        (sync.status == OnlineSyncStatus.Complete && policy.scope.type == OnlineSyncScopeType.All)

    private companion object {
        const val MAX_RESOURCES = 100_000
        const val MAX_OCCURRENCES = 200_000
        const val MAX_BLOCKS = 20_000
    }
}

@Serializable
internal data class OnlineLibraryDiskSnapshot(
    val schema: Int = SCHEMA,
    val accounts: List<OnlineLibraryAccountSnapshot> = emptyList(),
    @kotlinx.serialization.Transient val storageError: Boolean = false,
) {
    init {
        require(schema == SCHEMA)
        require(accounts.size <= MAX_ACCOUNTS)
    }

    companion object {
        const val SCHEMA = 1
        const val MAX_ACCOUNTS = 12
    }
}

internal data class OnlineLibraryReadResult(
    val resources: List<OnlineLibraryResource>,
    val occurrences: List<OnlinePlaylistOccurrence>,
    /** False means the response was paginated, truncated, or otherwise unsafe to replace. */
    val complete: Boolean,
    val snapshotHash: String? = null,
)

internal interface ProviderOnlineLibraryAdapter : OnlineLibraryManager {
    val source: Source
    fun currentAccount(): OnlineAccountKey?
    suspend fun read(policy: OnlineSyncPolicy): OnlineLibraryReadResult
    suspend fun writablePlaylists(account: OnlineAccountKey): List<OnlineLibraryResource>
    fun validatePlaylistName(name: String)
    suspend fun createPlaylist(account: OnlineAccountKey, name: String, isPrivate: Boolean = false): OnlineLibraryResource
    suspend fun addTracks(account: OnlineAccountKey, target: OnlineWriteTarget, tracks: List<Track>): OnlineWriteReceipt
    /** Reads the complete target under this account; never creates a target or adds missing tracks. */
    suspend fun verifyTracks(account: OnlineAccountKey, target: OnlineWriteTarget, tracks: List<Track>): OnlineWriteReceipt
}

@Serializable
internal enum class OnlineWriteTargetKind { Library, Favorites, Playlist }

@Serializable
internal data class OnlineWriteTarget(val kind: OnlineWriteTargetKind, val playlistId: String = "")

internal data class OnlineWriteReceipt(
    val confirmedIds: List<String>,
    val unconfirmedIds: List<String> = emptyList(),
    val diagnostics: List<String> = emptyList(),
)

internal data class OnlineSyncRunResult(
    val status: OnlineSyncStatus,
    val account: OnlineAccountKey?,
    val resourceCount: Int = 0,
    val occurrenceCount: Int = 0,
    val errorClass: String? = null,
)

/** Account-scoped online mirror; Room stores metadata and playlist relationships, never credentials. */
internal class OnlineLibraryStore(context: Context, private val database: LibraryDatabase) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "online-library.json"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val _snapshot = MutableStateFlow(OnlineLibraryDiskSnapshot())
    private var loaded = false

    suspend fun loadedSnapshot(): OnlineLibraryDiskSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock { ensureLoaded(); _snapshot.value }
    }
    val snapshot: StateFlow<OnlineLibraryDiskSnapshot> = _snapshot.asStateFlow()

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            mutex.withLock { ensureLoaded() }
        }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        _snapshot.value = try {
            val document = database.documents().get(ONLINE_LIBRARY_DOCUMENT)
            if (document != null) decode(document.payload)
            else loadLegacy().also { legacy ->
                if (!legacy.storageError) persist(legacy)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            OnlineLibraryDiskSnapshot(storageError = true)
        }
        loaded = true
    }

    fun account(account: OnlineAccountKey): OnlineLibraryAccountSnapshot? =
        _snapshot.value.accounts.firstOrNull { it.account == account }

    suspend fun activateDefault(account: OnlineAccountKey, isCurrent: () -> Boolean) {
        mutate { disk ->
            if (!isCurrent() || disk.accounts.any { it.account.sameAccount(account) }) disk
            else disk.copy(accounts = disk.accounts + OnlineLibraryAccountSnapshot(account, OnlineSyncPolicy(account)))
        }
    }

    suspend fun activate(account: OnlineAccountKey, policy: OnlineSyncPolicy = OnlineSyncPolicy(account),
        isCurrent: () -> Boolean = { true }) {
        require(policy.account == account)
        mutate { disk ->
            require(isCurrent()) { "Online library account changed" }
            val exact = disk.accounts.firstOrNull { it.account == account }
            val old = exact ?: disk.accounts.firstOrNull { it.account.sameAccount(account) }
            if (exact != null) {
                require(policy.revision > exact.policy.revision || policy == exact.policy) { "Stale online library policy" }
            }
            val next = old?.copy(
                account = account,
                policy = policy,
                blocks = old.blocks.map { it.copy(account = account) },
                mirrorComplete = old.hasCompleteMirror,
                sync = if (exact == null || old.policy != policy) OnlineSyncState() else old.sync,
            ) ?: OnlineLibraryAccountSnapshot(account, policy)
            disk.copy(accounts = disk.accounts.filterNot { it.account.sameAccount(account) } + next)
        }
    }

    suspend fun setEnabled(policy: OnlineSyncPolicy, enabled: Boolean, isCurrent: () -> Boolean) {
        mutate { disk ->
            require(isCurrent()) { "Online library account changed" }
            val index = disk.accounts.indexOfFirst { it.account == policy.account }
            require(index >= 0) { "Online library account is not active" }
            val old = disk.accounts[index]
            require(old.policy == policy) { "Online library policy changed" }
            disk.copy(accounts = disk.accounts.toMutableList().also {
                it[index] = old.copy(policy = policy.copy(revision = policy.revision + 1, enabled = enabled),
                    mirrorComplete = old.hasCompleteMirror)
            })
        }
    }

    suspend fun saveBlocks(policy: OnlineSyncPolicy, edits: List<OnlineLibraryBlockRule>, isCurrent: () -> Boolean) {
        require(edits.all { it.account == policy.account })
        mutate { disk ->
            require(isCurrent()) { "Online library account changed" }
            val index = disk.accounts.indexOfFirst { it.account == policy.account }
            require(index >= 0) { "Online library account is not active" }
            var next = disk.accounts[index]
            require(next.policy == policy && next.hasCompleteMirror) { "Online library mirror changed or incomplete" }
            for (rule in edits) {
                require(next.resources.any { it.kind == rule.kind && it.remoteId == rule.remoteId }) {
                    "Online library resource changed"
                }
                next = next.withBlock(rule)
            }
            next = next.copy(policy = policy.copy(scope = OnlineSyncScope(), revision = policy.revision + 1),
                mirrorComplete = true)
            disk.copy(accounts = disk.accounts.toMutableList().also { it[index] = next })
        }
    }

    suspend fun saveDiscovery(policy: OnlineSyncPolicy, result: OnlineLibraryReadResult, isCurrent: () -> Boolean) {
        require(result.complete) { "Incomplete online library read cannot replace mirror" }
        validateRead(result.resources, result.occurrences)
        mutate { disk ->
            require(isCurrent()) { "Online library account changed" }
            val index = disk.accounts.indexOfFirst { it.account == policy.account }
            require(index >= 0) { "Online library account is not active" }
            val old = disk.accounts[index]
            require(old.policy == policy) { "Online library policy changed during discovery" }
            val now = System.currentTimeMillis()
            val next = old.copy(
                policy = policy.copy(revision = policy.revision + 1),
                resources = result.resources.distinctBy { it.key },
                occurrences = result.occurrences,
                mirrorComplete = true,
                sync = OnlineSyncState(OnlineSyncStatus.Complete, completedAtMs = now,
                    remoteSnapshotHash = result.snapshotHash),
            )
            disk.copy(accounts = disk.accounts.toMutableList().also { it[index] = next })
        }
    }


    suspend fun replaceComplete(policy: OnlineSyncPolicy, result: OnlineLibraryReadResult) {
        require(result.complete) { "Incomplete online library read cannot replace mirror" }
        validateRead(result.resources, result.occurrences)
        mutate { disk ->
            val index = disk.accounts.indexOfFirst { it.account == policy.account }
            require(index >= 0) { "Online library account is not active" }
            val old = disk.accounts[index]
            require(old.policy == policy) { "Online library policy changed during sync" }
            val now = System.currentTimeMillis()
            val previousResources = old.resources.associateBy { it.key }
            val next = old.copy(
                resources = result.resources.distinctBy { it.key }.map { resource ->
                    resource.copy(observedAtMs = previousResources[resource.key]?.observedAtMs?.takeIf { it > 0 }
                        ?: resource.observedAtMs.takeIf { it > 0 } ?: now)
                },
                occurrences = result.occurrences.distinctBy { "${it.playlistId}:${it.occurrenceId}" },
                mirrorComplete = true,
                sync = OnlineSyncState(
                    status = OnlineSyncStatus.Complete,
                    startedAtMs = old.sync.startedAtMs,
                    completedAtMs = now,
                    remoteSnapshotHash = result.snapshotHash,
                ),
            )
            disk.copy(accounts = disk.accounts.toMutableList().also { it[index] = next })
        }
    }

    suspend fun replaceQqPlaylist(policy: OnlineSyncPolicy, playlist: QqPlaylistSnapshot, isCurrent: () -> Boolean) {
        mutate { disk ->
            val index = disk.accounts.indexOfFirst { it.account == policy.account }
            val old = disk.accounts.getOrNull(index)
            if (old == null || old.policy != policy || !policy.enabled) throw OnlineLibraryException(
                OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired)
            val next = playlist.mergeInto(old)
            validateRead(next.resources, next.occurrences)
            if (!isCurrent()) throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
            disk.copy(accounts = disk.accounts.toMutableList().also { it[index] = next })
        }
    }

    suspend fun markStarted(account: OnlineAccountKey) {
        mutate { disk -> updateSync(disk, account, OnlineSyncState(OnlineSyncStatus.Running, System.currentTimeMillis())) }
    }

    suspend fun markFailed(account: OnlineAccountKey, status: OnlineSyncStatus, errorClass: String) {
        require(status == OnlineSyncStatus.Partial || status == OnlineSyncStatus.Failed || status == OnlineSyncStatus.AccountChanged)
        try {
            mutate { disk ->
                val old = disk.accounts.firstOrNull { it.account == account } ?: return@mutate disk
                updateSync(disk, account, old.sync.copy(status = status, completedAtMs = System.currentTimeMillis(), errorClass = errorClass))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: OnlineLibraryException) {
            if (error.reason != OnlineLibraryFailureReason.Storage) throw error
            // A failed database cannot save its own failure. Publish status only in memory;
            // keep every resource/relationship from the last successfully persisted mirror.
            mutex.withLock {
                val disk = _snapshot.value
                val old = disk.accounts.firstOrNull { it.account == account }
                _snapshot.value = (if (old == null) disk else updateSync(disk, account, old.sync.copy(
                    status = OnlineSyncStatus.Failed, completedAtMs = System.currentTimeMillis(), errorClass = error.diagnostic,
                ))).copy(storageError = true)
            }
        }
    }

    suspend fun clear(account: OnlineAccountKey) {
        mutate { disk -> disk.copy(accounts = disk.accounts.filterNot { it.account == account }) }
    }

    fun visible(account: OnlineAccountKey): OnlineLibraryProjection? =
        _snapshot.value.accounts.firstOrNull { it.account == account }?.project()

    private fun updateSync(
        disk: OnlineLibraryDiskSnapshot,
        account: OnlineAccountKey,
        sync: OnlineSyncState,
    ): OnlineLibraryDiskSnapshot {
        val index = disk.accounts.indexOfFirst { it.account == account }
        if (index < 0) return disk
        return disk.copy(accounts = disk.accounts.toMutableList().also {
            val old = it[index]
            it[index] = old.copy(sync = sync, mirrorComplete = old.hasCompleteMirror)
        })
    }

    private fun validateRead(resources: List<OnlineLibraryResource>, occurrences: List<OnlinePlaylistOccurrence>) {
        require(resources.size <= MAX_RESOURCES)
        require(occurrences.size <= MAX_OCCURRENCES)
        require(resources.none { it.state == OnlineResourceState.Incomplete })
        val songs = resources.asSequence().filter { it.kind == OnlineResourceKind.Song }.mapTo(hashSetOf()) { it.remoteId }
        val playlists = resources.asSequence().filter { it.kind == OnlineResourceKind.Playlist }.mapTo(hashSetOf()) { it.remoteId }
        require(occurrences.all { it.songId in songs && it.playlistId in playlists })
        require(occurrences.distinctBy { it.playlistId to it.occurrenceId }.size == occurrences.size)
    }

    private suspend fun mutate(transform: (OnlineLibraryDiskSnapshot) -> OnlineLibraryDiskSnapshot) = mutex.withLock {
        ensureLoaded()
        if (_snapshot.value.storageError) throw OnlineLibraryException(OnlineLibraryStage.Storage, OnlineLibraryFailureReason.Storage)
        val next = transform(_snapshot.value)
        if (next == _snapshot.value) return@withLock
        require(next.accounts.size <= MAX_ACCOUNTS)
        persist(next)
        _snapshot.value = next
    }

    private fun loadLegacy(): OnlineLibraryDiskSnapshot = try {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) OnlineLibraryDiskSnapshot()
        else file.openRead().use {
            require(it.channel.size() <= MAX_FILE_BYTES) { "Online library file exceeds limit" }
            decode(it.bufferedReader(Charsets.UTF_8).readText())
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        OnlineLibraryDiskSnapshot(storageError = true)
    }

    private fun decode(payload: String): OnlineLibraryDiskSnapshot =
        json.decodeFromString<OnlineLibraryDiskSnapshot>(payload).also(::validateDisk)

    private fun validateDisk(disk: OnlineLibraryDiskSnapshot) {
        require(disk.accounts.size <= MAX_ACCOUNTS)
        disk.accounts.forEach { account ->
            require(account.policy.account == account.account)
            require(account.resources.size <= MAX_RESOURCES)
            require(account.occurrences.size <= MAX_OCCURRENCES)
        }
    }

    private suspend fun persist(value: OnlineLibraryDiskSnapshot) {
        try {
            val encoded = json.encodeToString(value)
            require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES) { "Online library file exceeds limit" }
            database.documents().put(LibraryDocument(ONLINE_LIBRARY_DOCUMENT, encoded, System.currentTimeMillis()))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw OnlineLibraryException(OnlineLibraryStage.Storage, OnlineLibraryFailureReason.Storage)
        }
    }

    private companion object {
        const val MAX_ACCOUNTS = 12
        const val MAX_RESOURCES = 100_000
        const val MAX_OCCURRENCES = 200_000
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
    }
}

internal data class OnlineLibraryProjection(
    val account: OnlineAccountKey,
    val resources: List<OnlineLibraryResource>,
    val occurrences: List<OnlinePlaylistOccurrence>,
    val songs: List<OnlineLibraryResource>,
    val qqPlaylistOnlySongIds: Set<String> = emptySet(),
)

/** Serializes each platform while rejecting account and policy changes at the commit boundary. */
internal class LibrarySyncCoordinator(private val store: OnlineLibraryStore) {
    private val locks = Source.entries.associateWith { Mutex() }

    /** Shares the refresh lock so a pre-write read can never overwrite the post-write mirror. */
    suspend fun manage(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        kind: OnlineResourceKind,
        id: String,
        mutation: OnlineLibraryMutation,
    ): OnlineLibraryMutationResult = withContext(Dispatchers.IO) { locks.getValue(adapter.source).withLock {
        fun requireAccount() {
            if (adapter.source != account.source || adapter.currentAccount() != account) {
                throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
            }
        }
        requireAccount()
        adapter.mutateResource(account, kind, id, mutation)
        requireAccount()
        val target = when {
            adapter !is QqAccountClient -> null
            kind == OnlineResourceKind.Song -> OnlineWriteTarget(OnlineWriteTargetKind.Favorites)
            mutation.action == OnlineLibraryAction.RemoveTracks -> OnlineWriteTarget(OnlineWriteTargetKind.Playlist, id)
            else -> null
        }
        refreshAfterWrite(adapter, account, target) { playlist ->
            when (mutation.action) {
                OnlineLibraryAction.RemoveTracks -> mutation.tracks.none { it.id in playlist.mids }
                OnlineLibraryAction.Unfavorite -> !playlist.containsSong(id)
                else -> playlist.containsSong(id)
            }
        }
    } }

    suspend fun createPlaylist(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        name: String,
        isPrivate: Boolean,
    ): OnlinePlaylistCreationResult = withContext(Dispatchers.IO) { locks.getValue(adapter.source).withLock {
        if (adapter.source != account.source || adapter.currentAccount() != account) {
            throw OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
        }
        val playlist = adapter.createPlaylist(account, name, isPrivate)
        val refresh = refreshAfterWrite(adapter, account)
        OnlinePlaylistCreationResult(playlist, refresh.refreshDiagnostic)
    } }

    suspend fun discover(adapter: ProviderOnlineLibraryAdapter, policy: OnlineSyncPolicy, isCurrent: () -> Boolean) {
        locks.getValue(adapter.source).withLock {
            require(isCurrent()) { "Online library account changed" }
            val result = adapter.read(policy.copy(scope = OnlineSyncScope(), enabled = true))
            store.saveDiscovery(policy, result, isCurrent)
        }
    }

    suspend fun refreshQqTracks(
        adapter: QqAccountClient, account: OnlineAccountKey, target: OnlineWriteTarget, items: List<OnlineMigrationItem>,
    ): OnlineLibraryMutationResult = locks.getValue(adapter.source).withLock {
        refreshAfterWrite(adapter, account, target) { playlist ->
            items.all { it.status != OnlineMigrationItemStatus.Confirmed || it.id in playlist.mids }
        }
    }

    private suspend fun refreshAfterWrite(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        target: OnlineWriteTarget? = null,
        matches: (QqPlaylistSnapshot) -> Boolean = { true },
    ): OnlineLibraryMutationResult {
        fun requireAccount() {
            if (adapter.currentAccount() != account) throw OnlineLibraryException(
                OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
        }
        requireAccount()
        return try {
            if (target != null) store.activateDefault(account) { adapter.currentAccount() == account }
            val disk = store.loadedSnapshot()
            if (disk.storageError) throw OnlineLibraryException(OnlineLibraryStage.Storage, OnlineLibraryFailureReason.Storage)
            val previous = disk.accounts.firstOrNull { it.account.sameAccount(account) }
            if (previous == null || !previous.policy.enabled) return OnlineLibraryMutationResult()
            requireAccount()
            if (previous.account != account) store.activate(account, previous.policy.copy(account = account)) {
                adapter.currentAccount() == account
            }
            val stored = store.account(account) ?: throw OnlineLibraryException(
                OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired)
            if (target != null && adapter is QqAccountClient) {
                val playlist = adapter.readWritePlaylist(account, target)
                requireAccount()
                if (!matches(playlist)) throw OnlineLibraryException(
                    OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete)
                store.replaceQqPlaylist(stored.policy, playlist) { adapter.currentAccount() == account }
                return OnlineLibraryMutationResult()
            }
            val result = adapter.read(stored.policy)
            requireAccount()
            if (!result.complete) throw OnlineLibraryException(OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.Incomplete)
            if (store.account(account)?.policy != stored.policy) {
                OnlineLibraryMutationResult(OnlineLibraryException(
                    OnlineLibraryStage.Refresh, OnlineLibraryFailureReason.SyncRequired).diagnostic)
            } else {
                store.replaceComplete(stored.policy, result)
                OnlineLibraryMutationResult()
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireAccount()
            val diagnostic = onlineLibraryDiagnostic(error, OnlineLibraryStage.Refresh)
            if ((error as? OnlineLibraryException)?.reason != OnlineLibraryFailureReason.SyncRequired) {
                store.markFailed(account, OnlineSyncStatus.Failed, diagnostic)
            }
            OnlineLibraryMutationResult(diagnostic)
        }
    }

    suspend fun sync(adapter: ProviderOnlineLibraryAdapter, policy: OnlineSyncPolicy): OnlineSyncRunResult =
        withContext(Dispatchers.IO) { locks.getValue(adapter.source).withLock {
            if (!policy.enabled) return@withLock OnlineSyncRunResult(OnlineSyncStatus.Never, policy.account)
            if (policy.account.source != adapter.source || adapter.currentAccount() != policy.account) {
                return@withLock OnlineSyncRunResult(OnlineSyncStatus.AccountChanged, adapter.currentAccount(), errorClass =
                    OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged).diagnostic)
            }
            var stage = OnlineLibraryStage.Storage
            try {
                store.activate(policy.account, policy) { adapter.currentAccount() == policy.account }
                store.markStarted(policy.account)
                stage = OnlineLibraryStage.Read
                val result = adapter.read(policy.copy(scope = OnlineSyncScope()))
                when {
                    adapter.currentAccount() != policy.account -> {
                        val diagnostic = OnlineLibraryException(OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged).diagnostic
                        store.markFailed(policy.account, OnlineSyncStatus.AccountChanged, diagnostic)
                        OnlineSyncRunResult(OnlineSyncStatus.AccountChanged, adapter.currentAccount(), errorClass = diagnostic)
                    }
                    store.account(policy.account)?.policy != policy ->
                        OnlineSyncRunResult(OnlineSyncStatus.Partial, policy.account, errorClass = "policy_changed")
                    !result.complete -> {
                        val diagnostic = OnlineLibraryException(OnlineLibraryStage.Read, OnlineLibraryFailureReason.Incomplete).diagnostic
                        store.markFailed(policy.account, OnlineSyncStatus.Partial, diagnostic)
                        OnlineSyncRunResult(OnlineSyncStatus.Partial, policy.account, errorClass = diagnostic)
                    }
                    else -> {
                        stage = OnlineLibraryStage.Commit
                        store.replaceComplete(policy, result)
                        OnlineSyncRunResult(OnlineSyncStatus.Complete, policy.account, result.resources.size, result.occurrences.size)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (!store.snapshot.value.storageError && store.account(policy.account)?.policy == policy) {
                    store.markFailed(policy.account, OnlineSyncStatus.Partial, "cancelled")
                }
                throw cancelled
            } catch (error: Exception) {
                val changed = adapter.currentAccount() != policy.account
                val failure = if (changed) OnlineLibraryException(
                    (error as? OnlineLibraryException)?.stage ?: OnlineLibraryStage.Account,
                    OnlineLibraryFailureReason.AccountChanged,
                ) else error
                val status = when {
                    changed -> OnlineSyncStatus.AccountChanged
                    (failure as? OnlineLibraryException)?.reason == OnlineLibraryFailureReason.Incomplete -> OnlineSyncStatus.Partial
                    else -> OnlineSyncStatus.Failed
                }
                val diagnostic = onlineLibraryDiagnostic(failure, stage)
                if (store.account(policy.account)?.policy == policy) {
                    store.markFailed(policy.account, status, diagnostic)
                } else if ((failure as? OnlineLibraryException)?.reason == OnlineLibraryFailureReason.Storage) {
                    store.markFailed(policy.account, status, diagnostic)
                }
                OnlineSyncRunResult(status, policy.account,
                    errorClass = if (store.snapshot.value.storageError) {
                        OnlineLibraryException(OnlineLibraryStage.Storage, OnlineLibraryFailureReason.Storage).diagnostic
                    } else diagnostic)
            }
        } }
}

/** Remote and catalog aliases share one explicit block; unchecked removes every known alias. */
internal fun OnlineLibraryAccountSnapshot.withBlock(rule: OnlineLibraryBlockRule): OnlineLibraryAccountSnapshot {
    val aliases = hashSetOf(rule.remoteId)
    resources.asSequence().filter { it.kind == rule.kind && it.remoteId == rule.remoteId }
        .mapNotNull { it.catalogId }.forEach(aliases::add)
    resources.asSequence().filter { it.kind == rule.kind && (it.remoteId in aliases || it.catalogId in aliases) }
        .forEach { aliases.add(it.remoteId); it.catalogId?.let(aliases::add) }
    val remaining = blocks.filterNot { it.kind == rule.kind && it.remoteId in aliases }
    return copy(blocks = if (rule.enabled) remaining + rule else remaining)
}


internal fun OnlineLibraryAccountSnapshot.blockedIds(): Map<OnlineResourceKind, Set<String>> {
    val ids = OnlineResourceKind.entries.associateWith { kind ->
        blocks.asSequence().filter { it.enabled && it.kind == kind }.mapTo(hashSetOf()) { it.remoteId }
    }
    // Library and catalog IDs name the same resource across different playlist occurrences.
    resources.forEach { resource ->
        val blocked = ids.getValue(resource.kind)
        if (resource.remoteId in blocked) resource.catalogId?.let(blocked::add)
    }
    resources.forEach { resource ->
        val blocked = ids.getValue(resource.kind)
        if (resource.catalogId in blocked) blocked.add(resource.remoteId)
    }
    return ids
}

/** Filtering never changes the stored source snapshot; unblocking needs no new network request. */
internal fun OnlineLibraryAccountSnapshot.project(addPlaylistSongs: Boolean = false): OnlineLibraryProjection {
    if (!policy.enabled) return OnlineLibraryProjection(account, emptyList(), emptyList(), emptyList())
    val blocked = blockedIds()
    fun OnlineLibraryResource.matches(ids: Set<String>): Boolean = remoteId in ids || catalogId?.let { it in ids } == true
    fun OnlineLibraryResource.blocked(): Boolean = matches(blocked[kind].orEmpty()) ||
        (kind == OnlineResourceKind.Song || kind == OnlineResourceKind.Album) &&
        (artistId in blocked[OnlineResourceKind.Artist].orEmpty() || catalogArtistId in blocked[OnlineResourceKind.Artist].orEmpty() ||
            artistIds.any { it in blocked[OnlineResourceKind.Artist].orEmpty() } ||
            albumId in blocked[OnlineResourceKind.Album].orEmpty() || catalogAlbumId in blocked[OnlineResourceKind.Album].orEmpty())
    val candidates = resources.filter { it.state == OnlineResourceState.Present && !it.blocked() }
    val isQq = account.source == Source.QQ
    val qqCollectedAlbums = if (isQq) resources.asSequence().filter {
        it.kind == OnlineResourceKind.Album && it.state == OnlineResourceState.Present && it.favorite
    }.mapTo(hashSetOf()) { it.remoteId } else emptySet()
    val scope = if (hasCompleteMirror) OnlineSyncScope() else policy.scope
    val selected = scope.ids.toHashSet()
    val playlists = candidates.asSequence().filter { it.kind == OnlineResourceKind.Playlist }.filter {
        scope.type == OnlineSyncScopeType.All || scope.type == OnlineSyncScopeType.Playlists && it.matches(selected) ||
            scope.type == OnlineSyncScopeType.Favorites && it.favorite
    }.mapTo(hashSetOf()) { it.remoteId }
    val playlistSongs = occurrences.asSequence().filter { it.playlistId in playlists }.mapTo(hashSetOf()) { it.songId }
    val allPlaylistSongs = occurrences.mapTo(hashSetOf()) { it.songId }
    val unblockedPlaylists = candidates.asSequence().filter { it.kind == OnlineResourceKind.Playlist }.mapTo(hashSetOf()) { it.remoteId }
    val unblockedSongs = occurrences.asSequence().filter { it.playlistId in unblockedPlaylists }.mapTo(hashSetOf()) { it.songId }
    val selectedAlbums = candidates.asSequence().filter { it.kind == OnlineResourceKind.Album &&
        (scope.type == OnlineSyncScopeType.Albums && it.matches(selected) || scope.type == OnlineSyncScopeType.Favorites && it.favorite) }
        .flatMap { sequenceOf(it.remoteId, it.catalogId).filterNotNull() }.toHashSet()
    fun OnlineLibraryResource.independentMember(): Boolean = favorite || if (isQq) {
        // Older mirrors contain derived album cards and may retain rows whose playlist was removed.
        libraryMember && albumId in qqCollectedAlbums
    } else libraryMember || remoteId !in allPlaylistSongs
    val songs = candidates.filter { resource -> resource.kind == OnlineResourceKind.Song &&
        (resource.independentMember() || resource.remoteId in unblockedSongs) && when (scope.type) {
        OnlineSyncScopeType.All -> resource.independentMember() || resource.remoteId in playlistSongs
        OnlineSyncScopeType.Playlists -> resource.remoteId in playlistSongs
        OnlineSyncScopeType.Artists -> resource.artistId in selected || resource.catalogArtistId in selected || resource.artistIds.any { it in selected }
        OnlineSyncScopeType.Albums -> resource.albumId in selected || resource.catalogAlbumId in selected || resource.albumId in selectedAlbums
        OnlineSyncScopeType.Songs -> resource.matches(selected)
        OnlineSyncScopeType.Favorites -> resource.favorite || resource.remoteId in playlistSongs ||
            resource.albumId in selectedAlbums || resource.catalogAlbumId in selectedAlbums
    } }
    // Playlist relationships retain their songs without making those songs top-level library members.
    val librarySongs = if (addPlaylistSongs) songs else songs.filter { it.independentMember() }
    val artistIds = hashSetOf<String>()
    for (song in librarySongs) {
        if (isQq && !song.favorite) continue
        artistIds.addAll(song.artistIds)
        artistIds.add(song.artistId)
        artistIds.add(song.catalogArtistId)
    }
    val albumIds = librarySongs.flatMapTo(hashSetOf()) { listOf(it.albumId, it.catalogAlbumId) }
    val visible = candidates.filter { resource -> when (resource.kind) {
        OnlineResourceKind.Song -> false
        OnlineResourceKind.Playlist -> resource.remoteId in playlists
        OnlineResourceKind.Artist -> if (isQq) {
            // Older mirrors may also contain followed artists unrelated to any visible liked song.
            resource.matches(artistIds)
        } else {
            scope.type == OnlineSyncScopeType.All && (resource.libraryMember || resource.favorite) || resource.matches(artistIds) ||
                scope.type == OnlineSyncScopeType.Artists && resource.matches(selected) || scope.type == OnlineSyncScopeType.Favorites && resource.favorite
        }
        OnlineResourceKind.Album -> if (isQq) {
            resource.favorite && (scope.type == OnlineSyncScopeType.All || scope.type == OnlineSyncScopeType.Favorites ||
                scope.type == OnlineSyncScopeType.Albums && resource.matches(selected) || resource.matches(albumIds))
        } else scope.type == OnlineSyncScopeType.All && (resource.libraryMember || resource.favorite) || resource.matches(albumIds) ||
            scope.type == OnlineSyncScopeType.Albums && resource.matches(selected) || scope.type == OnlineSyncScopeType.Favorites && resource.favorite
    } } + librarySongs
    val songIds = songs.mapTo(hashSetOf()) { it.remoteId }
    val qqPlaylistOnly = if (isQq && addPlaylistSongs) librarySongs.asSequence()
        .filterNot { it.independentMember() }.mapTo(hashSetOf()) { it.remoteId } else emptySet()
    return OnlineLibraryProjection(account, visible, occurrences.filter { it.playlistId in playlists && it.songId in songIds },
        songs, qqPlaylistOnly)
}

internal fun OnlineLibraryResource.toTrack(account: OnlineAccountKey): Track? {
    if (kind != OnlineResourceKind.Song || state != OnlineResourceState.Present) return null
    val playableId = (if (account.source == Source.Apple) catalogId else catalogId ?: remoteId) ?: return null
    if (!validCatalogId(account.source, "song", playableId)) return null
    return Track(playableId, account.source, title, artist, album, artwork, durationMs,
        if (account.source == Source.Apple) catalogArtistId else artistId,
        if (account.source == Source.Apple) catalogAlbumId else albumId,
        albumArtist = albumArtist, discNumber = discNumber, trackNumber = trackNumber,
        contentRating = contentRating, albumContentRating = albumContentRating,
        country = country.normalizedAppleCountry() ?: account.storefront.normalizedAppleCountry(),
        providerAccountId = account.accountId.takeUnless { account.source == Source.Apple })
}

/** Expand library-ID and multi-artist rules before presenting catalog tracks to a writer. */
internal fun OnlineLibraryAccountSnapshot.writeBlocks(): List<OnlineLibraryBlockRule> {
    val enabled = blocks.filter { it.enabled }
    if (enabled.isEmpty()) return emptyList()
    val direct = blockedIds()
    val extra = ArrayList<OnlineLibraryBlockRule>()
    resources.asSequence().filter { it.kind == OnlineResourceKind.Song }.forEach { resource ->
        val blocked = resource.remoteId in direct[OnlineResourceKind.Song].orEmpty() ||
            resource.catalogId?.let { it in direct[OnlineResourceKind.Song].orEmpty() } == true ||
            resource.albumId in direct[OnlineResourceKind.Album].orEmpty() || resource.catalogAlbumId in direct[OnlineResourceKind.Album].orEmpty() ||
            resource.artistId in direct[OnlineResourceKind.Artist].orEmpty() || resource.catalogArtistId in direct[OnlineResourceKind.Artist].orEmpty() ||
            resource.artistIds.any { it in direct[OnlineResourceKind.Artist].orEmpty() }
        if (blocked) resource.toTrack(account)?.let { track ->
            extra += OnlineLibraryBlockRule(account, OnlineResourceKind.Song, track.id)
        }
    }
    return (enabled + extra).distinctBy { it.kind to it.remoteId }
}
