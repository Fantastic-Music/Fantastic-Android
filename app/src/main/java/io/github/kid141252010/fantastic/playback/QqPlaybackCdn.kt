package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.Source
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owned by FantasticApp's NativeAudioHttp. Only the host preference survives a song change. */
internal class QqPlaybackCdn {
    private val firstOpen = Mutex()
    @Volatile private var preferred: String? = null

    fun supports(address: AudioAddress): Boolean = address.source == Source.QQ && address.stage == AudioStage.Cdn &&
        (address.url.host == ISURE || address.url.host == DL)

    suspend fun open(request: suspend (String) -> AudioBody): AudioBody {
        if (preferred == null) firstOpen.withLock {
            if (preferred == null) return chooseFirst(request)
        }
        if (preferred == DL) return request(DL)
        return try {
            request(ISURE)
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            request(DL).also { preferred = DL }
        }
    }

    private suspend fun chooseFirst(request: suspend (String) -> AudioBody): AudioBody {
        var primary: AudioBody? = null
        var backup: AudioBody? = null
        var selected: AudioBody? = null
        try {
            // Start both real GETs. A fast dl must not displace a working isure.
            val result = supervisorScope {
                val dl = async(start = CoroutineStart.UNDISPATCHED) { request(DL).also { backup = it } }
                try {
                    request(ISURE).also { primary = it; dl.cancel() }
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    dl.await()
                }
            }
            currentCoroutineContext().ensureActive()
            preferred = if (result === primary && result.address.url.host != DL) ISURE else DL
            selected = result
            return result
        } finally {
            // The scope has joined both calls, including a response racing cancellation.
            primary?.takeUnless { it === selected }?.let { it.cancel(); it.close() }
            backup?.takeUnless { it === selected }?.let { it.cancel(); it.close() }
        }
    }

    fun failedStream(address: AudioAddress, error: IOException): Boolean {
        if (!supports(address) || address.url.host != ISURE) return false
        val failed = when (error) {
            is AudioHttpFailure -> error.stage == AudioStage.Cdn && error.status != 416
            is AudioReadFailure -> error.stage == AudioStage.Cdn
            is EOFException -> true
            else -> false
        }
        if (failed) preferred = DL
        return failed
    }

    private companion object {
        const val ISURE = "isure.stream.qqmusic.qq.com"
        const val DL = "dl.stream.qqmusic.qq.com"
    }
}
