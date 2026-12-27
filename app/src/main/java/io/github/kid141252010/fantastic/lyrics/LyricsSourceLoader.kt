package io.github.kid141252010.fantastic.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout

internal data class ParsedLyrics(
    val source: String,
    val song: LyricSong,
    val requestMs: Long,
    val parseMs: Long,
    val chars: Int,
)

// 同一份 QQ 正文重新解析后允许补全旧缓存；不以音译换掉译文、已有注音或其他来源。
private fun ParsedLyrics.improvesQrc(cached: CachedLyrics): Boolean {
    if (source != cached.source || (source != "qqDirect" && source != "qq") || song.timing != "Word" ||
        cached.song.timing != song.timing || song.lines.size != cached.song.lines.size) return false
    var improved = false
    fun compatible(old: LyricVoice, fresh: LyricVoice): Boolean {
        if (old === fresh) return true
        if (old.text != fresh.text || old.translation != fresh.translation || old.agentName != fresh.agentName ||
            old.tokens.size != fresh.tokens.size) return false
        if (old.pronunciation.isNotBlank() && fresh.pronunciation.isBlank() &&
            fresh.tokens.none { it.pronunciation.isNotBlank() }) return false
        if (old.pronunciation.isBlank() && fresh.pronunciation.isNotBlank()) improved = true
        for (i in old.tokens.indices) {
            val a = old.tokens[i]
            val b = fresh.tokens[i]
            if (a.begin != b.begin || a.end != b.end || a.text != b.text || a.ruby != b.ruby) return false
            if (a.pronunciation.isNotBlank() && a.pronunciation != b.pronunciation) return false
            if (a.pronunciation.isBlank() && b.pronunciation.isNotBlank()) improved = true
        }
        return true
    }
    for (i in song.lines.indices) {
        val old = cached.song.lines[i]
        val fresh = song.lines[i]
        if (old.begin != fresh.begin || old.end != fresh.end ||
            !compatible(old.main, fresh.main) || !compatible(old.background, fresh.background)) return false
    }
    return improved
}

/**
 * Isolates parallel sources and serializes publication: the first backup wins until 1412 arrives,
 * a better-ranked backup or more complete readings for the same cached QRC may replace it.
 */
internal class LyricsSourceLoader(
    private val timeoutMs: Long,
    private val request: suspend (String) -> ParsedLyrics?,
    private val report: (source: String, result: Int, error: Exception?) -> Unit,
    private val reportDecision: (source: String, decision: Int) -> Unit = { _, _ -> },
    private val rank: ((String, LyricSong) -> Int)? = null,
) {
    suspend fun candidate(source: String): ParsedLyrics? = try {
        withTimeout(timeoutMs) {
            request(source).also { report(source, if (it == null) 2 else 1, null) }
        }
    } catch (timeout: TimeoutCancellationException) {
        // Isolate a source timeout, but propagate cancellation of the whole load.
        currentCoroutineContext().ensureActive()
        report(source, 4, null)
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        report(source, 3, error)
        null
    }

    suspend fun loadApple(
        cached: CachedLyrics?,
        publishCached: (CachedLyrics) -> Unit,
        publishResolved: suspend (ParsedLyrics) -> Unit,
        isCurrent: () -> Boolean = { true },
    ): ParsedLyrics? = loadSources(listOf("1412", "community", "apple"),
        cached, publishCached, publishResolved, isCurrent)

    suspend fun loadProvider(
        kind: String,
        cached: CachedLyrics?,
        publishCached: (CachedLyrics) -> Unit,
        publishResolved: suspend (ParsedLyrics) -> Unit,
        isCurrent: () -> Boolean = { true },
    ): ParsedLyrics? = loadSources(listOf("1412", kind), cached, publishCached, publishResolved, isCurrent)

    private suspend fun loadSources(
        sources: List<String>,
        cached: CachedLyrics?,
        publishCached: (CachedLyrics) -> Unit,
        publishResolved: suspend (ParsedLyrics) -> Unit,
        isCurrent: () -> Boolean,
    ): ParsedLyrics? = supervisorScope {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return@supervisorScope null
        if (cached != null) publishCached(cached)
        var bestRank = cached?.let { rank?.invoke(it.source, it.song) } ?: Int.MAX_VALUE
        var authoritative = cached?.source == "1412"
        var best: ParsedLyrics? = null
        val results = Channel<ParsedLyrics?>(sources.size)
        val jobs = sources.map { source ->
            launch { results.send(candidate(source)) }
        }
        try {
            repeat(sources.size) {
                val resolved = results.receive()
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@supervisorScope null
                if (resolved != null) {
                    val current = best
                    val nextRank = rank?.invoke(resolved.source, resolved.song) ?: 0
                    val accepted = if (resolved.source == "1412") !authoritative || nextRank <= bestRank
                        else !authoritative && (nextRank < bestRank || (nextRank == bestRank && current == null &&
                            cached != null && resolved.improvesQrc(cached)))
                    // 1: primary accepted; 2: first backup; 3: primary locked; 4: backup already selected;
                    // 5: better format or more complete QRC readings replaced the published backup.
                    reportDecision(resolved.source, when {
                        accepted && resolved.source == "1412" -> 1
                        accepted && current == null && cached == null -> 2
                        accepted -> 5
                        authoritative -> 3
                        else -> 4
                    })
                    if (accepted) {
                        best = resolved
                        bestRank = nextRank
                        authoritative = resolved.source == "1412"
                        // Only accepted results can update the UI and disk cache.
                        publishResolved(resolved)
                    }
                }
            }
            best
        } finally {
            jobs.forEach { it.cancel() }
            results.cancel()
        }
    }

}
