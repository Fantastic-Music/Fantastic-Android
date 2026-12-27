package io.github.kid141252010.fantastic.ui.player

import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import androidx.compose.ui.res.stringResource

import android.content.res.ColorStateList
import android.view.accessibility.AccessibilityManager
import android.widget.ProgressBar
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.core.view.ViewCompat
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.kid141252010.fantastic.data.LyricBlurOptions
import io.github.kid141252010.fantastic.data.LyricLayoutOptions
import io.github.kid141252010.fantastic.data.LyricPhraseDictionarySnapshot
import io.github.kid141252010.fantastic.lyrics.LyricsController
import io.github.kid141252010.fantastic.playback.PlayerState
import io.github.kid141252010.fantastic.ui.theme.LocalFontWeights
import io.github.kid141252010.fantastic.ui.theme.LocalFontSnapshot
import io.github.kid141252010.fantastic.ui.theme.FontWeightRole
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal const val PlayerControlsHeight = .345f

private enum class CoverSlot { DragRegion, MetadataProbe, Metadata, Artwork, Controls }

private enum class LyricsControlsMode { Shown, HiddenByScroll, Hidden }

private const val ControlsFadeMs = 500
private val ControlsFadeIn = tween<Float>(ControlsFadeMs, easing = Easing { it * it })
private val ControlsFadeOut = tween<Float>(ControlsFadeMs, easing = Easing { 1f - (1f - it) * (1f - it) })

/** Keep a single measured artwork slot and a single scrubber in both wide layouts. */
@Composable
internal fun LandscapePlayer(
    state: PlayerState,
    artwork: @Composable (Modifier) -> Unit,
    marquee: Boolean,
    drag: Modifier,
    favorite: Boolean,
    onFavorite: (() -> Unit)?,
    onMore: () -> Unit,
    onOpenEntities: (() -> Unit)?,
    onRoute: () -> Unit,
    controls: @Composable (Modifier) -> Unit,
    contentFade: Modifier,
    detail: (@Composable () -> Unit)?,
) {
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        if (detail == null) {
            Box(Modifier.weight(1f).fillMaxSize().then(drag).padding(24.dp), contentAlignment = Alignment.Center) {
                artwork(Modifier.aspectRatio(1f))
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) {
            val transportHeight = landscapeTransportHeight(state.isLive)
            val inlineArt = detail != null && maxHeight < transportHeight + 60.dp * 2 + 32.dp
            Column(
                Modifier.widthIn(max = 600.dp).fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (detail != null && !inlineArt) {
                    Box(Modifier.weight(1f, fill = false).fillMaxWidth().then(drag)
                        .padding(horizontal = 32.dp, vertical = 16.dp), contentAlignment = Alignment.Center) {
                        artwork(Modifier.aspectRatio(1f))
                    }
                }
                Row(Modifier.fillMaxWidth().then(drag).padding(start = 32.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (inlineArt) artwork(Modifier.padding(end = 8.dp).size(60.dp))
                    PlayerMetadataText(state.title, state.artist, compact = false, marquee = marquee,
                        modifier = Modifier.weight(1f).then(contentFade), onOpenEntities = onOpenEntities)
                    val route = rememberPlatformRouteName()?.takeIf { it.isNotBlank() }
                    HeaderAction(PlayerSymbol.Route,
                        if (route == null) stringResource(R.string.player_audio_output)
                        else stringResource(R.string.player_audio_output_named, route),
                        PaddingValues(8.dp), modifier = contentFade, checked = route != null, onClick = onRoute)
                    TrackHeaderActions(favorite, onFavorite, onMore, compact = false, modifier = contentFade)
                }
                controls(Modifier.fillMaxWidth().height(transportHeight).panelTouchBoundary())
            }
        }
        if (detail != null) Box(Modifier.weight(1f).fillMaxSize()) { detail() }
    }
}

/** The square fits between the 24dp guides and the title's −44dp barrier. */
@Composable
internal fun CoverPane(
    state: PlayerState,
    artwork: @Composable (Modifier) -> Unit,
    marquee: Boolean,
    drag: Modifier,
    favorite: Boolean,
    onFavorite: (() -> Unit)?,
    onMore: () -> Unit,
    onOpenEntities: (() -> Unit)?,
    controls: @Composable (Modifier) -> Unit,
    contentFade: Modifier,
) {
    SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val wide = width >= 600.dp.roundToPx()
        val controlsHeight = (height * PlayerControlsHeight).roundToInt()
        val controlsTop = height - controlsHeight
        val dragRegion = subcompose(CoverSlot.DragRegion) { Box(Modifier.fillMaxSize().then(drag)) }.single()
            .measure(Constraints.fixed(width, controlsTop))
        val metadataBottom = (controlsTop - 16.dp.roundToPx()).coerceAtLeast(0)
        val artworkMaxWidth = (width - 2 * 24.dp.roundToPx()).coerceAtLeast(0)
        val barrier = 44.dp.roundToPx()

        // Metadata is always two single-line labels. The wide layout ties its width to the square,
        // so read their height before solving the square and measuring the actual metadata/buttons.
        val wideArtwork = if (wide) {
            val labels = subcompose(CoverSlot.MetadataProbe) {
                PlayerMetadataText(state.title, state.artist, compact = false, marquee = false,
                    modifier = Modifier.clearAndSetSemantics {})
            }.single().measure(Constraints(maxWidth = artworkMaxWidth, maxHeight = metadataBottom))
            minOf(artworkMaxWidth, (metadataBottom - labels.height - barrier).coerceAtLeast(0))
        } else 0
        val metadataWidth = if (wide) wideArtwork else artworkMaxWidth
        val metadata = subcompose(CoverSlot.Metadata) {
            Row(Modifier.fillMaxWidth().then(drag).then(contentFade).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                PlayerMetadataText(state.title, state.artist, compact = false, marquee = marquee,
                    modifier = Modifier.weight(1f), onOpenEntities = onOpenEntities)
                TrackHeaderActions(favorite, onFavorite, onMore, compact = false)
            }
        }.single().measure(Constraints(minWidth = metadataWidth, maxWidth = metadataWidth, maxHeight = metadataBottom))
        val metadataTop = metadataBottom - metadata.height
        val artworkBottom = (metadataTop - barrier).coerceAtLeast(0)
        val square = if (wide) wideArtwork else minOf(artworkMaxWidth, artworkBottom)
        val artworkSlot = if (square > 0) subcompose(CoverSlot.Artwork) {
            artwork(Modifier.fillMaxSize())
        }.single().measure(Constraints.fixed(square, square)) else null
        val transportWidth = if (wide && square > 0) square else width
        val transport = subcompose(CoverSlot.Controls) { controls(Modifier.fillMaxSize()) }.single()
            .measure(Constraints.fixed(transportWidth, controlsHeight))
        layout(width, height) {
            dragRegion.placeRelative(0, 0)
            artworkSlot?.placeRelative((width - square) / 2, ((artworkBottom - square) / 2).coerceAtLeast(0))
            metadata.placeRelative((width - metadataWidth) / 2, metadataTop)
            transport.placeRelative((width - transportWidth) / 2, controlsTop)
        }
    }
}

