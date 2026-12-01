package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

enum class MixCurve { EQUAL_POWER, LINEAR }

enum class StretchTarget { A_ONLY, NONE }

enum class TransitionMode { STRETCH, BRIDGE, CROSSFADE }

enum class TempoRelation(internal val lengthFactor: Double) {
    LOCKED(1.0), NEAR(0.97), STRETCHABLE(0.90), DRIFTING(0.35), FAR(0.0);

    internal val canBeatMatch: Boolean get() = this <= STRETCHABLE
}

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
    val typeParams: TransitionTypeParams = TransitionTypeParams(),
    val tempoRelation: TempoRelation = TempoRelation.LOCKED,
    val aDownbeatStride: Int = 1,
    val bDownbeatStride: Int = 1,
    val crossover: Double? = null,
    val held: Double = 0.0,
    val midTiltDb: Double = 0.0,
    val tailRiseAt: Double = 0.5,
    val aDownbeatPhase: Int = 0
) {
    // 回声换手时 B 等回声衰减后再进入。这个位置与 A 共用输出时间轴。
    val bStartSec: Double get() = transitionStartSec +
        (if (transitionType == TransitionType.ECHO_OUT) typeParams.echoTailFrames.toDouble() / Mixer.SR else 0.0)
}

object MixPlanner {
    private const val ENTER_BRIDGE = 0.085
    private const val EXIT_BRIDGE = 0.075
    private const val MAX_OVERLAP_SEC = 25.0
    private const val MIN_OVERLAP_SEC = 0.8
    private const val MIN_LENGTH_FACTOR = 0.25
    private const val SILENCE_RMS = 0.001 // -60 dBFS
    private const val VOCAL_TOLERANCE_SEC = 0.02
    private const val VOCAL_MARGIN_SEC = 0.15
    private const val VOCAL_SCORE_THRESHOLD = 0.55
    private const val AUDIBLE_RMS = 0.0056234132519 // -45 dBFS
    private const val MATCH_TOLERANCE_LU = 0.5
    private const val SILENT_LEAD_SEC = 0.25
    private const val TIME_EPSILON = 1e-9
    private const val BAR_ROUNDING_TOLERANCE_SEC = 0.5 / Mixer.SR
    private const val FIT_DOWNBEATS = 4
    private const val ALIGN_TOLERANCE_SEC = 0.010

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
        val structure: StructureAnalysis.Result? = null,
        val medianRms: Double? = null
    ) {
        val profile: TrackProfile get() = RmsProfile(this).edgeProfile(this)
    }

    data class TrackProfile(val startsHot: Boolean, val endsHot: Boolean, val outroSlope: Double, val leadIn: Double)

    private data class Span(val start: Double, val end: Double) {
        val seconds: Double get() = end - start

        fun intersect(from: Double, to: Double): Span? {
            val first = maxOf(start, from)
            val last = minOf(end, to)
            return if (first < last) Span(first, last) else null
        }
    }

    private data class Alignment(
        val start: Double, val speed: Double, val offset: Double = 0.0,
        val description: String? = null, val errorSec: Double = 0.0
    )
    private data class Candidate(
        val start: Double, val seconds: Double, val bars: Int, val speed: Double,
        val offset: Double = 0.0, val availableSec: Double = seconds,
        val aSpan: Span = Span(start, start + seconds * speed)
    )
    private data class Selection(val a: Candidate, val bStart: Double, val alignment: String? = null)
    private data class Position(val start: Double, val span: Span, val alignment: Alignment?, val cueDistance: Double)

    private data class TempoMatch(val ratio: Double, val aStride: Int, val bStride: Int, val tolerance: Double) {
        val difference: Double get() = abs(ratio - 1.0)
        val folded: Boolean get() = aStride != bStride

        fun relation(previousMode: TransitionMode): TempoRelation = when {
            folded || difference <= 0.015 + tolerance -> TempoRelation.LOCKED
            difference <= 0.03 + tolerance -> TempoRelation.NEAR
            difference > 0.25 + tolerance -> TempoRelation.FAR
            difference > ENTER_BRIDGE + tolerance ||
                (previousMode == TransitionMode.BRIDGE && difference >= EXIT_BRIDGE - tolerance) -> TempoRelation.DRIFTING
            else -> TempoRelation.STRETCHABLE
        }
    }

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

        val vocalsA = vocalSpans(a)
        val vocalsB = vocalSpans(b)
        val lastAVocalEnd = vocalsA.lastOrNull()?.end
        val vocalStartB = vocalsB.firstOrNull()?.start
        val aRms = RmsProfile(a)
        val bRms = RmsProfile(b)
        val firstSource = b.firstAudibleSec.takeIf { it >= b.analyzedFromSec && it < b.analyzedToSec } ?: b.analyzedFromSec
        val lastSoundA = aRms.active.lastOrNull()?.end ?: a.analyzedToSec
        val outroStart = a.structure?.outroStartSec?.takeIf { it in 0.0..a.durationSec }
        val introEnd = b.structure?.introEndSec?.takeIf { it in 0.0..b.durationSec }
        val dropStart = b.structure?.firstDropSec?.takeIf { it in 0.0..b.durationSec }
        val vocalDeadline = vocalStartB?.minus(VOCAL_MARGIN_SEC) ?: Double.POSITIVE_INFINITY
        val deadline = minOf(b.analyzedToSec, introEnd ?: b.analyzedToSec, dropStart ?: b.analyzedToSec, vocalDeadline)

        // 只用落在有效尾奏、前奏内的一对拍点来估计局部拍长。
        val aTempoStart = maxOf(outroStart ?: a.analyzedFromSec, aRms.active.firstOrNull()?.start ?: a.analyzedFromSec)
        val bTempoStart = bRms.active.firstNotNullOfOrNull { it.intersect(firstSource, deadline)?.start } ?: firstSource
        val aBeat = beatSeconds(a.bpm, aGrid.beats, aTempoStart, lastSoundA)
        val bBeat = beatSeconds(b.bpm, bGrid.beats, bTempoStart, deadline)
        val tempo = tempoMatch(aBeat, bBeat)
        val tempoRelation = tempo.relation(previousMode)
        val harmony = HarmonicPolicy.between(a.key, b.key)
        val aProfile = aRms.edgeProfile(a)
        val bProfile = bRms.edgeProfile(b)

        val aSpans = aRms.audible(aBeat)
        val bSpans = bRms.audible(bBeat).mapNotNull { it.intersect(firstSource, b.analyzedToSec) }
        val firstSoundB = bSpans.firstOrNull()?.start ?: firstSource
        val startsWithVocal = vocalStartB != null && vocalStartB <= firstSoundB

        val outroSpans = if (outroStart == null) aSpans else {
            aSpans.mapNotNull { it.intersect(outroStart, a.analyzedToSec) }
        }
        val introSpans = bSpans.mapNotNull { it.intersect(firstSoundB, deadline) }
        val bBar = barSeconds(bGrid.downbeats, bBeat, firstSoundB, deadline)
        val aTailLength = minOf(4 * barSeconds(aGrid.downbeats, aBeat), 8.0)
        val mixOutCues = a.structure?.mixOutCandidates.orEmpty().filter { it in a.analyzedFromSec..a.analyzedToSec }.sorted()
        val mixInCues = b.structure?.mixInCandidates.orEmpty().filter { it >= firstSoundB && it < b.analyzedToSec }
        val aLufs = a.loudness?.integratedLufs ?: Double.NEGATIVE_INFINITY
        val bLufs = b.loudness?.integratedLufs ?: Double.NEGATIVE_INFINITY
        val gapLu = aLufs - bLufs
        val bGainDb = if (gapLu.isFinite() && abs(gapLu) > MATCH_TOLERANCE_LU) gapLu else 0.0
        val preMixLufs = if (aLufs.isFinite()) aLufs else bLufs

        val keepLeadIn = bProfile.leadIn >= 0.3
        val tailIntro = introSpans.firstOrNull()?.let { if (keepLeadIn) Span(b.analyzedFromSec, it.end) else it }
        val tailFrom = maxOf(outroStart ?: a.analyzedFromSec,
            aSpans.lastOrNull()?.start ?: maxOf(a.analyzedFromSec, a.durationSec - 10.0))
        val tailOutro = Span(tailFrom, a.analyzedToSec).takeIf { it.seconds > 0.0 }
        val tailBudget = if (tailIntro != null && tailOutro != null) minOf(tailIntro.seconds, tailOutro.seconds) else 0.0
        val tailEligible = aProfile.outroSlope < -1.5 && (keepLeadIn || !bProfile.startsHot) &&
            tailBudget > 0.0
        val intro = introSpans.maxByOrNull { it.seconds }
        val outro = outroSpans.maxByOrNull { it.seconds }
        val choice = TransitionScorer.select(
            TransitionScorer.Features(
                tempo.difference, tempoRelation, harmony.distance,
                vocalsA.any { v -> outro?.let { v.start < it.end && v.end > it.start } == true } &&
                    vocalsB.any { v -> intro?.let { v.start < it.end && v.end > it.start } == true },
                maxOf(bandRatio(a, outro) { it.bassRatio } ?: 0.0, bandRatio(b, intro) { it.bassRatio } ?: 0.0),
                if (tailEligible) tailBudget else intro?.seconds ?: 0.0, bBeat, bBar,
                TransitionScorer.beatResidual(bGrid.beats.filter { it in firstSoundB..firstSoundB + 8 * bBar }, bBeat),
                tailRide = tailEligible
            ),
            manualType
        )
        val params = TransitionTypeParams(echoBeatSec = aBeat.coerceIn(0.01, 4.0))
        if (choice.type.sequential) {
            val noMix = choice.type == TransitionType.NO_MIX
            val cut = if (noMix) a.durationSec else {
                aGrid.bars.lastOrNull { it > 0.0 && it <= lastSoundA &&
                    aSpans.any { span -> it > span.start && it <= span.end } } ?: lastSoundA
            }
            val bEntry = if (noMix) 0.0 else firstSoundB
            val tail = if (choice.type == TransitionType.ECHO_OUT) params.echoTailFrames.toDouble() / Mixer.SR else 0.0
            val notes = buildList {
                add(choice.reason)
                add(String.format(Locale.ROOT, "A 原速，%.2fs 切换，B 从 %.2fs 原速进入", cut, bEntry))
                if (startsWithVocal) add("B 开头即有人声")
                if (tail > 0.0) add(String.format(Locale.ROOT, "B 等待 %.2fs 回声尾", tail))
                if (!noMix && firstSoundB >= b.analyzedFromSec + SILENT_LEAD_SEC) add("避开 B 的静音开头")
            }.joinToString(" · ")
            return MixPlan(
                cut, bEntry, 0, tail, 1.0, null, MixCurve.EQUAL_POWER, notes,
                aRmsDb = 20 * log10(aRms.rms((cut - aBeat).coerceAtLeast(0.0), cut)),
                bRmsDb = 20 * log10(bRms.rms(bEntry, minOf(bEntry + bBeat, b.durationSec))),
                vocalStartBSec = vocalStartB, bGainDb = bGainDb, preMixLufs = preMixLufs,
                transitionType = choice.type, typeParams = params, tempoRelation = tempoRelation
            )
        }

        val tailRide = choice.type == TransitionType.TAIL_RIDE
        val mode = when {
            choice.type == TransitionType.BRIDGE -> TransitionMode.BRIDGE
            !tailRide && matchTempo && tempoRelation.canBeatMatch -> TransitionMode.STRETCH
            else -> TransitionMode.CROSSFADE
        }
        val planningRatio = if (mode == TransitionMode.STRETCH) tempo.ratio else 1.0
        // B 保持原速。把 A 的源音频时长换算到与 B 相同的输出时间线再取整。
        fun overlapBudget(aSpans: List<Span>, bSpans: List<Span>): Double = minOf(
            (aSpans.maxOfOrNull { it.seconds } ?: 0.0) / planningRatio,
            bSpans.maxOfOrNull { it.seconds } ?: 0.0,
            MAX_OVERLAP_SEC
        )

        fun beforeLastVocal(start: Double): Boolean = lastAVocalEnd != null && start + VOCAL_TOLERANCE_SEC < lastAVocalEnd

        fun placeA(bStart: Double, bars: Int, seconds: Double, spans: List<Span>): Selection? {
            if (!bRms.isAudible(bStart, seconds)) return null
            val bridge = if (mode == TransitionMode.BRIDGE) bridgeAlignment(aGrid, bGrid, bStart, seconds) else null
            val alignments = bridge ?: alignments(
                aGrid, bGrid, bStart, seconds, tempo, mode == TransitionMode.STRETCH
            )
            val positions = buildList {
                for (span in spans.asReversed()) {
                    val firstCue = mixOutCues.firstOrNull { it >= span.start }
                    fun position(start: Double, latest: Double, alignment: Alignment? = null): Position {
                        val distance = mixOutCues.asSequence().filter { it in span.start..latest }
                            .minOfOrNull { abs(it - start) } ?: Double.POSITIVE_INFINITY
                        return Position(start, span, alignment, distance)
                    }
                    val aligned = alignments.mapNotNull { fit ->
                        val latest = span.end - seconds * fit.speed
                        val earliest = minOf(maxOf(span.start, latest - aTailLength), firstCue ?: latest)
                        if (fit.start >= span.start && fit.start in earliest..latest) position(fit.start, latest, fit) else null
                    }

                    addAll(aligned.filterNot { beforeLastVocal(it.start) })
                    addAll(aligned.asReversed().filter { beforeLastVocal(it.start) })
                    val sourceSeconds = seconds * planningRatio
                    if (sourceSeconds <= span.seconds + TIME_EPSILON) {
                        val latest = (span.end - sourceSeconds).coerceAtLeast(span.start)
                        mixOutCues.filter { it in span.start..latest }.forEach { add(position(it, latest)) }
                        add(position(latest, latest))
                    }
                }
            }
            val chosen = positions.sortedWith(compareBy<Position> { beforeLastVocal(it.start) }
                .thenByDescending { it.alignment != null }
                .thenBy { ((it.alignment?.errorSec ?: 0.0) - ALIGN_TOLERANCE_SEC).coerceAtLeast(0.0) }
                .thenBy { it.cueDistance })
                .firstOrNull {
                    val speed = it.alignment?.speed ?: planningRatio
                    aRms.isAudible(it.start, seconds * speed) && aRms.overlaps(bRms, it.start, bStart, seconds, speed)
                } ?: return null
            val fit = chosen.alignment
            return Selection(
                Candidate(chosen.start, seconds, bars, fit?.speed ?: planningRatio, fit?.offset ?: 0.0,
                    (chosen.span.end - chosen.start) / (fit?.speed ?: planningRatio), chosen.span),
                bStart, fit?.description
            )
        }

        fun place(aSpans: List<Span>, bSpans: List<Span>, seconds: Double, bars: Int): Selection? {
            if (seconds <= 0.0) return null
            var best: Selection? = null
            var bestRank = Int.MAX_VALUE
            val bStarts = (mixInCues + bSpans.map { it.start }).distinct()
            for (bStart in bStarts) {
                val bSpan = bSpans.firstOrNull { bStart >= it.start && seconds <= it.end - bStart + TIME_EPSILON } ?: continue
                val placed = placeA(bStart, bars, seconds, aSpans) ?: continue
                val selection = placed.copy(a = placed.a.copy(availableSec = minOf(placed.a.availableSec, bSpan.end - bStart)))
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

        val aSpan = if (tailRide) tailOutro else outro
        val bSpan = if (tailRide) tailIntro else intro
        val measured = overlapBudget(listOfNotNull(aSpan), listOfNotNull(bSpan))
        val aLevel = aSpan?.let { aRms.rms(it.end - measured * planningRatio, it.end) } ?: 0.0
        val bLevel = bSpan?.let { bRms.rms(firstSoundB.coerceAtLeast(it.start), it.start + measured) } ?: 0.0
        val stepDb = if (aLevel > 0.0 && bLevel > 0.0) 20 * log10(bLevel / aLevel) + bGainDb else 0.0
        val lengthFactor = harmony.relation.lengthFactor * choice.type.lengthFactor * tempoRelation.lengthFactor *
            (1.0 + stepDb / 12.0 * 0.3)
        val desired = (measured * lengthFactor.coerceAtLeast(MIN_LENGTH_FACTOR))
            .coerceIn(MIN_OVERLAP_SEC, MAX_OVERLAP_SEC)

        fun wholeBars(seconds: Double): Int = ((seconds + BAR_ROUNDING_TOLERANCE_SEC) / bBar).toInt()

        fun placeWithin(aSpans: List<Span>, bSpans: List<Span>, length: Double): Selection? {
            val available = overlapBudget(aSpans, bSpans)
            val bars = wholeBars(minOf(available, maxOf(bBar, length)))
            return (bars downTo 1).firstNotNullOfOrNull { place(aSpans, bSpans, minOf(it * bBar, available), it) }
                ?: if (bars == 0) place(aSpans, bSpans, minOf(available, bBar), 0) else null
        }

        val selection = if (tailRide) {
            val tailA = aSpan ?: Span(a.analyzedFromSec, a.analyzedToSec)
            val headB = bSpan ?: Span(firstSoundB, b.analyzedToSec)
            val available = overlapBudget(listOf(tailA), listOf(headB))
            val bars = wholeBars(minOf(available, maxOf(desired, bBar)))
            val seconds = if (bars == 0) available else minOf(available, bars * bBar)
            Selection(Candidate(tailA.end - seconds, seconds, bars, 1.0), headB.start)
        } else {
            placeWithin(outroSpans, introSpans, desired)
                // 结构段放不下时尽可能保住 B 的人声和 drop 边界。
                ?: placeWithin(aSpans, introSpans, bBar)
                ?: placeWithin(outroSpans, bSpans, bBar)
                ?: placeWithin(aSpans, bSpans, bBar)
                ?: run {
                    val fallbackA = aSpan ?: aSpans.lastOrNull() ?: Span(a.analyzedFromSec, a.analyzedToSec)
                    val fallbackB = bSpan ?: bSpans.firstOrNull() ?: Span(b.analyzedFromSec, b.analyzedToSec)
                    val seconds = minOf(bBar, overlapBudget(listOf(fallbackA), listOf(fallbackB)))
                    val start = fallbackA.start + (fallbackA.seconds - seconds * planningRatio).coerceAtLeast(0.0) / 2.0
                    Selection(Candidate(start, seconds, wholeBars(seconds), planningRatio), fallbackB.start)
                }
        }

        fun crossoverFor(candidate: Candidate): Crossover = snapCrossover(
            aGrid.bars, candidate, bBar,
            aRms.crossoverPosition(candidate.start + candidate.seconds * candidate.speed, aProfile.endsHot),
            allowAdjust = !tailRide
        )

        var provisional = selection.a
        var crossover = crossoverFor(provisional)
        var alignment = selection.alignment
        if (!tailRide && !crossover.snapped && provisional.seconds > 0.0) {
            // 一小节可能只有起止下拍。按整拍移动 A，使小节线进入过渡而保留节拍相位。
            for (beatOffset in listOf(-1, 1, -2, 2)) {
                val start = provisional.start + beatOffset * aBeat
                val end = start + provisional.seconds * provisional.speed
                if (start < provisional.aSpan.start || end > provisional.aSpan.end + TIME_EPSILON ||
                    (!beforeLastVocal(provisional.start) && beforeLastVocal(start)) ||
                    !aRms.overlaps(bRms, start, selection.bStart, provisional.seconds, provisional.speed)) continue
                val candidate = provisional.copy(start = start, offset = 0.0, availableSec = provisional.seconds)
                val snapped = crossoverFor(candidate)
                if (snapped.snapped) {
                    provisional = candidate
                    crossover = snapped
                    alignment = if (mode == TransitionMode.STRETCH) "A 按节拍移动，保留交接重拍" else null
                    break
                }
            }
        }
        val chosen = provisional.copy(seconds = crossover.seconds)
        val ratio = chosen.speed
        val target = if (ratio == 1.0) StretchTarget.NONE else StretchTarget.A_ONLY
        val bSourceStart = selection.bStart
        val aEnd = chosen.start + chosen.seconds * ratio
        val bEnd = bSourceStart + chosen.seconds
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
        val handoff = crossover.position.takeUnless { tailRide }
        val held = when {
            harmony.relation == KeyRelation.CLASHING -> 0.0
            harmony.relation == KeyRelation.COMPATIBLE && tempoRelation.canBeatMatch -> 0.5
            else -> 0.2
        }
        val aMid = bandRatio(a, Span(chosen.start, aEnd)) { it.midRatio }
        val bMid = bandRatio(b, Span(bSourceStart, bEnd)) { it.midRatio }
        val midTilt = if (aMid == null || bMid == null) 0.0 else
            (10 * log10(aMid.coerceAtLeast(1e-6) / bMid.coerceAtLeast(1e-6))).coerceIn(-3.0, 3.0)
        val half = if (tailRide) aRms.halfLevelSec(chosen.start, aEnd) else null
        val curve = if (energyDiffers || startsWithVocal) MixCurve.LINEAR else MixCurve.EQUAL_POWER
        val reason = buildList {
            add(tempoRelation.name)
            if (tempo.folded) add("二倍速等价")
            when {
                choice.type == TransitionType.BRIDGE -> add("原速桥接")
                mode == TransitionMode.STRETCH -> add(String.format(Locale.ROOT, "变速同步，A ×%.3f，B 原速", ratio))
                else -> add("A 与 B 均以原速试听")
            }
            if (tempo.difference in (EXIT_BRIDGE - tempo.tolerance)..(ENTER_BRIDGE + tempo.tolerance)) {
                add("处于滞回区，沿用同步模式")
            }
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
            if (!tailRide && !aRms.overlaps(bRms, chosen.start, bSourceStart, chosen.seconds, ratio)) {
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
                add(alignment ?: "有声区内缺少可用的对齐拍点")
            }
            harmony.distance?.let { add("Camelot 距离 $it") }
            if (bGainDb != 0.0) add(String.format(Locale.ROOT, "B 响度增益 %+.1f dB", bGainDb))
            val fade = when {
                tailRide -> String.format(Locale.ROOT, "尾部斜率 %.2f dB/s，保留自然渐弱", aProfile.outroSlope)
                choice.type == TransitionType.FILTER_SWEEP -> "双侧扫频"
                else -> "三频段交接"
            }
            add(String.format(Locale.ROOT, "过渡 %.2f 秒，%s", chosen.seconds, fade))
            if (handoff != null) {
                val action = if (crossover.snapped) "低频在 %.1f%% 处随 A 重拍换手" else "低频在 %.1f%% 处换手"
                add(String.format(Locale.ROOT, action, handoff * 100))
            }
            add(choice.reason)
        }.joinToString(" · ")

        return MixPlan(
            chosen.start, bSourceStart, chosen.bars, chosen.seconds, ratio, handoff, curve, reason,
            target, chosen.offset, 20 * log10(aWindowRms), 20 * log10(bWindowRms), vocalStartB, mode,
            bGainDb, preMixLufs, harmony.overlap, choice.type, params, tempoRelation,
            tempo.aStride, tempo.bStride, crossover.position, held, midTilt,
            tailRiseAt = if (tailRide && chosen.seconds > 0.0) {
                (half ?: (chosen.seconds - 0.005).coerceAtLeast(0.0)) / chosen.seconds
            } else 0.5,
            aDownbeatPhase = if (tempo.aStride > 1 && mode == TransitionMode.STRETCH) {
                aGrid.downbeats.count { it >= chosen.start && it < chosen.start - chosen.offset } % tempo.aStride
            } else 0
        )
    }

    private fun tempoMatch(aBeat: Double, bBeat: Double): TempoMatch {
        val raw = aBeat / bBeat
        val rawTolerance = BAR_ROUNDING_TOLERANCE_SEC / bBeat
        val aStride = if (abs(raw - 0.5) <= 0.5 * 0.02 + rawTolerance) 2 else 1
        val bStride = if (abs(raw - 2.0) <= 2.0 * 0.02 + rawTolerance) 2 else 1
        val tolerance = BAR_ROUNDING_TOLERANCE_SEC / (bBeat * bStride)
        val folded = raw * aStride / bStride
        return TempoMatch(if (abs(folded - 1.0) <= tolerance) 1.0 else folded, aStride, bStride, tolerance)
    }

    private data class Crossover(val position: Double, val seconds: Double, val snapped: Boolean = false)

    private fun snapCrossover(
        downbeats: List<Double>, a: Candidate, barSec: Double, desired: Double, allowAdjust: Boolean
    ): Crossover {
        if (a.seconds <= 0.0) return Crossover(desired, a.seconds)
        val shortest = if (allowAdjust) maxOf(a.seconds * 0.88, minOf(barSec, a.seconds)) else a.seconds
        val longest = if (allowAdjust) {
            minOf(a.availableSec, a.seconds * 1.12, MAX_OVERLAP_SEC).coerceAtLeast(a.seconds)
        } else a.seconds
        val offset = downbeats.asSequence().map { (it - a.start) / a.speed }
            .filter { it in 0.15 * shortest..0.85 * longest }
            .minByOrNull { abs(it - desired * a.seconds) } ?: return Crossover(desired, a.seconds)
        val seconds = a.seconds.coerceIn(maxOf(shortest, offset / 0.85), minOf(longest, offset / 0.15))
        return Crossover((offset / seconds).coerceIn(0.15, 0.85), seconds, snapped = true)
    }

    private fun bandRatio(track: Track, span: Span?, ratio: (MixFeatures.Bar) -> Double?): Double? {
        if (span == null) return null
        var bandPower = 0.0
        var totalPower = 0.0
        for (bar in track.bars) {
            val fraction = ratio(bar) ?: continue
            val seconds = span.intersect(bar.startSec, bar.endSec)?.seconds ?: continue
            val power = bar.rms * bar.rms * seconds
            bandPower += fraction * power
            totalPower += power
        }
        return if (totalPower > 0.0) bandPower / totalPower else null
    }

    private fun alignments(
        a: BeatGrid, b: BeatGrid, bSourceStart: Double, seconds: Double,
        tempo: TempoMatch, matchTempo: Boolean
    ): List<Alignment> {
        val beatGrid = a.beats.ifEmpty { a.downbeats }
        if (!matchTempo) return beatGrid.map { Alignment(it, 1.0) }

        val downbeats = fitGrid(a.downbeats, b.downbeats, bSourceStart, seconds, tempo, "A 与 B 的重拍对齐")
        if (downbeats.isNotEmpty()) return downbeats
        val bBeats = b.beats.ifEmpty { b.downbeats }
        return fitGrid(beatGrid, bBeats, bSourceStart, seconds, tempo, "按可用节拍对齐")
            .ifEmpty { beatGrid.map { Alignment(it, tempo.ratio) } }
    }

    private fun fitGrid(
        a: List<Double>, b: List<Double>, bStart: Double, seconds: Double, tempo: TempoMatch, description: String
    ): List<Alignment> {
        val speed = tempo.ratio
        val delays = b.asSequence().map { it - bStart }.filter { it in 0.0..<seconds }
            .filterIndexed { index, _ -> index % tempo.bStride == 0 }.take(FIT_DOWNBEATS).toList()
        if (delays.isEmpty()) return emptyList()
        return a.mapIndexedNotNull { index, anchor ->
            val stride = tempo.aStride
            val count = minOf(delays.size, (a.lastIndex - index) / stride + 1)
            // 对 a[i] = start + speed * (b[i] - bStart) 同时拟合起点和速比。
            // 先减去首拍和局部中位拍长的预测，避免长曲的绝对时间影响残差。
            val indices = 0 until count
            val meanDelay = indices.sumOf { delays[it] } / count
            val meanResidual = indices.sumOf { a[index + it * stride] - anchor - speed * delays[it] } / count
            fun fittedSpeed(delayOrigin: Double, residualOrigin: Double): Double {
                val corrections = indices.sumOf {
                    (delays[it] - delayOrigin) * (a[index + it * stride] - anchor - speed * delays[it] - residualOrigin)
                }
                val squaredDelays = indices.sumOf {
                    val centered = delays[it] - delayOrigin
                    centered * centered
                }
                val correction = corrections / squaredDelays
                val fitted = speed + correction
                return fitted.takeIf {
                    abs(it - 1.0) <= (if (tempo.folded) 0.02 else ENTER_BRIDGE) + tempo.tolerance &&
                        abs(correction) * seconds > BAR_ROUNDING_TOLERANCE_SEC
                } ?: speed
            }
            var fitted = if (count >= 2) fittedSpeed(meanDelay, meanResidual) else speed
            var offset = meanResidual - (fitted - speed) * meanDelay
            // 保留已在采样精度内吻合的起点，避免同曲自混无谓变速或偏移。
            val firstOffset = -delays.first() * fitted
            if (abs(offset - firstOffset) <= BAR_ROUNDING_TOLERANCE_SEC) offset = firstOffset
            if (offset > 0.0) {
                // B 从小节线入场时，约束 A 的首个重拍仍在过渡内。
                offset = 0.0
                if (count >= 2) fitted = fittedSpeed(0.0, 0.0)
            }
            val start = anchor + offset
            if (start < 0.0 || (index >= stride && a[index - stride] >= start)) return@mapIndexedNotNull null
            val error = if (count < delays.size || a[index + (count - 1) * stride] >= start + seconds * fitted) {
                Double.POSITIVE_INFINITY
            } else {
                indices.maxOf { abs((a[index + it * stride] - start) / fitted - delays[it]) }
            }
            Alignment(start, fitted, offset, description, error)
        }
    }

    private fun bridgeAlignment(a: BeatGrid, b: BeatGrid, bStart: Double, seconds: Double): List<Alignment>? {
        val handoff = nearestOffset(b.bars, bStart, seconds) ?: return null
        if (a.bars.isEmpty()) return null
        // 原速下两张拍网会逐渐错开，优先在低频换手的那一拍对齐。
        return a.bars.filter { it >= handoff }.map { Alignment(it - handoff, 1.0, -handoff, "A 与 B 在低频交接点对齐重拍") }
    }

    private fun nearestOffset(points: List<Double>, start: Double, seconds: Double): Double? =
        points.asSequence().map { it - start }
            .filter { it in 0.15 * seconds..0.85 * seconds }
            .minByOrNull { abs(it - seconds / 2.0) }

    private fun barSeconds(
        downbeats: List<Double>, beat: Double, from: Double = 0.0, to: Double = Double.POSITIVE_INFINITY
    ): Double {
        fun intervals(start: Double, end: Double) = downbeats.zipWithNext { first, second ->
            (second - first).takeIf { first < end && second > start && it / beat in 2.0..6.0 }
        }.filterNotNull()
        return median(intervals(from, to)) ?: median(intervals(0.0, Double.POSITIVE_INFINITY)) ?: 4 * beat
    }

    private fun beatSeconds(bpm: Double, beats: List<Double>, from: Double, to: Double): Double =
        median(beats.filter { it in from..to }.zipWithNext { first, second -> second - first })
            ?: (60.0 / bpm).takeIf { it > 0.0 && it.isFinite() }
            ?: median(beats.zipWithNext { first, second -> second - first })
            ?: 0.5

    private fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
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
        }.filter { it.startSec.isFinite() && it.endSec > it.startSec && it.rms in 0.0..Double.MAX_VALUE }
            .sortedBy { it.startSec }
        private val reference = track.medianRms ?: median(windows.map { it.rms })

        fun edgeProfile(track: Track): TrackProfile {
            val grid = MixFeatures.barStarts(track.beats, track.downbeats, track.durationSec)
            val firstBarStart = grid.firstOrNull() ?: 0.0
            val firstBarEnd = grid.getOrNull(1) ?: minOf(track.durationSec, firstBarStart +
                4 * beatSeconds(track.bpm, emptyList(), 0.0, track.durationSec))
            val startsHot = reference != null && windows.isNotEmpty() &&
                track.analyzedFromSec == 0.0 && firstBarEnd <= track.analyzedToSec &&
                rms(firstBarStart, firstBarEnd) >= reference
            val last = windows.lastOrNull()
            val endsHot = reference != null && last != null &&
                last.endSec >= track.durationSec - BAR_ROUNDING_TOLERANCE_SEC && last.rms >= reference
            val leadIn = if (track.analyzedFromSec == 0.0) {
                val firstSound = windows.firstOrNull { it.rms >= SILENCE_RMS }
                if (firstSound != null) {
                    // 在同一个短窗内优先用已有的 10 毫秒静音检测结果。
                    track.firstAudibleSec.takeIf { it in firstSound.startSec..firstSound.endSec } ?: firstSound.startSec
                } else last?.endSec ?: 0.0
            } else 0.0
            return TrackProfile(startsHot, endsHot, outroSlope(track.durationSec), leadIn)
        }

        private fun outroSlope(end: Double): Double {
            var n = 0
            var timeSum = 0.0
            var levelSum = 0.0
            var timeSquared = 0.0
            var timeLevel = 0.0
            for (window in windows.asReversed()) {
                val time = (window.startSec + window.endSec) * 0.5 - end
                if (time < -10.0) break
                // 静音没有有限的 dB 值，跳过静音窗，避免把硬切拟合成渐弱。
                if (time > 0.0 || window.rms < SILENCE_RMS) continue
                val level = 20 * log10(window.rms)
                n++
                timeSum += time
                levelSum += level
                timeSquared += time * time
                timeLevel += time * level
            }
            val variance = n * timeSquared - timeSum * timeSum
            return if (n >= 2 && variance > TIME_EPSILON) (n * timeLevel - timeSum * levelSum) / variance else 0.0
        }

        fun crossoverPosition(end: Double, endsHot: Boolean): Double {
            val median = reference?.takeIf { it > 0.0 } ?: return 0.5
            val level = rms(end - 0.5, end).coerceAtLeast(SILENCE_RMS)
            val relativeDb = 20 * log10(level / median)
            val center = if (endsHot) 0.4 else 0.5
            return (center - relativeDb / 24.0).coerceIn(0.15, 0.85)
        }

        fun halfLevelSec(start: Double, end: Double): Double? {
            val half = rms(start, minOf(start + 0.5, end)) * 0.5
            if (half < SILENCE_RMS) return null
            return windows.asSequence().map { (it.startSec + it.endSec) * 0.5 }
                .filter { it >= start + 0.25 && it < end }
                .firstOrNull { rms(maxOf(start, it - 0.25), minOf(it + 0.25, end)) <= half }
                ?.minus(start)
        }

        val active = buildList<Span> {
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
        fun audible(beat: Double): List<Span> = buildList {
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
