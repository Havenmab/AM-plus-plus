package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.sqrt

enum class MixCurve { EQUAL_POWER, LINEAR }

enum class StretchTarget { A_ONLY, NONE }

/** 变速比为 A 每输出一秒所消耗的源音频秒数。 */
data class MixPlan(
    val transitionStartSec: Double,
    val bSourceStartSec: Double = 0.0,
    val transitionBars: Int,
    val transitionDurationSec: Double,
    val tempoRatio: Double,
    val bassHandoffAt: Double?,
    val curve: MixCurve,
    val reason: String,
    val stretchTarget: StretchTarget = StretchTarget.NONE,
    // 实际淡出起点与 A 对齐拍点的差值，单位为 A 源音频秒。
    val alignOffsetSec: Double = 0.0,
    val aRmsDb: Double = Double.NEGATIVE_INFINITY,
    val bRmsDb: Double = Double.NEGATIVE_INFINITY,
    val vocalStartBSec: Double? = null
) {
    // B 在过渡起点进入。这个位置与 A 共用时间轴。
    val bStartSec: Double get() = transitionStartSec
}

object MixPlanner {
    private const val MIN_RATIO = 0.85
    private const val MAX_RATIO = 1.15
    // 32 个四拍小节在 120 BPM 下为 64 秒，慢歌也受同一时长上限约束。
    private const val MAX_OVERLAP_SEC = 64.0
    private const val VOCAL_TOLERANCE_SEC = 0.02
    private const val VOCAL_MARGIN_SEC = 0.15
    private const val MIN_FADE_SEC = 1.5
    private const val AUDIBLE_RMS = 0.0056234132519 // -45 dBFS
    private const val SILENT_LEAD_SEC = 0.25
    private val lengths = listOf(32, 24, 16, 8, 4)

    data class Track(
        val bpm: Double,
        val beats: FloatArray,
        val downbeats: FloatArray,
        val bars: List<MixFeatures.Bar>,
        val key: MixFeatures.Key?,
        val durationSec: Double,
        val firstAudibleSec: Double = 0.0,
        val rmsWindows: List<MixFeatures.RmsWindow> = emptyList()
    )

    private data class Span(val start: Double, val end: Double)
    private data class Alignment(val offset: Double, val starts: List<Double>, val description: String?)
    private data class Candidate(val start: Double, val seconds: Double, val bars: Int, val offset: Double)
    private data class Selection(val a: Candidate, val bStart: Double, val alignment: String? = null)

