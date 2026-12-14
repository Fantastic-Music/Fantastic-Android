package io.github.kid141252010.fantastic.apple.runtime

import org.json.JSONObject

internal enum class AppleRuntimeAvailability(val wire: Int) {
    Unsupported(0),
    Starting(1),
    Ready(2),
    Disconnected(3),
    Failed(4);

    companion object {
        fun fromWire(value: Int): AppleRuntimeAvailability = entries.firstOrNull { it.wire == value } ?: Failed
    }
}

internal enum class AppleLoginState(val wire: Int) {
    SignedOut(0),
    Authenticating(1),
    Challenge(2),
    SignedIn(3),
    Invalidating(4),
    Failed(5);

    companion object {
        fun fromWire(value: Int): AppleLoginState = entries.firstOrNull { it.wire == value } ?: Failed
    }
}

internal enum class AppleEntitlementState(val wire: Int) {
    Unknown(0),
    Active(1),
    Inactive(2);

    companion object {
        fun fromWire(value: Int): AppleEntitlementState = entries.firstOrNull { it.wire == value } ?: Unknown
    }
}

internal data class AppleRuntimeSnapshot(
    val availability: AppleRuntimeAvailability,
    val login: AppleLoginState,
    val entitlement: AppleEntitlementState,
    val mediaCapabilityMask: Int,
    val accountKey: String?,
    val displayName: String?,
    val storefront: String?,
    val runtimeEpoch: Long,
    val loginGeneration: Long = 0L,
    val diagnostic: String?,
) {
    companion object {
        val starting = AppleRuntimeSnapshot(
            availability = AppleRuntimeAvailability.Starting,
            login = AppleLoginState.SignedOut,
            entitlement = AppleEntitlementState.Unknown,
            mediaCapabilityMask = 0,
            accountKey = null,
            displayName = null,
            storefront = null,
            runtimeEpoch = 0L,
            diagnostic = "service_not_bound",
        )

        fun fromWire(
            availability: Int,
            login: Int,
            entitlement: Int,
            mediaCapabilityMask: Int,
            accountKey: String?,
            displayName: String?,
            storefront: String?,
            runtimeEpoch: Long,
            loginGeneration: Long,
            diagnostic: String?,
        ) = AppleRuntimeSnapshot(
            AppleRuntimeAvailability.fromWire(availability),
            AppleLoginState.fromWire(login),
            AppleEntitlementState.fromWire(entitlement),
            mediaCapabilityMask,
            accountKey?.takeIf(String::isNotBlank),
            displayName?.takeIf(String::isNotBlank),
            storefront?.takeIf(String::isNotBlank),
            runtimeEpoch,
            loginGeneration,
            diagnostic?.takeIf(String::isNotBlank),
        )
    }
}

internal enum class AppleChallengeKind(val wire: Int) {
    Credentials(1), Verification(2), Protocol(3), TrustedPhones(4), SmsCode(5), DeviceOnly(6);
}

/** Ephemeral form contents: never log, serialize to preferences, or use saveable UI state. */
internal class AppleChallengeField(
    val label: String,
    val keyboardType: Int,
    val secure: Boolean,
    val initialValue: String,
)

internal class AppleChallengeButton(val title: String, val action: String) {
    val supported: Boolean get() = action == "native"
}