@Composable
internal fun CurrentTrackHeader(
    state: PlayerState,
    artwork: @Composable (Modifier) -> Unit,
    marquee: Boolean,
    favorite: Boolean,
    onFavorite: (() -> Unit)?,
    onMore: () -> Unit,
    onOpenEntities: (() -> Unit)?,
    modifier: Modifier = Modifier,
    contentFade: Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(start = 32.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        artwork(Modifier.size(60.dp))
        PlayerMetadataText(state.title, state.artist, compact = true, marquee = marquee,
            modifier = Modifier.weight(1f).padding(start = 8.dp).then(contentFade), onOpenEntities = onOpenEntities)
        TrackHeaderActions(favorite, onFavorite, onMore, compact = true, modifier = contentFade)
    }
}

@Composable
private fun TrackHeaderActions(
    favorite: Boolean,
    onFavorite: (() -> Unit)?,
    onMore: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val vertical = if (compact) 16.dp else 0.dp
    HeaderAction(
        PlayerSymbol.Star, if (favorite) stringResource(R.string.player_unfavorite) else stringResource(R.string.player_favorite),
        PaddingValues(start = if (compact) 16.dp else 8.dp, end = 8.dp, top = vertical, bottom = vertical),
        modifier = modifier,
        tint = if (onFavorite != null) PlayerPrimary else Color(0x14FFFFFF), checked = favorite, enabled = onFavorite != null,
    ) { onFavorite?.invoke() }
    HeaderAction(
        PlayerSymbol.More, stringResource(R.string.player_more_options),
        PaddingValues(end = 16.dp, top = vertical, bottom = vertical), modifier = modifier,
        tint = if (compact) PlayerSecondary else PlayerPrimary, onClick = onMore,
    )
}

