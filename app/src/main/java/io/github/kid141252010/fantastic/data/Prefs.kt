package io.github.kid141252010.fantastic.data

import android.content.Context
import androidx.core.content.edit
import androidx.annotation.StringRes
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.fonts.FontPreferences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class QualityOption(val id: String, @StringRes val labelRes: Int) {
    val label: String get() = AppText.get(labelRes)
}

internal enum class PlaybackCacheLimit(val id: String, @StringRes val labelRes: Int, val bytes: Long) {
    Mb200("200mb", R.string.settings_cache_200mb, 200_000_000L),
    Mb500("500mb", R.string.settings_cache_500mb, 500_000_000L),
    Gb1("1gb", R.string.settings_cache_1gb, 1_000_000_000L),
    Gb5("5gb", R.string.settings_cache_5gb, 5_000_000_000L);

    val label: String get() = AppText.get(labelRes)
}

/** Zero preserves each existing text style; nonzero values are exact user-selected weights. */
internal data class FontWeights(val body: Int = 0, val title: Int = 0, val lyrics: Int = 0) {
    init {
        require(valid(body) && valid(title) && valid(lyrics))
    }

    companion object {
        const val MIN = 100
        const val MAX = 900
        private fun valid(weight: Int) = weight == 0 || weight in MIN..MAX
    }
}

internal data class LyricBlurOptions(val enabled: Boolean = true, val radiusOffsetPx: Int = 0) {
    companion object {
        const val MIN_OFFSET = -10
        const val MAX_OFFSET = 10
    }
}

internal data class LyricLayoutOptions(val minimumFillPercent: Int = DEFAULT_FILL_PERCENT) {
    val minimumFillFraction: Float get() = minimumFillPercent / 100f

    companion object {
        const val MIN_FILL_PERCENT = 30
        const val MAX_FILL_PERCENT = 100
        const val FILL_STEP_PERCENT = 5
        const val DEFAULT_FILL_PERCENT = 55
        val DEFAULT = LyricLayoutOptions()
    }
}

internal data class FantasticServerConfig(val baseUrl: String, val generation: Long)

