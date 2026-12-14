/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/auth/store.py and session.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: Android/store-only Kotlin login, session and signed requests.
 */
package io.github.kid141252010.fantastic.apple.hiro

import org.json.JSONObject

internal const val HIRO_STORE_AGENT = "Music/6.0 Android/14 model/Pixel 8 build/1447 (dt:66)"

internal class HiroStoreSession(
    val guid: String,
    val userAgent: String,
    val machineId: String,
    var storefront: String,
    val cookies: HiroCookieJar,
    val account: MutableMap<String, Any?>,
) {
    val dsid: String get() = account["dsPersonId"].hiroString()
    val passwordToken: String get() = account["passwordToken"].hiroString()

    /** Sensitive representation, for the caller's Keystore-encrypted envelope only. */
    fun toJson(): JSONObject = JSONObject().put("guid", guid).put("userAgent", userAgent)
        .put("machineId", machineId).put("storefront", storefront).put("cookies", cookies.toJson())
        .put("account", JSONObject(persistableAccount(account)))

    fun clear() { cookies.clear(); account.clear() }

    companion object {
        fun fromJson(json: JSONObject): HiroStoreSession {
            try {
                val account = persistableAccount(HiroPlist.jsonMap(json.getJSONObject("account")))
                val result = HiroStoreSession(json.getString("guid"), json.getString("userAgent"), json.getString("machineId"),
                    json.getString("storefront"), HiroCookieJar.fromJson(json.getJSONArray("cookies")), account)
                if (result.dsid.isEmpty() || result.passwordToken.isEmpty() || result.guid.length != 111 || result.machineId.isEmpty() || result.storefront.isEmpty()) throw HiroError("apple_session_unreadable")
                return result
            } catch (failure: HiroError) { throw failure }
            catch (_: Exception) { throw HiroError("apple_session_unreadable") }
        }
    }
}

/** Only the credentials and subscription fields consumed by this port survive login. */
private fun persistableAccount(source: Map<String, Any?>): MutableMap<String, Any?> {
    val output = linkedMapOf<String, Any?>()
    for (key in listOf("dsPersonId", "passwordToken")) {
        val value = source[key].hiroString()
        if (value.isNotEmpty()) output[key] = value
    }
    val nested = source["account"].hiroMap()
    for (key in listOf("subscriptionStatus", "accountFlags")) {
        val raw = (source[key] ?: nested?.get(key)).hiroMap() ?: continue
        output[key] = if (key == "accountFlags") raw.filter { it.key in ACCOUNT_FLAGS && it.value is Boolean }
            else cleanSubscription(raw)
    }
    return output
}

private val ACCOUNT_FLAGS = setOf("isDisabledAccount", "isRestrictedAccount", "isInBadCredit", "isInRestrictedRegion", "isManagedAccount", "underThirteen", "hasAgreedToTerms", "isInFamily", "hasSubscriptionFamilySharingEnabled")
private val SUBSCRIPTION_FIELDS = setOf("status", "reason", "expirationDate", "isAutoRenewEnabled", "isInFreeTrial", "isInFreePeriod", "isFamilySubscription", "isPurchaser", "isActive", "isSubscribed", "active", "subscribed")
private fun cleanSubscription(raw: Map<String, Any?>): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
    raw.forEach { (key, value) ->
        if (key in SUBSCRIPTION_FIELDS && (value is Boolean || value is Number || value is String && value.length <= 64 && '@' !in value)) put(key, value)
    }
    raw["music"].hiroMap()?.let { put("music", cleanSubscription(it)) }
}

