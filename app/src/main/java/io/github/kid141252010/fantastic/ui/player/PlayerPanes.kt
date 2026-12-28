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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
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

/** Move one header and one action row; never resize the scrolling view during a page transition. */
@Composable
private fun PlayerDetailLayout(
    pane: PlayerPane,
    titleInset: Dp,
    controlsHeight: Dp,
    header: @Composable () -> Unit,
    controls: @Composable () -> Unit,
    body: @Composable () -> Unit,
) {
    val centered by animateFloatAsState(
        if (pane == PlayerPane.Cover) 1f else 0f, PlayerFragmentMotion, label = "player-header-position",
    )
    Layout(content = {
        Box { header() }
        Box(Modifier.drawWithContent {
            val progress = centered
            if (progress == 0f) {
                drawContent()
            } else if (progress < 1f) {
                val space = (size.height - controlsHeight.roundToPx()).coerceAtLeast(0f)
                val top = (space - titleInset.roundToPx()) * .5f * progress
                clipRect(top = top, bottom = top + space * (1f - progress)) { this@drawWithContent.drawContent() }
            }
        }) { body() }
        Box { controls() }
    }, modifier = Modifier.fillMaxSize()) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val inset = titleInset.roundToPx()
        val headerRow = children[0].measure(Constraints(minWidth = width, maxWidth = width, maxHeight = height - inset))
        val bodyTop = inset + headerRow.height
        val content = children[1].measure(Constraints.fixed(width, height - bodyTop))
        val actions = children[2].measure(Constraints.fixed(width, controlsHeight.roundToPx().coerceAtMost(height)))
        val actionsTop = height - actions.height
        val centerTop = ((actionsTop - headerRow.height) / 2).coerceAtLeast(0)
        layout(width, height) {
            val progress = centered
            content.placeRelative(0, bodyTop)
            headerRow.placeRelative(0, inset + ((centerTop - inset) * progress).roundToInt())
            actions.placeRelative(0, actionsTop + ((centerTop + headerRow.height - actionsTop) * progress).roundToInt())
        }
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
                    contentRating = state.currentTrack?.contentRating,
                    modifier = Modifier.clearAndSetSemantics {})
            }.single().measure(Constraints(maxWidth = artworkMaxWidth, maxHeight = metadataBottom))
            minOf(artworkMaxWidth, (metadataBottom - labels.height - barrier).coerceAtLeast(0))
        } else 0
        val metadataWidth = if (wide) wideArtwork else artworkMaxWidth
        val metadata = subcompose(CoverSlot.Metadata) {
            Row(Modifier.fillMaxWidth().then(drag).then(contentFade).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                PlayerMetadataText(state.title, state.artist, compact = false, marquee = marquee,
                    contentRating = state.currentTrack?.contentRating,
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
    artwork: (@Composable (Modifier) -> Unit)?,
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
        artwork?.invoke(Modifier.size(60.dp))
        PlayerMetadataText(state.title, state.artist, compact = artwork != null, marquee = marquee,
            contentRating = state.currentTrack?.contentRating,
            modifier = Modifier.weight(1f).padding(start = if (artwork == null) 0.dp else 8.dp).then(contentFade),
            onOpenEntities = onOpenEntities)
        TrackHeaderActions(favorite, onFavorite, onMore, compact = artwork != null, modifier = contentFade)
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
internal fun PlayerDetailPane(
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
    controls: @Composable (Modifier) -> Unit,
    pane: PlayerPane,
    titleInset: Dp,
    queue: @Composable () -> Unit,
    modifier: Modifier,
    sideBySide: Boolean,
    contentFade: Modifier,
) {
    val lyricFontWeight = LocalFontWeights.current.lyrics
    val fontSnapshot = LocalFontSnapshot.current
    val showingLyrics = pane == PlayerPane.Lyrics
    var controlsMode by remember(mediaId, sideBySide, pane) { mutableStateOf(LyricsControlsMode.Shown) }
    val showAnnotations = annotations.translation || annotations.pronunciation || annotations.agentNames
    var popupExpanded by remember(mediaId, showAnnotations, sideBySide, pane) { mutableStateOf(false) }
    var pointerDown by remember { mutableStateOf(false) }
    var headerHeight by remember { mutableIntStateOf(0) }
    val touchExploration = touchExplorationActive()
    val controlsVisible = controlsMode == LyricsControlsMode.Shown || status != LyricsController.Status.Ready || touchExploration
    val controlsProgress = if (!showingLyrics) 1f else animateFloatAsState(
        targetValue = if (controlsVisible) 1f else 0f,
        animationSpec = if (controlsVisible) ControlsFadeIn else ControlsFadeOut,
        label = "Lyrics controls and bottom fade",
    ).value
    val lyricsInteractive = interactive && showingLyrics
    val onLyricsScroll: (() -> Unit)? = remember(lyricsInteractive, touchExploration, mediaId, sideBySide) {
        if (lyricsInteractive && !touchExploration) ({ controlsMode = LyricsControlsMode.HiddenByScroll }) else null
    }
    val onLyricSeek: (() -> Unit)? = remember(lyricsInteractive, touchExploration, mediaId, sideBySide) {
        if (lyricsInteractive && !touchExploration) ({
            if (controlsMode == LyricsControlsMode.HiddenByScroll) controlsMode = LyricsControlsMode.Hidden
        }) else null
    }
    val onControlsTap: (() -> Unit)? = remember(lyricsInteractive, mediaId, sideBySide) {
        if (lyricsInteractive) ({ controlsMode = LyricsControlsMode.Shown }) else null
    }
    LaunchedEffect(playing, controlsMode, controlsVisible, pointerDown, popupExpanded, lyricsInteractive, status, mediaId, touchExploration, sideBySide) {
        if ((playing || controlsMode == LyricsControlsMode.HiddenByScroll) &&
            controlsMode != LyricsControlsMode.Hidden && lyricsInteractive && !pointerDown && !popupExpanded &&
            status == LyricsController.Status.Ready && !touchExploration) {
            delay(3000)
            controlsMode = LyricsControlsMode.Hidden
        }
    }
    // A pane that becomes interactive again follows on its own; no pointer event inside the player is required.
    LaunchedEffect(lyricsInteractive, status) {
        if (lyricsInteractive && status == LyricsController.Status.Ready) lyrics.attachedView?.onSurfaceVisible()
    }
    BoxWithConstraints(modifier.fillMaxSize().pointerInput(lyrics) {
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
        val tapTargetY = with(density) { (maxHeight - titleInset - controlsHeight).roundToPx() }
        val showControls = controlsVisible || controlsProgress > 0f
        PlayerDetailLayout(pane, titleInset, controlsHeight, header = {
            Box(Modifier.onSizeChanged { headerHeight = it.height }) { header() }
        }, controls = {
            if (showControls) {
                controls(Modifier.fillMaxSize().graphicsLayer { alpha = controlsProgress }.panelTouchBoundary())
            }
        }) {
            if (pane == PlayerPane.Queue) queue()
            if (showingLyrics) Box(Modifier.fillMaxSize().then(contentFade)) {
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
                            view.setControlsInset(controlInsetPx, controlsProgress, sideBySide)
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
        if (showingLyrics && showControls && showAnnotations) {
            Row(
                modifier = Modifier.align(Alignment.BottomStart)
                    .padding(bottom = if (sideBySide) controlsHeight else controlsHeight + 27.dp)
                    .then(contentFade).graphicsLayer { alpha = controlsProgress },
                verticalAlignment = Alignment.CenterVertically,
            ) {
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
