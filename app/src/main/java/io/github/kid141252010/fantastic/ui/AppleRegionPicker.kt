package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeSnapshot
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import java.util.Locale

internal class AppleAccountRegionState(
    val country: String?,
    val loading: Boolean,
    val error: String?,
    private val onRetry: () -> Unit,
) {
    fun retry() = onRetry()
}

/** Settings and search observe the same process-owned, session-fenced account region. */
@Composable
internal fun rememberAppleAccountRegion(
    app: FantasticApp,
    account: AppleRuntimeSnapshot,
    active: Boolean = true,
): AppleAccountRegionState {
    val shared by app.apple.accountRegionState.collectAsStateWithLifecycle()
    val region = if (shared.key == app.apple.accountRegionKey(account)) shared else app.apple.accountRegionFor(account)
    val unavailable = app.apple.accountRegionKey(account) == null || region.failed
    return AppleAccountRegionState(region.country, active && region.loading,
        if (unavailable) AppText.get(R.string.settings_apple_region_account_unavailable) else null,
        app.apple::retryAccountRegion)
}

@Composable
internal fun rememberAppleCatalogStorefront(app: FantasticApp): String {
    val account by app.appleRuntime.state.collectAsStateWithLifecycle()
    val region by app.apple.accountRegionState.collectAsStateWithLifecycle()
    val fallback by app.prefs.storefrontState.collectAsStateWithLifecycle()
    return region.takeIf { it.key == app.apple.accountRegionKey(account) }?.country
        ?: app.apple.accountRegionFor(account).country ?: fallback
}

@Composable
internal fun appleRegionName(country: String): String {
    val locale = LocalConfiguration.current.locales[0]
    return Locale("", country.uppercase(Locale.ROOT)).getDisplayCountry(locale)
}

@Composable
internal fun AppleRegionPicker(
    app: FantasticApp,
    accountCountry: String?,
    accountSignedIn: Boolean,
    onDismiss: () -> Unit,
) {
    val override by app.prefs.appleSearchRegionOverrideState.collectAsStateWithLifecycle()
    var countries by remember(app) { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember(app) { mutableStateOf(true) }
    var failed by remember(app) { mutableStateOf(false) }
    var request by remember(app) { mutableIntStateOf(0) }
    LaunchedEffect(app, request) {
        loading = true
        failed = false
        try {
            countries = app.apple.storefronts().map { it.id }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppText.get(R.string.settings_apple_region)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.settings_apple_region_summary), style = MaterialTheme.typography.bodySmall)
                if (accountSignedIn) {
                    RegionChoice(
                        title = AppText.get(R.string.settings_apple_region_follow),
                        summary = accountCountry?.let { AppText.get(R.string.settings_apple_region_account, appleRegionName(it)) },
                        selected = override == null,
                    ) {
                        app.prefs.appleSearchRegionOverride = null
                        onDismiss()
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed || !loading && countries.isEmpty()) {
                    Text(AppText.get(R.string.settings_apple_region_list_unavailable), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { request++ }) { Text(AppText.get(R.string.catalog_retry)) }
                }
                LazyColumn {
                    items(countries, key = { it }) { country ->
                        RegionChoice(appleRegionName(country), country.uppercase(Locale.ROOT), override == country) {
                            app.prefs.appleSearchRegionOverride = country
                            onDismiss()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(AppText.get(R.string.settings_apple_runtime_cancel)) }
        },
    )
}


@Composable
private fun RegionChoice(title: String, summary: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