internal class AppleRuntimeChallenge private constructor(
    val id: Long,
    val kind: AppleChallengeKind,
    val title: String,
    val message: String,
    val fields: List<AppleChallengeField>,
    val buttons: List<AppleChallengeButton>,
    val runtimeEpoch: Long,
    val loginGeneration: Long,
) {
    fun accepts(selectedButton: Int, values: List<String>, dismissed: Boolean): Boolean {
        if (dismissed) return selectedButton == -1 && values.isEmpty()
        if (selectedButton !in buttons.indices || !buttons[selectedButton].supported || values.size != fields.size) return false
        return when (kind) {
            AppleChallengeKind.Credentials -> selectedButton == 0 && values[0].isNotBlank() && values[1].isNotEmpty()
            AppleChallengeKind.TrustedPhones -> values.isEmpty()
            AppleChallengeKind.Verification, AppleChallengeKind.SmsCode, AppleChallengeKind.DeviceOnly ->
                if (selectedButton == 1) kind != AppleChallengeKind.DeviceOnly && values.single().isEmpty()
                else selectedButton == 0 && values.single().length == 6 && values.single().all { it in '0'..'9' }
            AppleChallengeKind.Protocol -> true
        }
    }

    companion object {
        fun fromWire(id: Long, kind: Int, title: String, message: String,
            labels: Array<out String>, keyboards: IntArray, secure: BooleanArray, values: Array<out String>,
            choices: Array<out String>, actions: Array<out String>, epoch: Long, generation: Long): AppleRuntimeChallenge {
            val formKind = requireNotNull(AppleChallengeKind.entries.firstOrNull { it.wire == kind })
            require(id > 0 && labels.size == keyboards.size && labels.size == secure.size && labels.size == values.size)
            require(choices.size == actions.size)
            require(formKind != AppleChallengeKind.Credentials || (labels.size == 2 && choices.size == 2))
            when (formKind) {
                AppleChallengeKind.Verification, AppleChallengeKind.SmsCode, AppleChallengeKind.DeviceOnly ->
                    require(labels.size == 1 && choices.size == 2)
                AppleChallengeKind.TrustedPhones -> require(labels.isEmpty() && choices.size in 2..33)
                else -> Unit
            }
            return AppleRuntimeChallenge(id, formKind, title, message,
                labels.indices.map { AppleChallengeField(labels[it], keyboards[it], secure[it], values[it]) },
                choices.indices.map { AppleChallengeButton(choices[it], actions[it]) }, epoch, generation)
        }
    }
}

/** Fixed vocabulary only; protocol stage values contain no remote response text. */
internal fun isAppleLoginStage(stage: String?, value: Int): Boolean = when (stage) {
    "hiro_sms_error" -> value in -99999..99999 && value != 0
    "hiro_sms_lookup", "hiro_sms_decode", "hiro_sms_init", "hiro_sms_proof", "hiro_sms_confirm",
    "hiro_sms_session", "hiro_sms_phones", "hiro_sms_send", "hiro_sms_verify", "hiro_sms_store" -> value in 1..2
    "hiro_sms_lookup_reply", "hiro_sms_auth_reply" -> value in 1..5
    "hiro_sms_missing_endpoint" -> value in 1..4
    "hiro_sms_certificate", "hiro_sms_tls", "hiro_sms_dns", "hiro_sms_timeout", "hiro_sms_connect",
    "hiro_sms_io", "hiro_sms_invalid_response", "hiro_sms_invalid_request" -> value == 1
    "hiro_sms_http" -> value in 100..599
    "hiro_store_switch" -> value == 1
    "hiro_catalog_token", "hiro_music_token",
    "hiro_bag", "hiro_provision", "hiro_sap", "hiro_store_login", "hiro_verification", "hiro_amp" -> value in 1..2
    else -> false
}

internal data class AppleLoginTraceEvent(val stage: String, val value: Int)

internal enum class AppleLoginProgress { AwaitingCode, Submitted, SmsVerified, AccountVerified, MusicAuthorized }

/** Only these non-sensitive milestones are forwarded to the release settings UI. */
internal fun appleLoginProgress(stage: String, value: Int): AppleLoginProgress? = when (stage) {
    "hiro_verification" -> if (value == 1) AppleLoginProgress.AwaitingCode else AppleLoginProgress.Submitted
    "hiro_sms_verify" -> if (value == 2) AppleLoginProgress.SmsVerified else null
    "hiro_store_login" -> if (value == 2) AppleLoginProgress.AccountVerified else null
    "hiro_amp" -> if (value == 2) AppleLoginProgress.MusicAuthorized else null
    else -> null
}