    fun plan(a: Track, b: Track, matchTempo: Boolean = true): MixPlan {
        require(a.durationSec.isFinite() && a.durationSec > 0.0) { "A 没有可用音频" }
        require(b.durationSec.isFinite() && b.durationSec > 0.0) { "B 没有可用音频" }
        val aBeat = beatSeconds(a)
        val bBeat = beatSeconds(b)
        val rawRatio = aBeat / bBeat
        val ratio = if (matchTempo) rawRatio.coerceIn(MIN_RATIO, MAX_RATIO) else 1.0
        val target = if (ratio == 1.0) StretchTarget.NONE else StretchTarget.A_ONLY
        val tempoDifference = abs(rawRatio - 1.0)
        val distance = if (a.key != null && b.key != null) keyDistance(a.key, b.key) else null
        val maxBars = when {
            tempoDifference > 0.15 + 1e-9 -> 4
            tempoDifference > 0.10 + 1e-9 -> 8
            distance != null && distance <= 1 && tempoDifference < 0.05 -> 32
            distance != null && distance <= 1 -> 24
            else -> 16
        }
        val firstSource = b.firstAudibleSec.takeIf { it >= 0.0 && it < b.durationSec } ?: 0.0
        val lastAVocalEnd = vocalSpans(a).lastOrNull()?.end
        val vocalStartB = vocalSpans(b).firstOrNull()?.start
        val bBar = barSeconds(b, bBeat)
        val minimum = minOf(MAX_OVERLAP_SEC, maxOf(2 * bBar, MIN_FADE_SEC))
        val aRms = RmsProfile(a)
        val bRms = RmsProfile(b)
        val lastSoundA = aRms.audible.lastOrNull()?.end ?: a.durationSec
        val aTailLength = minOf(4 * barSeconds(a, aBeat), 8.0)
        val silentIntro = (bRms.audible.firstOrNull()?.start ?: b.durationSec) >= SILENT_LEAD_SEC
        val bStarts = bRms.audible.asSequence()
            .filter { it.end > firstSource && it.start < firstSource + MAX_OVERLAP_SEC }
            .map { maxOf(firstSource, it.start) }
            .toList().ifEmpty { listOf(firstSource) }
        val playable = minOf(a.durationSec / ratio, b.durationSec, MAX_OVERLAP_SEC)
        val noIntro = vocalStartB != null && vocalStartB <= firstSource
        val deadline = vocalStartB?.minus(VOCAL_MARGIN_SEC) ?: Double.POSITIVE_INFINITY
        val shortIntro = deadline - bStarts.first() < 4 * bBar

        fun select(bStart: Double, durations: List<Pair<Int, Double>>): Selection? {
            val alignment = alignment(a, b, bStart, ratio, matchTempo)
            val audibleDurations = durations.filter { (_, seconds) -> bRms.isAudible(bStart, seconds) }
            for (span in aRms.audible.asReversed()) {
                for ((bars, seconds) in audibleDurations) {
                    val sourceSeconds = seconds * ratio
                    val latestStart = span.end - sourceSeconds
                    if (latestStart + 1e-9 < span.start) continue
                    val earliestStart = maxOf(span.start, latestStart - aTailLength)
                    fun hasOverlap(start: Double): Boolean =
                        aRms.isAudible(start, sourceSeconds) &&
                            aRms.overlaps(bRms, start, bStart, seconds, ratio)
                    val aligned = alignment.starts.filter {
                        it in earliestStart..latestStart && hasOverlap(it)
                    }
                    val start = aligned.firstOrNull {
                        lastAVocalEnd == null || it + VOCAL_TOLERANCE_SEC >= lastAVocalEnd
                    } ?: aligned.lastOrNull()
                    if (start != null) {
                        return Selection(Candidate(start, seconds, bars, alignment.offset), bStart, alignment.description)
                    }
                    val unaligned = latestStart.coerceAtLeast(span.start)
                    if (hasOverlap(unaligned)) {
                        return Selection(Candidate(unaligned, seconds, bars, 0.0), bStart)
                    }
                }
            }
            return null
        }

        val preferred = bStarts.firstNotNullOfOrNull { bStart ->
            val introBudget = deadline - bStart
            val available = minOf(playable, b.durationSec - bStart, introBudget)
            if (available < minimum) return@firstNotNullOfOrNull null
            val durations = buildList {
                // 允许在小节中间结束，以便接上 B 的首句。
                if (introBudget >= 4 * bBar && introBudget <= available && introBudget <= maxBars * bBar) {
                    add(ceil(introBudget / bBar).toInt() to introBudget)
                }
                for (bars in lengths) {
                    if (bars <= maxBars && bars * bBar in minimum..available) add(bars to bars * bBar)
                }
                add(2 to minimum)
            }
            select(bStart, durations)
        }
        val selection = if (preferred != null) {
            preferred
        } else {
            // 人声前的余量不足时，保留足够长的交叉淡化。
            val seconds = minOf(minimum, playable)
            val fallbackStarts = bStarts.map { start ->
                (if (silentIntro) start - SILENT_LEAD_SEC else start)
                    .coerceIn(0.0, (b.durationSec - seconds).coerceAtLeast(0.0))
            }.distinct()
            fallbackStarts.firstNotNullOfOrNull { select(it, listOf(2 to seconds)) } ?: run {
                // 有声尾段不足时，让最后一段声音尽量落在两边都已打开的淡化中段。
                val bStart = fallbackStarts.maxByOrNull { bRms.rms(it + seconds * 0.25, it + seconds * 0.75) }!!
                val sourceSeconds = seconds * ratio
                val latestStart = (a.durationSec - sourceSeconds).coerceAtLeast(0.0)
                val lastSpan = aRms.audible.lastOrNull()
                val center = lastSpan?.let { (it.start + it.end) / 2.0 } ?: a.durationSec
                val start = minOf(lastSoundA - sourceSeconds * 0.5, center - sourceSeconds * 0.5)
                    .coerceIn(0.0, latestStart)
                Selection(Candidate(start, seconds, 2, 0.0), bStart)
            }
        }
        val chosen = selection.a
        val bSourceStart = selection.bStart
        val aEnd = chosen.start + chosen.seconds * ratio
        val bEnd = bSourceStart + chosen.seconds
        val aBassRatio = bassRatio(a.bars, chosen.start, aEnd)
        val bBassRatio = bassRatio(b.bars, bSourceStart, bEnd)
        val aWindowRms = aRms.rms(chosen.start, aEnd)
        val bWindowRms = bRms.rms(bSourceStart, bEnd)
        val loud = maxOf(aWindowRms, bWindowRms)
        val quiet = minOf(aWindowRms, bWindowRms)
        val energyDiffers = loud >= 0.015 && loud >= quiet * 1.8
        val bassDifference = bBassRatio - aBassRatio
        val handoff = when {
            bassDifference >= 0.20 -> 0.60
            bassDifference <= -0.20 -> 0.40
            energyDiffers -> 0.50
            else -> null
        }
        val curve = if (energyDiffers || noIntro) MixCurve.LINEAR else MixCurve.EQUAL_POWER
        val reason = buildList {
            if (lastAVocalEnd != null) {
                add(if (chosen.start + VOCAL_TOLERANCE_SEC < lastAVocalEnd) "A 尾段空间不足，已前移过渡起点" else "A 在末段人声后过渡")
            }
            if (lastSoundA < a.durationSec - VOCAL_TOLERANCE_SEC) add("避开 A 的静音尾部")
            when {
                noIntro -> add("B 开头即有人声，使用 2 小节短交叉")
                bEnd > deadline + 1e-9 -> add("B 的 intro 过短，放宽人声限制以保留 2 小节短交叉")
                shortIntro -> add("B 的 intro 过短，使用 2 小节，保留人声前余量")
                vocalStartB != null && bEnd <= vocalStartB - VOCAL_MARGIN_SEC + 1e-9 ->
                    add("B 的淡化上限设在首段人声前 0.15 秒")
            }
            if (silentIntro && (bSourceStart < bStarts.first() || bRms.audible.isEmpty())) {
                add("B 前奏为静音，过渡覆盖静音段")
            }
            if (!aRms.overlaps(bRms, chosen.start, bSourceStart, chosen.seconds, ratio)) {
                add("可用音频缺少同时达到 -45 dBFS 的片段")
            }
            if (chosen.seconds < minimum) add("可用音频不足，已缩短过渡")
            if (!noIntro) {
                if (bSourceStart <= 0.0) add("B 从前奏第一帧进入")
                else if (bRms.audible.any { bSourceStart >= it.start && bSourceStart < it.end }) add("B 从有效前奏进入")
            }
            when {
                !matchTempo -> add("A 与 B 均以原速试听")
                selection.alignment == null -> add("有声区内缺少可用的对齐拍点")
                else -> add(selection.alignment)
            }
            if (maxBars <= 8) add("速度差较大，最多过渡 ${maxBars} 小节")
            if (matchTempo && ratio != rawRatio) {
                add(String.format(Locale.ROOT, "A 的变速比从 %.3f 限至 %.3f", rawRatio, ratio))
            }
            if (distance != null) add("五度圈相距 ${distance} 格")
            val fade = if (curve == MixCurve.LINEAR) "线性交叉" else "等功率交叉"
            add(String.format(Locale.ROOT, "过渡 %.2f 秒，%s", chosen.seconds, fade))
            if (handoff != null) add("低频在 ${(handoff * 100).toInt()}% 处交接")
        }.joinToString(" · ")
        return MixPlan(
            chosen.start, bSourceStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason,
            target, chosen.offset, 20 * log10(aWindowRms), 20 * log10(bWindowRms), vocalStartB
        )
    }