// Store header includes a numeric region followed by an optional routing suffix.
private val storeLanguages = mapOf(
    "143441" to "en-US", "143442" to "fr-FR", "143443" to "de-DE", "143444" to "en-GB",
    "143445" to "de-AT", "143446" to "nl-BE", "143447" to "fi-FI", "143448" to "el-GR",
    "143449" to "en-IE", "143450" to "it-IT", "143451" to "fr-LU", "143452" to "nl-NL",
    "143453" to "pt-PT", "143454" to "es-ES", "143455" to "en-CA", "143456" to "sv-SE",
    "143457" to "nb-NO", "143458" to "da-DK", "143459" to "de-CH", "143460" to "en-AU",
    "143461" to "en-NZ", "143462" to "ja-JP", "143463" to "zh-HK", "143464" to "en-SG",
    "143465" to "zh-CN", "143466" to "ko-KR", "143467" to "en-IN", "143468" to "es-MX",
    "143469" to "ru-RU", "143470" to "zh-TW", "143471" to "vi-VN", "143472" to "en-ZA",
    "143473" to "ms-MY", "143474" to "en-PH", "143475" to "th-TH", "143476" to "id-ID",
    "143478" to "pl-PL", "143479" to "ar-SA", "143480" to "tr-TR", "143481" to "ar-AE",
    "143482" to "hu-HU", "143483" to "es-CL", "143489" to "cs-CZ", "143491" to "he-IL",
    "143492" to "uk-UA", "143501" to "es-CO", "143503" to "pt-BR", "143505" to "es-AR",
    "143507" to "es-PE", "143515" to "zh-MO", "143516" to "ar-EG", "143561" to "en-NG",
)

// Locale/time zone pairs follow Hiro auth/profile.py.
private val storeZones = mapOf(
    "en-US" to "America/New_York", "en-GB" to "Europe/London", "zh-CN" to "Asia/Shanghai",
    "ja-JP" to "Asia/Tokyo", "zh-HK" to "Asia/Hong_Kong", "zh-MO" to "Asia/Macau",
    "zh-TW" to "Asia/Taipei", "ko-KR" to "Asia/Seoul", "de-DE" to "Europe/Berlin",
    "fr-FR" to "Europe/Paris", "en-AU" to "Australia/Sydney", "en-CA" to "America/Toronto",
    "it-IT" to "Europe/Rome", "es-ES" to "Europe/Madrid", "nl-NL" to "Europe/Amsterdam",
    "pt-BR" to "America/Sao_Paulo", "es-MX" to "America/Mexico_City", "en-IN" to "Asia/Kolkata",
    "en-SG" to "Asia/Singapore", "en-NZ" to "Pacific/Auckland", "sv-SE" to "Europe/Stockholm",
    "nb-NO" to "Europe/Oslo", "da-DK" to "Europe/Copenhagen", "fi-FI" to "Europe/Helsinki",
    "de-AT" to "Europe/Vienna", "de-CH" to "Europe/Zurich", "nl-BE" to "Europe/Brussels",
    "en-IE" to "Europe/Dublin", "pt-PT" to "Europe/Lisbon", "el-GR" to "Europe/Athens",
    "fr-LU" to "Europe/Luxembourg", "tr-TR" to "Europe/Istanbul", "ru-RU" to "Europe/Moscow",
    "vi-VN" to "Asia/Ho_Chi_Minh", "en-ZA" to "Africa/Johannesburg", "ms-MY" to "Asia/Kuala_Lumpur",
    "en-PH" to "Asia/Manila", "th-TH" to "Asia/Bangkok", "id-ID" to "Asia/Jakarta",
    "pl-PL" to "Europe/Warsaw", "ar-SA" to "Asia/Riyadh", "ar-AE" to "Asia/Dubai",
    "hu-HU" to "Europe/Budapest", "es-CL" to "America/Santiago", "cs-CZ" to "Europe/Prague",
    "he-IL" to "Asia/Jerusalem", "uk-UA" to "Europe/Kyiv", "es-CO" to "America/Bogota",
    "es-AR" to "America/Argentina/Buenos_Aires", "es-PE" to "America/Lima", "ar-EG" to "Africa/Cairo",
    "en-NG" to "Africa/Lagos",
)

