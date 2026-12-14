package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleChallengeKind
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginProgress
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeSnapshot
import io.github.kid141252010.fantastic.apple.runtime.isAppleLoginDiagnostic
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
internal fun rememberAppleSourceIdentity(app: FantasticApp, active: Boolean = true): String? {
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val consumer = remember(app) { "ui:${UUID.randomUUID()}" }
    DisposableEffect(app.appleRuntime, active, consumer) {
        if (active) app.appleRuntime.retainLease(consumer)
        onDispose {
            if (active) app.appleRuntime.releaseLease(consumer)
        }
    }
    return remember(runtime) { app.apple.originCacheKey() }
}


@Composable
internal fun AppleRuntimeSection(app: FantasticApp) {
    val runtime = app.appleRuntime
    val state by runtime.state.collectAsStateWithLifecycle()
    val accountRegion = rememberAppleAccountRegion(app, state)
    val regionOverride by app.prefs.appleSearchRegionOverrideState.collectAsStateWithLifecycle()
    var regionPickerOpen by remember { mutableStateOf(false) }
    var licenseOpen by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    val challenge by runtime.challenge.collectAsStateWithLifecycle()
    val progress by runtime.loginProgress.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Credentials/challenge answers deliberately never use rememberSaveable or preferences.
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val authenticating = state.login == AppleLoginState.Authenticating || state.login == AppleLoginState.Challenge
    val loginInProgress = authenticating || (busy && state.login != AppleLoginState.SignedIn)
    DisposableEffect(runtime) {
        runtime.retainLease("settings")
        onDispose { runtime.cancelInteractive(); runtime.releaseLease("settings") }
    }

    Md3SectionHeader(AppText.get(R.string.settings_apple_runtime))
    Text(AppText.get(R.string.settings_apple_runtime_summary),
        Modifier.padding(horizontal = Dimens.Page, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(accountStateLabel(state), style = MaterialTheme.typography.titleMedium)
                if (state.login == AppleLoginState.SignedIn) {
                    state.displayName?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                    accountRegion.country?.let {
                        Text(AppText.get(R.string.settings_apple_region_account, appleRegionName(it)),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (accountRegion.error != null) {
                        Text(AppText.get(R.string.settings_apple_region_account_unavailable),
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            accountErrorLabel(state)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!BuildConfig.DEBUG && state.login == AppleLoginState.Failed && !busy) {
                state.diagnostic?.takeIf { it != "apple_login_cancelled" && isAppleLoginDiagnostic(it) }?.let { code ->
                    Text(AppText.get(R.string.settings_apple_runtime_diagnostic, code), style = MaterialTheme.typography.bodySmall)
                    CopyAppleLoginDiagnostics(R.string.apple_sms_copy_diagnostics) { "diagnostic=$code" }
                }
            }
            if (failed && state.login != AppleLoginState.Failed)
                Text(AppText.get(R.string.settings_apple_runtime_action_failed), color = MaterialTheme.colorScheme.error)
            if (state.login != AppleLoginState.SignedIn && !authenticating) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = username, onValueChange = { username = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(AppText.get(R.string.settings_apple_runtime_username)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                OutlinedTextField(value = password, onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(AppText.get(R.string.settings_apple_runtime_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Text(AppText.get(R.string.settings_apple_runtime_login_privacy),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && state.availability == AppleRuntimeAvailability.Ready &&
                    username.isNotBlank() && password.isNotEmpty(), onClick = {
                    val name = username.trim()
                    val secret = password
                    password = ""
                    busy = true
                    failed = false
                    scope.launch {
                        try { runtime.login(name, secret) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed = true }
                        finally { busy = false }
                    }
                }) { Text(AppText.get(R.string.settings_apple_runtime_login)) }
                }
            }
            if (authenticating || busy) {
                Text(AppText.get(when {
                    !loginInProgress -> R.string.settings_apple_runtime_action_progress
                    !authenticating || challenge != null -> R.string.settings_apple_runtime_login_progress
                    else -> progressLabel(progress) ?: R.string.settings_apple_runtime_login_progress
                }),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (loginInProgress) TextButton(onClick = { scope.launch {
                    try { runtime.cancelLogin() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                } }) { Text(AppText.get(R.string.settings_apple_runtime_cancel)) }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = !busy && !authenticating, onClick = {
                    failed = false
                    runtime.probe()
                    accountRegion.retry()
                }) { Text(AppText.get(R.string.settings_apple_runtime_check)) }
                if (state.login == AppleLoginState.SignedIn) {
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        failed = false
                        scope.launch {
                            try { runtime.logoutAccount() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { failed = true }
                            finally { busy = false }
                        }
                    }) { Text(AppText.get(R.string.settings_apple_runtime_logout)) }
                }
            }
        }
    }
    Md3PreferenceRow(
        title = AppText.get(R.string.settings_apple_region),
        summary = regionOverride?.let { AppText.get(R.string.settings_apple_region_manual, appleRegionName(it)) }
            ?: accountRegion.country?.let { AppText.get(R.string.settings_apple_region_follow_account, appleRegionName(it)) }
            ?: AppText.get(R.string.settings_apple_region_follow),
        onClick = { regionPickerOpen = true },
    )
    if (regionPickerOpen) AppleRegionPicker(app, accountRegion.country, state.login == AppleLoginState.SignedIn,
        onDismiss = { regionPickerOpen = false })
    TextButton(onClick = { licenseOpen = true }, modifier = Modifier.padding(horizontal = Dimens.Page)) {
        Text(AppText.get(R.string.settings_apple_runtime_license))
    }
    if (licenseOpen) {
        val licenseText = remember(app) { app.assets.open("licenses/hiro-agpl-3.0-only.txt").bufferedReader().use { it.readText() } }
        AlertDialog(onDismissRequest = { licenseOpen = false },
            title = { Text(AppText.get(R.string.settings_apple_runtime_license)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(AppText.get(R.string.settings_apple_runtime_license_notice))
                Text(licenseText)
            } },
            confirmButton = { TextButton(onClick = {
                uriHandler.openUri("https://github.com/kid141252010/Fantastic-Android/tree/" +
                    BuildConfig.GIT_SHA.takeUnless { it == "local" }.orEmpty().ifEmpty { "feat/apple-hiro-runtime" })
            }) { Text(AppText.get(R.string.settings_apple_runtime_license_source)) } },
            dismissButton = { TextButton(onClick = { licenseOpen = false }) { Text(AppText.get(R.string.settings_apple_runtime_license_close)) } })
    }
    if (BuildConfig.DEBUG) AppleLoginDiagnostics(app, state, progress)
    challenge?.let { pending ->
        var values by remember(pending) { mutableStateOf(pending.fields.map { it.initialValue }) }
        var answering by remember(pending) { mutableStateOf(false) }
        val isSms = pending.kind == AppleChallengeKind.SmsCode
        val isPhones = pending.kind == AppleChallengeKind.TrustedPhones
        val isVerification = isSms || pending.kind == AppleChallengeKind.Verification ||
            pending.kind == AppleChallengeKind.DeviceOnly
        var showOptions by remember(pending) { mutableStateOf(false) }
        val isProtocol = pending.kind == AppleChallengeKind.Protocol
        fun answer(selectedButton: Int, dismissed: Boolean = false) {
            if (answering || runtime.challenge.value !== pending) return
            val submitted = when {
                dismissed -> emptyList()
                isVerification && selectedButton == 1 -> listOf("")
                else -> values
            }
            if (!pending.accepts(selectedButton, submitted, dismissed)) return
            answering = true
            values = pending.fields.map { "" }
            scope.launch {
                try {
                    if (!runtime.answerChallenge(pending, selectedButton, submitted, dismissed) && runtime.challenge.value === pending)
                        failed = true
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
                finally { answering = false }
            }
        }
        AlertDialog(onDismissRequest = { answer(-1, dismissed = true) },
            title = { Column {
                Text(pending.title.ifBlank { AppText.get(R.string.settings_apple_runtime_challenge) })
                Text(AppText.get(R.string.settings_apple_runtime_challenge_origin),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            } },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                when (pending.kind) {
                    AppleChallengeKind.TrustedPhones -> {
                        Text(AppText.get(R.string.apple_sms_choose))
                        pending.buttons.dropLast(1).forEachIndexed { index, button ->
                            TextButton(enabled = !answering, onClick = { answer(index) }) {
                                val label = if (index == 0 && pending.message == "sent") R.string.apple_sms_existing
                                    else R.string.apple_sms_send
                                Text(AppText.get(label, button.title))
                            }
                        }
                    }
                    AppleChallengeKind.SmsCode -> Text(AppText.get(R.string.apple_sms_sent, pending.message))
                    AppleChallengeKind.DeviceOnly -> if (pending.message.isNotEmpty()) {
                        val reason = if (pending.message == "sms_init_denied") R.string.apple_sms_init_denied
                            else R.string.apple_sms_fallback
                        Text(AppText.get(reason))
                        if (BuildConfig.DEBUG) CopyAppleLoginDiagnostics(R.string.apple_sms_copy_diagnostics, runtime::loginDiagnostics)
                    }
                    else -> if (pending.message.isNotBlank()) Text(pending.message)
                }
                if (isProtocol) Text(AppText.get(R.string.settings_apple_runtime_dialog_notice),
                    modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                pending.fields.forEachIndexed { index, field ->
                    val invalidCode = isVerification && values[index].isNotEmpty() &&
                        (values[index].length != 6 || values[index].any { it !in '0'..'9' })
                    val fallbackLabel = when {
                        isVerification -> R.string.settings_apple_runtime_verification
                        pending.kind == AppleChallengeKind.Credentials && index == 0 -> R.string.settings_apple_runtime_username
                        pending.kind == AppleChallengeKind.Credentials -> R.string.settings_apple_runtime_password
                        else -> R.string.settings_apple_runtime_response
                    }
                    OutlinedTextField(value = values[index], onValueChange = { updated ->
                        values = values.mapIndexed { position, value -> if (position == index) updated else value }
                    }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !answering,
                        isError = invalidCode, label = { Text(field.label.ifBlank { AppText.get(fallbackLabel) }) },
                        visualTransformation = if (field.secure) PasswordVisualTransformation()
                            else androidx.compose.ui.text.input.VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = when (field.keyboardType) {
                            1 -> KeyboardType.Email
                            2 -> if (field.secure) KeyboardType.NumberPassword else KeyboardType.Number
                            else -> if (field.secure) KeyboardType.Password else KeyboardType.Text
                        }))
                    if (invalidCode) Text(AppText.get(R.string.settings_apple_runtime_code_six_digits),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    if (isVerification && !answering && !invalidCode && values[index].isNotEmpty()) {
                        Text(AppText.get(R.string.settings_apple_runtime_code_entered),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (pending.kind == AppleChallengeKind.Verification) {
                    if (!showOptions) {
                        TextButton(enabled = !answering, onClick = { showOptions = true }) {
                            Text(AppText.get(R.string.apple_sms_missing))
                        }
                    } else {
                        Text(AppText.get(R.string.apple_sms_notice), style = MaterialTheme.typography.bodySmall)
                        TextButton(enabled = !answering, onClick = { answer(1) }) {
                            Text(AppText.get(R.string.apple_sms_switch))
                        }
                    }
                }
                if (isSms || isPhones) {
                    TextButton(enabled = !answering, onClick = { answer(pending.buttons.lastIndex) }) {
                        Text(AppText.get(R.string.apple_sms_back))
                    }
                }
                if (pending.buttons.any { !it.supported })
                    Text(AppText.get(R.string.settings_apple_runtime_action_unsupported), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                if (answering) LinearProgressIndicator(Modifier.fillMaxWidth())
            } },
            confirmButton = { Column {
                pending.buttons.forEachIndexed { index, button ->
                    if (!isPhones && (isProtocol || index == 0)) TextButton(
                        enabled = !answering && pending.accepts(index, values, dismissed = false),
                        onClick = { answer(index) },
                    ) { Text(button.title.ifBlank { AppText.get(R.string.settings_apple_runtime_submit) }) }
                }
            } },
            dismissButton = { TextButton(enabled = !answering, onClick = { answer(-1, dismissed = true) }) {
                Text(if (!isProtocol && !isPhones) pending.buttons[1].title.ifBlank { AppText.get(R.string.settings_apple_runtime_cancel) }
                    else AppText.get(R.string.settings_apple_runtime_cancel))
            } })
    }
}

private fun progressLabel(progress: AppleLoginProgress?): Int? = when (progress) {
    AppleLoginProgress.AwaitingCode -> R.string.settings_apple_runtime_code_requested
    AppleLoginProgress.Submitted -> R.string.settings_apple_runtime_code_submitted
    AppleLoginProgress.SmsVerified -> R.string.settings_apple_runtime_sms_verified
    AppleLoginProgress.AccountVerified -> R.string.settings_apple_runtime_account_verified
    AppleLoginProgress.MusicAuthorized -> R.string.settings_apple_runtime_music_authorized
    null -> null
}

private fun accountStateLabel(state: AppleRuntimeSnapshot): String = AppText.get(when (state.availability) {
    AppleRuntimeAvailability.Unsupported -> R.string.settings_apple_runtime_unsupported
    AppleRuntimeAvailability.Starting -> R.string.settings_apple_runtime_starting
    AppleRuntimeAvailability.Disconnected -> R.string.settings_apple_runtime_disconnected
    AppleRuntimeAvailability.Failed -> R.string.settings_apple_runtime_failed
    AppleRuntimeAvailability.Ready -> when (state.login) {
        AppleLoginState.SignedIn -> R.string.settings_apple_runtime_signed_in
        AppleLoginState.Authenticating -> R.string.settings_apple_runtime_authenticating
        AppleLoginState.Challenge -> R.string.settings_apple_runtime_challenge
        AppleLoginState.Invalidating -> R.string.settings_apple_runtime_invalidating
        else -> R.string.settings_apple_runtime_signed_out
    }
})

private fun accountErrorLabel(state: AppleRuntimeSnapshot): String? {
    val diagnostic = state.diagnostic ?: return null
    val message = when {
        diagnostic == "apple_session_migration_required" -> R.string.settings_apple_runtime_error_migration
        diagnostic == "apple_profile_provision_failed" -> R.string.settings_apple_runtime_error_provision
        diagnostic == "apple_sap_failed" -> R.string.settings_apple_runtime_error_sap
        diagnostic == "apple_store_bag_failed" -> R.string.settings_apple_runtime_error_bag
        diagnostic == "apple_profile_challenge_unexpected" -> R.string.settings_apple_runtime_error_device
        diagnostic == "apple_store_region_failed" -> R.string.settings_apple_runtime_error_region
        diagnostic == "apple_verification_rejected" -> R.string.settings_apple_runtime_error_code
        diagnostic == "apple_store_session_rejected" -> R.string.settings_apple_runtime_error_session
        diagnostic == "apple_store_response_invalid" || diagnostic == "apple_http_body_invalid" ->
            R.string.settings_apple_runtime_error_reply
        diagnostic.startsWith("apple_store_http_") || diagnostic.startsWith("apple_http_") ->
            R.string.settings_apple_runtime_error_connection
        diagnostic == "apple_store_login_unconfirmed" -> R.string.settings_apple_runtime_error_store
        diagnostic == "apple_store_sms_unconfirmed" || diagnostic == "apple_store_verification_unconfirmed" ->
            R.string.settings_apple_runtime_error_unconfirmed
        diagnostic == "apple_store_account_mismatch" -> R.string.settings_apple_runtime_error_mismatch
        diagnostic == "apple_store_cookie_invalid" || diagnostic == "apple_store_session_incomplete" ->
            R.string.settings_apple_runtime_error_incomplete
        diagnostic == "apple_auth_action_unsupported" -> R.string.settings_apple_runtime_error_action
        diagnostic == "apple_session_storage_failed" -> R.string.settings_apple_runtime_error_storage
        diagnostic == "apple_amp_token_failed" -> R.string.settings_apple_runtime_error_amp
        diagnostic == "apple_session_validation_deferred" -> R.string.settings_apple_runtime_error_deferred
        diagnostic == "apple_fps_failed" -> R.string.settings_apple_runtime_error_fps
        diagnostic == "apple_cbc_error" -> R.string.settings_apple_runtime_error_cbc
        diagnostic == "apple_auth_rejected_response_4" -> R.string.settings_apple_runtime_error_response4
        diagnostic == "apple_auth_rejected" || diagnostic.startsWith("apple_auth_rejected_") -> R.string.settings_apple_runtime_error_rejected
        diagnostic == "apple_auth_flow_unavailable" -> R.string.settings_apple_runtime_error_unavailable
        diagnostic == "apple_login_cancelled" -> R.string.settings_apple_runtime_error_cancelled
        diagnostic == "apple_verification_invalid" -> R.string.settings_apple_runtime_error_verification
        diagnostic == "apple_auth_account_missing" -> R.string.settings_apple_runtime_error_account
        state.login == AppleLoginState.Failed -> R.string.settings_apple_runtime_error_generic
        else -> return null
    }
    return AppText.get(message)
}

@Composable
private fun AppleLoginDiagnostics(app: FantasticApp, state: AppleRuntimeSnapshot, progress: AppleLoginProgress?) {
    val loginTrace by app.appleRuntime.loginTrace.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(horizontal = Dimens.Page)) {
        Text(AppText.get(R.string.settings_apple_runtime_debug_details))
    }
    if (!expanded) return
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.accountKey?.let {
                Text(AppText.get(R.string.settings_apple_runtime_account_key, it), style = MaterialTheme.typography.bodySmall)
            }
            state.diagnostic?.let {
                Text(AppText.get(R.string.settings_apple_runtime_diagnostic, it), style = MaterialTheme.typography.bodySmall)
            }
            Text(AppText.get(R.string.settings_apple_runtime_trace_title), style = MaterialTheme.typography.titleSmall)
            Text(AppText.get(R.string.settings_apple_runtime_trace_notice),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            Text(AppText.get(progressLabel(progress) ?: R.string.settings_apple_runtime_code_not_requested),
                style = MaterialTheme.typography.bodySmall)
            Text(loginTrace.joinToString("\n") { "${it.stage}=${it.value}" }, style = MaterialTheme.typography.bodySmall)
            CopyAppleLoginDiagnostics(R.string.settings_playback_copy, app.appleRuntime::loginDiagnostics)
        }
    }
}

@Composable
private fun CopyAppleLoginDiagnostics(@androidx.annotation.StringRes label: Int, diagnostics: () -> String) {
    val clipboard = LocalClipboardManager.current
    TextButton(onClick = {
        clipboard.setText(AnnotatedString(buildString {
            appendLine("Fantastic Apple login ${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA})")
            append(diagnostics())
        }))
    }) { Text(AppText.get(label)) }
}
