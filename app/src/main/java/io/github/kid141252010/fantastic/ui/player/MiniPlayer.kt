package io.github.kid141252010.fantastic.ui.player
import io.github.kid141252010.fantastic.ui.RatedTitle

import io.github.kid141252010.fantastic.R
import androidx.compose.ui.res.stringResource

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.PlayerState
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.Glass
import io.github.kid141252010.fantastic.ui.theme.FontWeightRole
import io.github.kid141252010.fantastic.ui.theme.withUserFontWeight

/**
 * 常驻 48dp Apple material capsule；sheet host 通过同一 frame 驱动透明度与封面测量。
 */
@Composable
internal fun MiniPlayer(
    state: PlayerState,
    player: PlayerConnection,
    sheetFrame: State<PlayerSheetFrame>,
    artworkSlot: @Composable (Modifier) -> Unit,
    dragModifier: Modifier,
    enabled: Boolean,
    onOpen: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val primary = if (dark) Color.White else Color.Black
    val secondary = if (dark) Color(0x99EBEBF5) else Color(0x993C3C43)
    val density = LocalDensity.current
    Glass(
        shape = CircleShape,
        modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().height(Dimens.MiniPlayerHeight)
            .graphicsLayer { alpha = sheetFrame.value.miniAlpha }
            .then(dragModifier)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = stringResource(R.string.player_open_now_playing), onClick = onOpen),
    ) {
        Row(
            Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            artworkSlot(Modifier.size(30.dp))
            CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.5f))) {
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    RatedTitle(state.title, state.currentTrack?.contentRating, color = primary,
                        style = LocalTextStyle.current.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium).withUserFontWeight(FontWeightRole.Title))
                    if (state.error != null) {
                        Text(stringResource(R.string.player_playback_failed, state.error.orEmpty()), fontSize = 12.sp, color = MaterialTheme.colorScheme.error,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text(state.artist, fontSize = 12.sp, color = secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            val paused = !state.playWhenReady || state.ended || state.error != null
            val symbol = if (paused) PlayerSymbol.MiniPlay else PlayerSymbol.MiniPause
            ControlTarget(
                description = stringResource(if (paused) R.string.player_play else R.string.player_pause),
                modifier = Modifier.size(32.dp), circularFeedbackSize = 32.dp, enabled = enabled,
                onClick = player::togglePlay,
            ) {
                PlayerGlyph(symbol, null, primary, Modifier.size(symbol.intrinsicSize))
            }
            Spacer(Modifier.width(8.dp))
            ControlTarget(
                description = stringResource(R.string.player_next),
                modifier = Modifier.size(32.dp), circularFeedbackSize = 32.dp, enabled = enabled && state.hasNext,
                onClick = player::next,
            ) {
                PlayerGlyph(PlayerSymbol.MiniNext, null, if (state.hasNext) primary else secondary,
                    Modifier.padding(1.dp).size(PlayerSymbol.MiniNext.intrinsicSize))
            }
        }
    }
}
