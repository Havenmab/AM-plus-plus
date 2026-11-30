package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.sqrt

enum class MixCurve { EQUAL_POWER, LINEAR }

enum class StretchTarget { A_ONLY, NONE }

enum class TransitionMode { STRETCH, BRIDGE, CROSSFADE }

/** 变速比为 A 每输出一秒所消耗的源音频秒数。 */
data class MixPlan(
    val transitionStartSec: Double,
    val bSourceStartSec: Double = 0.0,
    val transitionBars: Int,
    val transitionDurationSec: Double,
    val tempoRatio: Double,
    // 相对于过渡时长的比例，0.0 表示起点，1.0 表示终点。
    val bassHandoffAt: Double?,
    val curve: MixCurve,
    val reason: String,
    val stretchTarget: StretchTarget = StretchTarget.NONE,
    // 实际淡出起点与 A 对齐拍点的差值，单位为 A 源音频秒。
    val alignOffsetSec: Double = 0.0,
    val aRmsDb: Double = Double.NEGATIVE_INFINITY,
    val bRmsDb: Double = Double.NEGATIVE_INFINITY,
    val vocalStartBSec: Double? = null,
    val transitionMode: TransitionMode = if (stretchTarget == StretchTarget.A_ONLY) TransitionMode.STRETCH else TransitionMode.CROSSFADE,
    val bGainDb: Double = 0.0,
    val preMixLufs: Double = Double.NEGATIVE_INFINITY
) {
    // B 在过渡起点进入。这个位置与 A 共用时间轴。
    val bStartSec: Double get() = transitionStartSec
}

object MixPlanner {
    private const val STRETCH_LIMIT = 0.08
    private const val MIN_RATIO = 1.0 - STRETCH_LIMIT
    private const val MAX_RATIO = 1.0 + STRETCH_LIMIT
    private const val BRIDGE_LIMIT = 0.25
    // 32 个四拍小节在 120 BPM 下为 64 秒，慢歌也受同一时长上限约束。
    private const val MAX_OVERLAP_SEC = 64.0
    private const val VOCAL_TOLERANCE_SEC = 0.02
    private const val VOCAL_MARGIN_SEC = 0.15
    private const val VOCAL_SCORE_THRESHOLD = 0.55
    private const val MIN_FADE_SEC = 1.5
    private const val AUDIBLE_RMS = 0.0056234132519 // -45 dBFS
    private const val MATCH_TOLERANCE_LU = 0.5
    private const val SILENT_LEAD_SEC = 0.25
    private val lengths = listOf(32, 24, 16, 8, 4)
    private val bridgeLengths = listOf(4, 3)

    data class Track(
        val bpm: Double,
        val beats: FloatArray,
        val downbeats: FloatArray,
        val bars: List<MixFeatures.Bar>,
        val key: MixFeatures.Key?,
        val durationSec: Double,
        val firstAudibleSec: Double = 0.0,
        val rmsWindows: List<MixFeatures.RmsWindow> = emptyList(),
        val loudness: MixFeatures.LoudnessAnalysis? = null
    )

    private data class Span(val start: Double, val end: Double)
    private data class Alignment(val offset: Double, val starts: List<Double>, val description: String?)
    private data class Candidate(val start: Double, val seconds: Double, val bars: Int, val offset: Double)
    private data class Selection(val a: Candidate, val bStart: Double, val alignment: String? = null)

    private class BeatGrid(track: Track) {
        val beats = MixFeatures.timingPoints(track.beats, track.durationSec)
        val downbeats = MixFeatures.timingPoints(track.downbeats, track.durationSec)
        val bars = MixFeatures.barStarts(track.beats, track.downbeats, track.durationSec)
    }

