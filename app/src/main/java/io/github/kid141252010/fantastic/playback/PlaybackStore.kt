package io.github.kid141252010.fantastic.playback

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.Player
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.ProviderAccountStore
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.musicProvider
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class QueuedSong(
    val uid: Int,
    val track: Track,
    val quality: String? = null,
    val offlineDownloadFileId: String? = null,
)

@Serializable
internal data class PlaybackSnapshot(
    val songs: List<QueuedSong> = emptyList(),
    val order: List<Int> = emptyList(),
    val current: Int? = null,
    val shuffle: Boolean = false,
    val repeat: Int = Player.REPEAT_MODE_OFF,
    val queueSectionStartIndex: Int = -1,
    val queueSectionEndIndex: Int = -1,
)
/** Queue edits and transport checkpoints are independent, so a position update never encodes a playlist. */
internal class PlaybackStore(context: Context, private val settings: Prefs, private val accounts: ProviderAccountStore) {
    private val prefs = context.getSharedPreferences("fantastic-playback", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): PlaybackSnapshot {
        val saved = runCatching {
            json.decodeFromString<PlaybackSnapshot>(prefs.getString("queue", null).orEmpty())
        }.getOrDefault(PlaybackSnapshot())
        // Modes outlive queue snapshots, including session-only and invalidated queues.
        val modes = PlaybackSnapshot(shuffle = prefs.getBoolean("shuffle", saved.shuffle),
            repeat = prefs.getInt("repeat", saved.repeat)
                .takeIf { it in Player.REPEAT_MODE_OFF..Player.REPEAT_MODE_ALL } ?: Player.REPEAT_MODE_OFF)
        if (!prefs.contains("shuffle") || !prefs.contains("repeat")) {
            prefs.edit().putBoolean("shuffle", modes.shuffle).putInt("repeat", modes.repeat).apply()
        }
        if (prefs.getString("server", null) != settings.baseUrl && saved.songs.any { it.offlineDownloadFileId == null }) return modes
        if (prefs.getString("storefront", null) != settings.storefront && saved.songs.any {
                it.offlineDownloadFileId == null && it.track.source == Source.Apple && it.track.country.normalizedAppleCountry() == null
            }) return modes
        val ids = saved.songs.mapTo(hashSetOf()) { it.uid }
        val selected = prefs.getInt("positionUid", -1).takeIf { it in ids } ?: saved.current
        if (saved.songs.size != ids.size || saved.order.size != ids.size || saved.order.toSet() != ids || selected == null || selected !in ids) {
            return modes
        }
        val selectedIndex = saved.order.indexOf(selected)
        val sectionStart = prefs.getInt("sectionStart", saved.queueSectionStartIndex)
        val sectionEnd = prefs.getInt("sectionEnd", saved.queueSectionEndIndex)
        val section = if (sectionStart in saved.order.indices && sectionEnd in sectionStart..saved.order.lastIndex) {
            QueueSectionWindow(sectionStart, sectionEnd).apply {
                if (!prefs.contains("sectionStart") && selected != saved.current) {
                    onPlayingIndexChanged(saved.current?.let(saved.order::indexOf) ?: -1, selectedIndex)
                }
            }
        } else QueueSectionWindow()
        val snapshot = saved.copy(
            current = selected,
            shuffle = modes.shuffle,
            repeat = modes.repeat,
            queueSectionStartIndex = section.startIndex,
            queueSectionEndIndex = section.endIndex,
        )
        val signedIn = accounts.summaries.value
        val stale = saved.songs.mapNotNullTo(hashSetOf()) { song ->
            val owner = song.track.providerAccountId
            song.uid.takeIf {
                song.offlineDownloadFileId == null && owner != null &&
                    song.track.source.musicProvider?.let(signedIn::get)?.accountId != owner
            }
        }
        if (stale.isEmpty()) return snapshot

        val order = ArrayList<Int>(snapshot.order.size - stale.size)
        var nextIndex = 0
        for ((index, uid) in snapshot.order.withIndex()) {
            if (uid in stale) section.onItemRemoved(order.size)
            else {
                if (index < selectedIndex) nextIndex++
                order.add(uid)
            }
        }
        val current = if (selected !in stale) selected else {
            val replacementIndex = nextIndex.coerceAtMost(order.lastIndex)
            if (section.contains(replacementIndex)) section.onPlayingIndexChanged(-1, replacementIndex)
            order.getOrNull(replacementIndex)
        }
        return snapshot.copy(
            songs = snapshot.songs.filterNot { it.uid in stale }, order = order, current = current,
            queueSectionStartIndex = section.startIndex, queueSectionEndIndex = section.endIndex,
        ).also { save(it, position(current)) }
    }

    fun position(uid: Int?): Long = if (uid != null && prefs.getInt("positionUid", -1) == uid)
        prefs.getLong("position", 0).coerceAtLeast(0) else 0

    fun save(snapshot: PlaybackSnapshot, position: Long) {
        prefs.edit().putBoolean("shuffle", snapshot.shuffle).putInt("repeat", snapshot.repeat)
            .putString("server", settings.baseUrl).putString("storefront", settings.storefront)
            .putString("queue", json.encodeToString(PlaybackSnapshot.serializer(), snapshot))
            .putCheckpoint(snapshot.current ?: -1, position, snapshot.queueSectionStartIndex, snapshot.queueSectionEndIndex)
            .apply()
    }

    fun checkpoint(uid: Int, position: Long, section: QueueSectionWindow) {
        prefs.edit().putCheckpoint(uid, position, section.startIndex, section.endIndex).apply()
    }

    private fun SharedPreferences.Editor.putCheckpoint(uid: Int, position: Long, sectionStart: Int, sectionEnd: Int) =
        putInt("positionUid", uid).putLong("position", position.coerceAtLeast(0L))
            .putInt("sectionStart", sectionStart).putInt("sectionEnd", sectionEnd)
}