internal fun storeTimeZone(locale: String): String = storeZones[locale] ?: storeZones.getValue("en-US")

internal fun storeLanguage(storefront: String): String =
    storeLanguages[storefront.substringBefore('-').substringBefore(',')] ?: "en-US"

internal class HiroStoreClient(val http: HiroHttp, initialProfile: HiroDeviceProfile?) {
    var currentProfile = initialProfile
        private set
    val profile: HiroDeviceProfile get() = currentProfile ?: throw HiroError("apple_profile_provision_failed")
    var sap: HiroSapSession? = null
    private var bag: Map<String, Any?>? = null
    private var storefront = initialProfile?.storefront ?: "143441"
    internal fun cachedBagEndpoint(name: String): String? = bag?.get(name) as? String

    fun loadBag(): Map<String, Any?> {
        bag?.let { return it }
        var url = "https://init.itunes.apple.com/bag.xml?ix=6&format=json&locale=${storeLanguage(storefront)}"
        for (hop in 0..3) {
            val response = http.request(url, headers = mapOf("User-Agent" to HIRO_STORE_AGENT))
            if (response.status in HiroOkHttp.REDIRECTS) {
                if (hop == 3) throw HiroError("apple_store_bag_failed")
                url = HiroUrls.redirect(url, response.header("Location"))
                continue
            }
            if (response.status != 200) throw HiroError("apple_store_bag_failed", response.status)
            val document = try { HiroPlist.decode(response.body) } catch (_: HiroError) { throw HiroError("apple_store_bag_failed") }
            val loaded = document["urlBag"].hiroMap() ?: document
            storefront = loaded["storeFrontId"].hiroString().let { id -> if (id.isEmpty()) storefront else id + loaded["storefront-header-suffix"].hiroString() }
            bag = loaded
            return loaded
        }
        throw HiroError("apple_store_bag_failed")
    }

    fun baseHeaders(region: String = storefront): MutableMap<String, String> = linkedMapOf(
        "User-Agent" to HIRO_STORE_AGENT,
        "Content-Type" to "application/x-apple-plist",
        "Accept-Language" to storeLanguage(region),
        "X-Apple-Store-Front" to region,
    ).apply {
        currentProfile?.let {
            put("X-Apple-AMD-M", it.machineIdHeader())
            put("X-Apple-AMD", it.otpHeader())
        }
    }

