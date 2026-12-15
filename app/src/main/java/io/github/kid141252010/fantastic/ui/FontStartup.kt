package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.fonts.FontState
import io.github.kid141252010.fantastic.ui.theme.AppleRed

/** No dependency on FantasticTheme: even the repair instructions must work without fonts. */
@Composable
internal fun FontStartup(state: FontState, retry: () -> Unit, exit: () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = remember(dark) {
        if (dark) darkColorScheme(primary = AppleRed, background = Color.Black)
        else lightColorScheme(primary = AppleRed, background = Color.White)
    }
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            when (state) {
                FontState.Checking, is FontState.Preparing -> Column(
                    Modifier.safeDrawingPadding().padding(horizontal = Dimens.Player),
                    verticalArrangement = Arrangement.spacedBy(Dimens.Page, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge)
                    if (state is FontState.Preparing) {
                        Text(stringResource(R.string.fonts_preparing, state.percent))
                        LinearProgressIndicator(
                            progress = { state.percent / 100f },
                            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
                        )
                    }
                }
                is FontState.NeedsFull -> {
                    val handler = LocalUriHandler.current
                    val release = if (BuildConfig.DEBUG) "tag/nightly" else "latest"
                    val url = "https://github.com/kid141252010/Fantastic-Android/releases/$release"
                    var showLink by remember { mutableStateOf(false) }
                    StartupDialog(
                        if (state.freshInstall) R.string.fonts_first_title else R.string.fonts_repair_title,
                        if (state.freshInstall) R.string.fonts_first_message else R.string.fonts_repair_message,
                        R.string.fonts_get_full, exit, if (showLink) url else null,
                    ) {
                        try {
                            handler.openUri(url)
                        } catch (_: IllegalArgumentException) {
                            showLink = true
                        }
                    }
                }
                is FontState.Failed -> StartupDialog(
                    R.string.fonts_failed_title,
                    if (state.insufficientSpace) R.string.fonts_space else R.string.fonts_failed_message,
                    R.string.fonts_retry, exit, confirm = retry,
                )
                is FontState.Ready -> Unit
            }
        }
    }
}

@Composable
private fun StartupDialog(
    title: Int, message: Int, action: Int, exit: () -> Unit, link: String? = null, confirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = exit,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.BarGap)) {
                Text(stringResource(message))
                if (link != null) SelectionContainer { Text(link) }
            }
        },
        dismissButton = { TextButton(onClick = exit) { Text(stringResource(R.string.fonts_exit)) } },
        confirmButton = { TextButton(onClick = confirm) { Text(stringResource(action)) } },
    )
}
