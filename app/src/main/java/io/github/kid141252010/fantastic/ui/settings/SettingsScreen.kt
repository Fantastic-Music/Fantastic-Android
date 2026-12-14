package io.github.kid141252010.fantastic.ui.settings

import android.content.Intent
import android.app.Activity
import android.os.Build
import androidx.compose.ui.platform.LocalContext
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.QualityOption
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.localization.AppLanguage
import io.github.kid141252010.fantastic.localization.AppLanguages
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.NeteaseCapabilities
import io.github.kid141252010.fantastic.data.FontWeights
import io.github.kid141252010.fantastic.data.LyricBlurOptions
import io.github.kid141252010.fantastic.data.LyricLayoutOptions
import io.github.kid141252010.fantastic.data.PlaybackCacheLimit
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.data.isValidAppleLyricsTag
import io.github.kid141252010.fantastic.lyrics.LyricsController
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3PreferenceRow
import io.github.kid141252010.fantastic.ui.Md3SectionHeader
import io.github.kid141252010.fantastic.ui.ProviderAccountsSection
import io.github.kid141252010.fantastic.ui.AppleRuntimeSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    app: FantasticApp,
    lyrics: LyricsController,
    showLibrarySources: Boolean,
    onShowLibrarySourcesChange: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val prefs = app.prefs
    val context = LocalContext.current
    val activity = context as Activity
    val selectedLanguage = AppLanguages.selected(context)
    val diag by lyrics.diag.collectAsStateWithLifecycle()
    val motionDiag by app.apple.motionDiagnostics.report.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    var diagnosticsFilter by remember { mutableStateOf(PlaybackDebugDiagnostics.Filter.All) }
    val scope = rememberCoroutineScope()
    var baseUrl by remember { mutableStateOf(prefs.baseUrl) }
    val fontWeights by prefs.fontWeightsState.collectAsStateWithLifecycle()
    val fonts by app.fonts.state.collectAsStateWithLifecycle()
    val lyricBlur by prefs.lyricBlurState.collectAsStateWithLifecycle()
    val lyricTailAcceleration by prefs.lyricTailAccelerationState.collectAsStateWithLifecycle()
    val lyricHdr by prefs.lyricHdrState.collectAsStateWithLifecycle()
    val lyricLayout by prefs.lyricLayoutState.collectAsStateWithLifecycle()
    val addPlaylistSongs by prefs.addPlaylistSongsState.collectAsStateWithLifecycle()
    var rejectPinyin by remember { mutableStateOf(prefs.lyricRejectPinyin) }
    val phraseDictionary by app.lyricPhraseDictionary.state.collectAsStateWithLifecycle()
    val lyricBlurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    var qqQuality by remember { mutableStateOf(prefs.qqQuality) }
    var neteaseQuality by remember { mutableStateOf(prefs.neteaseQuality) }
    var appleDownloadQuality by remember { mutableStateOf(prefs.appleQuality) }
    var appleWifiQuality by remember { mutableStateOf(prefs.appleWifiQuality) }
    var appleCellularQuality by remember { mutableStateOf(prefs.appleCellularQuality) }
    var appleSpatial by remember { mutableStateOf(prefs.appleSpatial) }
    var appleTransition by remember { mutableStateOf(prefs.appleTransition) }
    var appleCrossfade by remember { mutableStateOf(prefs.appleCrossfade) }
    var playbackCacheLimit by remember { mutableStateOf(prefs.playbackCacheLimit) }
    val defaultLyricsOptions = AppleLyricsOptions.DEFAULT
    var appleLyricsScript by remember { mutableStateOf(prefs.appleLyricsScript) }
    var lyricsScriptError by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var wrapperStatus by remember { mutableStateOf<SourceStatus.Wrapper?>(null) }
    var wrapperError by remember { mutableStateOf<String?>(null) }
    var checkedAddress by remember { mutableStateOf<String?>(null) }
    var neteaseCapabilities by remember { mutableStateOf<NeteaseCapabilities?>(null) }
    var neteaseError by remember { mutableStateOf<String?>(null) }
    var choicePanel by rememberSaveable { mutableStateOf<SettingsChoicePanel?>(null) }
    var settingsSection by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
    var phraseDictionaryOpen by remember { mutableStateOf(false) }
    var fontManagement by rememberSaveable { mutableStateOf(false) }
    var serverRequestGeneration by remember { mutableStateOf(0) }
    val serverRequestBusy = checking


    fun checkServer() {
        if (serverRequestBusy) return
        val normalized = SourceStatus.normalizeBaseUrl(baseUrl)
        if (normalized == null) {
            saveError = AppText.get(R.string.settings_server_invalid)
            return
        }
        val requestGeneration = ++serverRequestGeneration
        saveError = null
        wrapperStatus = null
        wrapperError = null
        neteaseCapabilities = null
        neteaseError = null
        checkedAddress = null
        checking = true
        scope.launch {
            try {
                val statusResult = sourceResult { SourceStatus.wrapper(app.api.client, normalized) }
                val status = statusResult.getOrNull()
                wrapperStatus = status
                if (status == null) {
                    wrapperError = statusResult.exceptionOrNull()?.message ?: AppText.get(R.string.settings_status_unreadable)
                    return@launch
                }
                if (!status.serverReachable || status.httpCode !in 200..299) {
                    wrapperError = AppText.get(R.string.settings_status_invalid)
                    return@launch
                }
                prefs.baseUrl = normalized
                checkedAddress = normalized
                try {
                    app.serverRegions.refresh(normalized, status)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (serverRequestGeneration == requestGeneration &&
                        SourceStatus.normalizeBaseUrl(prefs.baseUrl) == normalized) {
                        saveError = AppText.get(R.string.settings_regions_refresh_error, error.message ?: AppText.get(R.string.settings_unknown_error))
                    }
                }
                val capabilitiesResult = sourceResult { app.netease.capabilities(normalized) }
                if (serverRequestGeneration == requestGeneration &&
                    SourceStatus.normalizeBaseUrl(prefs.baseUrl) == normalized) {
                    capabilitiesResult.fold(
                        onSuccess = { neteaseCapabilities = it },
                        onFailure = { neteaseError = it.message ?: AppText.get(R.string.settings_capabilities_unreadable) },
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                saveError = error.message ?: AppText.get(R.string.settings_check_failed)
            } finally {
                checking = false
            }
        }
    }

    BackHandler(enabled = phraseDictionaryOpen) { phraseDictionaryOpen = false }
    if (phraseDictionaryOpen) {
        LyricPhraseDictionaryScreen(app, onBack = { phraseDictionaryOpen = false })
        return
    }

    val panel = choicePanel
    if (fontManagement) {
        FontManagementScreen(app, onBack = { fontManagement = false })
    } else if (panel == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { if (settingsSection == null) onClose() else settingsSection = null }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = AppText.get(if (settingsSection == null) R.string.settings_close else R.string.settings_back))
                        }
                    },
                    title = { Text(settingsSection?.title ?: AppText.get(R.string.settings_title)) },
                )
            },
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = innerPadding,
            ) {
                item {
                    if (settingsSection == null) {
                        SettingsSection.entries.forEach { destination ->
                            Md3PreferenceRow(
                                title = destination.title,
                                summary = destination.summary,
                                onClick = { settingsSection = destination },
                            )
                        }
                    }
                    if (settingsSection == SettingsSection.Application) {
                        Md3SectionHeader(AppText.get(R.string.settings_language))
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_language),
                            summary = AppLanguages.label(selectedLanguage),
                            onClick = { choicePanel = SettingsChoicePanel.Language },
                        )
                        Text(AppText.get(R.string.settings_language_summary),
                            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (settingsSection == SettingsSection.Server) {
                        Md3SectionHeader(AppText.get(R.string.settings_server))
                        AppleRuntimeSection(app)
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = {
                                baseUrl = it
                                saveError = if (SourceStatus.normalizeBaseUrl(it) == null) {
                                    AppText.get(R.string.settings_server_invalid)
                                } else null
                            },
                            label = { Text(AppText.get(R.string.settings_server_address)) },
                            singleLine = true,
                            enabled = !checking,
                            isError = saveError != null,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                            supportingText = if (baseUrl.trim().startsWith("http://", ignoreCase = true)) {
                                { Text(AppText.get(R.string.settings_http_warning)) }
                            } else null,
                        )

                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = ::checkServer, enabled = !serverRequestBusy) {
                                Text(if (checking) AppText.get(R.string.settings_checking) else AppText.get(R.string.settings_check_save))
                            }
                            if (checking) CircularProgressIndicator(Modifier.size(20.dp))
                            Spacer(Modifier.weight(1f))
                            Text(AppText.get(R.string.settings_credentials_notice), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        saveError?.let { StatusMessage(it, isError = true) }
                        checkedAddress?.let { StatusMessage(AppText.get(R.string.settings_saved_server, it)) }
                        wrapperStatus?.let { status ->
                            StatusMessage(AppText.get(R.string.settings_status_summary, AppText.get(if (status.serverReachable) R.string.settings_reachable else R.string.settings_status_unknown), status.httpCode, AppText.get(if (status.available) R.string.settings_available else R.string.settings_unavailable), status.message))
                        }
                        wrapperError?.let {
                            StatusMessage(AppText.get(R.string.settings_status_error, it), isError = true)
                        }
                        neteaseCapabilities?.let { capabilities ->
                            StatusMessage(
                                if (capabilities.enabled) AppText.get(R.string.settings_adapter_enabled, capabilities.qualities.joinToString { it.displayName.ifBlank { it.quality } }.ifEmpty { AppText.get(R.string.settings_server_not_reported) })
                                else AppText.get(R.string.settings_adapter_disabled),
                                isError = !capabilities.enabled,
                            )
                        }
                        neteaseError?.let {
                            StatusMessage(AppText.get(R.string.settings_capabilities_error, it), isError = true)
                        }

                        ProviderAccountsSection(app)
                    }
                    if (settingsSection == SettingsSection.Appearance) {
                        Md3SectionHeader(AppText.get(R.string.fonts_section))
                        Md3PreferenceRow(
                            title = AppText.get(R.string.fonts_title),
                            summary = fontSettingsSummary(fonts, context),
                            onClick = { fontManagement = true },
                        )
                        Md3SectionHeader(AppText.get(R.string.settings_font_weights))
                        FontWeightPreference(AppText.get(R.string.settings_body), fontWeights.body, 400) {
                            prefs.fontWeights = prefs.fontWeights.copy(body = it)
                        }
                        FontWeightPreference(AppText.get(R.string.settings_heading), fontWeights.title, 600) {
                            prefs.fontWeights = prefs.fontWeights.copy(title = it)
                        }
                        FontWeightPreference(AppText.get(R.string.settings_lyrics), fontWeights.lyrics, 700) {
                            prefs.fontWeights = prefs.fontWeights.copy(lyrics = it)
                        }
                        Text(
                            AppText.get(R.string.settings_weights_notice),
                            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                    }
                    if (settingsSection == SettingsSection.Library) {
                        Md3SectionHeader(AppText.get(R.string.settings_library))
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_show_sources),
                            summary = AppText.get(R.string.settings_sources_summary),
                            trailing = { Switch(checked = showLibrarySources, onCheckedChange = onShowLibrarySourcesChange) },
                        )
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_add_playlist_songs),
                            summary = AppText.get(R.string.settings_add_playlist_songs_summary),
                            trailing = { Switch(checked = addPlaylistSongs, onCheckedChange = { prefs.addPlaylistSongs = it }) },
                        )
                        OnlineLibrarySettingsSection(app)

                    }
                    if (settingsSection == SettingsSection.Playback) {
                        Md3SectionHeader(AppText.get(R.string.settings_playback))
                        QualityPreference(SettingsChoicePanel.QQ.title, Prefs.QQ_QUALITIES.firstOrNull { it.id == qqQuality }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.QQ
                        }
                        QualityPreference(SettingsChoicePanel.Netease.title, Prefs.NETEASE_QUALITIES.firstOrNull { it.id == neteaseQuality }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.Netease
                        }
                        QualityPreference(SettingsChoicePanel.AppleWifi.title, Prefs.APPLE_PLAYBACK_QUALITIES.firstOrNull { it.id == appleWifiQuality }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.AppleWifi
                        }
                        QualityPreference(SettingsChoicePanel.AppleCellular.title, Prefs.APPLE_PLAYBACK_QUALITIES.firstOrNull { it.id == appleCellularQuality }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.AppleCellular
                        }
                        QualityPreference(SettingsChoicePanel.Spatial.title, Prefs.APPLE_SPATIALS.firstOrNull { it.id == appleSpatial }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.Spatial
                        }
                        QualityPreference(SettingsChoicePanel.Transition.title, Prefs.APPLE_TRANSITIONS.firstOrNull { it.id == appleTransition }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.Transition
                        }
                        Md3PreferenceRow(
                            title = SettingsChoicePanel.PlaybackCache.title,
                            summary = playbackCacheLimit.label,
                            onClick = { choicePanel = SettingsChoicePanel.PlaybackCache },
                        )

                        Md3SectionHeader(AppText.get(R.string.settings_downloads))
                        QualityPreference(SettingsChoicePanel.AppleDownload.title, Prefs.APPLE_QUALITIES.firstOrNull { it.id == appleDownloadQuality }?.label.orEmpty()) {
                            choicePanel = SettingsChoicePanel.AppleDownload
                        }

                    }
                    if (settingsSection == SettingsSection.Appearance) {
                        Md3SectionHeader(AppText.get(R.string.settings_lyrics))
                        LyricLayoutPreference(lyricLayout.minimumFillPercent) {
                            prefs.lyricLayout = prefs.lyricLayout.copy(minimumFillPercent = it)
                        }
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyric_phrase_wrap),
                            summary = AppText.get(R.string.settings_lyric_phrase_wrap_summary),
                            trailing = {
                                Switch(
                                    checked = phraseDictionary.enabled,
                                    onCheckedChange = app.lyricPhraseDictionary::setEnabled,
                                )
                            },
                        )
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyric_phrase_dictionary),
                            summary = AppText.get(R.string.phrase_count, phraseDictionary.phrases.size),
                            onClick = { phraseDictionaryOpen = true },
                        )
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyric_tail_acceleration),
                            summary = AppText.get(R.string.settings_lyric_tail_acceleration_summary),
                            trailing = {
                                Switch(
                                    checked = lyricTailAcceleration,
                                    onCheckedChange = { prefs.lyricTailAccelerationEnabled = it },
                                )
                            },
                        )
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyric_blur),
                            summary = AppText.get(if (lyricBlurSupported) R.string.settings_lyric_blur_summary else R.string.settings_lyric_blur_android_requirement),
                            trailing = {
                                Switch(
                                    checked = lyricBlur.enabled,
                                    onCheckedChange = { prefs.lyricBlur = prefs.lyricBlur.copy(enabled = it) },
                                    enabled = lyricBlurSupported,
                                )
                            },
                        )
                        LyricBlurOffsetPreference(
                            value = lyricBlur.radiusOffsetPx,
                            enabled = lyricBlurSupported && lyricBlur.enabled,
                        ) {
                            prefs.lyricBlur = prefs.lyricBlur.copy(radiusOffsetPx = it)
                        }
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyric_reject_pinyin),
                            summary = AppText.get(R.string.settings_lyric_reject_pinyin_summary),
                            trailing = {
                                Switch(
                                    checked = rejectPinyin,
                                    onCheckedChange = {
                                        rejectPinyin = it
                                        prefs.lyricRejectPinyin = it
                                        lyrics.onPinyinFilterChanged()
                                    },
                                )
                            },
                        )
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyrics_language),
                            summary = AppText.get(R.string.settings_lyrics_language_follow_app, AppLanguages.effective(context).tag),
                        )
                        OutlinedTextField(
                            value = appleLyricsScript,
                            onValueChange = {
                                appleLyricsScript = it
                                val script = it.trim().ifEmpty { defaultLyricsOptions.script }
                                lyricsScriptError = !isValidAppleLyricsTag(script)
                                if (!lyricsScriptError) {
                                    if (script != prefs.appleLyricsScript) {
                                        prefs.appleLyricsScript = script
                                        lyrics.onAppleLyricsScriptChanged()
                                    }
                                }
                            },
                            label = { Text(AppText.get(R.string.settings_lyrics_script)) },
                            singleLine = true,
                            placeholder = { Text(defaultLyricsOptions.script) },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                            isError = lyricsScriptError,
                            supportingText = if (lyricsScriptError) {
                                { Text(AppText.get(R.string.settings_lyrics_tag_error, defaultLyricsOptions.script)) }
                            } else null,
                        )
                        val hdrSupported = Build.VERSION.SDK_INT >= 34 && activity.display?.isHdr == true
                        Md3PreferenceRow(
                            title = AppText.get(R.string.settings_lyric_hdr),
                            summary = AppText.get(if (hdrSupported) R.string.settings_lyric_hdr_summary
                                else R.string.settings_lyric_hdr_requirement),
                            trailing = {
                                Switch(
                                    checked = lyricHdr,
                                    onCheckedChange = { prefs.lyricHdrEnabled = it },
                                    enabled = hdrSupported || lyricHdr,
                                )
                            },
                        )
                    }
                    if (settingsSection == SettingsSection.Diagnostics) {
                        Md3SectionHeader(AppText.get(R.string.settings_diagnostics))
                        val details = when {
                            diag.isBlank() -> motionDiag
                            motionDiag.isBlank() -> diag
                            else -> "$diag\n$motionDiag"
                        }
                        val report = AppText.get(R.string.settings_version, BuildConfig.VERSION_NAME, BuildConfig.GIT_SHA) +
                            details.ifBlank { AppText.get(R.string.settings_no_playback) }
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).clickable {
                                clipboard.setText(AnnotatedString(report))
                            },
                        ) {
                            Text(AppText.get(R.string.settings_diagnostics_copy), Modifier.padding(16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Text(report, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    if (BuildConfig.DEBUG) {
                        OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(AppText.get(R.string.settings_playback_diagnostics), style = MaterialTheme.typography.titleSmall)
                                Text(AppText.get(R.string.settings_playback_diagnostics_hint),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    FilterChip(diagnosticsFilter == PlaybackDebugDiagnostics.Filter.All,
                                        onClick = { diagnosticsFilter = PlaybackDebugDiagnostics.Filter.All },
                                        label = { Text(AppText.get(R.string.settings_playback_filter_all)) })
                                    FilterChip(diagnosticsFilter == PlaybackDebugDiagnostics.Filter.Audio,
                                        onClick = { diagnosticsFilter = PlaybackDebugDiagnostics.Filter.Audio },
                                        label = { Text(AppText.get(R.string.settings_playback_filter_audio)) })
                                    FilterChip(diagnosticsFilter == PlaybackDebugDiagnostics.Filter.Web,
                                        onClick = { diagnosticsFilter = PlaybackDebugDiagnostics.Filter.Web },
                                        label = { Text(AppText.get(R.string.settings_playback_filter_web)) })
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { PlaybackDebugDiagnostics.clear() }) {
                                        Text(AppText.get(R.string.settings_playback_clear))
                                    }
                                    TextButton(onClick = {
                                        clipboard.setText(AnnotatedString(PlaybackDebugDiagnostics.export(diagnosticsFilter)))
                                    }) {
                                        Text(AppText.get(R.string.settings_playback_copy))
                                    }
                                    TextButton(onClick = {
                                        val report = PlaybackDebugDiagnostics.export(diagnosticsFilter)
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, AppText.get(R.string.settings_playback_diagnostics))
                                            putExtra(Intent.EXTRA_TEXT, report)
                                        }
                                        activity.startActivity(Intent.createChooser(send, AppText.get(R.string.settings_playback_share)))
                                    }) {
                                        Text(AppText.get(R.string.settings_playback_share))
                                    }
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(LocalBarsPadding.current.calculateBottomPadding())) }
            }
        }
    } else {
        val options: List<QualityOption> = when (panel) {
            SettingsChoicePanel.Language -> emptyList()
            SettingsChoicePanel.QQ -> Prefs.QQ_QUALITIES
            SettingsChoicePanel.Netease -> Prefs.NETEASE_QUALITIES
            SettingsChoicePanel.AppleWifi, SettingsChoicePanel.AppleCellular -> Prefs.APPLE_PLAYBACK_QUALITIES
            SettingsChoicePanel.AppleDownload -> Prefs.APPLE_QUALITIES
            SettingsChoicePanel.Spatial -> Prefs.APPLE_SPATIALS
            SettingsChoicePanel.Transition -> Prefs.APPLE_TRANSITIONS
            SettingsChoicePanel.PlaybackCache -> PlaybackCacheLimit.entries.map { QualityOption(it.id, it.labelRes) }
        }
        val selected = when (panel) {
            SettingsChoicePanel.Language -> selectedLanguage.tag
            SettingsChoicePanel.QQ -> qqQuality
            SettingsChoicePanel.Netease -> neteaseQuality
            SettingsChoicePanel.AppleWifi -> appleWifiQuality
            SettingsChoicePanel.AppleCellular -> appleCellularQuality
            SettingsChoicePanel.AppleDownload -> appleDownloadQuality
            SettingsChoicePanel.Spatial -> appleSpatial
            SettingsChoicePanel.Transition -> appleTransition
            SettingsChoicePanel.PlaybackCache -> playbackCacheLimit.id
        }
        val select: (String) -> Unit = { value ->
            when (panel) {
                SettingsChoicePanel.Language -> AppLanguages.select(activity, AppLanguage.entries.first { it.tag == value })
                SettingsChoicePanel.QQ -> {
                    qqQuality = value
                    prefs.qqQuality = value
                }
                SettingsChoicePanel.Netease -> {
                    neteaseQuality = value
                    prefs.neteaseQuality = value
                }
                SettingsChoicePanel.AppleWifi -> {
                    appleWifiQuality = value
                    prefs.appleWifiQuality = value
                }
                SettingsChoicePanel.AppleCellular -> {
                    appleCellularQuality = value
                    prefs.appleCellularQuality = value
                }
                SettingsChoicePanel.AppleDownload -> {
                    appleDownloadQuality = value
                    prefs.appleQuality = value
                }
                SettingsChoicePanel.Spatial -> {
                    appleSpatial = value
                    prefs.appleSpatial = value
                }
                SettingsChoicePanel.Transition -> {
                    appleTransition = value
                    prefs.appleTransition = value
                }
                SettingsChoicePanel.PlaybackCache -> {
                    val limit = PlaybackCacheLimit.entries.first { it.id == value }
                    app.playbackCache.setLimit(limit)
                    playbackCacheLimit = limit
                }
            }
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { choicePanel = null }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = AppText.get(R.string.settings_back))
                        }
                    },
                    title = { Text(panel.title) },
                )
            },
        ) { innerPadding ->
            LazyColumn(Modifier.fillMaxSize(), contentPadding = innerPadding) {
                item {
                    if (panel == SettingsChoicePanel.Language) {
                        AppLanguage.entries.forEach { language ->
                            Md3PreferenceRow(
                                title = AppLanguages.label(language),
                                onClick = { select(language.tag) },
                                trailing = { RadioButton(selected = selected == language.tag, onClick = null) },
                            )
                        }
                    }
                    options.forEach { option ->
                        val id = option.id
                        val label = option.label
                        Md3PreferenceRow(
                            title = label,
                            onClick = { select(id) },
                            trailing = { RadioButton(selected = selected == id, onClick = null) },
                        )
                    }
                    if (panel == SettingsChoicePanel.PlaybackCache) {
                        Text(
                            AppText.get(R.string.settings_cache_summary),
                            Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (panel == SettingsChoicePanel.Transition && appleTransition == "crossfade") {
                        OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(AppText.get(R.string.settings_crossfade_duration), style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    TextButton(onClick = {
                                        appleCrossfade = (appleCrossfade - 1).coerceAtLeast(1)
                                        prefs.appleCrossfade = appleCrossfade
                                    }, enabled = appleCrossfade > 1) { Text("−") }
                                    Text(AppText.quantity(R.plurals.settings_seconds, appleCrossfade, appleCrossfade))
                                    TextButton(onClick = {
                                        appleCrossfade = (appleCrossfade + 1).coerceAtMost(12)
                                        prefs.appleCrossfade = appleCrossfade
                                    }, enabled = appleCrossfade < 12) { Text("+") }
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(LocalBarsPadding.current.calculateBottomPadding())) }
            }
        }
    }
    BackHandler(enabled = !fontManagement && (choicePanel != null || settingsSection != null)) {
        if (choicePanel != null) choicePanel = null else settingsSection = null
    }
}

private suspend fun <T> sourceResult(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}


@Composable
private fun FontWeightPreference(title: String, value: Int, initialWeight: Int, onChange: (Int) -> Unit) {
    var pendingWeight by remember(value) { mutableIntStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(if (pendingWeight == 0) AppText.get(R.string.settings_default) else pendingWeight.toString(),
                style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = {
                pendingWeight = 0
                onChange(0)
            }, enabled = pendingWeight != 0) { Text(AppText.get(R.string.settings_reset)) }
        }
        Slider(
            value = (if (pendingWeight == 0) initialWeight else pendingWeight).toFloat(),
            onValueChange = { pendingWeight = it.roundToInt().coerceIn(FontWeights.MIN, FontWeights.MAX) },
            onValueChangeFinished = { onChange(pendingWeight) },
            valueRange = FontWeights.MIN.toFloat()..FontWeights.MAX.toFloat(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = AppText.get(R.string.settings_weight_description, title) },
        )
    }
}