    fun login(
        username: String,
        password: String,
        identity: HiroIdentity,
        verification: (HiroPrompt) -> HiroAnswer,
        stage: (String, Int) -> Unit,
    ): HiroStoreSession {
        if (username.isEmpty() || password.isEmpty()) throw HiroError("apple_auth_credentials_failed")
        val signer = sap ?: throw HiroError("apple_sap_failed")
        val loginUrl = loadBag()["authenticateAccount"] as? String ?: throw HiroError("apple_store_bag_failed")
        HiroUrls.requireApple(loginUrl)
        var url = loginUrl
        val jar = HiroCookieJar()
        var code = ""
        var sms: HiroSmsCredential? = null
        var smsTried = false
        var retried = false
        var switched = false
        var redirects = 0
        while (true) {
            val credential = sms
            val payload = linkedMapOf<String, Any>(
                "attempt" to if (code.isEmpty() && !retried) "1" else "2",
                "appleId" to username,
                "password" to (credential?.token ?: (password + code)),
                "rmp" to "0",
                "createSession" to "true",
                "why" to "signIn",
                "guid" to (currentProfile?.guid ?: identity.wrapperGuid),
            )
            if (credential != null) {
                payload["credentialSource"] = 5
                payload["isSilentAuthentication"] = false
            }
            val body = HiroPlist.encode(payload)
            val response = try {
                val headers = baseHeaders()
                if (credential != null) headers["X-DSID"] = credential.dsid
                jar.headerFor(url).takeIf { it.isNotEmpty() }?.let { headers["Cookie"] = it }
                headers["X-Apple-ActionSignature"] = HiroCrypto.b64(signer.sign(body))
                http.request(url, body, headers, "POST")
            } finally { body.fill(0) }
            jar.updateFromHeaders(url, response.headers)
            if (response.status == 302 || response.status == 307) {
                if (++redirects > 3) throw HiroError("apple_http_redirect_invalid")
                url = HiroUrls.redirect(url, response.header("Location"))
                continue
            }
            if (response.status != 200) throw HiroError("apple_store_http_${response.status}", response.status)
            val result = try {
                HiroPlist.decode(response.body)
            } catch (_: HiroError) {
                throw HiroError("apple_store_response_invalid")
            } finally {
                response.body.fill(0)
            }
            val next = response.header("x-set-apple-store-front").trim()
            val region = next.ifEmpty { response.header("x-apple-store-front").trim() }.ifEmpty { storefront }
            if (response.header("X-Apple-AMD-Action").trim().equals("SP", true) ||
                result["customerMessage"].hiroString().startsWith("AMD-Action::SP")) {
                // Never overwrite a provisioned identity, even if challenged again.
                if (currentProfile != null || code.isNotEmpty()) throw HiroError("apple_profile_challenge_unexpected")
                stage("hiro_provision", 1)
                currentProfile = HiroProvisioning.provisionStore(http, identity, loadBag(), region, response.header("X-Apple-AMD-Data"))
                storefront = region
                stage("hiro_provision", 2)
                continue
            }
            val action = result["action"].hiroMap()
            val allowed = when (result["m-allowed"]) {
                true, 1, 1L, "1", "true" -> true
                else -> false
            }
            val acceptedAction = action?.get("kind") == "SetUserAndReset" || result["action"] == null || action?.isEmpty() == true
            if (allowed && acceptedAction && result["dsPersonId"].hiroString().isNotEmpty() && result["passwordToken"].hiroString().isNotEmpty()) {
                if (credential != null) {
                    hiroCheck(result["dsPersonId"].hiroString() == credential.dsid, "apple_store_account_mismatch")
                    stage("hiro_sms_store", 2)
                }
                jar.mergeBodyCookies(url, result["cookies"])
                if (currentProfile == null) {
                    // Some endpoints accept the account without an inline device challenge.
                    stage("hiro_provision", 1)
                    currentProfile = HiroProvisioning.provisionStore(http, identity, loadBag(), region)
                    stage("hiro_provision", 2)
                }
                storefront = region
                return HiroStoreSession(profile.guid, HIRO_STORE_AGENT, profile.machineIdHeader(), region, jar, persistableAccount(result))
            }
            val failure = result["failureType"].hiroString()
            val error = result["errorCode"].hiroString()
            if (action?.get("kind") == "SetUserAndReset" && failure.isEmpty() && error.isEmpty() &&
                next.isNotEmpty() && next != storefront) {
                if (switched) throw HiroError("apple_store_region_failed")
                switched = true
                storefront = next
                code = ""
                stage("hiro_store_switch", 1)
                continue
            }
            val challenge = error == "-22947" ||
                failure.isEmpty() && result["customerMessage"] == "MZFinance.BadLogin.Configurator_message"
            if (challenge) {
                if (code.isNotEmpty() || credential != null) throw HiroError("apple_verification_rejected")
                var answer = verification(if (smsTried) HiroPrompt.Fallback.Back else HiroPrompt.Device)
                if (answer.button == 1 && !smsTried) {
                    smsTried = true
                    var fallback = HiroPrompt.Fallback.Back
                    sms = try {
                        val device = currentProfile ?: HiroProvisioning.provisionStore(http, identity, loadBag(), region)
                            .also { currentProfile = it }
                        HiroSmsLogin(http, device, region, stage).authenticate(username, password, verification)
                    } catch (failure: HiroError) {
                        if (failure.diagnostic == "apple_login_cancelled") throw failure
                        fallback = if (failure.diagnostic == "apple_sms_init_denied") {
                            HiroPrompt.Fallback.InitDenied
                        } else HiroPrompt.Fallback.Failed
                        if (failure.httpStatus in 100..599) stage("hiro_sms_http", failure.httpStatus)
                        null
                    }
                    if (sms != null) {
                        stage("hiro_sms_store", 1)
                        jar.clear()
                        url = loginUrl
                        retried = false
                        continue
                    }
                    answer = verification(fallback)
                }
                code = answer.code.filterNot { it.isWhitespace() }
                if (code.length != 6 || code.any { it !in '0'..'9' }) throw HiroError("apple_verification_invalid")
                continue
            }
            if (credential == null && failure == "-5000" && !retried && code.isEmpty()) { retried = true; continue }
            val reason = error.toIntOrNull() ?: failure.toIntOrNull()
            // Keep the failed step when Apple supplies no numeric reason. Never pass through reply text.
            throw HiroError(when {
                reason != null -> "apple_auth_rejected_$reason"
                !acceptedAction -> "apple_auth_action_unsupported"
                allowed -> "apple_store_session_incomplete"
                credential != null -> "apple_store_sms_unconfirmed"
                code.isNotEmpty() -> "apple_store_verification_unconfirmed"
                else -> "apple_store_login_unconfirmed"
            })
        }
    }

