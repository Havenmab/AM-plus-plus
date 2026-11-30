package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

enum class MixCurve { EQUAL_POWER, LINEAR }

/** 变速比为 B 源音频每输出一秒所消耗的秒数。 */
data class MixPlan(
    val transitionStartSec: Double,
    val bSourceStartSec: Double = 0.0,
    val transitionBars: Int,
    val transitionDurationSec: Double,
    val tempoRatio: Double,
    val bassHandoffAt: Double?,
    val curve: MixCurve,
    val reason: String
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
    private const val SEVERE_VOCAL_FRACTION = 0.30
    private val lengths = listOf(32, 24, 16, 8, 4)

    data class Track(
        val bpm: Double,
        val beats: FloatArray,
        val downbeats: FloatArray,
        val bars: List<MixFeatures.Bar>,
        val key: MixFeatures.Key?,
        val durationSec: Double,
        val firstAudibleSec: Double = 0.0
    )

    private data class Span(val start: Double, val end: Double)
    private data class Levels(val rms: Double, val bassRatio: Double)
    private data class Candidate(
        val aStart: Double,
        val bars: Int,
        val seconds: Double,
        val vocalOverlap: Double,
        val beforeAVocalEnd: Boolean
    ) {
        val severeVocalOverlap: Boolean get() = vocalOverlap >= seconds * SEVERE_VOCAL_FRACTION
    }

    private val preference = compareBy<Candidate> { it.severeVocalOverlap }
        .thenByDescending { it.bars }
        .thenBy { it.beforeAVocalEnd }
        .thenBy { it.vocalOverlap }
        .thenBy { it.aStart }

    fun plan(a: Track, b: Track, matchTempo: Boolean = true): MixPlan {
        require(a.durationSec.isFinite() && a.durationSec > 0.0) { "A 没有可用音频" }
        require(b.durationSec.isFinite() && b.durationSec > 0.0) { "B 没有可用音频" }
        val aBeat = beatSeconds(a)
        val rawRatio = beatSeconds(b) / aBeat
        val ratio = if (matchTempo) rawRatio.coerceIn(MIN_RATIO, MAX_RATIO) else 1.0
        val tempoDifference = abs(rawRatio - 1.0)
        val distance = if (a.key != null && b.key != null) keyDistance(a.key, b.key) else null
        val maxBars = when {
            tempoDifference > 0.15 + 1e-9 -> 4
            tempoDifference > 0.10 + 1e-9 -> 8
            distance != null && distance <= 1 && tempoDifference < 0.05 -> 32
            distance != null && distance <= 1 -> 24
            else -> 16
        }
        val aStarts = starts(a)
        val bSourceStart = b.firstAudibleSec.takeIf { it >= 0.0 && it < b.durationSec } ?: 0.0
        val bAvailable = (b.durationSec - bSourceStart) / ratio
        val aVocals = vocalSpans(a)
        val bVocals = vocalSpans(b)
        val lastAVocalEnd = aVocals.lastOrNull()?.end
        val barSec = median(aStarts.zipWithNext { from, to -> to - from }
            .filter { it / aBeat in 2.0..6.0 }) ?: 4.0 * aBeat
        // 保持过渡位于 A 的尾段，同时允许在自然结束前最多四小节或八秒完成淡出。
        val minEnd = (a.durationSec - minOf(4 * barSec, 8.0)).coerceAtLeast(0.0)
        val available = minOf(a.durationSec, bAvailable, MAX_OVERLAP_SEC)

        fun candidate(aStart: Double, bars: Int, seconds: Double): Candidate {
            val overlap = vocalOverlap(aVocals, bVocals, aStart, bSourceStart, seconds, ratio)
            return Candidate(
                aStart, bars, seconds,
                if (overlap > VOCAL_TOLERANCE_SEC) overlap else 0.0,
                lastAVocalEnd != null && aStart + VOCAL_TOLERANCE_SEC < lastAVocalEnd
            )
        }

        var best: Candidate? = null
        var rejectedVocalOverlap = false
        fun consider(option: Candidate) {
            if (option.bars > 8 && option.severeVocalOverlap) {
                rejectedVocalOverlap = true
                return
            }
            val current = best
            if (current == null || preference.compare(option, current) < 0) best = option
        }

        for (bars in lengths.filter { it <= maxBars }) {
            val expected = barSec * bars
            var fitsGrid = false
            for ((index, aStart) in aStarts.withIndex()) {
                val measured = aStarts.getOrNull(index + bars)?.minus(aStart)
                val nominal = measured?.takeIf { it / expected in 0.75..1.25 } ?: expected
                val limit = minOf(available, a.durationSec - aStart)
                if (nominal > limit + 1e-5 || aStart + nominal < minEnd) continue
                val seconds = minOf(nominal, limit)
                fitsGrid = true
                consider(candidate(aStart, bars, seconds))
            }
            // 缺少能容纳完整过渡的下拍时，从尾部反推起点。
            if (!fitsGrid && expected <= available + 1e-5) {
                val seconds = minOf(expected, available)
                consider(candidate(a.durationSec - seconds, bars, seconds))
            }
        }
        val full = best
        val seconds = minOf(4 * barSec, available)
        val chosen = full ?: candidate(a.durationSec - seconds, 4, seconds)
        val aLevels = levels(a.bars, chosen.aStart, chosen.aStart + chosen.seconds)
        val bLevels = levels(b.bars, bSourceStart, bSourceStart + chosen.seconds * ratio)
        val loud = maxOf(aLevels.rms, bLevels.rms)
        val quiet = minOf(aLevels.rms, bLevels.rms)
        val energyDiffers = loud >= 0.015 && loud >= quiet * 1.8
        val bassDifference = bLevels.bassRatio - aLevels.bassRatio
        val handoff = when {
            bassDifference >= 0.20 -> 0.60
            bassDifference <= -0.20 -> 0.40
            energyDiffers -> 0.50
            else -> null
        }
        val curve = if (energyDiffers || chosen.vocalOverlap > 0.0) MixCurve.LINEAR else MixCurve.EQUAL_POWER
        val reason = buildList {
            if (lastAVocalEnd != null) {
                add(if (chosen.beforeAVocalEnd) "A 尾段空间不足，已前移过渡起点" else "A 在末段人声后过渡")
            }
            add(if (bSourceStart > 0.0) "B 跳过片头静音，从有效前奏进入" else "B 从前奏第一帧进入")
            if (rejectedVocalOverlap && chosen.bars <= 8) add("长过渡人声冲突较大，已缩短")
            if (chosen.vocalOverlap > 0.0) {
                add(String.format(Locale.ROOT, "仍有约 %.1f 秒人声重叠", chosen.vocalOverlap))
            } else if (aVocals.isNotEmpty() && bVocals.isNotEmpty()) {
                add("避开两首歌的人声重叠")
            }
            if (maxBars <= 8) add("速度差较大，最多过渡 ${maxBars} 小节")
            if (!matchTempo) add("B 以原速试听")
            else if (ratio != rawRatio) add(String.format(Locale.ROOT, "变速比从 %.3f 限至 %.3f", rawRatio, ratio))
            if (distance != null) add("五度圈相距 ${distance} 格")
            val fade = if (curve == MixCurve.LINEAR) "线性交叉" else "等功率交叉"
            if (full == null) {
                add(String.format(Locale.ROOT, "可用音频不足 4 小节，按 %.2f 秒试听，%s", chosen.seconds, fade))
            } else {
                add("选用 ${chosen.bars} 小节，$fade")
            }
            if (handoff != null) add("低频在 ${(handoff * 100).toInt()}% 处交接")
        }.joinToString(" · ")
        return MixPlan(chosen.aStart, bSourceStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason)
    }

    private fun starts(track: Track): List<Double> {
        val times = MixFeatures.barStarts(track.beats, track.downbeats, track.durationSec)
        if (times.isNotEmpty()) return times
        return (listOf(0.0) + track.bars.map { it.startSec }
            .filter { it >= 0.0 && it < track.durationSec }).distinct().sorted()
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

    private fun vocalOverlap(
        a: List<Span>, b: List<Span>, aStart: Double, bStart: Double, seconds: Double, ratio: Double
    ): Double {
        var i = 0
        var j = 0
        var overlap = 0.0
        // 将 B 的原始时间换算到输出时间，再求两首歌的人声交集。
        while (i < a.size && j < b.size) {
            val aFrom = a[i].start - aStart
            val aTo = a[i].end - aStart
            val bFrom = (b[j].start - bStart) / ratio
            val bTo = (b[j].end - bStart) / ratio
            if (aFrom >= seconds || bFrom >= seconds) break
            overlap += (minOf(aTo, bTo, seconds) - maxOf(aFrom, bFrom, 0.0)).coerceAtLeast(0.0)
            if (aTo < bTo) i++ else j++
        }
        return overlap
    }

    private fun levels(bars: List<MixFeatures.Bar>, from: Double, to: Double): Levels {
        var duration = 0.0
        var energy = 0.0
        var bass = 0.0
        for (bar in bars) {
            val seconds = (minOf(bar.endSec, to) - maxOf(bar.startSec, from)).coerceAtLeast(0.0)
            val power = bar.rms * bar.rms * seconds
            duration += seconds
            energy += power
            bass += power * bar.bassRatio
        }
        return Levels(
            if (duration > 0.0) sqrt(energy / duration) else 0.0,
            if (energy > 0.0) bass / energy else 0.0
        )
    }

    private fun keyDistance(a: MixFeatures.Key, b: MixFeatures.Key): Int {
        // 小调按关系大调映射到同一条五度圈。
        val rootA = a.root + if (a.isMajor) 0 else 3
        val rootB = b.root + if (b.isMajor) 0 else 3
        val difference = abs((rootA * 7) % 12 - (rootB * 7) % 12)
        return minOf(difference, 12 - difference)
    }
}
