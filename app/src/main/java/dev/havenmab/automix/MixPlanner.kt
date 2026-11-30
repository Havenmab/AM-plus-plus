package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs

enum class MixCurve { EQUAL_POWER, LINEAR }

/** 变速比为 B 源音频的读取速率。低频交接位置为空时保留两首的低频。 */
data class MixPlan(
    val transitionStartSec: Double,
    val bStartSec: Double,
    val transitionBars: Int,
    val transitionDurationSec: Double,
    val tempoRatio: Double,
    val bassHandoffAt: Double?,
    val curve: MixCurve,
    val reason: String
)

object MixPlanner {
    private const val MIN_RATIO = 0.9
    private const val MAX_RATIO = 1.1
    private const val VOCAL_TOLERANCE_SEC = 0.02
    private const val INTRO_BARS = 16
    private val lengths = listOf(16, 8, 4, 2)

    data class Track(
        val bpm: Double,
        val beats: FloatArray,
        val downbeats: FloatArray,
        val bars: List<MixFeatures.Bar>,
        val key: MixFeatures.Key?,
        val durationSec: Double
    )

    private data class Span(val start: Double, val end: Double)
    private data class Levels(val rms: Double, val bassRatio: Double)
    private data class Candidate(
        val aStart: Double,
        val bStart: Double,
        val bars: Int,
        val seconds: Double,
        val vocalOverlap: Double,
        val beforeAVocalEnd: Boolean,
        val afterBVocalStart: Boolean,
        val reachesBVocals: Boolean,
        val introError: Double
    )

    private val preference = compareBy<Candidate> { it.vocalOverlap > 0.0 }
        .thenBy { it.beforeAVocalEnd }
        .thenBy { it.afterBVocalStart }
        .thenBy { it.vocalOverlap }
        .thenBy { it.reachesBVocals }
        .thenByDescending { it.bars }
        .thenBy { it.introError }
        .thenByDescending { it.aStart }
        .thenBy { it.bStart }

