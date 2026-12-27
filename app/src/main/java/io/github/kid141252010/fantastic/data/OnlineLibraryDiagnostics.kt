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

internal enum class QqCodeLayer(val code: String) { Root("root"), Request("req"), Data("data"), Subcode("sub") }

/** Only the position in this sync, never the album title, account or response body. */
internal data class QqAlbumPageDiagnostic(val number: Int, val offset: Int, val layer: QqCodeLayer?) {
    val suffix: String get() = "@$number+$offset" + (layer?.let { "/${it.code}" } ?: "")
}

/** Never retain an upstream exception: its message/cause may contain account data or a URL. */
internal class OnlineLibraryException(
    val stage: OnlineLibraryStage,
    val reason: OnlineLibraryFailureReason,
    val numericCode: Long? = null,
    val createdPlaylistId: String? = null,
    albumPage: QqAlbumPageDiagnostic? = null,
) : IOException("${stage.code}:${reason.code}${numericCode?.takeIf {
    reason == OnlineLibraryFailureReason.Http || reason == OnlineLibraryFailureReason.Business ||
        reason == OnlineLibraryFailureReason.VerificationRequired
}?.let { ":$it" }.orEmpty()}${albumPage?.suffix.orEmpty()}") {
    val diagnostic: String get() = message!!
}

internal fun onlineLibraryDiagnostic(error: Exception, stage: OnlineLibraryStage = OnlineLibraryStage.Read): String =
    (error as? OnlineLibraryException)?.diagnostic
        ?: OnlineLibraryException(stage, OnlineLibraryFailureReason.Unexpected).diagnostic

/** Ignore legacy exception class names; never render unvalidated persisted error text. */
internal fun savedOnlineLibraryDiagnostic(value: String?): String? {
    if (value == null || value.length > 64) return null
    val position = value.indexOf('@')
    val fields = (if (position < 0) value else value.substring(0, position)).split(':')
    if (fields.size !in 2..3 || OnlineLibraryStage.entries.none { it.code == fields[0] } ||
        OnlineLibraryFailureReason.entries.none { it.code == fields[1] }) return null
    if (fields.size == 3 && (fields[1] !in listOf("http", "business", "verification_required") ||
        fields[2].toLongOrNull() == null)) return null
    if (position >= 0) {
        if (fields[0] != OnlineLibraryStage.AlbumSongs.code) return null
        val suffix = value.substring(position + 1)
        val number = suffix.substringBefore('+').toIntOrNull() ?: return null
        val offset = suffix.substringAfter('+').substringBefore('/').toIntOrNull() ?: return null
        if (number !in 1..100_000 || offset !in 0 until 100_000) return null
        val layer = if (fields[1] == OnlineLibraryFailureReason.Business.code) {
            if (fields.size != 3) return null
            QqCodeLayer.entries.firstOrNull { it.code == suffix.substringAfter('/') } ?: return null
        } else null
        if (value.substring(position) != QqAlbumPageDiagnostic(number, offset, layer).suffix) return null
    }
    return value
}

internal fun savedOnlineWriteDiagnostics(values: Iterable<String>): List<String> =
    values.asSequence().mapNotNull(::savedOnlineLibraryDiagnostic).distinct().take(4).toList()
