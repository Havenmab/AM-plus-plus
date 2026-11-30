package dev.havenmab.automix

import org.junit.Test

import kotlin.math.abs
import kotlin.math.ceil

class MixPlannerTest {
    private val cMajor = MixFeatures.Key(0, true)

    @Test
    fun keepsIntroAheadOfFirstDownbeatAndFadesBeforeTheEnd() {
        val a = track(key = cMajor, vocals = { it in 2..7 }, duration = 100.0)
        val b = track(key = cMajor, vocals = { it >= 6 }, duration = 92.0)
            .copy(downbeats = floatArrayOf(2f, 4f, 6f))
        val plan = MixPlanner.plan(a, b)
        check(plan.bSourceStartSec == 0.0 && plan.bStartSec == plan.transitionStartSec) { plan }
        check(plan.transitionBars == 6) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec < a.durationSec)
        check(plan.bSourceStartSec + plan.transitionDurationSec <= 12.0 - 0.15)
        check(abs(plan.transitionDurationSec - 11.85) < 1e-9)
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
    fun limitsTempoRatio() {
        val faster = track(bpm = 140.0, key = cMajor)
        val slower = track(bpm = 100.0, key = cMajor)
        val speedUp = MixPlanner.plan(slower, faster)
        val slowDown = MixPlanner.plan(faster, slower)
        check(speedUp.tempoRatio == 1.15 && slowDown.tempoRatio == 0.85)
        for (plan in listOf(speedUp, slowDown)) {
            check(plan.transitionBars == 4 && "速度差较大" in plan.reason && "限至" in plan.reason) { plan }
        }
        val moderate = MixPlanner.plan(track(key = cMajor), track(bpm = 129.6, key = cMajor))
        check(abs(moderate.tempoRatio - 1.08) < 1e-9 && moderate.transitionBars == 24) { moderate }
        val large = MixPlanner.plan(track(key = cMajor), track(bpm = 136.8, key = cMajor))
        check(large.transitionBars == 8) { large }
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
        val b = track().copy(bars = listOf(MixFeatures.Bar(0.75, 4.0, 0.3, 0.0, 0.8, 0.1, true)))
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
        val b = track().copy(bars = listOf(MixFeatures.Bar(0.1, 64.0, 0.3, 0.0, 0.8, 0.1, true)))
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
    fun choosesBassHandoffAndCurve() {
        val a = track()
        val flat = MixPlanner.plan(a, a)
        check(flat.bassHandoffAt == null && flat.curve == MixCurve.EQUAL_POWER)
        val bassier = MixPlanner.plan(a, track(bass = 0.6))
        check(bassier.bassHandoffAt == 0.6 && bassier.curve == MixCurve.EQUAL_POWER)
        val louder = MixPlanner.plan(a, track(rms = { 0.3 }))
        check(louder.bassHandoffAt == 0.5 && louder.curve == MixCurve.LINEAR)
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
                rms(i), 0.0, if (vocals(i)) 0.8 else 0.1, bass, vocals(i)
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