    private fun alignment(a: Track, b: Track, bSourceStart: Double, ratio: Double, matchTempo: Boolean): Alignment {
        val aDownbeats = MixFeatures.timingPoints(a.downbeats, a.durationSec)
        val bDownbeat = MixFeatures.timingPoints(b.downbeats, b.durationSec).firstOrNull { it >= bSourceStart }
        val useDownbeats = aDownbeats.isNotEmpty() && bDownbeat != null
        val aBeats = MixFeatures.timingPoints(a.beats, a.durationSec)
        val grid = if (useDownbeats) aDownbeats else aBeats.ifEmpty { aDownbeats }
        val bAnchor = if (useDownbeats) bDownbeat else {
            MixFeatures.timingPoints(b.beats, b.durationSec).firstOrNull { it >= bSourceStart } ?: bDownbeat
        }
        if (!matchTempo || grid.isEmpty() || bAnchor == null) return Alignment(0.0, grid, null)
        // B 保持原速。把 B 的拍点延时换算成 A 源时间，向前平移每个候选拍点。
        val offset = -(bAnchor - bSourceStart) * ratio
        val starts = grid.map { it + offset }.filter { it >= 0.0 }
        return Alignment(offset, starts, if (useDownbeats) "A 与 B 的重拍对齐" else "按首个可用节拍对齐")
    }

    private fun barSeconds(track: Track, beat: Double): Double {
        val downbeats = MixFeatures.timingPoints(track.downbeats, track.durationSec)
        return median(downbeats.zipWithNext { from, to -> to - from }.filter { it / beat in 2.0..6.0 }) ?: 4 * beat
    }

    private fun beatSeconds(track: Track): Double {
        val seconds = 60.0 / track.bpm
        if (seconds > 0.0 && seconds.isFinite()) return seconds
        val beats = MixFeatures.timingPoints(track.beats, track.durationSec)
        return median(beats.zipWithNext { from, to -> to - from }) ?: 0.5
    }