@Composable
internal fun LyricsPlayerPane(
    lyrics: LyricsController,
    mediaId: String?,
    playing: Boolean,
    status: LyricsController.Status,
    error: String?,
    controlsHeight: Dp,
    interactive: Boolean,
    translation: Boolean,
    pronunciation: Boolean,
    agentNames: Boolean,
    annotations: LyricsController.Annotations,
    onTranslationChange: (Boolean) -> Unit,
    onPronunciationChange: (Boolean) -> Unit,
    onAgentNamesChange: (Boolean) -> Unit,
    blur: LyricBlurOptions,
    layoutOptions: LyricLayoutOptions,
    phraseDictionary: LyricPhraseDictionarySnapshot,
    onSheetDragBy: (Float) -> Boolean,
    onSheetScrollEnd: (Float, Float) -> Boolean,
    header: @Composable () -> Unit,
    controls: (@Composable (Modifier) -> Unit)?,
    contentFade: Modifier,
) {
    val lyricFontWeight = LocalFontWeights.current.lyrics
    val fontSnapshot = LocalFontSnapshot.current
    val sideBySide = controls == null
    var controlsMode by remember(mediaId, sideBySide) { mutableStateOf(LyricsControlsMode.Shown) }
    val showAnnotations = annotations.translation || annotations.pronunciation || annotations.agentNames
    var popupExpanded by remember(mediaId, showAnnotations) { mutableStateOf(false) }
    var pointerDown by remember { mutableStateOf(false) }
    var headerHeight by remember { mutableIntStateOf(0) }
    val touchExploration = touchExplorationActive()
    val controlsVisible = sideBySide || controlsMode == LyricsControlsMode.Shown || status != LyricsController.Status.Ready || touchExploration
    val controlsProgress by animateFloatAsState(
        targetValue = if (controlsVisible) 1f else 0f,
        animationSpec = if (controlsVisible) ControlsFadeIn else ControlsFadeOut,
        label = "Lyrics controls and bottom fade",
    )
    val controlsHaveOpacity by remember { derivedStateOf { controlsProgress > 0f } }
    val onLyricsScroll: (() -> Unit)? = remember(interactive, touchExploration, mediaId, sideBySide) {
        if (interactive && !touchExploration && !sideBySide) ({ controlsMode = LyricsControlsMode.HiddenByScroll }) else null
    }
    val onLyricSeek: (() -> Unit)? = remember(interactive, touchExploration, mediaId, sideBySide) {
        if (interactive && !touchExploration && !sideBySide) ({
            if (controlsMode == LyricsControlsMode.HiddenByScroll) controlsMode = LyricsControlsMode.Hidden
        }) else null
    }
    val onControlsTap: (() -> Unit)? = remember(interactive, mediaId, sideBySide) {
        if (interactive && !sideBySide) ({ controlsMode = LyricsControlsMode.Shown }) else null
    }
    LaunchedEffect(playing, controlsMode, controlsVisible, pointerDown, popupExpanded, interactive, status, mediaId, touchExploration, sideBySide) {
        if (!sideBySide && (playing || controlsMode == LyricsControlsMode.HiddenByScroll) &&
            controlsMode != LyricsControlsMode.Hidden && interactive && !pointerDown && !popupExpanded &&
            status == LyricsController.Status.Ready && !touchExploration) {
            delay(3000)
            controlsMode = LyricsControlsMode.Hidden
        }
    }
    // A pane that becomes interactive again follows on its own; no pointer event inside the player is required.
    LaunchedEffect(interactive, status) {
        if (interactive && status == LyricsController.Status.Ready) lyrics.attachedView?.onSurfaceVisible()
    }
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(lyrics) {
        // Pause the auto-hide timer while the user is touching the lyrics, buttons or scrubber.
        awaitPointerEventScope {
            while (true) {
                pointerDown = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
            }
        }
    }) {
        val density = LocalDensity.current
        val controlInsetPx = with(density) { controlsHeight.roundToPx() }
        // 唤回控件的点击区就是控件自身会出现的底部区域，歌词行不再被更大的下半区吞掉。
        val tapTargetY = with(density) { (maxHeight - controlsHeight).roundToPx() }
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.onSizeChanged { headerHeight = it.height }) { header() }
            Box(Modifier.weight(1f).fillMaxWidth().then(contentFade)) {
                when (status) {
                    LyricsController.Status.Ready -> AndroidView(
                        factory = lyrics::createView,
                        modifier = Modifier.fillMaxSize(),
                        update = { view ->
                            view.setFontSnapshot(fontSnapshot)
                            view.setFontWeight(lyricFontWeight)
                            view.setLayoutOptions(layoutOptions)
                            view.setPhraseMatcher(phraseDictionary.matcher.takeIf { phraseDictionary.enabled })
                            view.setBlur(blur.enabled, blur.radiusOffsetPx)
                            view.onSheetDragBy = onSheetDragBy
                            view.onSheetScrollEnd = onSheetScrollEnd
                            if (view.isNestedScrollingEnabled != interactive) {
                                if (!interactive) view.stopNestedScroll(ViewCompat.TYPE_TOUCH)
                                view.isNestedScrollingEnabled = interactive
                            }
                            view.setControlsInset(controlInsetPx, if (sideBySide) 0f else controlsProgress, sideBySide)
                            view.onUserScroll = onLyricsScroll
                            view.onLyricSeek = onLyricSeek
                            view.setControlsTapTarget((tapTargetY - headerHeight).coerceAtLeast(0),
                                { controlsMode == LyricsControlsMode.Hidden && !touchExploration },
                                onControlsTap)
                        },
                    )
                    else -> Box(
                        Modifier.fillMaxSize().padding(start = 32.dp, end = 32.dp, bottom = controlsHeight),
                        contentAlignment = Alignment.Center,
                    ) {
                        when (status) {
                            LyricsController.Status.Loading -> AndroidView(
                                factory = { context -> ProgressBar(context).apply {
                                    isIndeterminate = true
                                    indeterminateTintList = ColorStateList.valueOf(0x4DFFFFFF)
                                    contentDescription = AppText.get(R.string.player_lyrics_loading)
                                } },
                                modifier = Modifier.size(42.dp),
                            )
                            LyricsController.Status.Failed -> Text(
                                error ?: stringResource(R.string.player_lyrics_failed), color = PlayerSecondary, fontSize = 17.sp,
                                textAlign = TextAlign.Center,
                            )
                            else -> Text(
                                stringResource(R.string.player_lyrics_unavailable), color = PlayerSecondary,
                                style = LocalTextStyle.current.copy(fontSize = 34.sp, fontWeight = FontWeight.Bold)
                                    .withUserFontWeight(FontWeightRole.Title), textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
        val showControls = controlsVisible || controlsHaveOpacity
        if (showControls && controls != null) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(controlsHeight)
                .graphicsLayer { alpha = controlsProgress }) {
                controls(Modifier.fillMaxSize().panelTouchBoundary())
            }
        }
        val showCandidates = status == LyricsController.Status.Ready
        if (showControls && (showAnnotations || showCandidates)) {
            Row(
                modifier = Modifier.align(if (sideBySide) Alignment.BottomEnd else Alignment.BottomStart)
                    .padding(bottom = if (sideBySide) 0.dp else controlsHeight + 27.dp, end = if (sideBySide) 16.dp else 0.dp)
                    .then(contentFade).graphicsLayer { alpha = controlsProgress },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showAnnotations) {
                    LyricsAnnotationLauncher(
                        translation = translation,
                        pronunciation = pronunciation,
                        agentNames = agentNames,
                        translationAvailable = annotations.translation,
                        pronunciationAvailable = annotations.pronunciation,
                        agentNamesAvailable = annotations.agentNames,
                        onTranslationChange = onTranslationChange,
                        onPronunciationChange = onPronunciationChange,
                        onAgentNamesChange = onAgentNamesChange,
                        expanded = popupExpanded && interactive,
                        onExpandedChange = { if (interactive) popupExpanded = it },
                    )
                }
                if (showCandidates) {
                    HeaderAction(
                        modifier = Modifier,
                        symbol = PlayerSymbol.More,
                        description = stringResource(R.string.player_lyrics_candidates),
                        padding = PaddingValues(start = if (showAnnotations) 4.dp else 32.dp, end = 10.dp, top = 10.dp),
                        tint = PlayerSecondary,
                        exactHitTarget = true,
                    ) { if (interactive) lyrics.showCandidateSheet() }
                }
            }
        }
    }
}


@Composable
private fun touchExplorationActive(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var active by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { active = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return active
}