private val APPLE_LOGIN_DIAGNOSTICS = setOf(
    "apple_auth_rejected", "apple_auth_flow_unavailable", "apple_login_cancelled",
    "apple_verification_invalid", "apple_auth_account_missing", "apple_login_failed",
    "apple_login_in_progress", "apple_login_superseded", "apple_device_source_required",
    "apple_login_service_unavailable", "apple_auth_action_unsupported",
    "apple_auth_credentials_failed", "apple_auth_protocol_failed", "apple_device_identifier_unavailable",
    "apple_session_migration_required", "apple_profile_provision_failed", "apple_sap_failed",
    "apple_store_bag_failed", "apple_store_response_invalid", "apple_store_region_failed",
    "apple_profile_challenge_unexpected", "apple_verification_rejected", "apple_store_session_rejected",
    "apple_http_failed", "apple_http_redirect_invalid", "apple_http_url_invalid", "apple_http_body_invalid",
    "apple_store_login_unconfirmed", "apple_store_verification_unconfirmed", "apple_store_sms_unconfirmed",
    "apple_store_account_mismatch", "apple_store_session_incomplete", "apple_store_cookie_invalid",
    "apple_store_request_failed", "apple_http_request_invalid", "apple_http_method_invalid",
    "apple_plist_invalid", "apple_profile_invalid", "apple_session_storage_failed",
    "apple_amp_token_failed", "apple_fps_failed", "apple_cbc_error",
)
private val APPLE_STORE_HTTP = Regex("apple_store_http_[1-5][0-9]{2}")
private val APPLE_AUTH_REJECTION_CODE = Regex("apple_auth_rejected_(?:-?\\d+|response_-?\\d+)")

internal fun isAppleLoginDiagnostic(value: String): Boolean =
    value in APPLE_LOGIN_DIAGNOSTICS || APPLE_AUTH_REJECTION_CODE.matches(value) || APPLE_STORE_HTTP.matches(value)

/** Non-secret identity retained for one authenticated runtime session. */
internal class AppleDeviceSession internal constructor(
    internal val epoch: Long,
    internal val generation: Long,
    val accountKey: String,
    internal val revision: Long,
)

internal data class AppleDeviceTransport(
    val accountId: String,
    val storefront: String,
    val developerToken: String,
    val musicUserToken: String,
    val runtimeEpoch: Long,
    val sessionGeneration: Long,
    internal val requestRevision: Long,
) {
    override fun toString(): String = "AppleDeviceTransport(accountId=$accountId, runtimeEpoch=$runtimeEpoch, sessionGeneration=$sessionGeneration)"
}

internal fun AppleRuntimeSnapshot.publicJson(): String = JSONObject().apply {
    put("availability", availability.wire)
    put("login", login.wire)
    put("entitlement", entitlement.wire)
    put("mediaCapabilityMask", mediaCapabilityMask)
    put("accountKey", accountKey ?: JSONObject.NULL)
    put("displayName", displayName ?: JSONObject.NULL)
    put("storefront", storefront ?: JSONObject.NULL)
    put("runtimeEpoch", runtimeEpoch)
    put("loginGeneration", loginGeneration)
    put("diagnostic", diagnostic ?: JSONObject.NULL)
}.toString()

internal fun publicRuntimeSnapshot(json: String): AppleRuntimeSnapshot = JSONObject(json).let {
    AppleRuntimeSnapshot.fromWire(
        it.getInt("availability"), it.getInt("login"), it.getInt("entitlement"),
        it.getInt("mediaCapabilityMask"), it.optString("accountKey").takeUnless { v -> v == "null" },
        it.optString("displayName").takeUnless { v -> v == "null" },
        it.optString("storefront").takeUnless { v -> v == "null" },
        it.getLong("runtimeEpoch"), it.getLong("loginGeneration"),
        it.optString("diagnostic").takeUnless { v -> v == "null" },
    )
}

/** Only non-secret, machine-readable diagnostics may reach public state. */
internal fun safeRuntimeDiagnostic(value: String): String =
    value.takeIf { it.matches(Regex("[a-z][a-z0-9_-]{0,95}")) } ?: "native_operation_failed"

