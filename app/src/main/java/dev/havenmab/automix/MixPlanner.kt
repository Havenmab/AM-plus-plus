package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

enum class MixCurve { EQUAL_POWER, LINEAR }

enum class StretchTarget { A_ONLY, NONE }

enum class TransitionMode { STRETCH, BRIDGE, CROSSFADE }

/** 变速比为 A 每输出一秒所消耗的源音频秒数。顺序过渡的起点为 A 的干声切点。 */
data class MixPlan(
    // A 源时间上的实际过渡起点，已经计入对齐偏移。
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
    // A 源时间上的偏移：实际过渡起点减去对齐拍点。供诊断使用。
    val alignOffsetSec: Double = 0.0,
    val aRmsDb: Double = Double.NEGATIVE_INFINITY,
    val bRmsDb: Double = Double.NEGATIVE_INFINITY,
    val vocalStartBSec: Double? = null,
    val transitionMode: TransitionMode = if (stretchTarget == StretchTarget.A_ONLY) TransitionMode.STRETCH else TransitionMode.CROSSFADE,
    val bGainDb: Double = 0.0,
    val preMixLufs: Double = Double.NEGATIVE_INFINITY,
    val harmonicOverlap: HarmonicOverlap = HarmonicOverlap.FULL,
    val transitionType: TransitionType = if (transitionMode == TransitionMode.BRIDGE) TransitionType.BRIDGE else TransitionType.CROSSFADE,
    val typeParams: TransitionTypeParams = TransitionTypeParams()
) {
    // 回声换手时 B 等回声衰减后再进入。这个位置与 A 共用输出时间轴。
    val bStartSec: Double get() = transitionStartSec +
        (if (transitionType == TransitionType.ECHO_OUT) typeParams.echoTailFrames.toDouble() / Mixer.SR else 0.0)
}

object MixPlanner {
    private const val ENTER_BRIDGE = 0.085
    private const val EXIT_BRIDGE = 0.075
    private const val BRIDGE_LIMIT = 0.25
    // 32 个四拍小节在 120 BPM 下为 64 秒，慢歌也受同一时长上限约束。
    private const val MAX_OVERLAP_SEC = 64.0
    private const val VOCAL_TOLERANCE_SEC = 0.02
    private const val VOCAL_MARGIN_SEC = 0.15
    private const val VOCAL_SCORE_THRESHOLD = 0.55
    private const val AUDIBLE_RMS = 0.0056234132519 // -45 dBFS
    private const val MATCH_TOLERANCE_LU = 0.5
    private const val SILENT_LEAD_SEC = 0.25
    private const val TIME_EPSILON = 1e-9
    private const val BAR_ROUNDING_TOLERANCE_SEC = 0.5 / Mixer.SR

    data class Track(
        val bpm: Double,
        val beats: FloatArray,
        val downbeats: FloatArray,
        val bars: List<MixFeatures.Bar>,
        val key: MixFeatures.Key?,
        val durationSec: Double,
        val firstAudibleSec: Double = 0.0,
        val rmsWindows: List<MixFeatures.RmsWindow> = emptyList(),
        val loudness: MixFeatures.LoudnessAnalysis? = null,
        val analyzedFromSec: Double = 0.0,
        val analyzedToSec: Double = durationSec,
        val structure: StructureAnalysis.Result? = null
    )

    private data class Span(val start: Double, val end: Double) {
        val seconds: Double get() = end - start

        fun intersect(from: Double, to: Double): Span? {
            val first = maxOf(start, from)
            val last = minOf(end, to)
            return if (first < last) Span(first, last) else null
        }
    }

    private data class Alignment(
        val offset: Double, val starts: List<Double>, val description: String?, val driftingStarts: Set<Double> = emptySet()
    )
    private data class Candidate(val start: Double, val seconds: Double, val bars: Int, val offset: Double)
    private data class Selection(val a: Candidate, val bStart: Double, val alignment: String? = null)
    private data class Position(val start: Double, val alignment: Alignment?, val cueDistance: Double)

    private class BeatGrid(track: Track) {
        val beats = MixFeatures.timingPoints(track.beats, track.durationSec)
        val downbeats = MixFeatures.timingPoints(track.downbeats, track.durationSec)
        val bars = MixFeatures.barStarts(track.beats, track.downbeats, track.durationSec)
    }

