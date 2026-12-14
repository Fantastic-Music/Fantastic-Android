package io.github.kid141252010.fantastic.data

import java.io.IOException

/** Only fixed identifiers and numeric protocol status values may leave a library operation. */
internal enum class OnlineLibraryStage(val code: String) {
    Account("account"),
    CreatedPlaylists("qq_created_playlists"),
    FavoriteIdentity("qq_favorite_identity"),
    CollectedPlaylists("qq_collected_playlists"),
    Albums("qq_albums"),
    PlaylistSongs("qq_playlist_songs"),
    PlaylistMetadata("qq_playlist_metadata"),
    PlaylistPage("qq_playlist_page"),
    PlaylistPageTotal("qq_playlist_page_total"),
    LikedTotalChanged("qq_liked_total_changed"),
    OwnedTotalChanged("qq_owned_total_changed"),
    CollectedTotalChanged("qq_collected_total_changed"),
    PlaylistPageBounds("qq_playlist_page_bounds"),
    PlaylistPageSize("qq_playlist_page_size"),
    PlaylistPageProgress("qq_playlist_page_progress"),
    PlaylistPageEnd("qq_playlist_page_end"),
    PlaylistSong("qq_playlist_song"),
    PlaylistTrack("qq_playlist_track"),
    AlbumSongs("qq_album_songs"),
    Read("read"),
    Commit("commit"),
    Storage("storage"),
    WritePreflight("write_preflight"),
    Backup("write_backup"),
    Journal("write_journal"),
    CreatePlaylist("write_create_playlist"),
    ResolveTarget("write_target"),
    ResolveTracks("write_resolve_tracks"),
    WriteTracks("write_tracks"),
    VerifyTracks("write_verify"),
    WebWriteContract("write_web_weapi"),
    FavoritePlaylistWriteContract("write_favorite_playlist_weapi"),
    Refresh("write_refresh"),
    Merge("write_merge"),
    Recovery("write_recovery"),
}

internal enum class OnlineLibraryFailureReason(val code: String) {
    AccountChanged("account_changed"),
    Authentication("authentication"),
    SessionMissing("session_missing"),
    SessionInvalid("session_invalid"),
    IdentityMissing("identity_missing"),
    IdentityMalformed("identity_malformed"),
    IdentityMismatch("identity_mismatch"),
    VerificationRequired("verification_required"),
    Transport("transport"),
    Http("http"),
    Business("business"),
    Malformed("malformed"),
    Incomplete("incomplete"),
    Storage("storage"),
    Unexpected("unexpected"),
    PendingOperation("pending_operation"),
    NoPendingOperation("no_pending_operation"),
    LocalNotReady("local_not_ready"),
    SyncRequired("sync_required"),
    BackupInvalid("backup_invalid"),
    TargetRejected("target_rejected"),
    InvalidInput("invalid_input"),
}

/** Never retain an upstream exception: its message/cause may contain account data or a URL. */
internal class OnlineLibraryException(
    val stage: OnlineLibraryStage,
    val reason: OnlineLibraryFailureReason,
    val numericCode: Long? = null,
    val createdPlaylistId: String? = null,
) : IOException("${stage.code}:${reason.code}${numericCode?.takeIf {
    reason == OnlineLibraryFailureReason.Http || reason == OnlineLibraryFailureReason.Business ||
        reason == OnlineLibraryFailureReason.VerificationRequired
}?.let { ":$it" }.orEmpty()}") {
    val diagnostic: String get() = message!!
}

internal fun onlineLibraryDiagnostic(error: Exception, stage: OnlineLibraryStage = OnlineLibraryStage.Read): String =
    (error as? OnlineLibraryException)?.diagnostic
        ?: OnlineLibraryException(stage, OnlineLibraryFailureReason.Unexpected).diagnostic

/** Ignore legacy exception class names; never render unvalidated persisted error text. */
internal fun savedOnlineLibraryDiagnostic(value: String?): String? {
    if (value == null || value.length > 64) return null
    val fields = value.split(':')
    if (fields.size !in 2..3 || OnlineLibraryStage.entries.none { it.code == fields[0] } ||
        OnlineLibraryFailureReason.entries.none { it.code == fields[1] }) return null
    if (fields.size == 3 && (fields[1] !in listOf("http", "business", "verification_required") ||
        fields[2].toLongOrNull() == null)) return null
    return value
}

internal fun savedOnlineWriteDiagnostics(values: Iterable<String>): List<String> =
    values.asSequence().mapNotNull(::savedOnlineLibraryDiagnostic).distinct().take(4).toList()
