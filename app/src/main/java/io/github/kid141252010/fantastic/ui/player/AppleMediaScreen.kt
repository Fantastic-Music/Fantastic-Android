package io.github.kid141252010.fantastic.ui.player

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.MediaActionContent
import io.github.kid141252010.fantastic.ui.rememberAppleSourceIdentity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The account runtime currently supports audio only; never open a legacy server media page. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppleMediaScreen(app: FantasticApp, hit: CatalogHit, onClose: () -> Unit) {
    val appleSourceIdentity = rememberAppleSourceIdentity(app)
    val storefront = io.github.kid141252010.fantastic.ui.rememberAppleCatalogStorefront(app)
    val route = remember(hit, storefront, appleSourceIdentity) { appleMediaRoute(hit, storefront) }
    var showActions by remember(hit, appleSourceIdentity) { mutableStateOf(false) }
    val message = stringResource(when {
        hit.source != Source.Apple -> R.string.player_media_requires_apple
        route == null -> R.string.player_media_invalid_link
        else -> R.string.catalog_non_audio_unsupported
    })
    val title = stringResource(if (hit.kind == "station") R.string.player_apple_station else R.string.player_apple_video)
    fun handleBack() {
        if (showActions) showActions = false else onClose()
    }
    Dialog(
        onDismissRequest = ::handleBack,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            dismissOnBackPress = true, dismissOnClickOutside = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                TopAppBar(
                    title = { Text(hit.title.ifBlank { title }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { Md3BackButton(::handleBack) },
                    actions = {
                        IconButton(onClick = { showActions = true }) { Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.player_more_actions)) }
                    },
                    windowInsets = WindowInsets(0, 0, 0, 0),
                )
                Column(Modifier.weight(1f).fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    Text(stringResource(R.string.player_media_unavailable), style = MaterialTheme.typography.titleMedium)
                    Text(message, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onClose) { Text(stringResource(R.string.player_close)) }
                }
            }
            if (showActions) GlassSheet(hit.title.ifBlank { title }, onDismissRequest = { showActions = false }, showHeader = false) {
                MediaActionContent(hit, app.library, emptyList(),
                    shareText = route?.let { "${hit.title}\nhttps://music.apple.com/${it.storefront}/${it.kind}/_/${Uri.encode(it.id)}" },
                    onDismiss = { showActions = false })
            }
        }
    }
}


private data class AppleMediaRoute(val kind: String, val storefront: String, val id: String)

/** Typed catalogue country wins; URL evidence still requires matching origin, type and ID. */
private fun appleMediaRoute(hit: CatalogHit, configuredStorefront: String): AppleMediaRoute? {
    if (hit.source != Source.Apple) return null
    val kind = when (hit.kind) {
        "music-video" -> "music-video"
        "post" -> "post"
        "station" -> "station"
        else -> return null
    }
    val validId = when (kind) {
        "station" -> hit.id.matches(Regex("ra\\.[A-Za-z0-9._-]{1,128}"))
        else -> hit.id.matches(Regex("[0-9]{1,20}"))
    }
    if (!validId) return null

    val attributes = hit.attributes as? JsonObject
    val attributeUrl = (attributes?.get("url") as? JsonPrimitive)?.contentOrNull
    val verifiedStorefront = attributeUrl?.let { validatedStorefront(it, kind, hit.id) }
    val storefront = hit.country.normalizedAppleCountry() ?: verifiedStorefront
        ?: configuredStorefront.normalizedAppleCountry()
        ?: return null
    return AppleMediaRoute(kind, storefront, hit.id)
}

private fun validatedStorefront(value: String, expectedKind: String, expectedId: String): String? {
    return try {
        val uri = Uri.parse(value)
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            !uri.host.equals("music.apple.com", ignoreCase = true) ||
            uri.userInfo != null || (uri.port != -1 && uri.port != 443) ||
            uri.encodedQuery != null || uri.encodedFragment != null
        ) return null
        val match = APPLE_ATTRIBUTE_PATH.matchEntire(uri.encodedPath.orEmpty()) ?: return null
        val storefront = match.groupValues[1]
        val kind = match.groupValues[2]
        val id = match.groupValues[3]
        if (storefront.matches(Regex("[a-z]{2}")) && kind == expectedKind && id == expectedId) storefront else null
    } catch (_: Exception) {
        null
    }
}

private val APPLE_ATTRIBUTE_PATH = Regex(
    "/([a-z]{2})/(music-video|post|station)/(?:[A-Za-z0-9._~%+-]+/)?([0-9]{1,20}|ra\\.[A-Za-z0-9._-]{1,128})/?",
)