@Composable
private fun LyricLayoutPreference(value: Int, onChange: (Int) -> Unit) {
    var percent by remember(value) { mutableIntStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Text(AppText.get(R.string.settings_lyric_layout), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(AppText.get(R.string.settings_lyric_minimum_fill), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(AppText.get(R.string.settings_lyric_fill_percent, percent), style = MaterialTheme.typography.bodyMedium)
            TextButton(
                onClick = {
                    percent = LyricLayoutOptions.DEFAULT_FILL_PERCENT
                    onChange(percent)
                },
                enabled = percent != LyricLayoutOptions.DEFAULT_FILL_PERCENT,
            ) { Text(AppText.get(R.string.settings_reset)) }
        }
        Slider(
            value = percent.toFloat(),
            onValueChange = {
                percent = it.roundToInt().coerceIn(LyricLayoutOptions.MIN_FILL_PERCENT, LyricLayoutOptions.MAX_FILL_PERCENT)
            },
            onValueChangeFinished = { onChange(percent) },
            valueRange = LyricLayoutOptions.MIN_FILL_PERCENT.toFloat()..LyricLayoutOptions.MAX_FILL_PERCENT.toFloat(),
            steps = (LyricLayoutOptions.MAX_FILL_PERCENT - LyricLayoutOptions.MIN_FILL_PERCENT) /
                LyricLayoutOptions.FILL_STEP_PERCENT - 1,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = AppText.get(R.string.settings_lyric_minimum_fill) },
        )
        Text(
            AppText.get(R.string.settings_lyric_minimum_fill_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LyricBlurOffsetPreference(value: Int, enabled: Boolean, onChange: (Int) -> Unit) {
    var offset by remember(value, enabled) { mutableIntStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(AppText.get(R.string.settings_lyric_blur_offset), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text("$offset px", style = MaterialTheme.typography.bodyMedium)
            TextButton(
                onClick = { offset = 0; onChange(0) },
                enabled = enabled && offset != 0,
            ) { Text(AppText.get(R.string.settings_reset)) }
        }
        Slider(
            value = offset.toFloat(),
            onValueChange = {
                offset = it.roundToInt().coerceIn(LyricBlurOptions.MIN_OFFSET, LyricBlurOptions.MAX_OFFSET)
            },
            onValueChangeFinished = { if (enabled) onChange(offset) },
            enabled = enabled,
            valueRange = LyricBlurOptions.MIN_OFFSET.toFloat()..LyricBlurOptions.MAX_OFFSET.toFloat(),
            steps = LyricBlurOptions.MAX_OFFSET - LyricBlurOptions.MIN_OFFSET - 1,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = AppText.get(R.string.settings_lyric_blur_offset_a11y) }
        )
    }
}

@Composable
private fun StatusMessage(message: String, isError: Boolean = false) {
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 3.dp)) {
        Text(
            message,
            Modifier.padding(12.dp),
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private enum class SettingsSection(val titleRes: Int, val summaryRes: Int) {
    Server(R.string.settings_server, R.string.settings_category_server_summary),
    Playback(R.string.settings_category_playback_title, R.string.settings_category_playback_summary),
    Appearance(R.string.settings_category_appearance_title, R.string.settings_category_appearance_summary),
    Library(R.string.settings_library, R.string.settings_category_library_summary),
    Application(R.string.settings_category_application_title, R.string.settings_category_application_summary),
    Diagnostics(R.string.settings_diagnostics, R.string.settings_category_diagnostics_summary);

    val title: String get() = AppText.get(titleRes)
    val summary: String get() = AppText.get(summaryRes)
}

private enum class SettingsChoicePanel(val titleRes: Int) {
    Language(R.string.settings_language),
    QQ(R.string.settings_quality_qq),
    Netease(R.string.settings_quality_netease),
    AppleWifi(R.string.settings_quality_wifi),
    AppleCellular(R.string.settings_quality_cellular),
    AppleDownload(R.string.settings_quality_download),
    Spatial(R.string.settings_spatial),
    Transition(R.string.settings_transition),
    PlaybackCache(R.string.settings_cache_limit);

    val title: String get() = AppText.get(titleRes)
}

@Composable
private fun QualityPreference(title: String, selectedLabel: String, onExpand: () -> Unit) {
    Md3PreferenceRow(
        title = title,
        summary = selectedLabel.ifBlank { AppText.get(R.string.settings_choose) },
        onClick = onExpand,
    )
}
