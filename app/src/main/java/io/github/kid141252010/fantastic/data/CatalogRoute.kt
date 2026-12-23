package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One cursor chain. Never append a provider's rows to a differently sorted Fantastic page. */
class CatalogRoute internal constructor() {
    private var server: FantasticServerConfig? = null
    private var identity: OnlineAccountKey? = null
    private var viaFantastic = false

    internal suspend fun <T> read(
        prefs: Prefs,
        account: () -> OnlineAccountKey?,
        direct: suspend () -> T,
        fallback: suspend (FantasticServerConfig) -> T,
    ): T {
        val config = prefs.serverState.value
        val expected = account()
        val first = server == null
        fun checkSource() {
            if (prefs.serverState.value != config || account() != expected ||
                !first && (server != config || identity != expected)) {
                throw CancellationException(BackendText.catalogServerChanged)
            }
        }
        currentCoroutineContext().ensureActive()
        checkSource()
        var fallbackUsed = viaFantastic
        val value = if (viaFantastic) fallback(config) else try {
            direct()
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            checkSource()
            if (!first || failure.catalogRefusal() || SourceStatus.normalizeBaseUrl(config.baseUrl) == null) throw failure
            fallbackUsed = true
            fallback(config)
        }
        currentCoroutineContext().ensureActive()
        checkSource()
        server = config
        identity = expected
        viaFantastic = fallbackUsed
        return value
    }
}

/** A service refusal is not a malformed response. Never change identity to retry it. */
internal class CatalogRejected : IOException(BackendText.catalogRejected)
internal class CatalogServiceMissing : IOException(BackendText.catalogServiceMissing)

internal fun Exception.catalogRefusal(): Boolean = when (this) {
    is CatalogRejected -> true
    is ProviderHttpException -> statusCode in 300..499
    is ProviderLoginException -> failure == ProviderLoginFailure.VerificationRequired ||
        failure == ProviderLoginFailure.Rejected || (httpStatus ?: 0) in 300..499
    else -> false
}

/** Avoid exposing raw transport exceptions, URLs or response fragments in search results. */
internal fun Exception.catalogMessage(): String = when {
    this is CatalogServiceMissing -> BackendText.catalogServiceMissing
    catalogRefusal() -> BackendText.catalogRejected
    this is ProviderHttpException -> "HTTP $statusCode"
    this is ProviderLoginException && failure == ProviderLoginFailure.Protocol -> BackendText.neteaseResponseInvalid
    this is kotlinx.serialization.SerializationException -> AppText.get(R.string.catalog_invalid_detail_response)
    else -> when (val reason = message) {
        BackendText.qqResponseInvalid, BackendText.neteaseResponseInvalid, BackendText.neteaseSongResponseInvalid,
        BackendText.albumPageStalled, BackendText.albumTracksMismatch, BackendText.albumWrong,
        AppText.get(R.string.catalog_page_no_progress) -> reason.orEmpty()
        else -> AppText.get(R.string.catalog_load_failed)
    }
}