    fun request(session: HiroStoreSession, url: String, body: ByteArray = byteArrayOf(), method: String = "GET", headers: Map<String, String> = emptyMap(), signData: ByteArray? = null, sign: Boolean = true, followRedirects: Boolean = true): HiroHttpResponse {
        var target = if ("://" in url) url else loadBag()[url] as? String ?: throw HiroError("apple_store_request_failed")
        var verb = method.uppercase(java.util.Locale.ROOT)
        var payload = body
        var signaturePayload = signData
        for (hop in 0..3) {
            HiroUrls.requireApple(target)
            if (session.dsid.isEmpty() || session.passwordToken.isEmpty()) throw HiroError("apple_store_request_failed")
            val final = baseHeaders(session.storefront)
            if (verb == "GET" && headers.keys.none { it.equals("Content-Type", true) }) final.remove("Content-Type")
            for ((name, value) in headers) {
                if (name.lowercase(java.util.Locale.ROOT) !in SERVICE_HEADERS) {
                    final.keys.firstOrNull { it.equals(name, true) }?.let { final.remove(it) }
                    final[name] = value
                }
            }
            final["User-Agent"] = session.userAgent
            final["X-Dsid"] = session.dsid
            final["X-Token"] = session.passwordToken
            final["X-Apple-Store-Front"] = session.storefront
            session.cookies.headerFor(target).takeIf { it.isNotEmpty() }?.let { final["Cookie"] = it }
            if (sign) final["X-Apple-ActionSignature"] = HiroCrypto.b64((sap ?: throw HiroError("apple_sap_failed")).sign(signaturePayload ?: payload))
            val response = http.request(target, payload, final, verb)
            session.cookies.updateFromHeaders(target, response.headers)
            if (response.status == 401 || response.status == 403) throw HiroError("apple_store_session_rejected", response.status)
            if (response.status !in HiroOkHttp.REDIRECTS || !followRedirects) return response
            if (hop == 3) throw HiroError("apple_http_redirect_invalid")
            target = HiroUrls.redirect(target, response.header("Location"))
            if (response.status == 303 || (response.status in setOf(301, 302) && verb == "POST")) {
                verb = "GET"
                payload = byteArrayOf()
                signaturePayload = null
            }
        }
        throw HiroError("apple_store_request_failed")
    }

    private companion object {
        val SERVICE_HEADERS = setOf("x-token", "x-dsid", "cookie", "x-apple-actionsignature", "x-apple-amd", "x-apple-amd-m", "x-apple-store-front", "user-agent", "host")
    }
}

