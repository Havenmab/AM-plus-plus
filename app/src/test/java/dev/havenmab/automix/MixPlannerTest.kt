package dev.havenmab.automix

import org.junit.Test

import kotlin.math.abs
import kotlin.math.ceil

class MixPlannerTest {
    private val cMajor = MixFeatures.Key(0, true)

    @Test
    fun plansAgainstTheFirstVocalBarFromModelScores() {
        val a = track()
        val b = track(vocals = { it == 0 || it >= 3 })
        val chunks = listOf(VocalModel.Chunk(0.0, 6.0, 0.01), VocalModel.Chunk(6.0, 12.0, 0.9))
        val scored = b.copy(bars = MixFeatures.withModelVocalScores(b.bars, chunks))
        check(MixPlanner.plan(a, b).vocalStartBSec == 0.0)
        val plan = MixPlanner.plan(a, scored)
        check(plan.vocalStartBSec == 6.0 && plan.transitionBars == 2 && plan.transitionDurationSec == 4.0) { plan }
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 5.85) { plan }
    }

    @Test
    fun keepsIntroAheadOfFirstDownbeatAndFadesBeforeTheEnd() {
        val a = track(key = cMajor, vocals = { it in 2..7 }, duration = 100.0)
        val b = track(key = cMajor, vocals = { it >= 6 }, duration = 92.0)
            .copy(downbeats = floatArrayOf(2f, 4f, 6f))
        val plan = MixPlanner.plan(a, b)
        check(plan.bSourceStartSec == 0.0 && plan.bStartSec == plan.transitionStartSec) { plan }
        check(plan.transitionBars == 4) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec < a.durationSec)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 12.0 - 0.15)
        check(plan.transitionDurationSec == 8.0)
        check("末段人声后" in plan.reason && "前奏第一帧" in plan.reason)
    }

    @Test
    fun shortensToAvoidVocals() {
        val a = track(vocals = { true })
        val b = track(vocals = { it >= 4 })
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 2 && plan.bSourceStartSec == 0.0) { plan }
        check("B 的 intro 过短" in plan.reason)
    }

    @Test
    fun handlesUnavoidableVocals() {
        val a = track(vocals = { true }, key = cMajor)
        val plan = MixPlanner.plan(a, a)
        check(plan.transitionBars == 2 && plan.curve == MixCurve.LINEAR) { plan }
        check("人声" in plan.reason)
    }

    @Test
    fun usesCircleOfFifths() {
        val a = track(key = cMajor)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(7, true))).transitionBars == 32)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(9, false))).transitionBars == 32)
        check(MixPlanner.plan(a, track()).transitionBars == 16)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(6, true))).transitionBars == 16)
    }

    @Test
    fun bridgesTenPercentTempoGapsAtOriginalSpeed() {
        val a = track(bpm = 120.0)
        for (b in listOf(track(bpm = 132.0), track(bpm = 108.0))) {
            val plan = MixPlanner.plan(a, b)
            check(plan.transitionMode == TransitionMode.BRIDGE && plan.transitionBars in setOf(2, 4)) { plan }
            check(plan.tempoRatio == 1.0 && plan.stretchTarget == StretchTarget.NONE) { plan }
            val elapsed = checkNotNull(plan.bassHandoffAt) * plan.transitionDurationSec
            check(a.downbeats.any { abs(it - (plan.transitionStartSec + elapsed)) < 1e-8 }) { plan }
            check(b.downbeats.any { abs(it - (plan.bSourceStartSec + elapsed)) < 1e-8 }) { plan }
            check("原速桥接" in plan.reason && "瞬时换手" in plan.reason) { plan }
        }
    }

    @Test
    fun shortensABridgeToTheNextCandidateAndAlignsDownbeats() {
        val a = track(bpm = 120.0, duration = 6.9)
        val b = track(bpm = 132.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 2 && plan.transitionMode == TransitionMode.BRIDGE) { plan }
        val handoffSec = checkNotNull(plan.bassHandoffAt) * plan.transitionDurationSec
        check(a.downbeats.any { abs(it - (plan.transitionStartSec + handoffSec)) < 1e-8 }) { plan }
        check(b.downbeats.any { abs(it - (plan.bSourceStartSec + handoffSec)) < 1e-8 }) { plan }
    }

    @Test
    fun stretchesWithinEightPercentIncludingBothLimits() {
        val a = track(bpm = 120.0, key = cMajor)
        for (bpm in listOf(124.0, 129.6, 110.4)) {
            val plan = MixPlanner.plan(a, track(bpm = bpm, key = cMajor))
            check(plan.transitionMode == TransitionMode.STRETCH && plan.stretchTarget == StretchTarget.A_ONLY) { plan }
            check(plan.tempoRatio in 0.92..1.08 && abs(plan.tempoRatio - bpm / 120.0) < 1e-9) { plan }
            check("变速同步" in plan.reason) { plan }
        }
    }

    @Test
    fun retainsTempoModeBetweenSeparateEntryAndExitThresholds() {
        val a = track()
        var previous = TransitionMode.STRETCH
        for ((ratio, expected) in listOf(
            1.08 to TransitionMode.STRETCH,
            1.085 to TransitionMode.STRETCH,
            1.09 to TransitionMode.BRIDGE,
            1.08 to TransitionMode.BRIDGE,
            1.075 to TransitionMode.BRIDGE,
            1.06 to TransitionMode.STRETCH
        )) {
            val plan = MixPlanner.plan(a, track(bpm = ratio * a.bpm), previousMode = previous)
            check(plan.transitionMode == expected) { plan }
            check(("处于滞回区" in plan.reason) == (ratio in 1.075..1.085)) { plan }
            if (expected == TransitionMode.STRETCH) check(abs(plan.tempoRatio - ratio) < 1e-9)
            previous = plan.transitionMode
        }
    }

    @Test
    fun choosesLargestWholeBarCandidateWithinVocalAndWindowBudgets() {
        val a = track(key = cMajor, duration = 180.0).copy(analyzedFromSec = 120.0)
        val allowed = setOf(2, 4, 8, 16, 32)
        for ((vocalStart, expected) in listOf(0 to 2, 6 to 2, 12 to 4, 20 to 8, 40 to 16, 60 to 16)) {
            val b = track(key = cMajor, duration = 180.0, vocals = { it * 2 >= vocalStart })
                .copy(analyzedToSec = 60.0)
            val plan = MixPlanner.plan(a, b)
            check(plan.transitionBars == expected && plan.transitionBars in allowed) { plan }
            check(plan.transitionDurationSec == expected * 2.0 && plan.transitionStartSec >= 120.0) { plan }
            check(plan.bSourceStartSec + plan.transitionDurationSec <= 60.0) { plan }
            if (vocalStart > 0) check(plan.bSourceStartSec + plan.transitionDurationSec <= vocalStart - 0.15)
        }
        val earlierLongerTail = a.copy(rmsWindows = listOf(
            MixFeatures.RmsWindow(120.0, 159.0, 0.2), MixFeatures.RmsWindow(174.0, 180.0, 0.2)
        ))
        val plan = MixPlanner.plan(earlierLongerTail, track(duration = 60.0, key = cMajor, vocals = { it >= 20 }))
        check(plan.transitionBars == 16 && plan.transitionStartSec + plan.transitionDurationSec <= 159.0) { plan }
    }

    @Test
    fun crossfadesAboveTwentyFivePercentAndBridgesAtTheLimit() {
        val a = track(bpm = 120.0)
        for (bpm in listOf(160.0, 80.0)) {
            val plan = MixPlanner.plan(a, track(bpm = bpm))
            check(plan.transitionMode == TransitionMode.CROSSFADE && plan.tempoRatio == 1.0) { plan }
            check(plan.stretchTarget == StretchTarget.NONE && plan.bassHandoffAt == null) { plan }
            check("原速短交叉" in plan.reason) { plan }
        }
        check(MixPlanner.plan(a, track(bpm = 150.0)).transitionMode == TransitionMode.BRIDGE)
        check(MixPlanner.plan(a, track(bpm = 90.0)).transitionMode == TransitionMode.BRIDGE)
    }

    @Test
    fun usesLongOverlapWhenKeysMatchAndTempoIsClose() {
        val a = track(duration = 140.0, bpm = 124.0, key = cMajor)
        val b = track(duration = 100.0, key = cMajor)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars in 16..32 && plan.bSourceStartSec == 0.0) { plan }
        check(abs(plan.tempoRatio - 120.0 / 124.0) < 1e-9)
        check(plan.transitionDurationSec in (8 * 240.0 / a.bpm)..64.0) { plan }
        val originalSpeed = MixPlanner.plan(a, b, matchTempo = false)
        check(originalSpeed.tempoRatio == 1.0 && originalSpeed.stretchTarget == StretchTarget.NONE)
        check(originalSpeed.transitionMode == TransitionMode.CROSSFADE)
    }

    @Test
    fun alignsStretchedADownbeatToBAtOriginalSpeed() {
        val a = track(duration = 90.0, bpm = 120.0, key = cMajor)
        val b = track(duration = 90.0, bpm = 128.0, key = cMajor, vocals = { it >= 6 })
            .copy(downbeats = FloatArray(42) { 0.375f + it * 1.875f }, firstAudibleSec = 0.125)
        val plan = MixPlanner.plan(a, b)
        check(abs(plan.tempoRatio - 128.0 / 120.0) < 1e-9 && plan.stretchTarget == StretchTarget.A_ONLY)
        val aAnchor = plan.transitionStartSec - plan.alignOffsetSec
        check(a.downbeats.any { abs(it - aAnchor) < 1e-9 })
        val aDownbeatOut = (aAnchor - plan.transitionStartSec) / plan.tempoRatio
        val bDownbeatOut = b.downbeats.first() - plan.bSourceStartSec
        check(abs(aDownbeatOut - bDownbeatOut) <= 1.0 / Mixer.SR)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.bars[6].startSec - 0.15)
    }

    @Test
    fun usesBeatsWhenAHasNoDownbeats() {
        val a = track().copy(downbeats = floatArrayOf(), beats = FloatArray(128) { it * 0.5f + 0.125f })
        val b = track(bpm = 128.0).copy(beats = floatArrayOf(0.25f))
        val plan = MixPlanner.plan(a, b)
        val aAnchor = plan.transitionStartSec - plan.alignOffsetSec
        check(a.beats.any { abs(it - aAnchor) < 1e-9 })
        check(abs(-plan.alignOffsetSec / plan.tempoRatio - 0.25) <= 1.0 / Mixer.SR)
        check("节拍对齐" in plan.reason)
    }

    @Test
    fun keepsTwoBarsWhenIntroIsShorterThanTheFade() {
        val a = track()
        val b = track().copy(bars = listOf(MixFeatures.Bar(0.75, 4.0, 0.3, 0.0, 0.8, 0.1)))
            .withAudio(0.0, 64.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 2 && plan.bSourceStartSec == 0.0)
        check(plan.transitionDurationSec >= 4.0 && "放宽人声限制" in plan.reason)
    }

    @Test
    fun movesTheFadeBeforeThreeSecondsOfSilentA() {
        val a = track(duration = 20.0, vocals = { it == 7 }).withAudio(0.0, 17.0)
        val b = track(duration = 4.0).withAudio(0.0, 4.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars >= 2 && plan.transitionDurationSec >= 4.0) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio <= 17.05) { plan }
        check(plan.aRmsDb > -45.0 && plan.bRmsDb > -45.0 && "静音尾部" in plan.reason) { plan }
    }

    @Test
    fun crossesEndOfSilentIntroWhenTheVocalDeadlineCannotFitTwoBars() {
        val a = track(duration = 20.0).withAudio(0.0, 20.0)
        val b = track(duration = 20.0, vocals = { it >= 4 }).withAudio(6.0, 20.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars >= 2 && plan.transitionDurationSec >= 4.0) { plan }
        check(plan.bSourceStartSec in 5.65..6.0 && plan.bRmsDb > -45.0) { plan }
        check(plan.vocalStartBSec == 8.0 && "B 前奏为静音，过渡覆盖静音段" in plan.reason) { plan }
    }

    @Test
    fun skipsQuietIntroWhenThereIsRoomBeforeVocals() {
        val a = track(duration = 20.0).withAudio(0.0, 20.0)
        val b = track(duration = 20.0, vocals = { it >= 6 }).withAudio(6.0, 20.0)
            .copy(firstAudibleSec = 0.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.bSourceStartSec in 5.95..6.05 && plan.bRmsDb > -45.0) { plan }
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 11.85 + 1e-9) { plan }
    }

    @Test
    fun keepsTwoBarsWhenVocalMarginWouldReduceFadeToZero() {
        val a = track()
        val b = track().copy(bars = listOf(MixFeatures.Bar(0.1, 64.0, 0.3, 0.0, 0.8, 0.1)))
            .withAudio(0.0, 64.0)
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 2 && plan.transitionDurationSec >= 4.0) { plan }
        check(plan.vocalStartBSec == 0.1 && "放宽人声限制" in plan.reason) { plan }
    }

    @Test
    fun capsSlowTracksBySeconds() {
        val a = track(duration = 144.0, bpm = 80.0, key = cMajor)
        val plan = MixPlanner.plan(a, a)
        check(plan.transitionBars == 16 && plan.transitionDurationSec == 48.0) { plan }
    }

    @Test
    fun movesFadeEarlierWhenOutroIsTooShort() {
        val a = track(duration = 100.0, key = cMajor, vocals = { it in 37..47 })
        val b = track(duration = 70.0, key = cMajor, vocals = { it >= 40 })
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionStartSec < 96.0 && plan.transitionBars == 32) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio <= a.durationSec)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.durationSec)
        check("已前移" in plan.reason)
    }

    @Test
    fun keepsPlanFreeOfPitchShiftFields() {
        val fields = MixPlan::class.java.declaredFields.map { it.name }
        check(fields.none { it.contains("pitch", ignoreCase = true) || it.contains("semitone", ignoreCase = true) })
    }

    @Test
    fun fitsShortAudio() {
        val a = track(duration = 1.3, bpm = 140.0).copy(downbeats = floatArrayOf(0.9f))
        val b = track(duration = 0.8).copy(downbeats = floatArrayOf(-1f, 0.7f, 0.8f, 9f, Float.NaN))
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 2 && plan.transitionDurationSec > 0.0) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio <= a.durationSec + 1e-9)
        check(plan.bSourceStartSec >= 0.0 && plan.bSourceStartSec < b.durationSec)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.durationSec + 1e-9)
        check(runCatching { MixPlanner.plan(a, b.copy(durationSec = 0.0)) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun usesMeasuredBarLength() {
        val track = track(duration = 24.0, beatsPerBar = 3)
        val plan = MixPlanner.plan(track, track)
        check(plan.transitionBars == 16 && plan.transitionDurationSec == 24.0 && plan.transitionStartSec == 0.0) { plan }
    }

    @Test
    fun skipsSilentLeadInToFirstAudibleFrame() {
        val b = track(duration = 30.0).copy(downbeats = floatArrayOf(4.5f), firstAudibleSec = 0.75)
        val plan = MixPlanner.plan(track(), b)
        check(plan.transitionBars == 8 && plan.bSourceStartSec == 0.75) { plan }
        check("有效前奏" in plan.reason)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= b.durationSec)
    }

    @Test
    fun placesBassHandoffOnBarlineNearestTheFadeMidpoint() {
        val a = track()
        val b = track(bass = 0.6).copy(firstAudibleSec = 0.75)
        val plan = MixPlanner.plan(a, b)
        val handoff = checkNotNull(plan.bassHandoffAt)
        val midpoint = plan.bSourceStartSec + plan.transitionDurationSec / 2
        val closest = b.downbeats.minBy { abs(it - midpoint) }
        check(abs(handoff - 0.5) > 1e-3) { plan }
        check(abs(plan.bSourceStartSec + handoff * plan.transitionDurationSec - closest) < 1e-9) { plan }
        check(plan.curve == MixCurve.EQUAL_POWER)
        val louder = MixPlanner.plan(a, track(rms = { 0.3 }))
        check(louder.bassHandoffAt == 0.5 && louder.curve == MixCurve.LINEAR)
    }

    @Test
    fun matchesIntegratedLoudnessWithoutAdjustingSmallGapsOrSilence() {
        fun withLufs(lufs: Double, bpm: Double = 120.0) =
            track(bpm = bpm).copy(loudness = MixFeatures.LoudnessAnalysis(lufs, emptyList()))
        val a = withLufs(-20.0)
        check(MixPlanner.plan(a, withLufs(-20.5)).bGainDb == 0.0)
        check(MixPlanner.plan(a, withLufs(-19.5)).bGainDb == 0.0)
        val quieter = MixPlanner.plan(a, withLufs(-26.0, 132.0))
        check(quieter.bGainDb == 6.0 && quieter.preMixLufs == -20.0 && quieter.transitionMode == TransitionMode.BRIDGE)
        check(MixPlanner.plan(a, withLufs(-17.0)).bGainDb == -3.0)
        check(MixPlanner.plan(a, withLufs(Double.NEGATIVE_INFINITY)).bGainDb == 0.0)
    }

    private fun track(
        duration: Double = 64.0,
        bpm: Double = 120.0,
        key: MixFeatures.Key? = null,
        beatsPerBar: Int = 4,
        vocals: (Int) -> Boolean = { false },
        rms: (Int) -> Double = { 0.1 },
        bass: Double = 0.1
    ): MixPlanner.Track {
        val beatSec = 60.0 / bpm
        val beats = FloatArray(ceil(duration / beatSec).toInt()) { (it * beatSec).toFloat() }
        val downbeats = beats.filterIndexed { index, _ -> index % beatsPerBar == 0 }.toFloatArray()
        val bars = downbeats.mapIndexed { i, start ->
            MixFeatures.Bar(
                start.toDouble(), downbeats.getOrNull(i + 1)?.toDouble() ?: duration,
                rms(i), 0.0, if (vocals(i)) 0.8 else 0.1, bass
            )
        }
        return MixPlanner.Track(bpm, beats, downbeats, bars, key, duration)
    }

    private fun MixPlanner.Track.withAudio(from: Double, to: Double): MixPlanner.Track {
        val sampleRate = MixFeatures.SAMPLE_RATE
        val pcm = FloatArray((durationSec * sampleRate).toInt()) { i ->
            val time = i.toDouble() / sampleRate
            if (time >= from && time < to) 0.2f else 0f
        }
        return copy(firstAudibleSec = MixFeatures.firstAudibleSec(pcm), rmsWindows = MixFeatures.rmsWindows(pcm))
    }
}
