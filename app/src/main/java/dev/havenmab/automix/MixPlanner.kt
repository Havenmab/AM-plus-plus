package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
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
    val alignOffsetSec: Double = 0.0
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
    private data class Alignment(val offset: Double, val starts: List<Double>, val description: String?)
    private data class Candidate(val start: Double, val seconds: Double, val bars: Int, val offset: Double)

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
        val bSourceStart = b.firstAudibleSec.takeIf { it >= 0.0 && it < b.durationSec } ?: 0.0
        val aVocals = vocalSpans(a)
        val bVocals = vocalSpans(b)
        val lastAVocalEnd = aVocals.lastOrNull()?.end
        val vocalStartB = bVocals.firstOrNull { it.end > bSourceStart }?.start
        val noIntro = vocalStartB != null && vocalStartB <= bSourceStart
        val bBar = barSeconds(b, bBeat)
        val introBudget = if (vocalStartB != null && !noIntro) {
            (vocalStartB - VOCAL_MARGIN_SEC - bSourceStart).coerceAtLeast(0.0)
        } else Double.POSITIVE_INFINITY
        val shortIntro = introBudget < 4 * bBar
        val available = minOf(a.durationSec / ratio, b.durationSec - bSourceStart, introBudget, MAX_OVERLAP_SEC)
        val alignment = alignment(a, b, bSourceStart, ratio, matchTempo)
        val minEnd = (a.durationSec - minOf(4 * barSeconds(a, aBeat), 8.0)).coerceAtLeast(0.0)

        val durations = if (noIntro || shortIntro) {
            listOf(2 to minOf(2 * bBar, available))
        } else {
            buildList {
                // 前奏结束落在小节中间时，也可以在第一句前精确结束淡化。
                if (introBudget <= available && introBudget <= maxBars * bBar) {
                    add(ceil(introBudget / bBar).toInt() to introBudget)
                }
                for (bars in lengths) {
                    if (bars <= maxBars && bars * bBar <= available) add(bars to bars * bBar)
                }
                add(2 to minOf(2 * bBar, available))
            }
        }

        var chosen: Candidate? = null
        for ((bars, seconds) in durations) {
            val latestStart = (a.durationSec - seconds * ratio).coerceAtLeast(0.0)
            val earliestStart = (minEnd - seconds * ratio).coerceIn(0.0, latestStart)
            val alignedStarts = alignment.starts.filter { it in earliestStart..latestStart }
            val start = alignedStarts.firstOrNull {
                lastAVocalEnd == null || it + VOCAL_TOLERANCE_SEC >= lastAVocalEnd
            } ?: alignedStarts.lastOrNull()
            if (start != null) {
                chosen = Candidate(start, seconds, bars, alignment.offset)
                break
            }
        }
        if (chosen == null) {
            val (bars, seconds) = durations.first()
            // 音频太短或拍点过于稀疏时，按可用尾段播放。
            chosen = Candidate((a.durationSec - seconds * ratio).coerceAtLeast(0.0), seconds, bars, 0.0)
        }
        val aLevels = levels(a.bars, chosen.start, chosen.start + chosen.seconds * ratio)
        val bLevels = levels(b.bars, bSourceStart, bSourceStart + chosen.seconds)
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
        val curve = if (energyDiffers || noIntro) MixCurve.LINEAR else MixCurve.EQUAL_POWER
        val reason = buildList {
            if (lastAVocalEnd != null) {
                add(if (chosen.start + VOCAL_TOLERANCE_SEC < lastAVocalEnd) "A 尾段空间不足，已前移过渡起点" else "A 在末段人声后过渡")
            }
            when {
                noIntro -> add("B 开头即有人声，使用 2 小节短交叉")
                shortIntro -> add("B 的 intro 过短，使用最多 2 小节，保留人声前余量")
                vocalStartB != null -> add("B 的淡化上限设在首段人声前 0.15 秒")
            }
            if (!noIntro) {
                add(if (bSourceStart > 0.0) "B 跳过片头静音，从有效前奏进入" else "B 从前奏第一帧进入")
            }
            when {
                !matchTempo -> add("A 与 B 均以原速试听")
                chosen.start !in alignment.starts -> add("尾段内缺少可用的对齐拍点")
                alignment.description != null -> add(alignment.description)
            }
            if (maxBars <= 8) add("速度差较大，最多过渡 ${maxBars} 小节")
            if (matchTempo && ratio != rawRatio) {
                add(String.format(Locale.ROOT, "A 的变速比从 %.3f 限至 %.3f", rawRatio, ratio))
            }
            if (distance != null) add("五度圈相距 ${distance} 格")
            val fade = if (curve == MixCurve.LINEAR) "线性交叉" else "等功率交叉"
            if (chosen.seconds == 0.0) add("直接切入 B")
            else add(String.format(Locale.ROOT, "过渡 %.2f 秒，%s", chosen.seconds, fade))
            if (handoff != null && chosen.seconds > 0.0) add("低频在 ${(handoff * 100).toInt()}% 处交接")
        }.joinToString(" · ")
        return MixPlan(chosen.start, bSourceStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason, target, chosen.offset)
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