    fun plan(a: Track, b: Track, matchTempo: Boolean = true): MixPlan {
        require(a.durationSec.isFinite() && a.durationSec > 0.0) { "A 没有可用音频" }
        require(b.durationSec.isFinite() && b.durationSec > 0.0) { "B 没有可用音频" }
        val aGrid = BeatGrid(a)
        val bGrid = BeatGrid(b)
        val aBeat = beatSeconds(a.bpm, aGrid.beats)
        val bBeat = beatSeconds(b.bpm, bGrid.beats)
        val rawRatio = aBeat / bBeat
        val tempoDifference = abs(rawRatio - 1.0)
        val largeGap = tempoDifference > BRIDGE_LIMIT + 1e-9
        val mode = when {
            !matchTempo || largeGap -> TransitionMode.CROSSFADE
            tempoDifference > STRETCH_LIMIT + 1e-9 -> TransitionMode.BRIDGE
            else -> TransitionMode.STRETCH
        }
        val ratio = if (mode == TransitionMode.STRETCH) rawRatio.coerceIn(MIN_RATIO, MAX_RATIO) else 1.0
        val target = if (ratio == 1.0) StretchTarget.NONE else StretchTarget.A_ONLY
        val distance = if (a.key != null && b.key != null) keyDistance(a.key, b.key) else null
        val maxBars = when {
            largeGap -> 2
            mode == TransitionMode.BRIDGE -> 4
            tempoDifference > 0.15 + 1e-9 -> 4
            tempoDifference > 0.10 + 1e-9 -> 8
            distance != null && distance <= 1 && tempoDifference < 0.05 -> 32
            distance != null && distance <= 1 -> 24
            else -> 16
        }
        val firstSource = b.firstAudibleSec.takeIf { it >= 0.0 && it < b.durationSec } ?: 0.0
        val lastAVocalEnd = vocalSpans(a).lastOrNull()?.end
        val vocalStartB = vocalSpans(b).firstOrNull()?.start
        val bBar = barSeconds(bGrid.downbeats, bBeat)
        val twoBars = 2 * bBar
        val minimum = minOf(MAX_OVERLAP_SEC, if (mode == TransitionMode.BRIDGE) twoBars else maxOf(twoBars, MIN_FADE_SEC))
        val aRms = RmsProfile(a)
        val bRms = RmsProfile(b)
        val lastSoundA = aRms.audible.lastOrNull()?.end ?: a.durationSec
        val aTailLength = minOf(4 * barSeconds(aGrid.downbeats, aBeat), 8.0)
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
            val fallbackAlignment = alignment(aGrid, bGrid, bStart, ratio, mode == TransitionMode.STRETCH)
            val audibleDurations = durations.mapNotNull { (bars, seconds) ->
                if (!bRms.isAudible(bStart, seconds)) return@mapNotNull null
                val bridge = if (mode == TransitionMode.BRIDGE) bridgeAlignment(aGrid, bGrid, bStart, seconds) else null
                Triple(bars, seconds, bridge ?: fallbackAlignment)
            }
            var unalignedBridge: Selection? = null
            for (span in aRms.audible.asReversed()) {
                for ((bars, seconds, alignment) in audibleDurations) {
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
                    val unaligned = latestStart.coerceAtLeast(span.start)
                    val selection = when {
                        start != null -> Selection(Candidate(start, seconds, bars, alignment.offset), bStart, alignment.description)
                        hasOverlap(unaligned) -> Selection(Candidate(unaligned, seconds, bars, 0.0), bStart)
                        else -> continue
                    }
                    // 长窗口无法对齐时，继续尝试较短的小节数。
                    if (mode != TransitionMode.BRIDGE || selection.alignment != null) return selection
                    if (unalignedBridge == null) unalignedBridge = selection
                }
            }
            return unalignedBridge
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
                for (bars in if (mode == TransitionMode.BRIDGE) bridgeLengths else lengths) {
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
        val aLufs = a.loudness?.integratedLufs ?: Double.NEGATIVE_INFINITY
        val bLufs = b.loudness?.integratedLufs ?: Double.NEGATIVE_INFINITY
        val gapLu = aLufs - bLufs
        val bGainDb = if (gapLu.isFinite() && abs(gapLu) > MATCH_TOLERANCE_LU) gapLu else 0.0
        val preMixLufs = if (aLufs.isFinite()) aLufs else bLufs
        val aWindowRms = aRms.rms(chosen.start, aEnd)
        val bWindowRms = bRms.rms(bSourceStart, bEnd)
        val aWindowLufs = a.loudness?.lufsIn(chosen.start, aEnd)
        val bWindowLufs = b.loudness?.lufsIn(bSourceStart, bEnd)?.plus(bGainDb)
        val energyDiffers = if (aWindowLufs != null && bWindowLufs != null) {
            maxOf(aWindowLufs, bWindowLufs) >= -36.5 && abs(aWindowLufs - bWindowLufs) >= 5.1
        } else {
            // 沿用只有 RMS 特征的轨道的曲线选择。
            val loud = maxOf(aWindowRms, bWindowRms)
            loud >= 0.015 && loud >= minOf(aWindowRms, bWindowRms) * 1.8
        }
        val handoff = if (largeGap) null else {
            // 优先用 B 的小节线。缺少小节线时，依次尝试节拍与过渡中点。
            val elapsed = nearestOffset(bGrid.bars, bSourceStart, chosen.seconds)
                ?: nearestOffset(aGrid.bars, chosen.start, chosen.seconds * ratio)?.div(ratio)
                ?: nearestOffset(bGrid.beats, bSourceStart, chosen.seconds)
                ?: nearestOffset(aGrid.beats, chosen.start, chosen.seconds * ratio)?.div(ratio)
                ?: chosen.seconds / 2.0
            elapsed / chosen.seconds
        }
        // 关闭分频时沿用按电平与人声选择的全频交叉曲线。
        val curve = if (energyDiffers || noIntro) MixCurve.LINEAR else MixCurve.EQUAL_POWER
        val reason = buildList {
            val gap = String.format(Locale.ROOT, "%.1f%%", tempoDifference * 100)
            when (mode) {
                TransitionMode.STRETCH -> add(String.format(Locale.ROOT, "变速同步，A ×%.3f，B 原速", ratio))
                TransitionMode.BRIDGE -> add("速度差 $gap，原速桥接")
                TransitionMode.CROSSFADE -> add(
                    if (largeGap) "速度差 $gap，使用原速短交叉" else "A 与 B 均以原速试听，使用交叉淡化"
                )
            }
            if (lastAVocalEnd != null) {
                add(if (chosen.start + VOCAL_TOLERANCE_SEC < lastAVocalEnd) "A 尾段空间不足，已前移过渡起点" else "A 在末段人声后过渡")
            }
            if (lastSoundA < a.durationSec - VOCAL_TOLERANCE_SEC) add("避开 A 的静音尾部")
            when {
                noIntro -> add("B 开头即有人声，使用短过渡")
                bEnd > deadline + 1e-9 -> add("B 的 intro 过短，放宽人声限制以保留短过渡")
                shortIntro -> add("B 的 intro 过短，缩短过渡以保留人声前余量")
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
            if (mode != TransitionMode.CROSSFADE) {
                add(selection.alignment ?: "有声区内缺少可用的对齐拍点")
            }
            if (distance != null) add("五度圈相距 ${distance} 格")
            if (bGainDb != 0.0) add(String.format(Locale.ROOT, "B 响度增益 %+.1f dB", bGainDb))
            val fade = when {
                mode == TransitionMode.BRIDGE -> "中高频短等功率交叉"
                handoff != null -> "中高频等功率交叉"
                curve == MixCurve.LINEAR -> "线性交叉"
                else -> "等功率交叉"
            }
            add(String.format(Locale.ROOT, "过渡 %.2f 秒，%s", chosen.seconds, fade))
            if (handoff != null) {
                val action = if (mode == TransitionMode.BRIDGE) "瞬时换手" else "线性交接"
                add(String.format(Locale.ROOT, "低频在 %.1f%% 处%s", handoff * 100, action))
            }
        }.joinToString(" · ")
        return MixPlan(
            chosen.start, bSourceStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason,
            target, chosen.offset, 20 * log10(aWindowRms), 20 * log10(bWindowRms), vocalStartB, mode,
            bGainDb, preMixLufs
        )
    }

    private fun alignment(a: BeatGrid, b: BeatGrid, bSourceStart: Double, ratio: Double, matchTempo: Boolean): Alignment {
        val bDownbeat = b.downbeats.firstOrNull { it >= bSourceStart }
        val useDownbeats = a.downbeats.isNotEmpty() && bDownbeat != null
        val grid = if (useDownbeats) a.downbeats else a.beats.ifEmpty { a.downbeats }
        val bAnchor = if (useDownbeats) bDownbeat else {
            b.beats.firstOrNull { it >= bSourceStart } ?: bDownbeat
        }
        if (!matchTempo || grid.isEmpty() || bAnchor == null) return Alignment(0.0, grid, null)
        // B 保持原速。把 B 的拍点延时换算成 A 源时间，向前平移每个候选拍点。
        val offset = -(bAnchor - bSourceStart) * ratio
        return shiftedAlignment(grid, offset, if (useDownbeats) "A 与 B 的重拍对齐" else "按首个可用节拍对齐")
    }

    private fun bridgeAlignment(a: BeatGrid, b: BeatGrid, bStart: Double, seconds: Double): Alignment? {
        val handoff = nearestOffset(b.bars, bStart, seconds) ?: return null
        if (a.bars.isEmpty()) return null
        // 原速下两张拍网会逐渐错开，优先在低频换手的那一拍对齐。
        return shiftedAlignment(a.bars, -handoff, "A 与 B 在低频交接点对齐重拍")
    }

    private fun shiftedAlignment(grid: List<Double>, offset: Double, description: String): Alignment =
        Alignment(offset, grid.map { it + offset }.filter { it >= 0.0 }, description)

    private fun nearestOffset(points: List<Double>, start: Double, seconds: Double): Double? =
        points.asSequence().map { it - start }
            .filter { it > 1e-9 && it < seconds - 1e-9 }
            .minByOrNull { abs(it - seconds / 2.0) }

    private fun barSeconds(downbeats: List<Double>, beat: Double): Double =
        median(downbeats.zipWithNext { from, to -> to - from }.filter { it / beat in 2.0..6.0 }) ?: 4 * beat

    private fun beatSeconds(bpm: Double, beats: List<Double>): Double {
        val seconds = 60.0 / bpm
        if (seconds > 0.0 && seconds.isFinite()) return seconds
        return median(beats.zipWithNext { from, to -> to - from }) ?: 0.5
    }

    private fun median(values: List<Double>): Double? {
        val sorted = values.sorted()
        return sorted.getOrNull(sorted.size / 2)
    }

    private fun vocalSpans(track: Track): List<Span> {
        val spans = ArrayList<Span>()
        for (bar in track.bars.sortedBy { it.startSec }) {
            if (!(bar.vocalScore >= VOCAL_SCORE_THRESHOLD)) continue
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

    private fun keyDistance(a: MixFeatures.Key, b: MixFeatures.Key): Int {
        // 小调按关系大调映射到同一条五度圈。
        val rootA = a.root + if (a.isMajor) 0 else 3
        val rootB = b.root + if (b.isMajor) 0 else 3
        val difference = abs((rootA * 7) % 12 - (rootB * 7) % 12)
        return minOf(difference, 12 - difference)
    }
}