    fun plan(a: Track, b: Track): MixPlan {
        require(a.durationSec.isFinite() && a.durationSec > 0.0) { "A 没有可用音频" }
        require(b.durationSec.isFinite() && b.durationSec > 0.0) { "B 没有可用音频" }
        val aBeat = beatSeconds(a)
        val rawRatio = beatSeconds(b) / aBeat
        val ratio = rawRatio.coerceIn(MIN_RATIO, MAX_RATIO)
        val tempoMismatch = abs(rawRatio - 1.0) > 0.08 + 1e-9
        val distance = if (a.key != null && b.key != null) keyDistance(a.key, b.key) else null
        val keyLimit = when (distance) {
            0, 1 -> 16
            4, 5, 6 -> 4
            else -> 8
        }
        val maxBars = if (tempoMismatch) minOf(keyLimit, 4) else keyLimit
        val aStarts = starts(a)
        val bStarts = starts(b).take(INTRO_BARS)
        val aVocals = vocalSpans(a)
        val bVocals = vocalSpans(b)
        val lastAVocalEnd = aVocals.lastOrNull()?.end
        val firstBVocalStart = bVocals.firstOrNull()?.start
        val drop = introDrop(b.bars, firstBVocalStart)
        val introTarget = listOfNotNull(drop, firstBVocalStart).minOrNull()
        val barSec = median(aStarts.zipWithNext { from, to -> to - from }
            .filter { it / aBeat in 2.0..6.0 }) ?: 4.0 * aBeat

        fun candidate(aStart: Double, bStart: Double, bars: Int, seconds: Double): Candidate {
            val bEnd = bStart + seconds * ratio
            val overlap = vocalOverlap(aVocals, bVocals, aStart, bStart, seconds, ratio)
            return Candidate(
                aStart, bStart, bars, seconds,
                if (overlap > VOCAL_TOLERANCE_SEC) overlap else 0.0,
                lastAVocalEnd != null && aStart + VOCAL_TOLERANCE_SEC < lastAVocalEnd,
                firstBVocalStart != null && bStart >= firstBVocalStart,
                firstBVocalStart != null && bEnd > firstBVocalStart + VOCAL_TOLERANCE_SEC,
                if (introTarget != null) abs(bEnd - introTarget) else bStart
            )
        }

        fun select(aGrid: List<Double>, bGrid: List<Double>): Candidate? {
            var best: Candidate? = null
            for ((index, aStart) in aGrid.withIndex()) {
                for (bars in lengths) {
                    if (bars > maxBars) continue
                    val expected = barSec * bars
                    val measured = aGrid.getOrNull(index + bars)?.minus(aStart)
                    val seconds = measured?.takeIf { it / expected in 0.75..1.25 } ?: expected
                    if (seconds > a.durationSec - aStart) continue
                    for (bStart in bGrid) {
                        if (seconds * ratio > b.durationSec - bStart) continue
                        val option = candidate(aStart, bStart, bars, seconds)
                        if (best == null || preference.compare(option, best) < 0) best = option
                    }
                }
            }
            return best
        }
        val aligned = select(aStarts, bStarts)
        // 下拍之后放不下两小节时，先试音频起点，再按可用音频裁短。
        val full = aligned ?: select((listOf(0.0) + aStarts).distinct(), (listOf(0.0) + bStarts).distinct())
        val chosen = full ?: candidate(0.0, 0.0, 2, minOf(2 * barSec, a.durationSec, b.durationSec / ratio))
        val aLevels = levels(a.bars, chosen.aStart, chosen.aStart + chosen.seconds)
        val bLevels = levels(b.bars, chosen.bStart, chosen.bStart + chosen.seconds * ratio)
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
                add(if (chosen.beforeAVocalEnd) "A 尾段空间不足，已调整切入小节" else "A 在末段人声后过渡")
            }
            if (firstBVocalStart != null) {
                add(if (chosen.afterBVocalStart) "B 缺少可用的纯伴奏前奏" else "B 在首段人声前进入")
            }
            if (drop != null && !chosen.afterBVocalStart) add("B 参考前奏能量跃升")
            if (chosen.vocalOverlap > 0.0) {
                add(String.format(Locale.ROOT, "仍有约 %.1f 秒人声重叠", chosen.vocalOverlap))
            } else if (aVocals.isNotEmpty() && bVocals.isNotEmpty()) {
                add("避开两首歌的人声重叠")
            }
            if (tempoMismatch) add("速度差超过 8%，最多过渡 4 小节")
            if (ratio != rawRatio) add(String.format(Locale.ROOT, "变速比从 %.3f 限至 %.3f", rawRatio, ratio))
            if (distance != null) add("五度圈相距 ${distance} 格，调性允许最多 ${keyLimit} 小节")
            if (full == null) add("可用音频较短，按实际时长试听")
            else if (aligned == null) add("下拍后空间不足，采用音频起点")
            add("选用 ${chosen.bars} 小节，" + if (curve == MixCurve.LINEAR) "线性交叉" else "等功率交叉")
            if (handoff != null) add("低频在 ${(handoff * 100).toInt()}% 处交接")
        }.joinToString(" · ")
        return MixPlan(chosen.aStart, chosen.bStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason)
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

    private fun introDrop(bars: List<MixFeatures.Bar>, firstVocal: Double?): Double? =
        bars.take(INTRO_BARS).zipWithNext()
            .filter { (intro, next) ->
                (firstVocal == null || next.startSec <= firstVocal) &&
                    next.rms >= intro.rms * 1.5 && next.rms - intro.rms >= 0.015
            }
            .maxByOrNull { (intro, next) -> next.rms - intro.rms }
            ?.second?.startSec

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
            if (duration > 0.0) kotlin.math.sqrt(energy / duration) else 0.0,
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
