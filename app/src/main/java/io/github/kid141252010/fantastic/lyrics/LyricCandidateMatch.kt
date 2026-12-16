package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.Track
import kotlin.math.abs

/** 候选与当前曲目吻合的方面；判据与自动匹配的打分保持一致。 */
enum class LyricCandidateTag { Name, Artist, Duration }

/** 候选列表界面使用的歌词候选。 */
data class LyricCandidate(
    val platform: String,
    val platformId: String,
    val secondaryId: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val durationDeltaMs: Long,
    val tags: Set<LyricCandidateTag>,
    val format: String,
    val matchScore: Int,
    val isBest: Boolean,
    val isCurrent: Boolean,
)

/** 各平台检索结果归一化后的候选。 */
internal data class LyricSearchHit(
    val platform: String,
    val platformId: String,
    val secondaryId: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
)

/** 打过分的候选；未通过硬门槛的候选保留在列表里供界面展示，但不会被自动选中。 */
internal data class ScoredLyricCandidate(
    val hit: LyricSearchHit,
    val score: Int,
    val tags: Set<LyricCandidateTag>,
    val accepted: Boolean,
)

private val stripPattern = Regex("""[、&;，,/|()·・\s\-_'"`~!?？！.。]+""")
private val artistSeparators = Regex("""[、&;，,/|·・]+""")

/** 子串命中时短串占长串的最低长度比，过低视为巧合。 */
private const val NAME_CONTAIN_MIN_RATIO = 0.34

/** 直连层自动选择的最低分数；低于它的候选视为「不是同一首」，整层放弃。 */
internal const val DIRECT_MIN_MATCH_SCORE = 9

internal fun normalizeLyricText(text: String?): String =
    text.orEmpty().lowercase().replace(stripPattern, "")

internal fun bothContains(left: String, right: String): Boolean =
    left.isNotEmpty() && right.isNotEmpty() && (left.contains(right) || right.contains(left))

internal fun splitLyricArtists(text: String?): List<String> =
    text.orEmpty().split(artistSeparators).map(::normalizeLyricText).filter { it.isNotEmpty() }

internal fun durationClose(left: Long, right: Long, toleranceMs: Long = 5_000): Boolean =
    left > 0 && right > 0 && abs(left - right) <= toleranceMs

internal fun durationFar(left: Long, right: Long, toleranceMs: Long = 20_000): Boolean =
    left > 0 && right > 0 && abs(left - right) > toleranceMs

internal class ArtistMatch(val exact: Boolean, val contains: Boolean) {
    val hit: Boolean get() = exact || contains
}

internal fun artistMatches(candidateArtist: String?, trackArtists: List<String>): ArtistMatch {
    if (trackArtists.isEmpty()) return ArtistMatch(false, false)
    val full = normalizeLyricText(candidateArtist)
    if (full.isEmpty()) return ArtistMatch(false, false)
    val parts = splitLyricArtists(candidateArtist)
    if (trackArtists.any { artist -> full == artist || parts.any { it == artist } }) {
        return ArtistMatch(exact = true, contains = false)
    }
    val contains = trackArtists.any { artist ->
        artist.length >= 2 && (bothContains(full, artist) || parts.any { part -> bothContains(part, artist) })
    }
    return ArtistMatch(exact = false, contains = contains)
}

/** 检索关键词用「标题 + 全部艺人」，减少平台返回同名异艺人的候选。 */
internal fun buildLyricSearchKeyword(track: Track): String =
    listOf(track.title.trim(), track.artist.trim()).filter { it.isNotEmpty() }.joinToString(" ")

/**
 * 给每个候选打分并标注硬门槛结果。
 *
 * 硬门槛（不满足即剔除）：
 *  - 名称全等；或双向包含且短串占长串比例不低于 [NAME_CONTAIN_MIN_RATIO]
 *  - 双方都有时长时，差距超过 20 秒视为不是同一首
 *  - 曲目有艺人时，候选必须命中至少一个艺人
 *  - 名称仅子串命中时，必须有艺人或 ±5 秒时长佐证，否则视为巧合
 *
 * 打分：名称全等 +10 / 子串 +4；艺人全等 +5 / 包含 +2；专辑全等 +2；时长接近（±5 秒）+3。
 */
internal fun scoreLyricCandidates(hits: List<LyricSearchHit>, track: Track): List<ScoredLyricCandidate> {
    val trackName = normalizeLyricText(track.title)
    val trackArtists = splitLyricArtists(track.artist)
    val trackAlbum = normalizeLyricText(track.album)
    val trackDuration = track.durationMs
    return hits.map { hit ->
        val candidateName = normalizeLyricText(hit.name)
        val candidateAlbum = normalizeLyricText(hit.album)
        val nameExact = candidateName.isNotEmpty() && candidateName == trackName
        var accepted = true
        if (!nameExact) {
            if (!bothContains(candidateName, trackName)) {
                accepted = false
            } else {
                val longer = maxOf(candidateName.length, trackName.length)
                val shorter = minOf(candidateName.length, trackName.length)
                if (shorter.toDouble() / longer < NAME_CONTAIN_MIN_RATIO) accepted = false
            }
        }
        if (accepted && durationFar(hit.durationMs, trackDuration)) accepted = false
        val artist = artistMatches(hit.artist, trackArtists)
        if (accepted && trackArtists.isNotEmpty() && !artist.hit) accepted = false
        val durationHit = durationClose(hit.durationMs, trackDuration)
        if (accepted && !nameExact && !artist.hit && !durationHit) accepted = false

        var score = if (nameExact) 10 else 4
        if (artist.exact) score += 5 else if (artist.contains) score += 2
        if (trackAlbum.isNotEmpty() && candidateAlbum == trackAlbum) score += 2
        if (durationHit) score += 3

        val tags = buildSet {
            if (nameExact) add(LyricCandidateTag.Name)
            if (artist.hit) add(LyricCandidateTag.Artist)
            if (durationHit) add(LyricCandidateTag.Duration)
        }
        ScoredLyricCandidate(hit, score, tags, accepted)
    }
}

/** 取分数最高的合格候选；同分保留先出现的那一条。 */
internal fun pickBestLyricCandidate(scored: List<ScoredLyricCandidate>): ScoredLyricCandidate? {
    var best: ScoredLyricCandidate? = null
    var bestScore = 0
    for (candidate in scored) {
        if (!candidate.accepted) continue
        if (candidate.score > bestScore) {
            bestScore = candidate.score
            best = candidate
        }
    }
    return best
}

/** 直连层的匹配度门槛：分数达标，且至少有艺人或时长之一佐证。 */
internal fun ScoredLyricCandidate.passesDirectThreshold(): Boolean =
    accepted && score >= DIRECT_MIN_MATCH_SCORE &&
        (LyricCandidateTag.Artist in tags || LyricCandidateTag.Duration in tags)

internal fun ScoredLyricCandidate.toUiCandidate(
    track: Track,
    format: String,
    isBest: Boolean,
    isCurrent: Boolean,
): LyricCandidate = LyricCandidate(
    platform = hit.platform,
    platformId = hit.platformId,
    secondaryId = hit.secondaryId,
    name = hit.name,
    artist = hit.artist,
    album = hit.album,
    durationMs = hit.durationMs,
    durationDeltaMs = hit.durationMs - track.durationMs,
    tags = tags,
    format = format,
    matchScore = score,
    isBest = isBest,
    isCurrent = isCurrent,
)
