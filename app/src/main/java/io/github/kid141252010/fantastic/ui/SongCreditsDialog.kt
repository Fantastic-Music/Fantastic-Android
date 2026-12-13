package io.github.kid141252010.fantastic.ui

import io.github.kid141252010.fantastic.R
import androidx.compose.ui.res.stringResource

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.SongCreditSection
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.localizedRoles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import io.github.kid141252010.fantastic.ui.rememberAppleSourceIdentity

private sealed interface SongCreditsState {
    data object Loading : SongCreditsState
    data class Loaded(val sections: List<SongCreditSection>) : SongCreditsState
    data object Failed : SongCreditsState
}

@Composable
internal fun SongCreditsDialog(app: FantasticApp, hit: CatalogHit, onDismiss: () -> Unit) {
    val appleSourceIdentity = rememberAppleSourceIdentity(app, active = hit.source == Source.Apple)
    val requestIdentity = appleSourceIdentity.takeIf { hit.source == Source.Apple }
    val storefront = rememberAppleCatalogStorefront(app)
    val country = hit.country.normalizedAppleCountry() ?: hit.track?.country.normalizedAppleCountry() ?: storefront
    val credits by produceState<SongCreditsState>(SongCreditsState.Loading, hit.source, hit.id, country, requestIdentity) {
        try {
            val sections = when (hit.source) {
                Source.Apple -> app.apple.songCredits(hit.id, country)
                Source.QQ -> app.qq.songCredits(hit.id)
                Source.Netease -> app.netease.songCredits(hit.id)
            }
            ensureActive()
            if (hit.source == Source.Apple && app.apple.originCacheKey() != appleSourceIdentity) return@produceState
            value = SongCreditsState.Loaded(sections)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ensureActive()
            if (hit.source == Source.Apple && app.apple.originCacheKey() != appleSourceIdentity) return@produceState
            Log.w("FantasticCatalog", "Song credits failed for ${hit.source}/${hit.id}: ${error.javaClass.simpleName}")
            value = SongCreditsState.Failed
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.player_credits)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (hit.title.isNotBlank()) Text(hit.title, style = MaterialTheme.typography.titleMedium)
                when (val state = credits) {
                    SongCreditsState.Loading -> Text(stringResource(R.string.player_credits_loading))
                    SongCreditsState.Failed -> Text(stringResource(R.string.player_credits_failed))
                    is SongCreditsState.Loaded -> {
                        if (state.sections.isEmpty()) Text(stringResource(R.string.player_credits_empty))
                        for (section in state.sections) {
                            if (!section.title.isNullOrBlank()) {
                                Text(
                                    section.title,
                                    Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                            for (entry in section.entries) {
                                Column {
                                    Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                                    if (entry.roles.isNotEmpty()) {
                                        Text(
                                            entry.localizedRoles().joinToString(", "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.player_close)) } },
    )
}
