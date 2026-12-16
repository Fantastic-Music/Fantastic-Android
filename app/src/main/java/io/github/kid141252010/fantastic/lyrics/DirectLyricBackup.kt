package io.github.kid141252010.fantastic.lyrics

import android.os.SystemClock
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 直连层的自动选择结果，以及同一轮检索得到的候选快照。 */
internal data class DirectLyricResolution(
    val parsed: ParsedLyrics,
    val winner: LyricSearchHit,
    val scored: List<ScoredLyricCandidate>,
    val formats: Map<String, String>,
)

/** 只刷新候选列表时使用的快照；不发布歌词。 */
internal data class DirectLyricInspection(
    val scored: List<ScoredLyricCandidate>,
    val formats: Map<String, String>,
    val bestKey: String?,
)

/**
 * 直连兜底层：并发检索 QQ 音乐与网易云，按匹配度门槛与格式阶梯选出唯一候选。
 *
 * 权威来源（1412 / AMLL / Apple）不在本层处理；本层只在备份槽位内工作。
 */
internal class DirectLyricBackup(
    private val qq: QqLyricClient,
    private val ncm: NeteaseLyricClient,
    private val diagnostic: (String) -> Unit,
) {
    private class Gather(
        val scored: List<ScoredLyricCandidate>,
        val fetched: List<Pair<ScoredLyricCandidate, ParsedLyrics>>,
    )

    suspend fun searchCandidates(track: Track): List<ScoredLyricCandidate> {
        val keyword = buildLyricSearchKeyword(track)
        if (keyword.isEmpty()) return emptyList()
        val hits = coroutineScope {
            val qqHits = async { attempt("qq", "search") { qq.search(keyword) } }
            val ncmHits = async { attempt("ncm", "search") { ncm.search(keyword) } }
            qqHits.await().orEmpty() + ncmHits.await().orEmpty()
        }
        if (hits.isEmpty()) return emptyList()
        return scoreLyricCandidates(hits, track)
    }

    /** 自动选择：检索 → 各平台最佳 → 取词解析 → 匹配门槛 + 格式阶梯。 */
    suspend fun resolve(track: Track): DirectLyricResolution? {
        val gather = gather(track)
        if (gather.fetched.isEmpty()) return null
        val formats = formatsOf(gather.fetched)
        val winner = selectWinner(gather.fetched, formats) ?: run {
            diagnostic(BackendText.lyricDirectRejected(gather.scored.size))
            return null
        }
        val hit = winner.first.hit
        val format = formats[candidateKey(hit)].orEmpty()
        diagnostic(
            BackendText.lyricDirectSelected(
                hit.platform,
                gather.scored.size,
                hit.platformId,
                format,
                winner.first.score,
                lyricFormatRank(format),
                hit.durationMs - track.durationMs,
            ),
        )
        return DirectLyricResolution(winner.second, hit, gather.scored, formats)
    }

    /** 重新检索并取回各平台最佳候选的歌词，用于刷新候选列表而不发布歌词。 */
    suspend fun inspect(track: Track): DirectLyricInspection {
        val gather = gather(track)
        val formats = formatsOf(gather.fetched)
        val winner = selectWinner(gather.fetched, formats)
        return DirectLyricInspection(gather.scored, formats, winner?.first?.hit?.let(::candidateKey))
    }

    suspend fun fetchBySelection(selection: ManualLyricSelection): ParsedLyrics? = fetchLyric(
        LyricSearchHit(
            platform = selection.platform,
            platformId = selection.platformId,
            secondaryId = selection.secondaryId,
            name = selection.name,
            artist = selection.artist,
            album = selection.album,
            durationMs = selection.durationMs,
        ),
    )

    suspend fun fetchLyric(hit: LyricSearchHit): ParsedLyrics? {
        var requestMs = 0L
        var parseMs = 0L
        val song = try {
            when (hit.platform) {
                "qq" -> {
                    val started = SystemClock.elapsedRealtime()
                    val payload = qq.lyric(hit)
                    requestMs = SystemClock.elapsedRealtime() - started
                    val parseStarted = SystemClock.elapsedRealtime()
                    val song = parseQq(payload)
                    parseMs = SystemClock.elapsedRealtime() - parseStarted
                    if (song != null || payload.qrc == null) song else {
                        // 正常 QRC 一次取齐；仅解析失败后才补取逐行文本。
                        val fallbackStart = SystemClock.elapsedRealtime()
                        val fallback = qq.lyric(hit, qrc = false)
                        val fallbackParse = SystemClock.elapsedRealtime()
                        requestMs += fallbackParse - fallbackStart
                        parseQq(fallback).also { parseMs += SystemClock.elapsedRealtime() - fallbackParse }
                    }
                }
                "ncm" -> {
                    val started = SystemClock.elapsedRealtime()
                    val payload = ncm.lyric(hit.platformId)
                    requestMs = SystemClock.elapsedRealtime() - started
                    val parseStarted = SystemClock.elapsedRealtime()
                    parseNcm(payload).also { parseMs = SystemClock.elapsedRealtime() - parseStarted }
                }
                else -> null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: DirectLyricFailure) {
            diagnostic(BackendText.lyricDirectFailed(hit.platform, failure.stage, failure.kind.name))
            null
        } catch (error: Exception) {
            diagnostic(BackendText.lyricDirectFailedOther(hit.platform, "lyric"))
            null
        } ?: return null
        if (song.lines.isEmpty()) return null
        val chars = song.lines.sumOf { it.main.text.length }
        return ParsedLyrics("${hit.platform}Direct", song, requestMs, parseMs, chars)
    }

    private suspend fun gather(track: Track): Gather {
        val scored = searchCandidates(track)
        if (scored.isEmpty()) return Gather(scored, emptyList())
        val bestPerPlatform = scored.filter { it.accepted }
            .groupBy { it.hit.platform }
            .mapNotNull { (_, candidates) -> pickBestLyricCandidate(candidates) }
        if (bestPerPlatform.isEmpty()) return Gather(scored, emptyList())
        val fetched = coroutineScope {
            bestPerPlatform.map { candidate -> async { candidate to fetchLyric(candidate.hit) } }.awaitAll()
        }
        return Gather(scored, fetched.mapNotNull { (candidate, parsed) -> parsed?.let { candidate to it } })
    }

    private fun formatsOf(fetched: List<Pair<ScoredLyricCandidate, ParsedLyrics>>): Map<String, String> =
        fetched.associate { (candidate, parsed) ->
            candidateKey(candidate.hit) to effectiveLyricFormat(declaredFormat(candidate.hit.platform), parsed.song)
        }

    /** 匹配门槛之后按格式阶梯、分数、平台顺序选出唯一候选。 */
    private fun selectWinner(
        fetched: List<Pair<ScoredLyricCandidate, ParsedLyrics>>,
        formats: Map<String, String>,
    ): Pair<ScoredLyricCandidate, ParsedLyrics>? {
        val qualified = fetched.filter { (candidate, _) -> candidate.passesDirectThreshold() }
        return qualified.minWithOrNull(
            compareBy<Pair<ScoredLyricCandidate, ParsedLyrics>> { (candidate, _) ->
                lyricFormatRank(formats[candidateKey(candidate.hit)].orEmpty())
            }
                .thenByDescending { it.first.score }
                .thenBy { if (it.first.hit.platform == "qq") 0 else 1 },
        )
    }

    private suspend fun parseQq(payload: QqLyricPayload): LyricSong? = parseOnWorker {
        val romans = payload.romanization?.let(QrcCodec::unwrapEnvelope)
        val translations = payload.translation?.let(QrcCodec::unwrapEnvelope)
        if (payload.qrc != null) {
            val metadata = QrcMetadata(payload.startTs, romans, translations)
            val song = QrcCodec.parseMainLyrics(payload.qrc, metadata)
            if (song.lines.isNotEmpty()) return@parseOnWorker song.toLyricSong()
        }
        val text = payload.lrc ?: payload.qrc ?: return@parseOnWorker null
        val parsed = parseNativeTimedText(QrcCodec.unwrapEnvelope(text), word = false)
        if (parsed.lines.isEmpty()) return@parseOnWorker null
        applyQrcAnnotations(parsed.lines, romans, translations)
        parsed.toLyricSong()
    }

    private suspend fun parseNcm(payload: NeteaseLyricPayload): LyricSong? = parseOnWorker {
        val parsed = when {
            !payload.yrc.isNullOrBlank() -> parseNativeTimedText(payload.yrc, word = true)
            !payload.lrc.isNullOrBlank() -> parseNativeTimedText(payload.lrc, word = false)
            else -> return@parseOnWorker null
        }
        if (parsed.lines.isEmpty()) return@parseOnWorker null
        val annotations = buildJsonObject {
            payload.translation?.let { put("rawTransText", it) }
            payload.romanization?.let { put("rawRomaText", it) }
        }
        applyTimedTextAnnotations(parsed, annotations)
        parsed.toLyricSong()
    }

    private suspend fun parseOnWorker(block: suspend () -> LyricSong?): LyricSong? = withTimeout(PARSE_TIMEOUT_MS) {
        withContext(Dispatchers.Default) { block()?.also { LyricTextWrapEngine.prepare(it) } }
    }

    private suspend fun <T> attempt(platform: String, stage: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: DirectLyricFailure) {
        diagnostic(BackendText.lyricDirectFailed(platform, stage, failure.kind.name))
        null
    } catch (error: Exception) {
        diagnostic(BackendText.lyricDirectFailedOther(platform, stage))
        null
    }

    private companion object {
        const val PARSE_TIMEOUT_MS = 5_000L

        fun candidateKey(hit: LyricSearchHit): String = "${hit.platform}:${hit.platformId}"

        fun declaredFormat(platform: String): String = if (platform == "qq") "qrc" else "yrc"
    }
}