/** 简单的键值设置。服务器地址指向用户自己部署的 Fantastic。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("fantastic", Context.MODE_PRIVATE)
    private val _serverState = MutableStateFlow(FantasticServerConfig(
        sp.getString("baseUrl", DEFAULT_BASE_URL)!!.trim().trimEnd('/'), 0L))
    internal val serverState: StateFlow<FantasticServerConfig> = _serverState.asStateFlow()
    private val _storefrontState = MutableStateFlow(sp.getString("storefront", DEFAULT_STOREFRONT)!!)
    val storefrontState: StateFlow<String> = _storefrontState.asStateFlow()
    private val _addPlaylistSongsState = MutableStateFlow(sp.getBoolean("addPlaylistSongs", false))
    internal val addPlaylistSongsState: StateFlow<Boolean> = _addPlaylistSongsState.asStateFlow()
    internal var addPlaylistSongs: Boolean
        get() = _addPlaylistSongsState.value
        set(value) {
            sp.edit { putBoolean("addPlaylistSongs", value) }
            _addPlaylistSongsState.value = value
        }

    private val _appleSearchRegionOverrideState = MutableStateFlow(
        sp.getString("appleSearchRegionOverride", null).normalizedAppleCountry())
    internal val appleSearchRegionOverrideState: StateFlow<String?> = _appleSearchRegionOverrideState.asStateFlow()
    private val _fontWeightsState = MutableStateFlow(FontWeights(
        body = savedFontWeight("bodyFontWeight"),
        title = savedFontWeight("titleFontWeight"),
        lyrics = savedFontWeight("lyricsFontWeight"),
    ))
    internal val fontWeightsState: StateFlow<FontWeights> = _fontWeightsState.asStateFlow()
    private val _fontPreferencesState = MutableStateFlow(try {
        Json.decodeFromString<FontPreferences>(sp.getString("downloadedPingFang", "{}")!!)
    } catch (_: IllegalArgumentException) {
        FontPreferences()
    })
    internal val fontPreferencesState: StateFlow<FontPreferences> = _fontPreferencesState.asStateFlow()
    private val _lyricBlurState = MutableStateFlow(LyricBlurOptions(
        enabled = sp.getBoolean("lyricBlurEnabled", true),
        radiusOffsetPx = sp.getInt("lyricBlurRadiusOffsetPx", 0)
            .coerceIn(LyricBlurOptions.MIN_OFFSET, LyricBlurOptions.MAX_OFFSET),
    ))
    internal val lyricBlurState: StateFlow<LyricBlurOptions> = _lyricBlurState.asStateFlow()
    private val _lyricTailAccelerationState = MutableStateFlow(sp.getBoolean("lyricTailAccelerationEnabled", true))
    internal val lyricTailAccelerationState = _lyricTailAccelerationState.asStateFlow()
    private val _lyricHdrState = MutableStateFlow(sp.getBoolean("lyricHdrEnabled", false))
    internal val lyricHdrState = _lyricHdrState.asStateFlow()
    private val _lyricLayoutState = MutableStateFlow(LyricLayoutOptions(
        minimumFillPercent = sp.getInt("lyricMinimumFillPercent", LyricLayoutOptions.DEFAULT_FILL_PERCENT)
            .coerceIn(LyricLayoutOptions.MIN_FILL_PERCENT, LyricLayoutOptions.MAX_FILL_PERCENT),
    ))
    internal val lyricLayoutState: StateFlow<LyricLayoutOptions> = _lyricLayoutState.asStateFlow()
    internal var lyricPhraseDictionaryEnabled: Boolean
        get() = sp.getBoolean("lyricPhraseDictionaryEnabled", false)
        set(value) = sp.edit { putBoolean("lyricPhraseDictionaryEnabled", value) }

    internal var lyricPhraseDictionaryVersion: Int
        get() = sp.getInt("lyricPhraseDictionaryVersion", 0)
        set(value) = sp.edit { putInt("lyricPhraseDictionaryVersion", value) }

    internal var lyricPhraseDictionaryUpdatedAt: Long
        get() = sp.getLong("lyricPhraseDictionaryUpdatedAt", 0L)
        set(value) = sp.edit { putLong("lyricPhraseDictionaryUpdatedAt", value) }


    private fun savedFontWeight(key: String): Int =
        sp.getInt(key, 0).takeIf { it in FontWeights.MIN..FontWeights.MAX } ?: 0

    internal var fontWeights: FontWeights
        get() = _fontWeightsState.value
        set(value) {
            if (value == _fontWeightsState.value) return
            sp.edit {
                putInt("bodyFontWeight", value.body)
                putInt("titleFontWeight", value.title)
                putInt("lyricsFontWeight", value.lyrics)
            }
            _fontWeightsState.value = value
        }
    internal var fontPreferences: FontPreferences
        get() = _fontPreferencesState.value
        set(value) {
            if (value == _fontPreferencesState.value) return
            sp.edit { putString("downloadedPingFang", Json.encodeToString(value)) }
            _fontPreferencesState.value = value
        }

    internal var lyricBlur: LyricBlurOptions
        get() = _lyricBlurState.value
        set(value) {
            val offset = value.radiusOffsetPx.coerceIn(LyricBlurOptions.MIN_OFFSET, LyricBlurOptions.MAX_OFFSET)
            val normalized = if (offset == value.radiusOffsetPx) value else value.copy(radiusOffsetPx = offset)
            if (normalized == _lyricBlurState.value) return
            sp.edit {
                putBoolean("lyricBlurEnabled", normalized.enabled)
                putInt("lyricBlurRadiusOffsetPx", normalized.radiusOffsetPx)
            }
            _lyricBlurState.value = normalized
        }

    internal var lyricTailAccelerationEnabled: Boolean
        get() = _lyricTailAccelerationState.value
        set(value) {
            if (value == _lyricTailAccelerationState.value) return
            sp.edit { putBoolean("lyricTailAccelerationEnabled", value) }
            _lyricTailAccelerationState.value = value
        }

    internal var lyricHdrEnabled: Boolean
        get() = _lyricHdrState.value
        set(value) {
            if (value == _lyricHdrState.value) return
            sp.edit { putBoolean("lyricHdrEnabled", value) }
            _lyricHdrState.value = value
        }

    internal var lyricLayout: LyricLayoutOptions
        get() = _lyricLayoutState.value
        set(value) {
            val percent = value.minimumFillPercent.coerceIn(LyricLayoutOptions.MIN_FILL_PERCENT, LyricLayoutOptions.MAX_FILL_PERCENT)
            val normalized = if (percent == value.minimumFillPercent) value else value.copy(minimumFillPercent = percent)
            if (normalized == _lyricLayoutState.value) return
            sp.edit { putInt("lyricMinimumFillPercent", normalized.minimumFillPercent) }
            _lyricLayoutState.value = normalized
        }

    var baseUrl: String
        get() = _serverState.value.baseUrl
        set(value) = synchronized(_serverState) {
            val normalized = value.trim().trimEnd('/')
            val previous = _serverState.value
            if (normalized != previous.baseUrl) {
                sp.edit { putString("baseUrl", normalized) }
                _serverState.value = FantasticServerConfig(normalized, previous.generation + 1L)
            }
        }

    /** Existing browse/playback region; search has a separate account-following preference. */
    var storefront: String
        get() = _storefrontState.value
        set(value) {
            val normalized = value.trim().lowercase()
            sp.edit { putString("storefront", normalized) }
            _storefrontState.value = normalized
        }

    /** Null follows the signed-in account; only an explicit region choice overrides search. */
    internal var appleSearchRegionOverride: String?
        get() = _appleSearchRegionOverrideState.value
        set(value) {
            val country = value.normalizedAppleCountry()
            sp.edit {
                if (country == null) remove("appleSearchRegionOverride")
                else putString("appleSearchRegionOverride", country)
            }
            _appleSearchRegionOverrideState.value = country
        }

    /** QQ 音乐首选音质，对应 /qq/song/:mid/play?quality=。 */
    var qqQuality: String
        get() = sp.getString("qqQuality", null)?.takeIf { it in QQ_QUALITY_IDS } ?: "SQ"
        set(value) = sp.edit { putString("qqQuality", value) }

    var neteaseQuality: String
        get() = sp.getString("neteaseQuality", null)?.takeIf { it in NETEASE_QUALITY_IDS } ?: "hires"
        set(value) = sp.edit { putString("neteaseQuality", value) }

    var appleQuality: String
        get() = sp.getString("appleQuality", "alac")!!.takeIf { q -> APPLE_QUALITIES.any { it.id == q } } ?: "alac"
        set(value) = sp.edit { putString("appleQuality", value) }
    var appleWifiQuality: String
        get() = sp.getString("appleWifiQuality", "hires")!!.takeIf { it in APPLE_PLAYBACK_QUALITIES_IDS } ?: "hires"
        set(value) = sp.edit { putString("appleWifiQuality", value) }

    var appleCellularQuality: String
        get() = sp.getString("appleCellularQuality", "high")!!.takeIf { it in APPLE_PLAYBACK_QUALITIES_IDS } ?: "high"
        set(value) = sp.edit { putString("appleCellularQuality", value) }

    var appleSpatial: String
        get() = sp.getString("appleSpatial", "auto")!!.takeIf { it in APPLE_SPATIALS_IDS } ?: "auto"
        set(value) = sp.edit { putString("appleSpatial", value) }

    var appleTransition: String
        get() = sp.getString("appleTransition", "off")!!.takeIf { it in APPLE_TRANSITIONS_IDS } ?: "off"
        set(value) = sp.edit { putString("appleTransition", value) }

    var appleCrossfade: Int
        get() = sp.getInt("appleCrossfade", 6).coerceIn(1, 12)
        set(value) = sp.edit { putInt("appleCrossfade", value.coerceIn(1, 12)) }

    internal var playbackCacheLimit: PlaybackCacheLimit
        get() {
            val id = sp.getString("playbackCacheLimit", null)
            return PlaybackCacheLimit.entries.firstOrNull { it.id == id } ?: PlaybackCacheLimit.Mb500
        }
        set(value) = sp.edit { putString("playbackCacheLimit", value.id) }

    internal var lastPlayerPane: String?
        get() = sp.getString("lastPlayerPane", null) ?: when (sp.getString("playerPage", null)) {
            "cover" -> "Cover"
            "lyrics" -> "Lyrics"
            "queue" -> "Queue"
            else -> null
        }
        set(value) = sp.edit { putString("lastPlayerPane", value) }

    internal var lyricTranslation: Boolean
        get() = sp.getBoolean("lyricTranslation", true)
        set(value) = sp.edit { putBoolean("lyricTranslation", value) }

    internal var lyricPronunciation: Boolean
        get() = sp.getBoolean("lyricPronunciation", false)
        set(value) = sp.edit { putBoolean("lyricPronunciation", value) }

    internal var lyricAgentNames: Boolean
        get() = sp.getBoolean("lyricAgentNames", true)
        set(value) = sp.edit { putBoolean("lyricAgentNames", value) }

    internal var lyricRejectPinyin: Boolean
        get() = sp.getBoolean("lyricRejectPinyin", false)
        set(value) = sp.edit { putBoolean("lyricRejectPinyin", value) }

    internal var librarySongsNewestFirst: Boolean
        get() = sp.getBoolean("librarySongsNewestFirst", false)
        set(value) = sp.edit { putBoolean("librarySongsNewestFirst", value) }

    internal var libraryAlbumsNewestFirst: Boolean
        get() = sp.getBoolean("libraryAlbumsNewestFirst", false)
        set(value) = sp.edit { putBoolean("libraryAlbumsNewestFirst", value) }

    internal var libraryArtistsNewestFirst: Boolean
        get() = sp.getBoolean("libraryArtistsNewestFirst", false)
        set(value) = sp.edit { putBoolean("libraryArtistsNewestFirst", value) }

    internal var showLibrarySources: Boolean
        get() = sp.getBoolean("showLibrarySources", true)
        set(value) = sp.edit { putBoolean("showLibrarySources", value) }

    internal var appleLyricsScript: String
        get() = sp.getString("appleLyricsScript", null)?.takeIf(::isValidAppleLyricsTag)
            ?: AppleLyricsOptions.DEFAULT.script
        set(value) = sp.edit {
            remove("appleLyricsLanguage")
            putString("appleLyricsScript", value)
        }


    companion object {
        const val DEFAULT_BASE_URL = "https://music.1412520.xyz"
        const val DEFAULT_STOREFRONT = "ca"

        val QQ_QUALITIES = listOf(
            QualityOption("RS", R.string.quality_hires_flac), QualityOption("SQ", R.string.quality_lossless_flac),
            QualityOption("HQ", R.string.quality_mp3_320), QualityOption("AAC192", R.string.quality_aac_192), QualityOption("WEB", R.string.quality_aac_96), QualityOption("AAC48", R.string.quality_aac_48),
            QualityOption("OGG192", R.string.quality_vorbis_192), QualityOption("OGG96", R.string.quality_vorbis_96), QualityOption("MP3128", R.string.quality_mp3_128),
        )
        val NETEASE_QUALITIES = listOf(
            QualityOption("hires", R.string.quality_hires_flac), QualityOption("lossless", R.string.quality_lossless_flac),
            QualityOption("exhigh", R.string.quality_mp3_320), QualityOption("higher", R.string.quality_mp3_192), QualityOption("standard", R.string.quality_mp3_128),
        )
        val APPLE_PLAYBACK_QUALITIES = listOf(
            QualityOption("efficient", R.string.quality_efficient),
            QualityOption("high", R.string.quality_high),
            QualityOption("lossless", R.string.quality_lossless_alac),
            QualityOption("hires", R.string.quality_hires_alac),
        )
        val APPLE_SPATIALS = listOf(QualityOption("auto", R.string.quality_spatial_auto), QualityOption("always", R.string.quality_spatial_always), QualityOption("off", R.string.quality_spatial_off))
        val APPLE_TRANSITIONS = listOf(QualityOption("off", R.string.quality_transition_off), QualityOption("automix", R.string.quality_transition_automix), QualityOption("crossfade", R.string.quality_transition_crossfade))

        private val QQ_QUALITY_IDS = QQ_QUALITIES.mapTo(hashSetOf()) { it.id }
        internal val NETEASE_QUALITY_IDS = NETEASE_QUALITIES.mapTo(hashSetOf()) { it.id }
        private val APPLE_PLAYBACK_QUALITIES_IDS = APPLE_PLAYBACK_QUALITIES.mapTo(hashSetOf()) { it.id }
        private val APPLE_SPATIALS_IDS = APPLE_SPATIALS.mapTo(hashSetOf()) { it.id }
        private val APPLE_TRANSITIONS_IDS = APPLE_TRANSITIONS.mapTo(hashSetOf()) { it.id }
        val APPLE_QUALITIES = listOf(
            QualityOption("alac", R.string.quality_download_alac), QualityOption("atmos", R.string.quality_download_atmos),
            QualityOption("aac", R.string.quality_aac_256), QualityOption("aac-128", R.string.quality_aac_128), QualityOption("aac-he", R.string.quality_heaac),
            QualityOption("aac-lc", R.string.quality_aac_lc),
            QualityOption("aac-binaural", R.string.quality_aac_binaural), QualityOption("aac-binaural-128", R.string.quality_aac_binaural128), QualityOption("he-binaural", R.string.quality_he_binaural),
            QualityOption("aac-downmix", R.string.quality_aac_downmix), QualityOption("aac-downmix-128", R.string.quality_aac_downmix128), QualityOption("he-downmix", R.string.quality_he_downmix),
        )
    }
}