/** Authentication and entitlement are deliberately different: inactive subscriptions do not log out. */
internal class HiroSubscriptionPrecheck(val status: Int, val active: Boolean?, val restricted: Boolean = false)

internal fun precheckSubscription(client: HiroStoreClient, session: HiroStoreSession): Int = precheckSubscriptionDetails(client, session).status

internal fun precheckSubscriptionDetails(client: HiroStoreClient, session: HiroStoreSession): HiroSubscriptionPrecheck {
    subscriptionState(session.account)?.let { return it }
    for (endpoint in listOf("getSubscriptionStatusSrv", "account-flags")) {
        // SAP restore/login loads the bag first; do not spend the two-probe budget loading one here.
        val target = client.cachedBagEndpoint(endpoint) ?: continue
        val response = try { client.request(session, target, headers = mapOf("Accept" to "application/json, text/xml, */*"), followRedirects = false) }
        catch (failure: HiroError) {
            if (failure.diagnostic == "apple_login_cancelled") throw failure
            if (failure.diagnostic == "apple_store_session_rejected") return HiroSubscriptionPrecheck(failure.httpStatus, null)
            continue
        }
        if (response.status != 200) continue
        val document = try { HiroPlist.decode(response.body) } catch (_: HiroError) { continue }
        // A body-level rejection is not invented HTTP 401/403, nor a positive authentication proof.
        if (document["failureType"].hiroString().isNotEmpty() || document["errorCode"].hiroString() !in setOf("", "0") ||
            document["status"].let { it is Number && it.toLong() != 0L }) continue
        subscriptionState(document)?.let { result ->
            persistableAccount(document).filterKeys { it in setOf("subscriptionStatus", "accountFlags") }.forEach { (key, value) -> session.account[key] = value }
            if (document["subscriptionStatus"] == null && document["music"].hiroMap() != null) session.account["subscriptionStatus"] = cleanSubscription(document)
            return result
        }
        if (endpoint == "account-flags" && document["accountFlags"].hiroMap() != null) {
            session.account["accountFlags"] = document["accountFlags"].hiroMap()!!.filter { it.key in ACCOUNT_FLAGS && it.value is Boolean }
            return HiroSubscriptionPrecheck(200, null)
        }
    }
    return HiroSubscriptionPrecheck(0, null)
}

private fun subscriptionState(doc: Map<String, Any?>): HiroSubscriptionPrecheck? {
    val account = doc["account"].hiroMap()
    val flags = (doc["accountFlags"] ?: account?.get("accountFlags")).hiroMap()
    if (listOf("isDisabledAccount", "isRestrictedAccount", "isInBadCredit", "isInRestrictedRegion").any { flags?.get(it) == true }) return HiroSubscriptionPrecheck(200, false, true)
    val root = (doc["subscriptionStatus"] ?: account?.get("subscriptionStatus")).hiroMap() ?: doc
    val music = root["music"].hiroMap() ?: root
    val expiry = (music["expirationDate"] ?: root["expirationDate"]).hiroString().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val expired = expiry?.let { (if (it > 1e11) it else it * 1000) <= System.currentTimeMillis() } ?: false
    when ((music["status"] as? String)?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "enabled", "active", "subscribed", "trial", "in_trial", "grace_period" -> return HiroSubscriptionPrecheck(200, !expired)
        "expired", "lapsed", "billing_retry_expired", "disabled", "inactive", "none", "not_subscribed", "notsubscribed", "unsubscribed", "canceled", "cancelled", "revoked", "suspended" -> return HiroSubscriptionPrecheck(200, false)
    }
    for (key in listOf("isSubscribed", "isActive", "active", "subscribed")) (music[key] as? Boolean)?.let { return HiroSubscriptionPrecheck(200, it && !expired) }
    return if (expired) HiroSubscriptionPrecheck(200, false) else null
}