    private fun median(values: List<Double>): Double? {
        val sorted = values.sorted()
        return sorted.getOrNull(sorted.size / 2)
    }

    private fun vocalSpans(track: Track): List<Span> {
        val spans = ArrayList<Span>()
        for (bar in track.bars.sortedBy { it.startSec }) {
            if (!bar.hasVocals) continue
            val start = bar.startSec.coerceAtLeast(0.0)
            val end = bar.endSec.coerceAtMost(track.durationSec)
            if (!start.isFinite() || !end.isFinite() || start >= end) continue
            val previous = spans.lastOrNull()
            if (previous != null && start <= previous.end) {
                spans[spans.lastIndex] = Span(previous.start, maxOf(previous.end, end))
            } else {
                spans.add(Span(start, end))
            }
        }
        return spans
    }

    private class RmsProfile(track: Track) {
        private val windows = track.rmsWindows.ifEmpty {
            track.bars.map { MixFeatures.RmsWindow(it.startSec, it.endSec, it.rms) }
        }.sortedBy { it.startSec }
        private val active = buildList<Span> {
            if (windows.isEmpty()) add(Span(0.0, track.durationSec))
            for (window in windows) {
                if (window.rms < AUDIBLE_RMS) continue
                val end = minOf(window.endSec, track.durationSec)
                val start = window.startSec.coerceAtLeast(0.0)
                if (start >= end) continue
                val previous = lastOrNull()
                if (previous != null && start <= previous.end) {
                    this[lastIndex] = Span(previous.start, maxOf(previous.end, end))
                } else {
                    add(Span(start, end))
                }
            }
        }
        val audible = buildList<Span> {
            for (span in active) {
                val previous = lastOrNull()
                // 合并短暂间隙，避免把鼓点之间的空隙当成片尾静音。
                if (previous != null && span.start <= previous.end + SILENT_LEAD_SEC) {
                    this[lastIndex] = Span(previous.start, span.end)
                } else {
                    add(span)
                }
            }
        }

        fun rms(from: Double, to: Double): Double {
            if (to <= from) return 0.0
            // 没有 RMS 特征时仍可按时长和拍点规划。
            if (windows.isEmpty()) return AUDIBLE_RMS
            var energy = 0.0
            for (window in windows) {
                if (window.startSec >= to) break
                if (window.endSec <= from) continue
                val seconds = minOf(window.endSec, to) - maxOf(window.startSec, from)
                energy += window.rms * window.rms * seconds
            }
            return sqrt(energy / (to - from))
        }

        fun isAudible(start: Double, seconds: Double): Boolean =
            rms(start, start + seconds) >= AUDIBLE_RMS &&
                rms(start + seconds * 0.25, start + seconds * 0.75) >= AUDIBLE_RMS

        fun overlaps(other: RmsProfile, aStart: Double, bStart: Double, seconds: Double, speed: Double): Boolean {
            // 在淡化中段比较映射到同一输出时间的有声区间。
            val from = seconds * 0.25
            val to = seconds * 0.75
            val minimum = minOf(0.1, to - from)
            var a = 0
            var b = 0
            var shared = 0.0
            while (a < active.size && b < other.active.size) {
                val aSpan = active[a]
                val bSpan = other.active[b]
                val aEnd = (aSpan.end - aStart) / speed
                val bEnd = bSpan.end - bStart
                val start = maxOf(from, (aSpan.start - aStart) / speed, bSpan.start - bStart)
                if (start >= to) break
                shared += (minOf(to, aEnd, bEnd) - start).coerceAtLeast(0.0)
                if (shared + 1e-9 >= minimum) return true
                if (aEnd <= bEnd) a++ else b++
            }
            return false
        }
    }

    private fun bassRatio(bars: List<MixFeatures.Bar>, from: Double, to: Double): Double {
        var energy = 0.0
        var bass = 0.0
        for (bar in bars) {
            val seconds = (minOf(bar.endSec, to) - maxOf(bar.startSec, from)).coerceAtLeast(0.0)
            val power = bar.rms * bar.rms * seconds
            energy += power
            bass += power * bar.bassRatio
        }
        return if (energy > 0.0) bass / energy else 0.0
    }

    private fun keyDistance(a: MixFeatures.Key, b: MixFeatures.Key): Int {
        // 小调按关系大调映射到同一条五度圈。
        val rootA = a.root + if (a.isMajor) 0 else 3
        val rootB = b.root + if (b.isMajor) 0 else 3
        val difference = abs((rootA * 7) % 12 - (rootB * 7) % 12)
        return minOf(difference, 12 - difference)
    }
}
