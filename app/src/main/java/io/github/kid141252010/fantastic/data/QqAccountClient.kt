package io.github.kid141252010.fantastic.data

import android.os.SystemClock
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.security.SecureRandom
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Independent protocol implementation; no upstream implementation code is incorporated.
 * Membership and ordinary audio requests follow the Android protocol.
 * Account flags do not authorize a song: its full-file grant is checked separately.
 * Source evidence is not live-account or device validation.
 * No credential, login ticket, or private response goes to Fantastic.
 */
internal class QqAccountClient(private val store: ProviderAccountStore) : ProviderSmsAccountClient, ProviderOnlineLibraryAdapter {
    override val provider = MusicProvider.QQ
    override val source = Source.QQ
    override val supportsPlaylistTrackRemoval: Boolean = true
    override val supportsPrivatePlaylistCreation: Boolean = false

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val deviceId = buildString(10) { repeat(10) { append(random.nextInt(10)) } }
    private val loginMutex = Mutex()
    private val loginStateLock = Any()
    private var pending: PendingLogin? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private val mutationHttp = http.newBuilder().addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (!response.isSuccessful) {
            val code = response.code.toLong()
            response.close()
            // Prevent OkHttp's implicit 503 follow-up from resending a committed mutation.
            throw RequestFailure(OnlineLibraryFailureReason.Http, "QQ 写入请求未成功", code)
        }
        response
    }.build()

    override suspend fun beginLogin(): ProviderQrChallenge = loginOperation("qr_begin") {
        createChallenge(store.generation(provider))
    }

    private suspend fun createChallenge(startGeneration: Long): ProviderQrChallenge = loginMutex.withLock {
        val challenge = newLogin(startGeneration, LoginKind.Qr)
        try {
            challenge.step = "qr_bootstrap"
            val bootstrap = XLOGIN.toHttpUrl().newBuilder()
                .addQueryParameter("appid", APP_ID)
                .addQueryParameter("daid", DAID)
                .addQueryParameter("style", "40")
                .addQueryParameter("target", "self")
                .addQueryParameter("s_url", LOGIN_JUMP)
                .addQueryParameter("pt_3rd_aid", THIRD_APP_ID)
                .build()
            val initialized = exchange(loginRequest(bootstrap), challenge.http, MAX_BOOTSTRAP_BYTES, challenge)
            requireLoginSuccess(initialized, challenge)
            challenge.loginSignature = challenge.cookies.value(QR_SHOW.toHttpUrl(), "pt_login_sig")
                ?.takeIf(::cookieValue) ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
            challenge.jsVersion = LOGIN_VERSION.find(initialized.bytes.toString(Charsets.UTF_8))?.groupValues?.get(1)
                ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
            challenge.step = "qr_image"
            val url = QR_SHOW.toHttpUrl().newBuilder()
                .addQueryParameter("appid", APP_ID)
                .addQueryParameter("e", "2")
                .addQueryParameter("l", "M")
                .addQueryParameter("s", "3")
                .addQueryParameter("d", "72")
                .addQueryParameter("v", "4")
                .addQueryParameter("t", "0.${random.nextInt(Int.MAX_VALUE)}")
                .addQueryParameter("daid", DAID)
                .addQueryParameter("pt_3rd_aid", THIRD_APP_ID)
                .addQueryParameter("u1", LOGIN_JUMP)
                .build()
            val response = exchange(loginRequest(url), challenge.http, MAX_QR_BYTES, challenge)
            requireLoginSuccess(response, challenge)
            challenge.signature = challenge.cookies.value(QR_SHOW.toHttpUrl(), "qrsig")
                ?.takeIf(::cookieValue) ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
            val image = response.bytes
            if (image.size < PNG_SIGNATURE.size || !PNG_SIGNATURE.indices.all { image[it] == PNG_SIGNATURE[it] }) {
                throw loginError(challenge.step, ProviderLoginFailure.Protocol)
            }
            currentCoroutineContext().ensureActive()
            ensureLogin(challenge)
            ProviderQrChallenge(provider, challenge.id, qrContent = "", imageBytes = image)
        } catch (cancelled: CancellationException) {
            discardLogin(challenge)
            throw cancelled
        } catch (error: ProviderLoginException) {
            discardLogin(challenge)
            throw error
        } catch (_: Exception) {
            val failedAt = challenge.step
            discardLogin(challenge)
            throw loginError(failedAt, ProviderLoginFailure.Protocol)
        }
    }

    override suspend fun pollLogin(challengeId: String): ProviderLoginPoll = loginOperation("qr_poll") {
        loginMutex.withLock {
            val challenge = currentLogin(challengeId, LoginKind.Qr)
            if (SystemClock.elapsedRealtime() - challenge.createdAt >= QR_LIFETIME_MS) {
                discardLogin(challenge)
                return@withLock ProviderLoginPoll.Expired
            }
            challenge.step = "qr_poll"
            val url = QR_POLL.toHttpUrl().newBuilder()
                .addQueryParameter("u1", LOGIN_JUMP)
                .addQueryParameter("ptqrtoken", token(challenge.signature, 0).toString())
                .addQueryParameter("ptredirect", "0")
                .addQueryParameter("h", "1")
                .addQueryParameter("t", "1")
                .addQueryParameter("g", "1")
                .addQueryParameter("from_ui", "1")
                .addQueryParameter("ptlang", "2052")
                .addQueryParameter("action", "0-0-${System.currentTimeMillis()}")
                .addQueryParameter("js_ver", challenge.jsVersion)
                .addQueryParameter("js_type", "1")
                .addQueryParameter("login_sig", challenge.loginSignature)
                .addQueryParameter("pt_uistyle", "40")
                .addQueryParameter("aid", APP_ID)
                .addQueryParameter("daid", DAID)
                .addQueryParameter("pt_3rd_aid", THIRD_APP_ID)
                .addQueryParameter("has_onekey", "1")
                .build()
            val response = exchange(loginRequest(url), challenge.http, MAX_LOGIN_BYTES, challenge)
            requireLoginSuccess(response, challenge)
            ensureLogin(challenge)
            val callback = callbackArguments(response.bytes.toString(Charsets.UTF_8))
            when (callback[0]) {
                "66" -> ProviderLoginPoll.Waiting
                "67" -> ProviderLoginPoll.Scanned
                "65" -> {
                    discardLogin(challenge)
                    ProviderLoginPoll.Expired
                }
                "0" -> {
                    val account = try {
                        finishLogin(challenge, callback[2])
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: ProviderLoginException) {
                        discardLogin(challenge)
                        throw error
                    } catch (_: Exception) {
                        val failedAt = challenge.step
                        discardLogin(challenge)
                        throw loginError(failedAt, ProviderLoginFailure.Protocol)
                    }
                    discardLogin(challenge)
                    ProviderLoginPoll.Complete(account)
                }
                else -> {
                    discardLogin(challenge)
                    throw loginError("qr_poll", ProviderLoginFailure.Rejected, businessCode = callback[0].toIntOrNull())
                }
            }
        }
    }

    override suspend fun cancelLogin(challengeId: String) = cancelPending(challengeId, LoginKind.Qr)

    override suspend fun beginPhoneLogin(phone: String, countryCode: String): ProviderPhoneChallenge = loginOperation("sms_send") {
        val number = phone.trim()
        val area = countryCode.trim().removePrefix("+")
        if (area != "86" || number.length != 11 || number.firstOrNull() != '1' || number.any { it !in '0'..'9' }) {
            throw loginError("sms_send", ProviderLoginFailure.InvalidInput)
        }
        loginMutex.withLock {
            val challenge = newLogin(store.generation(provider), LoginKind.Phone, number, area)
            sendPhoneChallenge(challenge)
        }
    }

    override suspend fun resumePhoneLogin(challengeId: String): ProviderPhoneChallenge = loginOperation("sms_send") {
        loginMutex.withLock {
            val challenge = currentLogin(challengeId, LoginKind.Phone)
            if (!challenge.awaitingSmsVerification) throw loginError("sms_send", ProviderLoginFailure.InvalidInput)
            sendPhoneChallenge(challenge)
        }
    }

    private suspend fun sendPhoneChallenge(challenge: PendingLogin): ProviderPhoneChallenge {
        try {
            challenge.step = "sms_send"
            musicu(
                "music.login.LoginServer", "SendPhoneAuthCode",
                buildJsonObject {
                    put("tmeAppid", "qqmusic")
                    put("phoneNo", challenge.phone)
                    put("areaCode", challenge.countryCode)
                },
                session = null, context = GatewayContext.Phone, challenge = challenge,
            )
            currentCoroutineContext().ensureActive()
            ensureLogin(challenge)
            challenge.awaitingSmsVerification = false
            return ProviderPhoneChallenge(provider, challenge.id)
        } catch (error: Exception) {
            if (error !is ProviderLoginException || error.verification == null) discardLogin(challenge)
            throw error
        }
    }

    override suspend fun completePhoneLogin(challengeId: String, code: String): ProviderAccountSummary = loginOperation("sms_verify") {
        val verificationCode = code.trim()
        if (verificationCode.length !in 4..8 || verificationCode.any { it !in '0'..'9' }) {
            throw loginError("sms_verify", ProviderLoginFailure.InvalidInput)
        }
        loginMutex.withLock {
            val challenge = currentLogin(challengeId, LoginKind.Phone)
            try {
                challenge.step = "sms_verify"
                val data = musicu(
                    "music.login.LoginServer", "Login",
                    buildJsonObject {
                        put("code", verificationCode)
                        put("phoneNo", challenge.phone)
                        put("loginMode", 1)
                    },
                    session = null, context = GatewayContext.Phone, challenge = challenge,
                )
                val loginType = data.number("loginType")?.toString()?.takeIf { it == "1" || it == "2" }
                    ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
                saveLogin(challenge, data, loginType, "3")
            } catch (error: CancellationException) {
                discardLogin(challenge)
                throw error
            } catch (error: ProviderLoginException) {
                if (error.failure == ProviderLoginFailure.Expired || error.failure == ProviderLoginFailure.VerificationRequired) {
                    discardLogin(challenge)
                }
                throw error
            } finally {
                // Successful publication changes generation. An invalid code remains retryable.
                if (store.generation(provider) != challenge.startGeneration) discardLogin(challenge)
            }
        }
    }

    override suspend fun cancelPhoneLogin(challengeId: String) = cancelPending(challengeId, LoginKind.Phone)

    private fun newLogin(generation: Long, kind: LoginKind, phone: String = "", countryCode: String = ""): PendingLogin {
        val cookies = LoginCookies()
        val challenge = PendingLogin(
            UUID.randomUUID().toString(), http.newBuilder().cookieJar(cookies).build(), cookies,
            SystemClock.elapsedRealtime(), generation, kind, phone, countryCode,
        )
        synchronized(loginStateLock) {
            pending?.cancel()
            pending = challenge
        }
        return challenge
    }

    private fun currentLogin(id: String, kind: LoginKind): PendingLogin {
        val challenge = synchronized(loginStateLock) { pending?.takeIf { it.id == id && it.kind == kind } }
            ?: throw loginError(if (kind == LoginKind.Phone) "sms_verify" else "qr_poll", ProviderLoginFailure.Expired)
        ensureLogin(challenge)
        return challenge
    }

    private fun cancelPending(id: String, kind: LoginKind) = synchronized(loginStateLock) {
        pending?.takeIf { it.id == id && it.kind == kind }?.let {
            it.cancel()
            pending = null
        }
        Unit
    }

    private fun ensureLogin(challenge: PendingLogin) = synchronized(loginStateLock) {
        if (pending !== challenge || challenge.cancelled || store.generation(provider) != challenge.startGeneration) {
            throw loginError(challenge.step, ProviderLoginFailure.Expired)
        }
    }

    private fun discardLogin(challenge: PendingLogin) = synchronized(loginStateLock) {
        challenge.cancel()
        if (pending === challenge) pending = null
    }

    private suspend fun finishLogin(challenge: PendingLogin, callbackUrl: String): ProviderAccountSummary {
        challenge.step = "qr_ticket"
        val callback = checkedUrl(callbackUrl, "ssl.ptlogin2.graph.qq.com", "/check_sig")
        val uin = callback.queryParameter("uin")?.takeIf { positiveId(it) != null }
            ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        val signature = callback.queryParameter("ptsigx")?.takeIf { ticket(it, 2048) }
            ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        val checkUrl = CHECK_SIG.toHttpUrl().newBuilder()
            .addQueryParameter("uin", uin)
            .addQueryParameter("pttype", "1")
            .addQueryParameter("service", "ptqrlogin")
            .addQueryParameter("nodirect", "0")
            .addQueryParameter("ptsigx", signature)
            .addQueryParameter("s_url", LOGIN_JUMP)
            .addQueryParameter("ptlang", "2052")
            .addQueryParameter("ptredirect", "100")
            .addQueryParameter("aid", APP_ID)
            .addQueryParameter("daid", DAID)
            .addQueryParameter("j_later", "0")
            .addQueryParameter("low_login_hour", "0")
            .addQueryParameter("regmaster", "0")
            .addQueryParameter("pt_login_type", "3")
            .addQueryParameter("pt_aid", "0")
            .addQueryParameter("pt_aaid", "16")
            .addQueryParameter("pt_light", "0")
            .addQueryParameter("pt_3rd_aid", THIRD_APP_ID)
            .build()
        val checked = exchange(loginRequest(checkUrl), challenge.http, MAX_LOGIN_BYTES, challenge)
        if (checked.status !in 200..299 && checked.status !in REDIRECT_STATUSES) {
            throw loginError(challenge.step, ProviderLoginFailure.Http, httpStatus = checked.status)
        }
        val key = challenge.cookies.value(AUTHORIZE.toHttpUrl(), "p_skey")
            ?.takeIf(::cookieValue) ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        challenge.step = "qr_authorize"
        val state = UUID.randomUUID().toString()
        val form = FormBody.Builder()
            .add("response_type", "code")
            .add("client_id", THIRD_APP_ID)
            .add("redirect_uri", MUSIC_REDIRECT)
            .add("scope", "get_user_info,get_app_friends")
            .add("state", state)
            .add("switch", "")
            .add("from_ptlogin", "1")
            .add("src", "1")
            .add("update_auth", "1")
            .add("openapi", "1010_1030")
            .add("g_tk", token(key, 5381).toString())
            .add("auth_time", System.currentTimeMillis().toString())
            .add("ui", UUID.randomUUID().toString())
            .build()
        val authorized = exchange(
            loginRequest(AUTHORIZE.toHttpUrl()).newBuilder()
                .header("Referer", "https://graph.qq.com/")
                .post(form).build(),
            challenge.http, MAX_LOGIN_BYTES, challenge,
        )
        if (authorized.status !in REDIRECT_STATUSES) {
            if (authorized.status !in 200..299) {
                throw loginError(challenge.step, ProviderLoginFailure.Http, httpStatus = authorized.status)
            }
            throw loginError(challenge.step, ProviderLoginFailure.Rejected)
        }
        val redirect = checkedUrl(authorized.headers["Location"].orEmpty(), "y.qq.com", "/portal/wx_redirect.html")
        if (redirect.queryParameter("state") != state) throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        val code = redirect.queryParameter("code")?.takeIf { ticket(it, 2048) }
            ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        challenge.step = "qr_exchange"
        val data = musicu(
            "QQConnectLogin.LoginServer", "QQLogin", buildJsonObject { put("code", code) },
            session = null, challenge = challenge,
        )
        return saveLogin(challenge, data, "2")
    }

    private suspend fun saveLogin(challenge: PendingLogin, data: JsonObject, loginType: String, loginMethod: String? = null): ProviderAccountSummary {
        val musicId = data.text("str_musicid").ifEmpty { data.text("musicid") }.takeIf { positiveId(it) != null }
            ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        val musicKey = data.text("musickey").ifEmpty { data.text("qm_keyst") }
            .takeIf(::cookieValue) ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        val credentials = mutableMapOf(
            "musicid" to musicId, "musickey" to musicKey, "login_type" to loginType, "guid" to deviceId,
            "mobile_guid" to UUID.randomUUID().toString().replace("-", ""),
        )
        if (loginMethod != null) credentials["login_method"] = loginMethod
        data.text("encryptUin").takeIf(::encryptedUin)?.let { credentials["encrypt_uin"] = it }
        if (loginType == "1") {
            credentials["wxopenid"] = data.text("openid").takeIf(::cookieValue)
                ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
            credentials["wxrefresh_token"] = data.text("refresh_token").takeIf(::cookieValue)
                ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
        }
        val session = ProviderAccountSession(
            provider = provider, accountId = musicId,
            displayName = data.text("nick").takeIf { it.isNotBlank() }?.take(MAX_TEXT_LENGTH) ?: musicId,
            credentials = credentials, membership = MembershipState.Unknown,
        )
        currentCoroutineContext().ensureActive()
        return synchronized(loginStateLock) {
            ensureLogin(challenge)
            store.saveIfGeneration(session, challenge.startGeneration)
        }
    }

    private suspend fun <T> loginOperation(step: String, operation: suspend () -> T): T = try {
        operation()
    } catch (error: CancellationException) {
        throw error
    } catch (error: ProviderLoginException) {
        throw error
    } catch (_: Exception) {
        // Never expose response text, credentials or a URL carried by a transport exception.
        throw loginError(step, ProviderLoginFailure.Protocol)
    }

    private fun loginError(
        step: String, failure: ProviderLoginFailure, httpStatus: Int? = null, businessCode: Int? = null,
        verification: ProviderWebLoginChallenge? = null, verificationHost: String? = null,
        networkIssue: ProviderLoginNetworkIssue? = null,
    ) = ProviderLoginException(provider, step, failure, httpStatus, businessCode, verification, verificationHost, networkIssue)

    private fun networkIssue(error: IOException): ProviderLoginNetworkIssue {
        var cause: Throwable? = error
        while (cause != null) {
            when (cause) {
                is UnknownHostException -> return ProviderLoginNetworkIssue.Dns
                is SocketTimeoutException, is InterruptedIOException -> return ProviderLoginNetworkIssue.Timeout
                is SSLException -> return ProviderLoginNetworkIssue.Tls
                is NoRouteToHostException, is ConnectException -> return ProviderLoginNetworkIssue.Connect
                is SocketException -> return ProviderLoginNetworkIssue.Socket
                is ProtocolException -> return ProviderLoginNetworkIssue.HttpProtocol
            }
            cause = cause.cause
        }
        return ProviderLoginNetworkIssue.Other
    }

    private fun responseReadIssue(error: IOException): ProviderLoginNetworkIssue =
        networkIssue(error).takeUnless { it == ProviderLoginNetworkIssue.Other } ?: ProviderLoginNetworkIssue.ResponseRead

    private fun requireLoginSuccess(reply: Reply, challenge: PendingLogin) {
        if (reply.status !in 200..299) throw loginError(challenge.step, ProviderLoginFailure.Http, httpStatus = reply.status)
    }

    override suspend fun refreshMembership(accountId: String): ProviderAccountSummary {
        val session = requireSession(accountId)
        val data = musicu(
            "VipLogin.VipLoginInter", "vip_login_base", buildJsonObject {}, session, GatewayContext.Mobile,
        )
        val identity = data["identity"] as? JsonObject ?: throw protocolError()
        // Missing primitive flags use the mobile model's zero defaults. The identity
        // object itself must exist; conditional ad rights are not a subscription.
        val vip = identity.flag("vip")
        val svip = data.flag("svip")
        val hugeVip = identity.flag("HugeVip")
        val eight = identity.flag("eight")
        val twelve = identity.flag("twelve")
        val couple = if (identity.containsKey("CPLoverFlag")) {
            identity.number("CPLoverFlag")?.takeIf { it in 0..3 } ?: throw protocolError()
        } else 0L
        val adVip = identity.flag("AdVipFlag")
        val active = vip == true || svip == true || hugeVip == true || eight == true ||
            twelve == true || couple == 3L
        val state = when {
            active -> MembershipState.Active
            vip == false && svip == false && hugeVip == false && eight == false &&
                twelve == false && couple != 3L && adVip == false -> MembershipState.Inactive
            else -> MembershipState.Unknown
        }
        val expirations = ArrayList<Long>(6)
        var expiryMissing = false
        fun addExpiry(enabled: Boolean, source: JsonObject, field: String) {
            if (!enabled) return
            val expiry = source.expiry(field)
            if (expiry == null) expiryMissing = true else expirations.add(expiry)
        }
        addExpiry(vip == true, identity, "overdate")
        addExpiry(svip == true, data, "send")
        addExpiry(hugeVip == true, identity, "HugeVipEnd")
        addExpiry(eight == true, identity, "eightEnd")
        addExpiry(twelve == true, identity, "twelveEnd")
        addExpiry(couple == 3L, identity, "CPLoverEnd")
        val expiresAt = if (expiryMissing) null else expirations.maxOrNull()
        if (active && expiresAt != null && expiresAt <= System.currentTimeMillis()) {
            throw IOException("QQ 会员标志与到期时间不一致，请在官方客户端检查后重试")
        }
        currentCoroutineContext().ensureActive()
        return store.updateMembership(session, state, expiresAt)
    }

    private fun JsonObject.flag(key: String): Boolean? {
        if (!containsKey(key)) return false
        return when (number(key)) {
            0L -> false
            1L -> true
            else -> throw protocolError()
        }
    }

    private fun JsonObject.expiry(key: String): Long? {
        if (!containsKey(key)) return null
        val value = text(key)
        if (value.isEmpty() || value == "0" || value == "-1") return null
        val seconds = value.toLongOrNull()
        if (seconds != null) {
            if (seconds !in 1..MAX_EXPIRY_SECONDS) throw protocolError()
            return seconds * 1000L
        }
        try {
            // [INFERENCE] Unzoned provider dates use China time, never the device's zone.
            val date = when (value.length) {
                10 -> LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE).atStartOfDay()
                19 -> LocalDateTime.parse(value, EXPIRY_FORMAT)
                else -> throw protocolError()
            }
            return date.atZone(PROVIDER_ZONE).toInstant().toEpochMilli().takeIf { it > 0 } ?: throw protocolError()
        } catch (_: DateTimeException) {
            throw protocolError()
        }
    }

    /** First mixed-feed page only; playlist cards are containers, not daily-song arrays. */
    override suspend fun recommendations(): ProviderRecommendations {
        val session = requireSession()
        val feed = musicu(
            "music.recommend.RecommendFeed", "get_recommend_feed",
            buildJsonObject {
                put("direction", 0)
                put("page", 1)
                put("v_cache", JsonArray(emptyList()))
                put("v_uniq", JsonArray(emptyList()))
                put("s_num", 0)
            },
            session, context = GatewayContext.Webkit,
        )
        val ids = ArrayList<Long>()
        val playlists = ArrayList<PersonalizedPlaylist>()
        var cardCount = 0
        for (shelf in feed.array("v_shelf")) {
            for (niche in shelf.objectValue().array("v_niche")) {
                for (entry in niche.objectValue().array("v_card")) {
                    if (++cardCount > MAX_FEED_CARDS) throw protocolError()
                    val card = entry.objectValue()
                    when (card.number("type")) {
                        200L -> ids += positiveId(card.text("id")) ?: throw protocolError()
                        500L -> {
                            val id = card.text("id").takeIf { positiveId(it) != null } ?: throw protocolError()
                            val title = card.text("title").takeIf { it.isNotBlank() } ?: throw protocolError()
                            playlists.add(PersonalizedPlaylist(
                                provider, id, title.take(MAX_TEXT_LENGTH), artworkUrl = artworkUrl(card.text("cover")),
                                // subtitle may name a song in an entrance card; it is not a creator.
                            ))
                        }
                    }
                }
            }
        }
        val songs = try {
            providerRequest(chain = 3, source = 2) { tracksById(ids.distinct(), session) }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { emptyMap() }
        ensureSession(session)
        return ProviderRecommendations(ids.mapNotNull(songs::get), playlists.toList())
    }

    override suspend fun playlistTracks(id: String, accountId: String): List<Track> {
        val playlistId = positiveId(id) ?: throw IOException("QQ 歌单 ID 必须是有效数字 ID")
        val session = requireSession(accountId)
        val data = musicu(
            "music.srfDissInfo.aiDissInfo", "uniform_get_Dissinfo",
            buildJsonObject {
                put("disstid", playlistId)
                put("enc_host_uin", "")
                put("tag", 1)
                put("userinfo", 1)
                put("song_begin", 0)
                put("song_num", PLAYLIST_LIMIT)
                put("onlysonglist", 0)
                put("orderlist", 1)
            },
            session,
        )
        val entries = data.array("songlist")
        // No source-backed pagination/total contract is available for this method.
        // At the request boundary, fail rather than expose a potentially truncated list.
        if (entries.size >= PLAYLIST_LIMIT) {
            throw IOException("QQ 歌单达到单次读取上限，尚不支持可靠分页；请使用少于 1000 首的歌单")
        }
        val ids = entries.map { entry ->
            val song = songObject(entry.objectValue())
            positiveId(song.text("id").ifEmpty { song.text("songid") }) ?: throw protocolError()
        }
        val tracks = tracksById(ids.distinct(), session)
        ensureSession(session)
        // Keep provider order and repeated entries, never turn a numeric ID into a MID.
        return ids.map(tracks::getValue)
    }

    override fun currentAccount(): OnlineAccountKey? {
        val generation = store.generation(provider)
        val session = store.session(provider) ?: return null
        return OnlineAccountKey(source, session.accountId, generation, sessionId = session.sessionId)
            .takeIf { store.generation(provider) == generation && store.session(provider)?.sessionId == session.sessionId }
    }

    private fun librarySession(account: OnlineAccountKey): ProviderAccountSession {
        if (account.source != source || account.storefront.isNotEmpty() || currentAccount() != account) {
            throw RequestFailure(OnlineLibraryFailureReason.AccountChanged, "QQ 音乐资料库账号或会话已更新，请刷新后重试")
        }
        return requireSession(account.accountId)
    }

    private suspend fun libraryRequest(
        account: OnlineAccountKey, module: String, method: String, param: JsonObject,
        context: GatewayContext = GatewayContext.Music,
    ): JsonObject {
        currentCoroutineContext().ensureActive()
        val session = librarySession(account)
        return musicu(module, method, param, session, context, expectedAccount = account).also { librarySession(account) }
    }

    override suspend fun writablePlaylists(account: OnlineAccountKey): List<OnlineLibraryResource> =
        ownedPlaylists(account).filter { it.dirId > 0 && it.dirId !in 201L..206L }.map { it.resource() }

    private data class PlaylistOwner(val accountId: String? = null, val encryptedUin: String? = null)

    private data class LibraryPlaylist(
        val tid: Long, val dirId: Long, val owner: PlaylistOwner, val title: String,
        val artwork: String? = null, val favorite: Boolean = false,
        val ownedByCurrentAccount: Boolean = false,
    ) {
        val id: String get() = tid.toString()
        fun resource() = OnlineLibraryResource(
            OnlineResourceKind.Playlist, id, title = title, artwork = artwork,
            favorite = favorite, writeId = dirId.toString(),
        )
    }

    private fun JsonObject.libraryText(vararg fields: String): String =
        fields.firstNotNullOfOrNull { text(it).takeIf(String::isNotBlank) }?.take(300) ?: throw protocolError()

    private fun JsonObject.libraryFlag(field: String): Boolean = when (text(field)) {
        "true", "1" -> true
        "false", "0" -> false
        else -> throw protocolError()
    }

    private fun JsonObject.libraryTotal(field: String): Int = number(field)
        ?.takeIf { it in 0..LIBRARY_LIMIT }?.toInt() ?: throw protocolError()

    private fun incompleteLibrary(): Nothing = throw RequestFailure(
        OnlineLibraryFailureReason.Incomplete, "QQ 列表分页不完整或读取期间发生变化，保留原有镜像",
    )

    private fun playlistSummary(value: JsonObject, account: OnlineAccountKey, owned: Boolean): LibraryPlaylist {
        val tid = positiveId(value.text("tid").ifEmpty { value.text("id") }.ifEmpty { value.text("dissid") })
            ?: throw protocolError()
        val dir = value.number("dirid") ?: value.number("dirId") ?: throw protocolError()
        if (dir < 0) throw protocolError()
        val rawOwner = value.text("uin")
        val owner = if (owned) {
            if (positiveId(rawOwner) == null) throw protocolError()
            if (rawOwner != account.accountId) identityMismatch()
            PlaylistOwner(accountId = rawOwner)
        } else {
            PlaylistOwner(encryptedUin = requireEncryptedIdentity(rawOwner))
        }
        if (value.containsKey("invalid") && value.libraryFlag("invalid")) incompleteLibrary()
        return LibraryPlaylist(
            tid, dir, owner, value.libraryText("title", "dissname", "name", "dirName"),
            artworkUrl(value.text("picurl").ifEmpty { value.text("picUrl") }.ifEmpty { value.text("cover") })
                ?.takeIf { it.length <= 2000 },
            favorite = !owned || dir == 201L,
            ownedByCurrentAccount = owned,
        )
    }

    private suspend fun ownedPlaylists(account: OnlineAccountKey): List<LibraryPlaylist> {
        val data = libraryRequest(account, "music.musicasset.PlaylistBaseRead", "GetPlaylistByUin",
            buildJsonObject { put("uin", account.accountId) })
        val entries = data.array("v_playlist")
        if (!data.libraryFlag("bFinish") || entries.size != data.libraryTotal("total")) incompleteLibrary()
        val playlists = entries.map { playlistSummary(it.objectValue(), account, owned = true) }
        if (playlists.map { it.tid }.distinct().size != playlists.size) incompleteLibrary()
        return playlists
    }

    private suspend fun playlistPage(
        account: OnlineAccountKey, tid: Long, dirId: Long, begin: Int, size: Int, euin: String = "",
    ): JsonObject = libraryRequest(account, "music.srfDissInfo.DissInfo", "CgiGetDiss", buildJsonObject {
        put("disstid", tid)
        put("dirid", dirId)
        put("song_begin", begin)
        put("song_num", size)
        put("tag", 1)
        put("userinfo", 1)
        put("orderlist", 1)
        put("onlysonglist", 0)
        if (euin.isNotEmpty()) put("enc_host_uin", euin)
    }).also {
        for (field in listOf("code", "subcode")) {
            val code = it.number(field) ?: if (it.containsKey(field)) throw protocolError() else continue
            if (code != 0L) throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 歌单读取被拒绝", code)
        }
    }

    private fun playlistInfo(
        data: JsonObject,
        account: OnlineAccountKey,
        favorite: Boolean,
        expected: LibraryPlaylist? = null,
    ): LibraryPlaylist {
        val info = data["dirinfo"] as? JsonObject ?: throw protocolError()
        val creator = info["creator"] as? JsonObject ?: throw protocolError()
        val tid = positiveId(info.text("id").ifEmpty { info.text("tid") }.ifEmpty { info.text("dissid") })
            ?: throw protocolError()
        val dir = info.number("dirid") ?: info.number("dirId") ?: throw protocolError()
        val creatorId = creator.text("musicid")
        val ownerId = if (creatorId == "0" && !favorite && expected != null &&
            expected.ownedByCurrentAccount && expected.owner.accountId == account.accountId &&
            expected.tid == tid && expected.dirId == dir && info.number("dir_show") == 2L &&
            info.number("owndir") == 1L) {
            account.accountId
        } else creatorId.takeIf { positiveId(it) != null } ?: throw protocolError()
        val encrypted = creator.text("encrypt_uin").takeIf(String::isNotEmpty)?.let(::requireEncryptedIdentity)
        if (dir < 0) throw protocolError()
        if (favorite && (ownerId != account.accountId || dir != 201L)) identityMismatch()
        val playlist = LibraryPlaylist(tid, dir, PlaylistOwner(ownerId, encrypted),
            info.libraryText("title", "dissname", "name", "dirName"),
            artworkUrl(info.text("picurl").ifEmpty { info.text("cover") })?.takeIf { it.length <= 2000 }, favorite,
            ownedByCurrentAccount = expected?.ownedByCurrentAccount == true || favorite)
        if (expected != null) requirePlaylistIdentity(expected, playlist)
        return playlist
    }

    private fun requireEncryptedIdentity(value: String): String {
        if (value.isEmpty()) throw RequestFailure(OnlineLibraryFailureReason.IdentityMissing, "QQ 尚未返回本人加密身份")
        if (!encryptedUin(value)) throw RequestFailure(
            OnlineLibraryFailureReason.IdentityMalformed, "QQ 加密身份格式与支持的协议不符",
        )
        return value
    }

    private fun identityMismatch(): Nothing = throw RequestFailure(
        OnlineLibraryFailureReason.IdentityMismatch, "QQ 账号与资源归属不一致，已停止操作",
    )

    private fun mergePlaylistOwners(first: PlaylistOwner, second: PlaylistOwner): PlaylistOwner {
        if (first.accountId != null && second.accountId != null && first.accountId != second.accountId) identityMismatch()
        if (first.encryptedUin != null && second.encryptedUin != null && first.encryptedUin != second.encryptedUin) identityMismatch()
        return PlaylistOwner(first.accountId ?: second.accountId, first.encryptedUin ?: second.encryptedUin)
    }

    private fun requirePlaylistIdentity(expected: LibraryPlaylist, actual: LibraryPlaylist) {
        // A collected card may carry directory zero; only its creator owns that directory namespace.
        if (expected.tid != actual.tid ||
            ((expected.ownedByCurrentAccount || expected.dirId != 0L) && expected.dirId != actual.dirId)) incompleteLibrary()
        if (expected.owner.accountId != null && expected.owner.accountId != actual.owner.accountId) identityMismatch()
        expected.owner.encryptedUin?.let { encrypted ->
            val actualEncrypted = actual.owner.encryptedUin
            if (actualEncrypted == null) {
                if (expected.owner.accountId == null) throw RequestFailure(
                    OnlineLibraryFailureReason.IdentityMissing, "QQ 歌单详情缺少创建者加密身份",
                )
            } else if (encrypted != actualEncrypted) identityMismatch()
        }
    }

    private suspend fun homepageIdentity(account: OnlineAccountKey): String {
        val session = librarySession(account)
        val url = PROFILE_HOME.toHttpUrl().newBuilder()
            .addQueryParameter("cid", "205360838").addQueryParameter("ct", "24")
            .addQueryParameter("userid", "0").addQueryParameter("hostUin", "0")
            .addQueryParameter("loginUin", account.accountId).addQueryParameter("reqfrom", "1")
            .addQueryParameter("reqtype", "0").addQueryParameter("needNewCode", "0")
            .addQueryParameter("format", "json")
            .addQueryParameter("g_tk", token(session.credentials.getValue("musickey"), 5381).toString())
            .build()
        val response = exchange(Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .header("Referer", "https://y.qq.com/").header("Origin", "https://y.qq.com")
            .header("Accept", "application/json").header("Cookie", accountCookies(session)).build(), http, MAX_JSON_BYTES)
        librarySession(account)
        requireSuccess(response)
        val root = try {
            json.parseToJsonElement(response.bytes.toString(Charsets.UTF_8)) as? JsonObject ?: throw protocolError()
        } catch (_: IllegalArgumentException) { throw protocolError() }
        checkBusinessCode(root)
        val data = root["data"] as? JsonObject ?: throw protocolError()
        val creator = data["creator"] as? JsonObject ?: throw protocolError()
        if (!creator.libraryFlag("ishost")) identityMismatch()
        val owner = creator.number("uin") ?: throw protocolError()
        if (owner != 0L && owner.toString() != account.accountId) identityMismatch()
        return requireEncryptedIdentity(creator.text("encrypt_uin"))
    }

    private suspend fun favoriteIdentity(account: OnlineAccountKey): Pair<LibraryPlaylist, String> {
        val session = librarySession(account)
        val saved = session.credentials["encrypt_uin"].orEmpty().takeIf(::encryptedUin).orEmpty()
        val page = playlistPage(account, 0, 201, 0, 1, saved)
        val playlist = playlistInfo(page, account, favorite = true)
        // The numeric owner above binds even a profile response whose public uin is zero.
        val euin = playlist.owner.encryptedUin ?: saved.takeIf(String::isNotEmpty) ?: homepageIdentity(account)
        librarySession(account)
        try {
            store.updateCredentials(session, account.generation) { current ->
                if (current["encrypt_uin"] == euin) current else current + ("encrypt_uin" to euin)
            }
        } catch (_: IOException) {
            librarySession(account)
            throw RequestFailure(OnlineLibraryFailureReason.Storage, "QQ 加密身份保存失败，已停止操作")
        }
        librarySession(account)
        return playlist.copy(owner = playlist.owner.copy(encryptedUin = euin)) to euin
    }

    /** Offsets are counted before any filtering so repeated songs retain their physical positions. */
    private suspend fun libraryPlaylistSongs(
        account: OnlineAccountKey, playlist: LibraryPlaylist, euin: String,
        stage: ((OnlineLibraryStage) -> Unit)? = null,
        restartOnTotalChange: Boolean = false,
    ): List<JsonObject> {
        val songs = ArrayList<JsonObject>()
        val ownFavorites = playlist.owner.accountId == account.accountId && playlist.dirId == 201L
        var canRestart = restartOnTotalChange
        var pageSize = LIBRARY_PAGE
        var total: Int? = null
        while (true) {
            stage?.invoke(OnlineLibraryStage.PlaylistSongs)
            val page = playlistPage(account, if (ownFavorites) 0 else playlist.tid,
                if (ownFavorites) 201 else 0, songs.size, pageSize, if (ownFavorites) euin else "")
            stage?.invoke(OnlineLibraryStage.PlaylistMetadata)
            playlistInfo(page, account, ownFavorites, expected = playlist)
            stage?.invoke(OnlineLibraryStage.PlaylistPageTotal)
            val count = page.libraryTotal("total_song_num")
            if (total != null && total != count) {
                if (!canRestart) {
                    stage?.invoke(when {
                        ownFavorites -> OnlineLibraryStage.LikedTotalChanged
                        playlist.ownedByCurrentAccount -> OnlineLibraryStage.OwnedTotalChanged
                        else -> OnlineLibraryStage.CollectedTotalChanged
                    })
                    incompleteLibrary()
                }
                // A changed playlist shifts offsets. Never mix pages from different reads.
                canRestart = false
                // Try to read a changing collected playlist in one response. The server may
                // cap the batch, so keep advancing by actual entries and checking every total.
                if (!ownFavorites && !playlist.ownedByCurrentAccount) pageSize = PLAYLIST_LIMIT
                songs.clear()
                total = null
                continue
            }
            total = count
            stage?.invoke(OnlineLibraryStage.PlaylistPage)
            val entries = page.array("songlist")
            stage?.invoke(OnlineLibraryStage.PlaylistPageBounds)
            if (entries.size > pageSize || songs.size + entries.size > count) incompleteLibrary()
            stage?.invoke(OnlineLibraryStage.PlaylistPageSize)
            if (page.libraryTotal("songlist_size") != entries.size) incompleteLibrary()
            stage?.invoke(OnlineLibraryStage.PlaylistPageProgress)
            if (entries.isEmpty() && songs.size < count) incompleteLibrary()
            stage?.invoke(OnlineLibraryStage.PlaylistSong)
            entries.mapTo(songs) { librarySongObject(it.objectValue()) }
            stage?.invoke(OnlineLibraryStage.PlaylistPageEnd)
            val more = if (page.containsKey("hasmore")) page.libraryFlag("hasmore") else songs.size < count
            // A full count is complete even if the continuation hint remains set; an early end is not.
            if (songs.size == count) return songs
            if (!more) incompleteLibrary()
        }
    }

    private suspend fun libraryPages(
        account: OnlineAccountKey, module: String, method: String, base: JsonObject,
    ): List<JsonObject> {
        val entries = ArrayList<JsonObject>()
        forEachLibraryPage("v_list", "total", moreField = "hasmore", request = { offset ->
            libraryRequest(account, module, method, JsonObject(base + mapOf(
                "offset" to JsonPrimitive(offset), "size" to JsonPrimitive(LIBRARY_PAGE),
            )))
        }) { entries.add(it) }
        return entries
    }

    private suspend fun libraryAlbumPage(account: OnlineAccountKey, mid: String, offset: Int): JsonObject {
        currentCoroutineContext().ensureActive()
        librarySession(account)
        // The collection is account-specific, but its track lists are public catalog metadata.
        val response = exchange(albumTracksRequest(mid, offset, LIBRARY_PAGE), http, MAX_JSON_BYTES)
        librarySession(account)
        val page = musicuData(response)
        if ("code" in page) checkBusinessCode(page, layer = QqCodeLayer.Data)
        if ("subcode" in page) checkBusinessCode(page, layer = QqCodeLayer.Subcode, field = "subcode")
        if (page.text("albumMid").let { it.isNotEmpty() && it != mid }) incompleteLibrary()
        return page
    }

    // Consume each page before advancing so even a malformed row is attributed to its actual offset.
    private suspend inline fun forEachLibraryPage(
        itemsField: String, totalField: String, moreField: String? = null,
        request: (Int) -> JsonObject, consume: (JsonObject) -> Unit,
    ) {
        var offset = 0
        var total: Int? = null
        do {
            val page = request(offset)
            if ((page.containsKey("hide") && page.libraryFlag("hide")) ||
                (page.number("LockFlag") ?: 0L) != 0L) incompleteLibrary()
            for (field in listOf("v_failTids", "v_failAlbumId")) {
                if (page.containsKey(field) && page.array(field).isNotEmpty()) incompleteLibrary()
            }
            val count = page.libraryTotal(totalField)
            if (total != null && total != count) incompleteLibrary()
            total = count
            val batch = page.array(itemsField)
            val next = offset + batch.size
            if (batch.size > LIBRARY_PAGE || next > count) incompleteLibrary()
            if (next < count && batch.isEmpty()) incompleteLibrary()
            if (moreField != null && page.libraryFlag(moreField) != (next < count)) incompleteLibrary()
            for (entry in batch) consume(entry.objectValue())
            offset = next
        } while (offset < count)
    }

    private fun librarySongObject(value: JsonObject): JsonObject {
        val song = songObject(value)
        val legacyId = song.text("id").isEmpty() && song.containsKey("songid")
        val legacyMid = song.text("mid").isEmpty() && song.containsKey("songmid")
        val legacyType = (song["type"] == null || song["type"] == JsonNull) && song.containsKey("songtype")
        if (!legacyId && !legacyMid && !legacyType) return song
        return JsonObject(song.toMutableMap().apply {
            if (legacyId) put("id", song.getValue("songid"))
            if (legacyMid) put("mid", song.getValue("songmid"))
            if (legacyType) put("type", song.getValue("songtype"))
        })
    }

    private fun librarySong(song: JsonObject, account: OnlineAccountKey, favorite: Boolean, member: Boolean): OnlineLibraryResource {
        val track = songTrack(song, account.accountId)
        val artistIds = ArrayList<String>()
        val artistNames = ArrayList<String>()
        for (entry in song.array("singer")) {
            val artist = entry.objectValue()
            val mid = artist.text("mid")
            // Display names remain in the song even when no catalog artist link is supplied.
            if (mid.isEmpty()) continue
            if (!songMid(mid)) throw protocolError()
            artistIds += mid
            artistNames += artist.libraryText("name", "title")
        }
        val type = song.number("type")?.takeIf { it in 0..Int.MAX_VALUE } ?: throw protocolError()
        return OnlineLibraryResource(
            OnlineResourceKind.Song, track.id, catalogId = track.id, title = track.title.take(300),
            artist = track.artist.take(300), album = track.album.take(300), artwork = track.artworkTemplate,
            durationMs = track.durationMs.takeIf { it <= 86_400_000L } ?: throw protocolError(),
            artistId = track.artistId, albumId = track.albumId, favorite = favorite, providerType = type.toString(),
            albumArtist = track.albumArtist.take(300), discNumber = track.discNumber, trackNumber = track.trackNumber,
            libraryMember = member, artistIds = artistIds, artistNames = artistNames,
            writeId = (positiveId(song.text("id")) ?: throw protocolError()).toString(),
        )
    }

    /** Re-read under the mirror lock: an earlier full refresh may have been in flight during the write. */
    suspend fun readWritePlaylist(account: OnlineAccountKey, target: OnlineWriteTarget): QqPlaylistSnapshot {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            val (playlist, euin) = writeTarget(account, target)
            val liked = target.kind == OnlineWriteTargetKind.Favorites
            val rows = libraryPlaylistSongs(account, playlist, euin, { stage = it }, restartOnTotalChange = true)
            stage = OnlineLibraryStage.PlaylistTrack
            val songs = rows.map { librarySong(it, account, favorite = liked, member = false) }
            librarySession(account)
            return QqPlaylistSnapshot(playlist.resource(), songs, liked)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    override suspend fun read(policy: OnlineSyncPolicy): OnlineLibraryReadResult {
        var stage = OnlineLibraryStage.Account
        var albumNumber = 0
        var albumOffset = 0
        try {
            return readLibrary(policy, onAlbumPage = { number, offset ->
                albumNumber = number
                albumOffset = offset
            }) { stage = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val reason = when {
                currentAccount() != policy.account -> OnlineLibraryFailureReason.AccountChanged
                error is RequestFailure -> error.reason
                error is IllegalArgumentException || error is ClassCastException -> OnlineLibraryFailureReason.Malformed
                else -> OnlineLibraryFailureReason.Unexpected
            }
            val failure = error as? RequestFailure
            val page = if (stage == OnlineLibraryStage.AlbumSongs && albumNumber > 0 &&
                reason != OnlineLibraryFailureReason.AccountChanged) {
                QqAlbumPageDiagnostic(albumNumber, albumOffset, failure?.layer)
            } else null
            throw OnlineLibraryException(stage, reason, failure?.numericCode
                ?.takeIf { reason == OnlineLibraryFailureReason.Http || reason == OnlineLibraryFailureReason.Business },
                albumPage = page)
        }
    }

    private suspend fun readLibrary(
        policy: OnlineSyncPolicy, onAlbumPage: (Int, Int) -> Unit, stage: (OnlineLibraryStage) -> Unit,
    ): OnlineLibraryReadResult {
        val account = policy.account
        librarySession(account)
        if (!policy.enabled) return OnlineLibraryReadResult(emptyList(), emptyList(), complete = false)
        stage(OnlineLibraryStage.CreatedPlaylists)
        val owned = ownedPlaylists(account)
        stage(OnlineLibraryStage.FavoriteIdentity)
        val (liked, euin) = favoriteIdentity(account)
        stage(OnlineLibraryStage.CollectedPlaylists)
        val collected = libraryPages(account, "music.musicasset.PlaylistFavRead", "CgiGetPlaylistFavInfo",
            base = buildJsonObject { put("uin", euin) }).map { playlistSummary(it, account, owned = false) }
        if (collected.map { it.tid }.distinct().size != collected.size) incompleteLibrary()
        stage(OnlineLibraryStage.Albums)
        val albums = libraryPages(account, "music.musicasset.AlbumFavRead", "CgiGetAlbumFavInfo",
            base = buildJsonObject { put("euin", euin) })
        if (albums.map { it.text("mid").ifEmpty { it.text("albumMid") } }.distinct().size != albums.size) incompleteLibrary()
        val resources = linkedMapOf<String, OnlineLibraryResource>()
        val occurrences = ArrayList<OnlinePlaylistOccurrence>()
        val scope = policy.scope
        fun selected(kind: OnlineResourceKind, id: String, favorite: Boolean = false): Boolean =
            scope.contains(kind, id, favorite)
        fun keepSong(song: OnlineLibraryResource): Boolean = when (scope.type) {
            OnlineSyncScopeType.Artists -> scope.ids.isEmpty() || song.artistIds.any { it in scope.ids }
            OnlineSyncScopeType.Albums -> scope.ids.isEmpty() || song.albumId in scope.ids
            OnlineSyncScopeType.Songs -> scope.ids.isEmpty() || song.remoteId in scope.ids
            else -> true
        }
        fun addSong(value: JsonObject, favorite: Boolean, member: Boolean, album: OnlineLibraryResource? = null): OnlineLibraryResource {
            val song = librarySong(value, account, favorite, member)
            if (keepSong(song)) {
                val preferred = resources[song.key]?.takeIf { it.favorite || it.libraryMember } ?: song
                val current = if (album == null || song.albumId != album.remoteId) preferred else {
                    val sameAlbum = preferred.albumId == song.albumId
                    preferred.copy(
                        libraryMember = true, albumId = song.albumId,
                        album = song.album.ifBlank { preferred.album.takeIf { sameAlbum && it.isNotBlank() } ?: album.title },
                        artwork = song.artwork ?: preferred.artwork, albumArtist = album.artist,
                        discNumber = preferred.discNumber.takeIf { sameAlbum && it > 0 } ?: song.discNumber,
                        trackNumber = preferred.trackNumber.takeIf { sameAlbum && it > 0 } ?: song.trackNumber,
                    )
                }
                resources[song.key] = current
                resources.addQqSongCredits(current)
                if (resources.size > LIBRARY_LIMIT) incompleteLibrary()
            }
            return song
        }
        stage(OnlineLibraryStage.PlaylistSongs)
        val playlists = linkedMapOf<Long, LibraryPlaylist>()
        for (playlist in owned + collected + liked) {
            val old = playlists[playlist.tid]
            if (old == null) {
                playlists[playlist.tid] = playlist
                continue
            }
            if (old.dirId != 0L && playlist.dirId != 0L && old.dirId != playlist.dirId) incompleteLibrary()
            val canonical = if (old.ownedByCurrentAccount) old else playlist
            playlists[playlist.tid] = canonical.copy(owner = mergePlaylistOwners(old.owner, playlist.owner),
                dirId = if (canonical.ownedByCurrentAccount) canonical.dirId else old.dirId.takeIf { it != 0L } ?: playlist.dirId,
                favorite = playlist.favorite || old.favorite,
                ownedByCurrentAccount = playlist.ownedByCurrentAccount || old.ownedByCurrentAccount)
        }
        if (scope.type == OnlineSyncScopeType.Playlists && scope.ids.any { id -> playlists.values.none { it.id == id } }) {
            incompleteLibrary()
        }
        for (playlist in playlists.values) {
            if (scope.type == OnlineSyncScopeType.Playlists && !selected(OnlineResourceKind.Playlist, playlist.id, playlist.favorite)) continue
            if (scope.type == OnlineSyncScopeType.Favorites && !playlist.favorite) continue
            val songs = libraryPlaylistSongs(account, playlist, euin, stage, restartOnTotalChange = true)
            stage(OnlineLibraryStage.PlaylistTrack)
            val added = ArrayList<OnlinePlaylistOccurrence>()
            val isLiked = playlist.dirId == 201L && playlist.owner.accountId == account.accountId
            for ((position, raw) in songs.withIndex()) {
                val song = addSong(raw, favorite = isLiked, member = false)
                if (keepSong(song)) added += OnlinePlaylistOccurrence(playlist.id, "${playlist.id}:$position", song.remoteId, position)
            }
            if (added.isNotEmpty() || selected(OnlineResourceKind.Playlist, playlist.id, playlist.favorite)) {
                resources[playlist.resource().key] = playlist.resource()
                occurrences.addAll(added)
            }
            if (occurrences.size > LIBRARY_OCCURRENCE_LIMIT) incompleteLibrary()
        }
        stage(OnlineLibraryStage.Albums)
        if (scope.type != OnlineSyncScopeType.Playlists) for ((index, album) in albums.withIndex()) {
            val mid = album.text("mid").ifEmpty { album.text("albumMid") }.takeIf(::songMid) ?: throw protocolError()
            val singers = album.array("v_singer").map { it.objectValue() }
            val artistIds = singers.map { it.text("mid").takeIf(::songMid) ?: throw protocolError() }
            if (scope.type == OnlineSyncScopeType.Albums && !selected(OnlineResourceKind.Album, mid, true)) continue
            if (scope.type == OnlineSyncScopeType.Artists && scope.ids.isNotEmpty() && artistIds.none { it in scope.ids }) continue
            val card = OnlineLibraryResource(OnlineResourceKind.Album, mid, title = album.libraryText("name", "title", "albumName"),
                artist = singers.joinToString(" / ") { it.libraryText("name") }.take(300),
                artistId = artistIds.firstOrNull().orEmpty(), favorite = true,
                artwork = "https://y.gtimg.cn/music/photo_new/T002R300x300M000$mid.jpg",
                artistIds = artistIds, artistNames = singers.map { it.libraryText("name") })
            stage(OnlineLibraryStage.AlbumSongs)
            var included = false
            forEachLibraryPage("songList", "totalNum", request = { offset ->
                onAlbumPage(index + 1, offset)
                libraryAlbumPage(account, mid, offset)
            }) { entry ->
                val song = addSong(librarySongObject(entry), favorite = false, member = true, album = card)
                if (song.albumId != mid) incompleteLibrary()
                included = included || keepSong(song)
            }
            if (included || selected(OnlineResourceKind.Album, mid, true)) resources[card.key] = card
            stage(OnlineLibraryStage.Albums)
        }
        stage(OnlineLibraryStage.Read)
        librarySession(account)
        if (resources.size > LIBRARY_LIMIT || occurrences.size > LIBRARY_OCCURRENCE_LIMIT) incompleteLibrary()
        return OnlineLibraryReadResult(resources.values.toList(), occurrences, complete = true)
    }

    private data class ManagedResource(
        val state: OnlineLibraryManagementState,
        val playlist: LibraryPlaylist? = null,
        val editInfo: JsonObject? = null,
        val song: JsonObject? = null,
        val albumId: Long? = null,
    )

    private fun rejectManagement(): Nothing = throw OnlineLibraryException(
        OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.TargetRejected,
    )

    private suspend fun favoriteFlag(account: OnlineAccountKey, kind: OnlineResourceKind, id: String): Boolean {
        val (module, method, param) = when (kind) {
            OnlineResourceKind.Song -> Triple("music.musicasset.SongFavRead", "IsSongFanByMid", buildJsonObject {
                put("v_songMid", JsonArray(listOf(JsonPrimitive(id))))
            })
            OnlineResourceKind.Album -> Triple("music.musicasset.AlbumFavRead", "IsAlbumFan", buildJsonObject {
                put("uin", account.accountId)
                put("v_albumMid", JsonArray(listOf(JsonPrimitive(id))))
            })
            OnlineResourceKind.Playlist -> Triple("music.musicasset.PlaylistFavRead", "IsPlaylistFan", buildJsonObject {
                put("v_tid", JsonArray(listOf(JsonPrimitive(positiveId(id) ?: rejectManagement()))))
            })
            OnlineResourceKind.Artist -> {
                val data = libraryRequest(account, "Concern.ConcernSystemServer", "cgi_qry_concern_status", buildJsonObject {
                    put("vec_userinfo", JsonArray(listOf(buildJsonObject { put("usertype", 1); put("userid", id) })))
                    put("opertype", 5)
                    put("encrypt_singerid", 1)
                }, GatewayContext.Webkit)
                val statuses = data["map_singer_status"] as? JsonObject ?: throw protocolError()
                return when (statuses.number(id)) { 0L -> false; 1L -> true; else -> throw protocolError() }
            }
        }
        val data = libraryRequest(account, module, method, param)
        val flags = data["m_fan"] as? JsonObject ?: throw protocolError()
        // A missing entry is not evidence of an uncollected resource.
        return flags.libraryFlag(id)
    }

    private suspend fun managedResource(
        account: OnlineAccountKey, kind: OnlineResourceKind, id: String,
    ): ManagedResource? {
        librarySession(account)
        return when (kind) {
            OnlineResourceKind.Playlist -> {
                val tid = positiveId(id) ?: rejectManagement()
                val owned = ownedPlaylists(account).singleOrNull { it.tid == tid }
                val page = playlistPage(account, tid, 0, 0, 1)
                val playlist = playlistInfo(page, account, favorite = owned?.dirId == 201L, expected = owned)
                val own = owned != null && playlist.owner.accountId == account.accountId
                if (!own && playlist.owner.accountId == account.accountId) identityMismatch()
                val editable = own && playlist.dirId > 0 && playlist.dirId !in 201L..206L
                val edit = if (editable) {
                    val data = libraryRequest(account, "music.srfDissInfo.aiDissInfo", "uniform_get_Dissinfo", buildJsonObject {
                        put("dirid", playlist.dirId); put("optype", 3); put("tag", 1); put("userinfo", 0); put("pic_dpi", 300)
                    })
                    val info = data["dirinfo"] as? JsonObject ?: throw protocolError()
                    if (positiveId(info.text("id")) != tid || info.number("dirid") != playlist.dirId) identityMismatch()
                    info.libraryText("title")
                    if (info.number("dir_show") !in listOf(1L, 2L)) throw protocolError()
                    for (field in listOf("desc", "picurl")) {
                        if ((info[field] as? JsonPrimitive)?.isString != true) throw protocolError()
                    }
                    if (info.containsKey("picurl2") && (info["picurl2"] as? JsonPrimitive)?.isString != true) {
                        throw protocolError()
                    }
                    for (tag in info.array("tag")) if (positiveId(tag.objectValue().text("id")) == null) throw protocolError()
                    info
                } else null
                val collected = !own && favoriteFlag(account, kind, id)
                ManagedResource(OnlineLibraryManagementState(
                    playlist.resource().copy(title = edit?.libraryText("title") ?: playlist.title,
                        favorite = collected || (own && playlist.dirId == 201L), libraryMember = own || collected),
                    canDelete = editable, canRename = editable, canSetPrivacy = editable,
                    isPrivate = edit?.let { it.number("dir_show") == 2L },
                    canRemoveTracks = editable, canSetFavorite = !own, canAddToLibrary = !own && !collected,
                ), playlist = playlist, editInfo = edit)
            }
            OnlineResourceKind.Song -> {
                val numeric = positiveId(id)
                if (numeric == null && !songMid(id)) rejectManagement()
                val data = libraryRequest(account, "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo", buildJsonObject {
                    if (numeric != null) put("ids", JsonArray(listOf(JsonPrimitive(numeric))))
                    else put("mids", JsonArray(listOf(JsonPrimitive(id))))
                    put("types", JsonArray(listOf(JsonPrimitive(if (numeric != null) 0 else 1))))
                })
                val entries = data.array("tracks")
                if (entries.isEmpty()) return null
                if (entries.size != 1) throw protocolError()
                val song = librarySongObject(entries.single().objectValue())
                if (numeric != null && positiveId(song.text("id")) != numeric) identityMismatch()
                if (numeric == null && song.text("mid") != id) identityMismatch()
                val liked = favoriteFlag(account, kind, song.text("mid"))
                ManagedResource(OnlineLibraryManagementState(librarySong(song, account, liked, liked),
                    canSetFavorite = true, canAddToLibrary = !liked), song = song)
            }
            OnlineResourceKind.Album -> {
                val numeric = positiveId(id)
                if (numeric == null && !songMid(id)) rejectManagement()
                val data = libraryRequest(account, "music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail", buildJsonObject {
                    if (numeric != null) put("albumID", numeric) else put("albumMid", id)
                })
                val basic = data["basicInfo"] as? JsonObject ?: throw protocolError()
                val mid = basic.text("albumMid").takeIf(::songMid) ?: throw protocolError()
                val albumId = positiveId(basic.text("albumID")) ?: throw protocolError()
                if ((numeric != null && numeric != albumId) || (numeric == null && mid != id)) identityMismatch()
                val singers = (data["singer"] as? JsonObject ?: throw protocolError()).array("singerList").map { it.objectValue() }
                val artistIds = singers.map { it.text("mid").takeIf(::songMid) ?: throw protocolError() }
                val names = singers.map { it.libraryText("name") }
                val favorite = favoriteFlag(account, kind, mid)
                ManagedResource(OnlineLibraryManagementState(OnlineLibraryResource(kind, mid, catalogId = mid,
                    title = basic.libraryText("albumName"), artist = names.joinToString(" / ").take(300),
                    artwork = "https://y.gtimg.cn/music/photo_new/T002R300x300M000$mid.jpg", favorite = favorite,
                    libraryMember = favorite, artistIds = artistIds, artistNames = names, writeId = albumId.toString()),
                    canSetFavorite = true, canAddToLibrary = !favorite), albumId = albumId)
            }
            OnlineResourceKind.Artist -> {
                if (!songMid(id)) rejectManagement()
                val data = libraryRequest(account, "music.UnifiedHomepage.UnifiedHomepageSrv", "GetHomepageHeader",
                    buildJsonObject { put("SingerMid", id) })
                val artist = (data["Info"] as? JsonObject)?.get("Singer") as? JsonObject
                    ?: data["Singer"] as? JsonObject ?: throw protocolError()
                val mid = artist.text("SingerMid").ifEmpty { artist.text("singerMid") }.ifEmpty { artist.text("singer_mid") }
                if (mid != id) identityMismatch()
                val followed = favoriteFlag(account, kind, mid)
                ManagedResource(OnlineLibraryManagementState(OnlineLibraryResource(kind, mid, catalogId = mid,
                    title = artist.libraryText("Name", "name", "singerName", "SingerName"),
                    favorite = followed, libraryMember = followed,
                    artwork = artworkUrl(artist.text("SingerPic"))?.takeIf { it.length <= 2000 }),
                    canSetFavorite = true, canAddToLibrary = !followed))
            }
        }.also { librarySession(account) }
    }

    override suspend fun inspectResource(
        account: OnlineAccountKey, kind: OnlineResourceKind, id: String,
    ): OnlineLibraryManagementState? = try {
        managedResource(account, kind, id)?.state
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw writeFailure(account, OnlineLibraryStage.ResolveTarget, error)
    }

    private fun writeSongType(type: Int): Int = when (type) {
        0, 1 -> 0
        5, 111, 112, 113 -> type
        else -> 1
    }

    private fun writeSongInfo(song: JsonObject): JsonObject {
        val id = positiveId(song.text("id")) ?: throw protocolError()
        val type = song.number("type")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt() ?: throw protocolError()
        return buildJsonObject {
            put("songId", id)
            put("songType", writeSongType(type))
        }
    }

    override suspend fun mutateResource(
        account: OnlineAccountKey, kind: OnlineResourceKind, id: String, mutation: OnlineLibraryMutation,
    ) {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            val target = managedResource(account, kind, id) ?: rejectManagement()
            val state = target.state
            val action = mutation.action
            val wantsFavorite = when (action) {
                OnlineLibraryAction.Favorite, OnlineLibraryAction.AddToLibrary -> true
                OnlineLibraryAction.Unfavorite -> false
                else -> null
            }
            val allowed = when (action) {
                OnlineLibraryAction.Delete -> state.canDelete
                OnlineLibraryAction.Rename -> state.canRename
                OnlineLibraryAction.MakePrivate -> state.canMakePrivate
                OnlineLibraryAction.MakePublic -> state.canMakePublic
                OnlineLibraryAction.RemoveTracks -> state.canRemoveTracks
                OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> state.canSetFavorite
                OnlineLibraryAction.AddToLibrary -> state.canAddToLibrary
            }
            if (!allowed) rejectManagement()
            stage = OnlineLibraryStage.WriteTracks
            when {
                action == OnlineLibraryAction.Delete -> {
                    val playlist = target.playlist ?: rejectManagement()
                    requireWriteSuccess(libraryRequest(account, "music.musicasset.PlaylistBaseWrite", "DelPlaylist",
                        buildJsonObject { put("dirId", playlist.dirId) }))
                    stage = OnlineLibraryStage.VerifyTracks
                    if (ownedPlaylists(account).any { it.tid == playlist.tid || it.dirId == playlist.dirId }) incompleteLibrary()
                }
                action == OnlineLibraryAction.Rename || action == OnlineLibraryAction.MakePrivate || action == OnlineLibraryAction.MakePublic -> {
                    val playlist = target.playlist ?: rejectManagement()
                    val info = target.editInfo ?: rejectManagement()
                    val name = if (action == OnlineLibraryAction.Rename) mutation.name.trim() else info.libraryText("title")
                    if (action == OnlineLibraryAction.Rename) {
                        validatePlaylistName(name)
                        if (name.length > 20) throw OnlineLibraryException(stage, OnlineLibraryFailureReason.InvalidInput)
                    }
                    val visibility = when (action) {
                        OnlineLibraryAction.MakePrivate -> 2L
                        OnlineLibraryAction.MakePublic -> 1L
                        else -> info.number("dir_show") ?: throw protocolError()
                    }
                    requireWriteSuccess(libraryRequest(account, "music.musicasset.PlaylistBaseWrite", "EditPlaylist", buildJsonObject {
                        put("dirId", playlist.dirId); put("mask", 95); put("dirNewName", name)
                        put("dirNewDesc", info.text("desc")); put("dirNewPicUrl", info.text("picurl"))
                        put("dirNewPicUrl2", info.text("picurl2"))
                        put("dirNewtaglist", info.array("tag").joinToString(",") { it.objectValue().text("id") })
                        put("dirShow", visibility)
                    }))
                    stage = OnlineLibraryStage.VerifyTracks
                    val after = managedResource(account, kind, state.resource.remoteId) ?: incompleteLibrary()
                    if (after.state.resource.title != name || after.state.isPrivate != (visibility == 2L)) incompleteLibrary()
                    val seen = after.editInfo ?: incompleteLibrary()
                    if (seen.text("desc") != info.text("desc") || seen.text("picurl") != info.text("picurl") ||
                        seen.text("picurl2") != info.text("picurl2") ||
                        seen.array("tag").map { it.objectValue().text("id") } !=
                        info.array("tag").map { it.objectValue().text("id") }) incompleteLibrary()
                }
                action == OnlineLibraryAction.RemoveTracks -> {
                    val playlist = target.playlist ?: rejectManagement()
                    val tracks = mutation.tracks
                    if (tracks.isEmpty() || tracks.size > LIBRARY_LIMIT || tracks.any { it.source != source || !songMid(it.id) ||
                            (it.providerAccountId != null && it.providerAccountId != account.accountId) }) rejectManagement()
                    val ids = tracks.mapTo(hashSetOf()) { it.id }
                    val existing = libraryPlaylistSongs(account, playlist, "")
                    val native = existing.filter { it.text("mid") in ids }.map(::writeSongInfo).distinct()
                    for (batch in native.chunked(DETAIL_BATCH_SIZE)) {
                        requireWriteSuccess(libraryRequest(account, "music.musicasset.PlaylistDetailWrite", "DelSonglist", buildJsonObject {
                            put("dirId", playlist.dirId); put("v_songInfo", JsonArray(batch))
                        }))
                    }
                    stage = OnlineLibraryStage.VerifyTracks
                    if (libraryPlaylistSongs(account, playlist, "").any { it.text("mid") in ids }) incompleteLibrary()
                }
                wantsFavorite != null -> {
                    val resource = state.resource
                    if (resource.favorite != wantsFavorite) when (kind) {
                        OnlineResourceKind.Song -> {
                            val (liked, _) = favoriteIdentity(account)
                            requireWriteSuccess(libraryRequest(account, "music.musicasset.PlaylistDetailWrite",
                                if (wantsFavorite) "AddSonglist" else "DelSonglist", buildJsonObject {
                                    put("dirId", liked.dirId)
                                    put("v_songInfo", JsonArray(listOf(writeSongInfo(target.song ?: rejectManagement()))))
                                }))
                        }
                        OnlineResourceKind.Playlist, OnlineResourceKind.Album -> {
                            val playlist = kind == OnlineResourceKind.Playlist
                            val euin = if (playlist) favoriteIdentity(account).second else ""
                            val data = libraryRequest(account, if (playlist) "music.musicasset.PlaylistFavWrite" else "music.musicasset.AlbumFavWrite",
                                if (playlist) { if (wantsFavorite) "FavPlaylist" else "CancelFavPlaylist" }
                                else { if (wantsFavorite) "FavAlbum" else "CancelFavAlbum" }, buildJsonObject {
                                    if (playlist) {
                                        put("uin", euin)
                                        put("v_playlistId", JsonArray(listOf(JsonPrimitive(positiveId(resource.remoteId) ?: rejectManagement()))))
                                    } else put("v_albumId", JsonArray(listOf(JsonPrimitive(target.albumId ?: rejectManagement()))))
                                })
                            val code = data.number("result") ?: throw protocolError()
                            if (code != 0L) throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 收藏操作被拒绝", code)
                            val failed = data.array(if (playlist) "v_failedPlaylistId" else "v_failedAlbumId")
                            if (failed.isNotEmpty()) throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 未完成收藏操作")
                        }
                        OnlineResourceKind.Artist -> {
                            val data = libraryRequest(account, "Concern.ConcernSystemServer", "cgi_concern_user_v2", buildJsonObject {
                                put("opertype", if (wantsFavorite) 0 else 1); put("source", 0); put("encrypt_singerid", 1)
                                put("userinfo", buildJsonObject { put("usertype", 1); put("userid", resource.remoteId) })
                            }, GatewayContext.Webkit)
                            val code = data.number("code") ?: throw protocolError()
                            if (code != 0L) throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 关注操作被拒绝", code)
                        }
                    }
                    stage = OnlineLibraryStage.VerifyTracks
                    if (favoriteFlag(account, kind, resource.remoteId) != wantsFavorite) incompleteLibrary()
                }
                else -> rejectManagement()
            }
            librarySession(account)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    override fun validatePlaylistName(name: String) {
        val title = name.trim()
        if (title.isBlank() || title.length > 100 || title.any { it.isISOControl() }) {
            throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
        }
    }

    override suspend fun createPlaylist(account: OnlineAccountKey, name: String, isPrivate: Boolean): OnlineLibraryResource {
        validatePlaylistName(name)
        // No evidenced atomic private-create contract; never briefly publish a requested private list.
        if (isPrivate) rejectManagement()
        var stage = OnlineLibraryStage.CreatePlaylist
        var createdPlaylistId: String? = null
        try {
            librarySession(account)
            val data = libraryRequest(account, "music.musicasset.PlaylistBaseWrite", "AddPlaylist",
                buildJsonObject { put("dirName", name.trim()) })
            requireWriteSuccess(data)
            val result = data["result"] as? JsonObject ?: throw protocolError()
            val tid = positiveId(result.text("tid")) ?: throw protocolError()
            createdPlaylistId = tid.toString()
            val dir = positiveId(result.text("dirId")) ?: throw protocolError()
            stage = OnlineLibraryStage.ResolveTarget
            val confirmed = ownedPlaylists(account).singleOrNull { it.tid == tid && it.dirId == dir }
                ?: throw OnlineLibraryException(stage, OnlineLibraryFailureReason.Incomplete)
            librarySession(account)
            return confirmed.resource()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val failure = writeFailure(account, stage, error)
            throw OnlineLibraryException(failure.stage, failure.reason, failure.numericCode,
                createdPlaylistId ?: failure.createdPlaylistId)
        }
    }

    private suspend fun writeTarget(
        account: OnlineAccountKey, target: OnlineWriteTarget,
    ): Pair<LibraryPlaylist, String> = when (target.kind) {
        OnlineWriteTargetKind.Favorites -> {
            require(target.playlistId.isEmpty())
            favoriteIdentity(account)
        }
        OnlineWriteTargetKind.Playlist -> {
            val owned = ownedPlaylists(account).singleOrNull { it.id == target.playlistId }
                ?: throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
            if (owned.dirId == 201L) throw OnlineLibraryException(
                OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected,
            )
            owned to ""
        }
        OnlineWriteTargetKind.Library -> throw OnlineLibraryException(
            OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected,
        )
    }

    override suspend fun verifyTracks(
        account: OnlineAccountKey, target: OnlineWriteTarget, tracks: List<Track>,
    ): OnlineWriteReceipt {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            librarySession(account)
            require(tracks.size <= LIBRARY_LIMIT)
            require(tracks.all { it.source == source && songMid(it.id) &&
                (it.providerAccountId == null || it.providerAccountId == account.accountId) })
            val (playlist, euin) = writeTarget(account, target)
            stage = OnlineLibraryStage.VerifyTracks
            val present = libraryPlaylistSongs(account, playlist, euin).mapTo(hashSetOf()) {
                it.text("mid").takeIf(::songMid) ?: throw protocolError()
            }
            librarySession(account)
            val ids = tracks.map { it.id }.distinct()
            return OnlineWriteReceipt(ids.filter { it in present }, ids.filterNot { it in present })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    override suspend fun addTracks(
        account: OnlineAccountKey, target: OnlineWriteTarget, tracks: List<Track>,
    ): OnlineWriteReceipt {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            librarySession(account)
            require(target.kind != OnlineWriteTargetKind.Library)
            require(tracks.size <= LIBRARY_LIMIT)
            require(tracks.all { it.source == source && songMid(it.id) &&
                (it.providerAccountId == null || it.providerAccountId == account.accountId) })
            val ids = tracks.map { it.id }.distinct()
            if (ids.isEmpty()) return OnlineWriteReceipt(emptyList())
            val (playlist, euin) = writeTarget(account, target)
            // Resume reads the real target before resolving or sending only its missing members.
            val existing = libraryPlaylistSongs(account, playlist, euin).map {
                it.text("mid").takeIf(::songMid) ?: throw protocolError()
            }.toHashSet()
            val missing = ids.filterNot { it in existing }
            if (missing.isEmpty()) {
                librarySession(account)
                return OnlineWriteReceipt(ids)
            }
            stage = OnlineLibraryStage.ResolveTracks
            val nativeSongs = ArrayList<Pair<Long, Int>>(missing.size)
            for (batch in missing.chunked(DETAIL_BATCH_SIZE)) {
                val data = libraryRequest(account, "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo", buildJsonObject {
                    put("ids", JsonArray(emptyList()))
                    put("mids", JsonArray(batch.map(::JsonPrimitive)))
                    put("types", JsonArray(batch.map { JsonPrimitive(1) }))
                })
                val found = linkedMapOf<String, Pair<Long, Int>>()
                for (entry in data.array("tracks")) {
                    val song = songObject(entry.objectValue())
                    val mid = song.text("mid").takeIf { it in batch } ?: throw protocolError()
                    val id = positiveId(song.text("id")) ?: throw protocolError()
                    val type = song.number("type")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt() ?: throw protocolError()
                    val writeType = writeSongType(type)
                    if (found.put(mid, id to writeType) != null) throw protocolError()
                }
                if (found.keys != batch.toSet()) incompleteLibrary()
                nativeSongs.addAll(batch.map { found.getValue(it) })
            }
            stage = OnlineLibraryStage.WriteTracks
            var diagnostics = emptyList<String>()
            // A failed reply may have committed a prefix. Stop sending, then read once, never retry.
            for (batch in nativeSongs.chunked(DETAIL_BATCH_SIZE)) {
                try {
                    val data = libraryRequest(account, "music.musicasset.PlaylistDetailWrite", "AddSonglist", buildJsonObject {
                        put("dirId", playlist.dirId)
                        put("tid", if (target.kind == OnlineWriteTargetKind.Favorites) 0L else playlist.tid)
                        put("bFmtUtf8", true)
                        put("v_songInfo", JsonArray(batch.map { (id, type) -> buildJsonObject {
                            put("songId", id)
                            put("songType", type)
                        } }))
                    })
                    requireWriteSuccess(data)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val failure = writeFailure(account, stage, error)
                    if (failure.reason == OnlineLibraryFailureReason.AccountChanged) throw failure
                    diagnostics = listOf(failure.diagnostic)
                    break
                }
            }
            stage = OnlineLibraryStage.VerifyTracks
            val present = try {
                libraryPlaylistSongs(account, playlist, euin).map {
                    it.text("mid").takeIf(::songMid) ?: throw protocolError()
                }.toHashSet().also { librarySession(account) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val failure = writeFailure(account, stage, error)
                if (failure.reason == OnlineLibraryFailureReason.AccountChanged) throw failure
                return OnlineWriteReceipt(emptyList(), ids, savedOnlineWriteDiagnostics(diagnostics + failure.diagnostic))
            }
            val unconfirmed = ids.filterNot { it in present }
            if (unconfirmed.isEmpty()) diagnostics = emptyList()
            else if (diagnostics.isEmpty()) diagnostics = listOf(
                OnlineLibraryException(stage, OnlineLibraryFailureReason.Incomplete).diagnostic)
            return OnlineWriteReceipt(ids.filter { it in present }, unconfirmed, savedOnlineWriteDiagnostics(diagnostics))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    private fun requireWriteSuccess(data: JsonObject) {
        val retCode = data.number("retCode") ?: throw protocolError()
        if (retCode != 0L) throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 写入被拒绝", retCode)
        for (field in listOf("code", "subcode")) {
            if (!data.containsKey(field)) continue
            val code = data.number(field) ?: throw protocolError()
            if (code != 0L) throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 写入被拒绝", code)
        }
    }

    private fun writeFailure(account: OnlineAccountKey, stage: OnlineLibraryStage, error: Exception): OnlineLibraryException {
        val reason = when {
            currentAccount() != account -> OnlineLibraryFailureReason.AccountChanged
            error is OnlineLibraryException -> error.reason
            error is RequestFailure -> error.reason
            error is IllegalArgumentException || error is ClassCastException -> OnlineLibraryFailureReason.Malformed
            else -> OnlineLibraryFailureReason.Unexpected
        }
        val numericCode = when (error) {
            is OnlineLibraryException -> error.numericCode
            is RequestFailure -> error.numericCode
            else -> null
        }?.takeIf { reason == OnlineLibraryFailureReason.Http || reason == OnlineLibraryFailureReason.Business }
        return OnlineLibraryException(stage, reason, numericCode, (error as? OnlineLibraryException)?.createdPlaylistId)
    }

    override suspend fun resolveAudio(track: Track, quality: String, accountId: String): ProviderAudioAddress {
        val session = requireSession(accountId)
        requireActiveMembership(session)
        if (track.source != Source.QQ || !songMid(track.id)) throw IOException("QQ 播放需要经过歌曲详情核实的歌曲 MID")
        if (track.providerAccountId != null && track.providerAccountId != session.accountId) {
            throw IOException("QQ 歌曲所属账号与当前账号不一致，请刷新后重试")
        }
        val format = AUDIO_FORMATS.firstOrNull { it.quality == quality }
            ?: throw IOException("QQ 账号直连不支持所选音频格式，请选择已支持的普通音频音质")
        val details = musicu(
            "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo",
            buildJsonObject {
                put("ctx", 0)
                put("client", 1)
                put("ids", JsonArray(emptyList()))
                put("types", JsonArray(listOf(JsonPrimitive(1))))
                put("modify_stamp", JsonArray(emptyList()))
                put("mids", JsonArray(listOf(JsonPrimitive(track.id))))
                put("scene", 0)
                put("mnc", 0)
            },
            session, GatewayContext.Mobile,
        ).array("tracks")
        if (details.size != 1) throw protocolError()
        val song = songObject(details[0].objectValue())
        if (song.text("mid") != track.id) throw protocolError()
        val songType = song.number("type")
        if (songType != 0L && songType != 1L) {
            throw IOException("QQ 账号直连仅支持已核实的普通歌曲类型")
        }
        val file = song["file"] as? JsonObject ?: throw protocolError()
        val mediaMid = file.text("media_mid").takeIf(::songMid) ?: throw protocolError()
        val size = file.number(format.sizeField) ?: throw protocolError()
        if (size <= 0) throw ProviderAudioException(provider, ProviderAudioStage.Validate, ProviderAudioFailure.Unavailable)
        val filename = "${format.prefix}$mediaMid.${format.extension}"
        val data = musicu(
            "music.vkey.GetEVkey", "UrlGetVkey",
            buildJsonObject {
                put("guid", mobileGuid(session))
                put("songmid", JsonArray(listOf(JsonPrimitive(track.id))))
                put("songtype", JsonArray(listOf(JsonPrimitive(1))))
                put("uin", session.accountId)
                put("filename", JsonArray(listOf(JsonPrimitive(filename))))
                put("vecPrefix", JsonArray(emptyList()))
                put("downloadfrom", 0)
                put("ctx", 1)
                put("biz", "")
            },
            session, GatewayContext.Mobile,
        )
        val retcode = data.number("retcode") ?: throw protocolError()
        if (retcode != 0L) throw IOException("QQ 未授权此账号获取完整音频（业务码 $retcode）")
        val grants = data.array("midurlinfo")
        if (grants.size != 1) throw protocolError()
        val grant = grants[0].objectValue()
        if (grant.text("filename") != filename || grant.text("songmid") != track.id) throw protocolError()
        val result = grant.number("result") ?: throw protocolError()
        if (result != 0L) throw IOException("QQ 未授权此账号播放所选完整音频（业务码 $result）")
        if (!ticket(grant.text("vkey"), MAX_AUDIO_URL_LENGTH)) {
            throw IOException("QQ 未返回完整音频的授权凭据")
        }
        // Mobile responses carry complete URLs. An exact full-file name excludes
        // alternate preview prefixes, encrypted containers, and substituted media.
        fun audioUrl(field: String): HttpUrl? = grant.text(field)
            .takeIf { it.length in 1..MAX_AUDIO_URL_LENGTH && it.all { char -> char in '!'..'~' } }
            ?.toHttpUrlOrNull()?.takeIf { trustedAudioUrl(it) && it.encodedPath == "/$filename" }
        val address = audioUrl("wifiurl") ?: audioUrl("flowurl")
            ?: throw IOException("QQ 未返回受信任的 HTTPS 完整音频地址，不接受试听或替代文件")
        // No Cookie is sent to the CDN, no redirect is followed, and a preview-sized
        // object cannot satisfy the full-file metadata size of the selected format.
        val checked = exchange(Request.Builder().url(address).head().build(), http, 0)
        if (checked.status != 200 || checked.headers["Content-Length"]?.toLongOrNull() != size) {
            throw IOException("QQ 音频地址未通过完整文件校验，不会回退到试听或其他音源")
        }
        currentCoroutineContext().ensureActive()
        requireActiveMembership(session)
        return ProviderAudioAddress(address.toString(), format.quality, sizeBytes = size)
    }

    private fun requireActiveMembership(expected: ProviderAccountSession) {
        val current = requireSession(expected.accountId)
        if (current.sessionId != expected.sessionId) throw IOException("QQ 音乐登录会话已更新，请刷新后重试")
        if (current.membership != MembershipState.Active || current.membershipCheckedAtMs <= 0 ||
            (current.membershipExpiresAtMs?.let { it <= System.currentTimeMillis() } == true)
        ) throw IOException("QQ 账号直连需要当前账号已核实且未到期的会员状态，请刷新会员信息")
    }

    private fun trustedAudioUrl(url: HttpUrl): Boolean =
        url.scheme == "https" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            url.fragment == null && url.host.endsWith(".stream.qqmusic.qq.com")

    private fun mobileGuid(session: ProviderAccountSession): String {
        val value = session.credentials["mobile_guid"] ?: session.sessionId.replace("-", "")
        return value.takeIf { it.length == 32 && it.all { char -> char in '0'..'9' || char in 'a'..'f' } }
            ?: throw IOException("QQ 音乐设备标识无效，请重新登录")
    }

    private suspend fun tracksById(ids: List<Long>, session: ProviderAccountSession): Map<Long, Track> {
        val tracks = linkedMapOf<Long, Track>()
        for (batch in ids.chunked(DETAIL_BATCH_SIZE)) {
            val requested = batch.toHashSet()
            val data = musicu(
                "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo",
                buildJsonObject {
                    put("ids", JsonArray(batch.map(::JsonPrimitive)))
                    put("types", JsonArray(batch.map { JsonPrimitive(0) }))
                },
                session,
            )
            for (entry in data.array("tracks")) {
                val song = songObject(entry.objectValue())
                val id = positiveId(song.text("id").ifEmpty { song.text("songid") }) ?: throw protocolError()
                if (id !in requested) throw protocolError()
                val track = songTrack(song, session.accountId)
                if (tracks.put(id, track) != null) throw protocolError()
            }
            if (batch.any { !tracks.containsKey(it) }) {
                throw IOException("QQ 未返回全部歌曲的有效 MID 详情，无法完整读取此列表")
            }
        }
        return tracks
    }

    private fun songTrack(song: JsonObject, accountId: String? = null): Track {
        // mid is the playback/catalog song MID. Numeric id is only for detail lookup;
        // file.media_mid is a separate media-file identity and must never replace mid.
        val mid = song.text("mid").ifEmpty { song.text("songmid") }.takeIf(::songMid) ?: throw protocolError()
        val title = song.text("name").ifEmpty { song.text("title") }.ifEmpty { song.text("songname") }
            .takeIf { it.isNotBlank() } ?: throw protocolError()
        val album = song["album"] as? JsonObject
        val albumMid = album?.text("mid").orEmpty().ifEmpty { song.text("albummid") }.takeIf(::songMid).orEmpty()
        val singers = song.array("singer").map { it.objectValue() }
        val artistMid = singers.firstOrNull()?.text("mid")?.takeIf(::songMid).orEmpty()
        val seconds = song.number("interval") ?: throw protocolError()
        if (seconds !in 0..MAX_DURATION_SECONDS) throw protocolError()
        return Track(
            id = mid,
            source = Source.QQ,
            title = title.take(MAX_TEXT_LENGTH),
            artist = singers.joinToString(" / ") { it.text("name").ifEmpty { it.text("title") }.take(MAX_TEXT_LENGTH) }.take(MAX_TEXT_LENGTH),
            album = album?.text("name").orEmpty().ifEmpty { album?.text("title").orEmpty() }
                .ifEmpty { song.text("albumname") }.take(MAX_TEXT_LENGTH),
            artworkTemplate = albumMid.takeIf(String::isNotEmpty)?.let {
                "https://y.gtimg.cn/music/photo_new/T002R{w}x{h}M000$it.jpg"
            },
            durationMs = seconds * 1000L,
            providerAccountId = accountId,
            artistId = artistMid,
            albumId = albumMid,
            discNumber = song.positiveIndex("index_cd"),
            trackNumber = song.positiveIndex("index_album"),
            artistArtworkTemplate = artistMid.takeIf(String::isNotEmpty)?.let {
                "https://y.gtimg.cn/music/photo_new/T001R{w}x{h}M000$it.jpg"
            },
        )
    }

    private suspend fun musicu(
        module: String,
        method: String,
        param: JsonObject,
        session: ProviderAccountSession?,
        context: GatewayContext = GatewayContext.Music,
        challenge: PendingLogin? = null,
        expectedAccount: OnlineAccountKey? = null,
    ): JsonObject {
        if (session != null) ensureSession(session)
        if (challenge != null) ensureLogin(challenge)
        val key = session?.credentials?.get("musickey")
        val loginType = session?.credentials?.get("login_type") ?: if (context == GatewayContext.Phone) "0" else "2"
        val body = buildJsonObject {
            put("comm", buildJsonObject {
                put("tmeLoginType", loginType)
                if (context == GatewayContext.Phone || session?.credentials?.get("login_method") == "3") {
                    put("tmeLoginMethod", "3")
                }
                if (session != null && loginType == "1") {
                    put("wxopenid", session.credentials.getValue("wxopenid"))
                    put("wxrefresh_token", session.credentials.getValue("wxrefresh_token"))
                }
                when (context) {
                    GatewayContext.Mobile -> {
                        val active = session ?: throw protocolError()
                        put("ct", 11)
                        put("cv", MOBILE_VERSION)
                        put("v", MOBILE_VERSION)
                        put("tmeAppID", "qqmusic")
                        put("qq", active.accountId)
                        put("authst", key.orEmpty())
                    }
                    GatewayContext.Music, GatewayContext.Webkit, GatewayContext.Phone -> {
                        val webkit = context == GatewayContext.Webkit
                        put("ct", if (webkit) 20 else 11)
                        put("cv", if (context == GatewayContext.Phone) 21000508 else if (webkit) 2276 else 13020508)
                        put("v", if (context == GatewayContext.Phone) 21000508 else 13020508)
                        put("tmeAppID", "qqmusic")
                        put("format", "json")
                        put("inCharset", "utf-8")
                        put("outCharset", "utf-8")
                        put("uid", session?.credentials?.get("guid")?.takeIf { it.length == 10 && it.all(Char::isDigit) } ?: deviceId)
                        if (session != null) {
                            put("qq", session.accountId)
                            put("authst", key.orEmpty())
                        }
                        if (webkit) {
                            put("platform", "wk_v17")
                            put("uin", session?.accountId ?: "0")
                            put("g_tk", token(key.orEmpty(), 5381))
                            put("g_tk_new_20200303", token(key.orEmpty(), 5381))
                            put("needNewCode", 1)
                            put("notice", 0)
                        }
                    }
                }
            })
            put(REQUEST_KEY, buildJsonObject {
                put("module", module)
                put("method", method)
                put("param", param)
            })
        }
        val request = musicuPost(body, context == GatewayContext.Mobile)
        if (context != GatewayContext.Mobile) {
            request.header("Referer", "https://y.qq.com/").header("Origin", "https://y.qq.com")
        }
        // Native requests carry account authentication in comm.
        if (session != null && context != GatewayContext.Mobile) {
            request.header("Cookie", accountCookies(session))
        }
        if (expectedAccount != null) librarySession(expectedAccount)
        val mutation = module.endsWith("Write") || method == "cgi_concern_user_v2"
        val response = exchange(request.build(), challenge?.http ?: if (mutation) mutationHttp else http,
            MAX_JSON_BYTES, challenge)
        if (expectedAccount != null) librarySession(expectedAccount)
        val data = musicuData(response, challenge)
        if (session != null) ensureSession(session)
        if (challenge != null) ensureLogin(challenge)
        return data
    }

    private fun musicuData(response: Reply, challenge: PendingLogin? = null): JsonObject {
        if (challenge != null) requireLoginSuccess(response, challenge) else requireSuccess(response)
        val root = try {
            json.parseToJsonElement(response.bytes.toString(Charsets.UTF_8)) as? JsonObject ?: throw protocolError()
        } catch (_: IllegalArgumentException) {
            throw protocolError()
        }
        checkBusinessCode(root, challenge)
        val result = root[REQUEST_KEY] as? JsonObject ?: throw protocolError()
        checkBusinessCode(result, challenge, QqCodeLayer.Request)
        return result["data"] as? JsonObject ?: throw protocolError()
    }

    private fun musicuPost(body: JsonObject, mobile: Boolean): Request.Builder = Request.Builder().url(MUSICU)
        .header("User-Agent", if (mobile) "QQMusic $MOBILE_VERSION(android ${android.os.Build.VERSION.RELEASE})" else USER_AGENT)
        .header("Accept", "application/json")
        .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))

    internal fun albumTracksRequest(mid: String, offset: Int, count: Int): Request =
        catalogRequest("music.musichallAlbum.AlbumSongList", "GetAlbumSongList", buildJsonObject {
            put("albumMid", mid)
            put("order", 2)
            put("begin", offset)
            put("num", count)
        })

    /** Public metadata never needs account credentials in the body. */
    internal fun catalogRequest(module: String, method: String, param: JsonObject): Request {
        val singerHeader = module == "music.UnifiedHomepage.UnifiedHomepageSrv" && method == "GetHomepageHeader"
        val body = buildJsonObject {
            // The profile service uses the music client contract, not the web album contract.
            put("comm", buildJsonObject {
                if (singerHeader) {
                    put("ct", 11); put("cv", 13020508); put("v", 13020508); put("tmeAppID", "qqmusic")
                    put("format", "json"); put("inCharset", "utf-8"); put("outCharset", "utf-8")
                } else {
                    put("ct", 19); put("cv", 1873); put("uin", "0")
                }
            })
            put(REQUEST_KEY, buildJsonObject { put("module", module); put("method", method); put("param", param) })
        }
        return musicuPost(body, mobile = !singerHeader).build()
    }

    /** Read-only catalog requests never need the WeChat refresh credentials. */
    internal fun catalogCookies(url: HttpUrl): String? {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || when (url.host) {
                "u.y.qq.com" -> url.encodedPath != "/cgi-bin/musicu.fcg"
                "c.y.qq.com" -> url.encodedPath !in CATALOG_PATHS
                else -> true
            }) return null
        val expected = currentAccount() ?: return null
        val session = try {
            librarySession(expected)
        } catch (error: RequestFailure) {
            if (error.reason == OnlineLibraryFailureReason.SessionInvalid) return null
            throw error
        }
        return musicCookies(session)
    }

    private fun musicCookies(session: ProviderAccountSession): String {
        val key = session.credentials.getValue("musickey")
        val loginType = session.credentials.getValue("login_type")
        return "uin=${session.accountId}; qqmusic_uin=${session.accountId}; qqmusic_key=$key; qm_keyst=$key; tmeLoginType=$loginType"
    }

    private fun accountCookies(session: ProviderAccountSession): String {
        val cookies = musicCookies(session)
        return if (session.credentials.getValue("login_type") == "1") {
            "$cookies; wxopenid=${session.credentials.getValue("wxopenid")}; wxrefresh_token=${session.credentials.getValue("wxrefresh_token")}"
        } else cookies
    }

    private fun requireSession(accountId: String? = null): ProviderAccountSession {
        val session = store.session(provider)
            ?: throw RequestFailure(OnlineLibraryFailureReason.SessionMissing, "请先登录 QQ 音乐账号")
        if (accountId != null && session.accountId != accountId) {
            throw RequestFailure(OnlineLibraryFailureReason.AccountChanged, "QQ 音乐账号已切换，请刷新后重试")
        }
        val loginType = session.credentials["login_type"]
        if (session.provider != provider || positiveId(session.accountId) == null ||
            session.credentials["musicid"] != session.accountId || (loginType != "1" && loginType != "2") ||
            session.credentials["musickey"]?.let(::cookieValue) != true ||
            (loginType == "1" && (session.credentials["wxopenid"]?.let(::cookieValue) != true ||
                session.credentials["wxrefresh_token"]?.let(::cookieValue) != true))
        ) {
            throw RequestFailure(OnlineLibraryFailureReason.SessionInvalid, "本机 QQ 音乐登录凭据不完整，请重新扫码登录")
        }
        return session
    }

    private fun ensureSession(expected: ProviderAccountSession) {
        val current = requireSession(expected.accountId)
        if (current.sessionId != expected.sessionId) {
            throw RequestFailure(OnlineLibraryFailureReason.AccountChanged, "QQ 音乐登录会话已更新，请刷新后重试")
        }
    }

    private fun checkBusinessCode(
        value: JsonObject, challenge: PendingLogin? = null, layer: QqCodeLayer = QqCodeLayer.Root, field: String = "code",
    ) {
        val code = value.number(field) ?: throw protocolError()
        if (code == 0L) return
        if (challenge != null) {
            val numericCode = code.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
                ?: throw loginError(challenge.step, ProviderLoginFailure.Protocol)
            val data = value["data"] as? JsonObject
            val securityUrl = data?.text("securityURL").orEmpty()
            if (challenge.kind == LoginKind.Phone && challenge.step == "sms_send" && securityUrl.isNotEmpty()) {
                val parsedUrl = securityUrl.takeIf { it.length <= MAX_AUDIO_URL_LENGTH }?.toHttpUrlOrNull()
                val verification = parsedUrl?.let { smsVerification(challenge, it) }
                challenge.awaitingSmsVerification = verification != null
                throw loginError(challenge.step, ProviderLoginFailure.VerificationRequired,
                    businessCode = numericCode, verification = verification, verificationHost = parsedUrl?.host)
            }
            val failure = if (numericCode == 1000) ProviderLoginFailure.Expired else ProviderLoginFailure.Rejected
            throw loginError(challenge.step, failure, businessCode = numericCode)
        }
        throw RequestFailure(OnlineLibraryFailureReason.Business, "QQ 音乐拒绝请求（业务码 $code），请检查登录状态或稍后重试", code, layer)
    }

    private fun smsVerification(challenge: PendingLogin, url: HttpUrl): ProviderWebLoginChallenge? {
        val firstParty = url.host == "qq.com" || url.host.endsWith(".qq.com") ||
            url.host == "qcloud.com" || url.host.endsWith(".qcloud.com")
        if (url.scheme != "https" || url.port != 443 || !firstParty ||
            url.username.isNotEmpty() || url.password.isNotEmpty()
        ) return null
        // Only the authenticated sign-in response may introduce one exact first-party origin.
        // Do not grant suffix-wide WebView navigation. Hash routes do not change that origin.
        val navigationHosts = SMS_NAVIGATION_HOSTS + url.host
        return ProviderWebLoginChallenge(
            provider, challenge.id, url.toString(), navigationHosts, SMS_RESOURCE_HOSTS + url.host, emptyList(),
        )
    }

    private fun loginRequest(url: HttpUrl): Request = Request.Builder().url(url)
        .header("User-Agent", USER_AGENT)
        .header("Referer", "https://xui.ptlogin2.qq.com/")
        .build()

    private suspend fun exchange(request: Request, client: OkHttpClient, limit: Long, challenge: PendingLogin? = null): Reply {
        val url = request.url
        val apiHost = url.host in REQUEST_HOSTS
        val audioHead = request.method == "HEAD" && trustedAudioUrl(url) && request.header("Cookie") == null
        if (url.scheme != "https" || url.port != 443 || (!apiHost && !audioHead) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null
        ) throw IOException("QQ 请求地址不在受信任的 HTTPS 主机列表内")
        if (challenge != null) ensureLogin(challenge)
        return suspendCancellableCoroutine { continuation ->
            val call = io.github.kid141252010.fantastic.NetworkCoordinator.client(client).newCall(request)
            challenge?.register(call)
            continuation.invokeOnCancellation {
                call.cancel()
                // Request cancellation stops this call; the login operation owns challenge cleanup.
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    challenge?.unregister(call)
                    // OkHttp exceptions may contain a ticket-bearing URL. Do not propagate it.
                    if (continuation.isActive) continuation.resumeWithException(
                        if (challenge != null) loginError(
                            challenge.step, ProviderLoginFailure.Network, networkIssue = networkIssue(e),
                        ) else if (e is RequestFailure) e
                        else RequestFailure(OnlineLibraryFailureReason.Transport, "QQ 网络请求失败，请检查网络后重试"),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val reply = response.use {
                            if (request.method == "HEAD") return@use Reply(it.code, it.headers, ByteArray(0))
                            if (challenge == null && it.code !in 200..299) {
                                throw RequestFailure(OnlineLibraryFailureReason.Http, "QQ 请求未成功", it.code.toLong())
                            }
                            val body = it.body ?: throw protocolError()
                            if (body.contentLength() > limit) throw protocolError()
                            val source = body.source()
                            source.request(limit + 1)
                            if (source.buffer.size > limit) throw protocolError()
                            Reply(it.code, it.headers, source.buffer.readByteArray())
                        }
                        if (continuation.isActive) continuation.resume(reply)
                    } catch (error: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(
                            if (challenge != null) loginError(
                                challenge.step, ProviderLoginFailure.Network, networkIssue = responseReadIssue(error),
                            ) else if (error is RequestFailure) error
                            else RequestFailure(OnlineLibraryFailureReason.Transport, "QQ 响应读取失败"),
                        )
                    } finally {
                        challenge?.unregister(call)
                    }
                }
            })
        }
    }

    private fun requireSuccess(reply: Reply) {
        if (reply.status !in 200..299) throw RequestFailure(
            OnlineLibraryFailureReason.Http, "QQ 请求未成功（HTTP ${reply.status}），请稍后重试", reply.status.toLong(),
        )
    }

    private fun checkedUrl(value: String, host: String, path: String): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IOException("QQ 授权回调地址无效，请重新扫码")
        if (url.scheme != "https" || url.port != 443 || url.host != host || url.encodedPath != path ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null
        ) throw IOException("QQ 授权回调不是预期的 HTTPS 地址，请重新扫码")
        return url
    }

    private fun artworkUrl(value: String): String? {
        if (value.isEmpty()) return null
        val url = value.toHttpUrlOrNull() ?: return null
        return url.takeIf {
            it.scheme == "https" && it.port == 443 && it.host in ARTWORK_HOSTS &&
                it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
        }?.toString()
    }

    /** Parse the bounded ptuiCB string arguments without evaluating provider JavaScript. */
    private fun callbackArguments(text: String): List<String> {
        val input = text.trim()
        if (!input.startsWith("ptuiCB(")) throw protocolError()
        var index = 7
        val args = ArrayList<String>(7)
        fun skipSpaces() { while (index < input.length && input[index].isWhitespace()) index++ }
        while (args.size < 7) {
            skipSpaces()
            if (index >= input.length || input[index++] != '\'') throw protocolError()
            val value = StringBuilder()
            var closed = false
            while (index < input.length) {
                val char = input[index++]
                if (char == '\'') {
                    closed = true
                    break
                }
                if (char != '\\') {
                    value.append(char)
                    continue
                }
                if (index >= input.length) throw protocolError()
                when (val escaped = input[index++]) {
                    '\\', '\'', '/' -> value.append(escaped)
                    'n' -> value.append('\n')
                    'r' -> value.append('\r')
                    't' -> value.append('\t')
                    'x', 'u' -> {
                        val digits = if (escaped == 'x') 2 else 4
                        if (index + digits > input.length) throw protocolError()
                        val number = input.substring(index, index + digits).toIntOrNull(16) ?: throw protocolError()
                        value.append(number.toChar())
                        index += digits
                    }
                    else -> throw protocolError()
                }
            }
            if (!closed) throw protocolError()
            args += value.toString()
            skipSpaces()
            if (index < input.length && input[index] == ')') break
            if (index >= input.length || input[index++] != ',') throw protocolError()
        }
        if (args.size !in 6..7) throw protocolError()
        val ending = input.substring(index).trim()
        if (ending != ")" && ending != ");") throw protocolError()
        return args
    }

    private fun songObject(value: JsonObject): JsonObject =
        value["songInfo"] as? JsonObject ?: if (value["mid"] == null && value["data"] is JsonObject) {
            value["data"] as JsonObject
        } else value

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: throw protocolError()
    private fun kotlinx.serialization.json.JsonElement.objectValue(): JsonObject = this as? JsonObject ?: throw protocolError()
    private class RequestFailure(
        val reason: OnlineLibraryFailureReason, message: String, val numericCode: Long? = null,
        val layer: QqCodeLayer? = null,
    ) : IOException(message)

    private fun protocolError() = RequestFailure(
        OnlineLibraryFailureReason.Malformed, "QQ 响应格式与已核实协议不符，请更新客户端或稍后重试",
    )
    private fun positiveId(value: String): Long? = value.takeIf { it.length in 1..19 && it.all { char -> char in '0'..'9' } }
        ?.toLongOrNull()?.takeIf { it > 0 }
    private fun songMid(value: String): Boolean = value.length == 14 && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    private fun encryptedUin(value: String): Boolean = value.length in 1..256 && value.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '=' || it == '_' || it == '-' || it == '*'
    }
    private fun ticket(value: String, limit: Int): Boolean = value.length in 1..limit && value.all { it in '!'..'~' }
    private fun cookieValue(value: String): Boolean = value.length in 1..4096 && value.all {
        it in '!'..'~' && it != ';' && it != ',' && it != '"' && it != '\\'
    }

    private fun token(value: String, initial: Int): Int {
        var hash = initial
        for (char in value) hash = hash * 33 + char.code
        return hash and Int.MAX_VALUE
    }

    private data class Reply(val status: Int, val headers: Headers, val bytes: ByteArray)
    private enum class GatewayContext { Music, Webkit, Mobile, Phone }
    private enum class LoginKind { Qr, Phone }

    private data class AudioFormat(val quality: String, val prefix: String, val extension: String, val sizeField: String)

    private class PendingLogin(
        val id: String,
        val http: OkHttpClient,
        val cookies: LoginCookies,
        val createdAt: Long,
        val startGeneration: Long,
        val kind: LoginKind,
        var phone: String,
        var countryCode: String,
    ) {
        var signature: String = ""
        var loginSignature: String = ""
        var jsVersion: String = ""
        @Volatile var step: String = if (kind == LoginKind.Phone) "sms_send" else "qr_bootstrap"
        var awaitingSmsVerification = false
        @Volatile var cancelled = false
            private set
        private var call: Call? = null

        @Synchronized
        fun register(call: Call) {
            if (cancelled) throw IOException("QQ 登录已取消，请重新扫码")
            this.call = call
        }

        @Synchronized
        fun unregister(call: Call) {
            if (this.call === call) this.call = null
        }

        @Synchronized
        fun cancel() {
            cancelled = true
            call?.cancel()
            call = null
            signature = ""
            loginSignature = ""
            jsVersion = ""
            phone = ""
            countryCode = ""
            awaitingSmsVerification = false
            cookies.clear()
        }
    }

    private class LoginCookies : CookieJar {
        private val cookies = ArrayList<Cookie>()
        private var closed = false

        @Synchronized
        fun clear() {
            closed = true
            cookies.clear()
        }

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (url.scheme != "https" || url.host !in LOGIN_HOSTS) return
            if (closed) return
            val now = System.currentTimeMillis()
            this.cookies.removeAll { it.expiresAt <= now }
            for (cookie in cookies) {
                this.cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                if (cookie.expiresAt > now && this.cookies.size < 64) this.cookies += cookie
            }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (url.scheme != "https" || url.host !in LOGIN_HOSTS) return emptyList()
            val now = System.currentTimeMillis()
            cookies.removeAll { it.expiresAt <= now }
            return cookies.filter { it.matches(url) }
        }

        fun value(url: HttpUrl, name: String): String? = loadForRequest(url).firstOrNull { it.name == name }?.value
    }

    private companion object {
        const val APP_ID = "716027609"
        const val DAID = "383"
        const val THIRD_APP_ID = "100497308"
        const val XLOGIN = "https://xui.ptlogin2.qq.com/cgi-bin/xlogin"
        const val QR_SHOW = "https://ssl.ptlogin2.qq.com/ptqrshow"
        const val QR_POLL = "https://ssl.ptlogin2.qq.com/ptqrlogin"
        const val CHECK_SIG = "https://ssl.ptlogin2.graph.qq.com/check_sig"
        const val LOGIN_JUMP = "https://graph.qq.com/oauth2.0/login_jump"
        const val AUTHORIZE = "https://graph.qq.com/oauth2.0/authorize"
        const val MUSIC_REDIRECT = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https://y.qq.com/"
        const val MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        const val REQUEST_KEY = "req_0"
        val CATALOG_PATHS = setOf("/soso/fcgi-bin/client_search_cp", "/splcloud/fcgi-bin/smartbox_new.fcg",
            "/splcloud/fcgi-bin/gethotkey.fcg")
        const val PROFILE_HOME = "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg"
        const val MOBILE_VERSION = 21000508
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        const val QR_LIFETIME_MS = 5 * 60 * 1000L
        const val MAX_QR_BYTES = 256 * 1024L
        const val MAX_LOGIN_BYTES = 64 * 1024L
        const val MAX_BOOTSTRAP_BYTES = 1024 * 1024L
        val LOGIN_VERSION = Regex("""ptui_version\s*:\s*encodeURIComponent\("([0-9]{8,16})"\)""")
        const val MAX_JSON_BYTES = 4 * 1024 * 1024L
        const val MAX_FEED_CARDS = 500
        const val MAX_TEXT_LENGTH = 1000
        const val MAX_DURATION_SECONDS = 7 * 24 * 60 * 60L
        const val DETAIL_BATCH_SIZE = 100
        const val PLAYLIST_LIMIT = 1000
        const val LIBRARY_PAGE = 100
        const val LIBRARY_LIMIT = 100_000
        const val LIBRARY_OCCURRENCE_LIMIT = 200_000
        const val MAX_AUDIO_URL_LENGTH = 8192
        const val MAX_EXPIRY_SECONDS = 253402300799L
        val PROVIDER_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
        val EXPIRY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT)
        val AUDIO_FORMATS = listOf(
            AudioFormat("RS", "RS01", "flac", "size_hires"),
            AudioFormat("SQ", "F000", "flac", "size_flac"),
            AudioFormat("HQ", "M800", "mp3", "size_320mp3"),
            AudioFormat("MP3128", "M500", "mp3", "size_128mp3"),
            AudioFormat("AAC192", "C600", "m4a", "size_192aac"),
            AudioFormat("WEB", "C400", "m4a", "size_96aac"),
            AudioFormat("AAC48", "C200", "m4a", "size_48aac"),
            AudioFormat("OGG192", "O600", "ogg", "size_192ogg"),
            AudioFormat("OGG96", "O400", "ogg", "size_96ogg"),
        )
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val LOGIN_HOSTS = setOf("xui.ptlogin2.qq.com", "ssl.ptlogin2.qq.com", "ssl.ptlogin2.graph.qq.com", "graph.qq.com")
        val REQUEST_HOSTS = LOGIN_HOSTS + setOf("u.y.qq.com", "u6.y.qq.com", "c.y.qq.com")
        val ARTWORK_HOSTS = setOf("y.gtimg.cn", "qpic.y.qq.com", "y.qq.com")
        val SMS_NAVIGATION_HOSTS = setOf("y.qq.com")
        val SMS_RESOURCE_HOSTS = SMS_NAVIGATION_HOSTS + setOf(
            "u.y.qq.com", "c.y.qq.com", "y.gtimg.cn", "imgcache.qq.com", "ssl.captcha.qq.com",
            "turing.captcha.qcloud.com", "captcha.tencentcloudapi.com",
            "t.captcha.qq.com", "captcha.gtimg.com", "qq-web.cdn-go.cn", "static-res.qq.com",
        )
    }
}