    fun plan(
        a: Track, b: Track, matchTempo: Boolean = true,
        previousMode: TransitionMode = TransitionMode.STRETCH,
        manualType: TransitionType? = null
    ): MixPlan {
        require(a.durationSec.isFinite() && a.durationSec > 0.0) { "A 没有可用音频" }
        require(b.durationSec.isFinite() && b.durationSec > 0.0) { "B 没有可用音频" }
        val aGrid = BeatGrid(a)
        val bGrid = BeatGrid(b)
        val aBeat = beatSeconds(a.bpm, aGrid.beats)
        val bBeat = beatSeconds(b.bpm, bGrid.beats)
        val rawRatio = aBeat / bBeat
        val tempoDifference = abs(rawRatio - 1.0)
        val largeGap = tempoDifference > BRIDGE_LIMIT + 1e-9
        val inHysteresis = tempoDifference >= EXIT_BRIDGE - 1e-9 && tempoDifference <= ENTER_BRIDGE + 1e-9
        val preferBridge = !largeGap && (tempoDifference > ENTER_BRIDGE + 1e-9 ||
            (inHysteresis && previousMode == TransitionMode.BRIDGE))
        val mode = when {
            !matchTempo || largeGap -> TransitionMode.CROSSFADE
            preferBridge -> TransitionMode.BRIDGE
            else -> TransitionMode.STRETCH
        }
        val ratio = if (mode == TransitionMode.STRETCH) rawRatio else 1.0
        val target = if (ratio == 1.0) StretchTarget.NONE else StretchTarget.A_ONLY
        val harmony = HarmonicPolicy.between(a.key, b.key)
        val tempoBars = when {
            largeGap -> 2
            preferBridge -> 4
            tempoDifference < 0.05 -> 32
            else -> 16
        }

        val vocalsA = vocalSpans(a)
        val vocalsB = vocalSpans(b)
        val lastAVocalEnd = vocalsA.lastOrNull()?.end
        val vocalStartB = vocalsB.firstOrNull()?.start
        val aRms = RmsProfile(a, aBeat)
        val bRms = RmsProfile(b, bBeat)
        val firstSource = b.firstAudibleSec.takeIf { it >= b.analyzedFromSec && it < b.analyzedToSec } ?: b.analyzedFromSec
        val aSpans = aRms.audible
        val bSpans = bRms.audible.mapNotNull { it.intersect(firstSource, b.analyzedToSec) }
        val firstSoundB = bSpans.firstOrNull()?.start ?: firstSource
        val lastSoundA = aSpans.lastOrNull()?.end ?: a.analyzedToSec
        val outroStart = a.structure?.outroStartSec?.takeIf { it in 0.0..a.durationSec }
        val introEnd = b.structure?.introEndSec?.takeIf { it in 0.0..b.durationSec }
        val dropStart = b.structure?.firstDropSec?.takeIf { it in 0.0..b.durationSec }
        val vocalDeadline = vocalStartB?.minus(VOCAL_MARGIN_SEC) ?: Double.POSITIVE_INFINITY
        val deadline = minOf(b.analyzedToSec, introEnd ?: b.analyzedToSec, dropStart ?: b.analyzedToSec, vocalDeadline)
        val startsWithVocal = vocalStartB != null && vocalStartB <= firstSoundB

        val outroSpans = if (outroStart == null) aSpans else {
            aSpans.mapNotNull { it.intersect(outroStart, a.analyzedToSec) }
        }
        val introSpans = bSpans.mapNotNull { it.intersect(firstSoundB, deadline) }
        val bBar = barSeconds(bGrid.downbeats, bBeat, firstSoundB, deadline)
        val aTailLength = minOf(4 * barSeconds(aGrid.downbeats, aBeat), 8.0)
        val mixOutCues = a.structure?.mixOutCandidates.orEmpty().filter { it in a.analyzedFromSec..a.analyzedToSec }.sorted()
        val mixInCues = b.structure?.mixInCandidates.orEmpty().filter { it >= firstSoundB && it < b.analyzedToSec }

        // B 保持原速。把 A 的源音频时长换算到与 B 相同的输出时间线再取整。
        fun overlapBudget(aSpans: List<Span>, bSpans: List<Span>): Double = minOf(
            (aSpans.maxOfOrNull { it.seconds } ?: 0.0) / ratio,
            bSpans.maxOfOrNull { it.seconds } ?: 0.0,
            MAX_OVERLAP_SEC
        )

        fun beforeLastVocal(start: Double): Boolean = lastAVocalEnd != null && start + VOCAL_TOLERANCE_SEC < lastAVocalEnd

        fun placeA(bStart: Double, bars: Int, seconds: Double, spans: List<Span>): Selection? {
            if (!bRms.isAudible(bStart, seconds)) return null
            val bridge = if (preferBridge) bridgeAlignment(aGrid, bGrid, bStart, seconds) else null
            val alignment = bridge ?: alignment(aGrid, bGrid, bStart, seconds, ratio, mode == TransitionMode.STRETCH)
            val sourceSeconds = seconds * ratio
            val positions = buildList {
                for (span in spans.asReversed()) {
                    if (sourceSeconds > span.seconds + TIME_EPSILON) continue
                    val latest = (span.end - sourceSeconds).coerceAtLeast(span.start)
                    val cues = mixOutCues.filter { it in span.start..latest }
                    val earliest = minOf(maxOf(span.start, latest - aTailLength), cues.firstOrNull() ?: latest)
                    val aligned = alignment.starts.filter { it in earliest..latest }
                    fun position(start: Double, beatAlignment: Alignment?): Position =
                        Position(start, beatAlignment, cues.minOfOrNull { abs(it - start) } ?: Double.POSITIVE_INFINITY)

                    aligned.filterNot(::beforeLastVocal).forEach { add(position(it, alignment)) }
                    aligned.asReversed().filter(::beforeLastVocal).forEach { add(position(it, alignment)) }
                    cues.forEach { add(position(it, null)) }
                    add(position(latest, null))
                }
            }
            val chosen = positions.sortedWith(compareBy<Position> { beforeLastVocal(it.start) }
                .thenByDescending { it.alignment != null }
                .thenBy { it.start in it.alignment?.driftingStarts.orEmpty() }
                .thenBy { it.cueDistance })
                .firstOrNull {
                    aRms.isAudible(it.start, sourceSeconds) && aRms.overlaps(bRms, it.start, bStart, seconds, ratio)
                } ?: return null
            return Selection(
                Candidate(chosen.start, seconds, bars, chosen.alignment?.offset ?: 0.0), bStart,
                chosen.alignment?.description
            )
        }

        fun place(aSpans: List<Span>, bSpans: List<Span>, seconds: Double, bars: Int): Selection? {
            if (seconds <= 0.0) return null
            var best: Selection? = null
            var bestRank = Int.MAX_VALUE
            val bStarts = (mixInCues + bSpans.map { it.start }).distinct()
            for (bStart in bStarts) {
                if (bSpans.none { bStart >= it.start && seconds <= it.end - bStart }) continue
                val selection = placeA(bStart, bars, seconds, aSpans) ?: continue
                val rank = (if (beforeLastVocal(selection.a.start)) 2 else 0) +
                    (if (mode != TransitionMode.CROSSFADE && selection.alignment == null) 1 else 0)
                if (rank == 0) return selection
                if (rank < bestRank) {
                    best = selection
                    bestRank = rank
                }
            }
            return best
        }

        fun shortPlacement(aSpans: List<Span>, bSpans: List<Span>): Selection? =
            place(aSpans, bSpans, minOf(bBeat, overlapBudget(aSpans, bSpans)), 0)

        val measured = overlapBudget(outroSpans, introSpans)
        // 浮点拍点乘以小节数可能产生亚采样误差，实际时长仍限制在有效段内。
        val wholeBars = minOf(((measured + BAR_ROUNDING_TOLERANCE_SEC) / bBar).toInt(), tempoBars, harmony.maxBars)
        val selection = (wholeBars downTo 1).firstNotNullOfOrNull {
            place(outroSpans, introSpans, minOf(it * bBar, measured), it)
        }
            ?: place(outroSpans, introSpans, minOf(measured, bBar), 0)
            ?: shortPlacement(outroSpans, introSpans)
            // 结构段放不下时，只用短交接，并尽可能保住 B 的人声和 drop 边界。
            ?: shortPlacement(aSpans, introSpans)
            ?: shortPlacement(outroSpans, bSpans)
            ?: shortPlacement(aSpans, bSpans)
            ?: run {
                // 两边没有同时响声时，仍将试听点留在已有的结构或有声区内。
                val aSpan = outroSpans.lastOrNull() ?: aSpans.lastOrNull() ?: Span(a.analyzedFromSec, a.analyzedToSec)
                val bSpan = introSpans.firstOrNull() ?: bSpans.firstOrNull() ?: Span(b.analyzedFromSec, b.analyzedToSec)
                val seconds = minOf(bBeat, aSpan.seconds / ratio, bSpan.seconds)
                val start = aSpan.start + (aSpan.seconds - seconds * ratio).coerceAtLeast(0.0) / 2.0
                Selection(Candidate(start, seconds, 0, 0.0), bSpan.start)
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
        fun bassRatio(track: Track, from: Double, to: Double): Double = track.bars
            .filter { it.startSec < to && it.endSec > from }.map { it.bassRatio }.average().takeIf { it.isFinite() } ?: 0.0
        val vocalsConflict = vocalsA.any { av ->
            vocalsB.any { bv ->
                maxOf(0.0, (av.start - chosen.start) / ratio, bv.start - bSourceStart) <
                    minOf(chosen.seconds, (av.end - chosen.start) / ratio, bv.end - bSourceStart)
            }
        }
        val choice = TransitionScorer.select(
            TransitionScorer.Features(
                tempoDifference, harmony.distance, vocalsConflict,
                maxOf(bassRatio(a, chosen.start, aEnd), bassRatio(b, bSourceStart, bEnd)),
                introSpans.maxOfOrNull { it.seconds } ?: 0.0, bBeat, bBar,
                TransitionScorer.beatResidual(bGrid.beats.filter { it in firstSoundB..firstSoundB + 8 * bBar }, bBeat),
                preferBridge = preferBridge
            ),
            manualType
        )
        val needsAnchor = choice.type == TransitionType.BRIDGE || choice.type == TransitionType.BASS_SWAP
        val handoff = if (needsAnchor && chosen.seconds > 0.0) {
            // 优先用 B 的小节线。缺少小节线时，依次尝试节拍与过渡中点。
            val elapsed = nearestOffset(bGrid.bars, bSourceStart, chosen.seconds)
                ?: nearestOffset(aGrid.bars, chosen.start, chosen.seconds * ratio)?.div(ratio)
                ?: nearestOffset(bGrid.beats, bSourceStart, chosen.seconds)
                ?: nearestOffset(aGrid.beats, chosen.start, chosen.seconds * ratio)?.div(ratio)
                ?: chosen.seconds / 2.0
            elapsed / chosen.seconds
        } else null
        // 关闭分频时沿用按电平与人声选择的全频交叉曲线。
        val curve = if (energyDiffers || startsWithVocal) MixCurve.LINEAR else MixCurve.EQUAL_POWER
        val reason = buildList {
            val gap = String.format(Locale.ROOT, "%.1f%%", tempoDifference * 100)
            when {
                choice.type == TransitionType.BRIDGE -> add("速度差 $gap，原速桥接")
                mode == TransitionMode.STRETCH -> add(String.format(Locale.ROOT, "变速同步，A ×%.3f，B 原速", ratio))
                else -> add("A 与 B 均以原速试听")
            }
            if (mode != TransitionMode.CROSSFADE && inHysteresis) add("处于滞回区，沿用同步模式")
            if (lastAVocalEnd != null) {
                add(if (beforeLastVocal(chosen.start)) "A 尾段空间不足，已前移过渡起点" else "A 在末段人声后过渡")
            }
            if (lastSoundA < a.durationSec - VOCAL_TOLERANCE_SEC) add("避开 A 的静音尾部")
            if (outroStart != null && chosen.start + TIME_EPSILON < outroStart) add("A 的 outro 过短，使用短过渡")
            if (chosen.start in mixOutCues) add("A 从结构换出点开始过渡")
            when {
                startsWithVocal -> add("B 开头即有人声，使用短过渡")
                bEnd > vocalDeadline + TIME_EPSILON -> add("B 的 intro 过短，放宽人声限制以保留短过渡")
                bEnd > deadline + TIME_EPSILON -> add("B 的 intro 过短，使用短过渡")
                dropStart != null && dropStart <= deadline -> add("B 的淡化上限设在首个 drop")
                vocalStartB != null && vocalDeadline <= deadline -> {
                    if (deadline - firstSoundB < 4 * bBar) add("B 的 intro 过短，缩短过渡以保留人声前余量")
                    else add("B 的淡化上限设在首段人声前 0.15 秒")
                }
            }
            if (firstSoundB >= b.analyzedFromSec + SILENT_LEAD_SEC && bSourceStart >= firstSoundB) add("避开 B 的静音开头")
            if (!aRms.overlaps(bRms, chosen.start, bSourceStart, chosen.seconds, ratio)) {
                add("可用音频缺少同时达到 -45 dBFS 的片段")
            }
            if (chosen.bars == 0) add("可用音频不足一小节，使用短过渡")
            if (deadline > firstSoundB) {
                when {
                    bSourceStart in mixInCues -> add("B 从结构混入点进入")
                    bSourceStart <= 0.0 -> add("B 从前奏第一帧进入")
                    bSpans.any { bSourceStart >= it.start && bSourceStart < it.end } -> add("B 从有效前奏进入")
                }
            }
            if (mode != TransitionMode.CROSSFADE || choice.type == TransitionType.BRIDGE) {
                add(selection.alignment ?: "有声区内缺少可用的对齐拍点")
            }
            harmony.distance?.let { add("Camelot 距离 $it") }
            if (bGainDb != 0.0) add(String.format(Locale.ROOT, "B 响度增益 %+.1f dB", bGainDb))
            val fade = when {
                choice.type == TransitionType.FILTER_SWEEP -> "双侧扫频"
                choice.type == TransitionType.BRIDGE && harmony.overlap == HarmonicOverlap.FILTERED -> "高通滤波桥接"
                choice.type == TransitionType.BRIDGE -> "中高频短等功率交叉"
                handoff != null -> "中高频等功率交叉"
                curve == MixCurve.LINEAR -> "线性交叉"
                else -> "等功率交叉"
            }
            add(String.format(Locale.ROOT, "过渡 %.2f 秒，%s", chosen.seconds, fade))
            if (handoff != null) {
                val action = when {
                    harmony.overlap == HarmonicOverlap.FILTERED -> "滤波在 %.1f%% 处交接"
                    choice.type == TransitionType.BRIDGE -> "低频在 %.1f%% 处瞬时换手"
                    else -> "低频在 %.1f%% 处线性交接"
                }
                add(String.format(Locale.ROOT, action, handoff * 100))
            }
        }.joinToString(" · ")
        val base = MixPlan(
            chosen.start, bSourceStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason,
            target, chosen.offset, 20 * log10(aWindowRms), 20 * log10(bWindowRms), vocalStartB, mode,
            bGainDb, preMixLufs, harmony.overlap
        )
        val params = TransitionTypeParams(echoBeatSec = aBeat.coerceIn(0.01, 4.0))
        if (choice.type.sequential) {
            val noMix = choice.type == TransitionType.NO_MIX
            val cut = if (noMix) a.durationSec else {
                // 干声切点尽量贴近原定交接位置，只使用有声区内的小节线。
                aGrid.bars.filter { it > 0.0 && it <= lastSoundA && aSpans.any { span -> it > span.start && it <= span.end } }
                    .minByOrNull { abs(it - aEnd) } ?: aEnd.coerceIn(0.0, lastSoundA)
            }
            val bEntry = if (noMix) 0.0 else firstSoundB
            val tail = if (choice.type == TransitionType.ECHO_OUT) params.echoTailFrames.toDouble() / Mixer.SR else 0.0
            val detail = String.format(Locale.ROOT, "A 原速，%.2fs 切换，B 从 %.2fs 原速进入", cut, bEntry)
            val notes = buildList {
                add(choice.reason)
                add(detail)
                if (startsWithVocal) add("B 开头即有人声")
                if (tail > 0.0) add(String.format(Locale.ROOT, "B 等待 %.2fs 回声尾", tail))
                if (!noMix && firstSoundB >= b.analyzedFromSec + SILENT_LEAD_SEC) add("避开 B 的静音开头")
            }.joinToString(" · ")
            val measuredB = bRms.rms(bEntry, minOf(bEntry + bBeat, b.durationSec))
            return base.copy(
                transitionStartSec = cut, bSourceStartSec = bEntry, transitionBars = 0, transitionDurationSec = tail,
                tempoRatio = 1.0, bassHandoffAt = null, stretchTarget = StretchTarget.NONE, alignOffsetSec = 0.0,
                transitionMode = TransitionMode.CROSSFADE, harmonicOverlap = HarmonicOverlap.FULL,
                aRmsDb = 20 * log10(aRms.rms((cut - aBeat).coerceAtLeast(0.0), cut)),
                bRmsDb = 20 * log10(measuredB),
                reason = notes, transitionType = choice.type, typeParams = params
            )
        }
        return base.copy(
            reason = "$reason · ${choice.reason}",
            transitionMode = if (choice.type == TransitionType.BRIDGE) TransitionMode.BRIDGE else mode,
            transitionType = choice.type, typeParams = params
        )
    }

    private fun alignment(
        a: BeatGrid, b: BeatGrid, bSourceStart: Double, seconds: Double, speed: Double, matchTempo: Boolean
    ): Alignment {
        val beatGrid = a.beats.ifEmpty { a.downbeats }
        if (!matchTempo) return Alignment(0.0, beatGrid, null)

        fun alignFirst(grid: List<Double>, bGrid: List<Double>, description: String): Alignment? {
            val bAnchors = bGrid.asSequence().filter { it >= bSourceStart && it < bSourceStart + seconds }
                .take(Mixer.ALIGNMENT_DOWNBEATS).toList()
            val bAnchor = bAnchors.firstOrNull() ?: return null
            // A 的起点 = A 拍点 - B 的输出延时 × A 的速度。
            val offset = -(bAnchor - bSourceStart) * speed
            val driftingStarts = mutableSetOf<Double>()
            val starts = grid.mapIndexedNotNull { index, anchor ->
                val start = anchor + offset
                // 该锚点须是淡入后遇到的第一个拍点，避免报告对齐了后面的小节。
                if (start < 0.0 || (index > 0 && grid[index - 1] >= start)) return@mapIndexedNotNull null
                // 首拍吻合时，再排查后两个重拍是否因局部速度变化而错开。
                for (next in 1 until bAnchors.size) {
                    val following = grid.getOrNull(index + next)
                    if (following == null || following >= start + seconds * speed ||
                        abs((following - anchor) / speed - (bAnchors[next] - bAnchor)) >= 0.010
                    ) {
                        driftingStarts.add(start)
                        break
                    }
                }
                start
            }
            return if (starts.isEmpty()) null else Alignment(offset, starts, description, driftingStarts)
        }

        val bBeats = b.beats.ifEmpty { b.downbeats }
        return alignFirst(a.downbeats, b.downbeats, "A 与 B 的重拍对齐")
            ?: alignFirst(beatGrid, bBeats, "按首个可用节拍对齐")
            ?: Alignment(0.0, beatGrid, null)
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

    private fun barSeconds(
        downbeats: List<Double>, beat: Double, from: Double = 0.0, to: Double = Double.POSITIVE_INFINITY
    ): Double {
        fun intervals(start: Double, end: Double) = downbeats.zipWithNext { first, second ->
            (second - first).takeIf { first < end && second > start && it / beat in 2.0..6.0 }
        }.filterNotNull()
        return median(intervals(from, to)) ?: median(intervals(0.0, Double.POSITIVE_INFINITY)) ?: 4 * beat
    }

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

    private class RmsProfile(track: Track, beat: Double) {
        private val windows = track.rmsWindows.ifEmpty {
            track.bars.map { MixFeatures.RmsWindow(it.startSec, it.endSec, it.rms) }
        }.sortedBy { it.startSec }
        private val active = buildList<Span> {
            if (windows.isEmpty()) add(Span(track.analyzedFromSec, track.analyzedToSec))
            for (window in windows) {
                if (window.rms < AUDIBLE_RMS) continue
                val end = minOf(window.endSec, track.analyzedToSec)
                val start = maxOf(window.startSec, track.analyzedFromSec)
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
                // 节拍内的间隙保留在有效段内。同时响声检查仍使用未合并的区间。
                if (previous != null && span.start <= previous.end + maxOf(SILENT_LEAD_SEC, beat)) {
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
}
