package dev.havenmab.automix

import org.junit.Test

import kotlin.math.abs
import kotlin.math.ceil

class MixPlannerTest {
    private val cMajor = MixFeatures.Key(0, true)

    @Test
    fun usesOutroAndIntroDrop() {
        val a = track(key = cMajor, vocals = { it in 18..25 })
        val b = track(key = cMajor, vocals = { it >= 9 }, rms = { if (it >= 7) 0.2 else 0.06 })
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionStartSec == 56.0 && plan.transitionBars == 4) { plan }
        check(plan.bStartSec == 6.0 && plan.bStartSec + plan.transitionDurationSec == 14.0) { plan }
        check("末段人声后" in plan.reason && "前奏能量跃升" in plan.reason)
    }

    @Test
    fun shortensToAvoidVocals() {
        val a = track(vocals = { true })
        val b = track(vocals = { it >= 4 })
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 4 && plan.bStartSec == 0.0) { plan }
        check("避开两首歌的人声重叠" in plan.reason)
    }

    @Test
    fun handlesUnavoidableVocals() {
        val a = track(vocals = { true })
        val plan = MixPlanner.plan(a, a)
        check(plan.transitionBars == 2 && plan.curve == MixCurve.LINEAR) { plan }
        check("仍有约 4.0 秒人声重叠" in plan.reason)
    }

    @Test
    fun usesCircleOfFifths() {
        val a = track(key = cMajor)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(7, true))).transitionBars == 16)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(9, false))).transitionBars == 16)
        check(MixPlanner.plan(a, track()).transitionBars == 8)
        check(MixPlanner.plan(a, track(key = MixFeatures.Key(6, true))).transitionBars == 4)
    }

    @Test
    fun limitsTempoRatio() {
        val faster = track(bpm = 140.0, key = cMajor)
        val slower = track(bpm = 100.0, key = cMajor)
        val speedUp = MixPlanner.plan(faster, slower)
        val slowDown = MixPlanner.plan(slower, faster)
        check(speedUp.tempoRatio == 1.1 && slowDown.tempoRatio == 0.9)
        for (plan in listOf(speedUp, slowDown)) {
            check(plan.transitionBars == 4 && "8%" in plan.reason && "限至" in plan.reason) { plan }
        }
        val moderate = MixPlanner.plan(track(bpm = 126.0, key = cMajor), track(key = cMajor))
        check(abs(moderate.tempoRatio - 1.05) < 1e-9 && moderate.transitionBars == 16) { moderate }
        val borderline = MixPlanner.plan(track(bpm = 129.6, key = cMajor), track(key = cMajor))
        check(borderline.transitionBars == 16) { borderline }
    }

    @Test
    fun fitsShortAudio() {
        val a = track(duration = 1.3, bpm = 140.0).copy(downbeats = floatArrayOf(0.9f))
        val b = track(duration = 0.8).copy(downbeats = floatArrayOf(-1f, 0.7f, 0.8f, 9f, Float.NaN))
        val plan = MixPlanner.plan(a, b)
        check(plan.transitionBars == 2 && plan.transitionDurationSec > 0.0) { plan }
        check(plan.transitionStartSec + plan.transitionDurationSec <= a.durationSec)
        check(plan.bStartSec >= 0.0 && plan.bStartSec < b.durationSec)
        check(plan.bStartSec + plan.transitionDurationSec * plan.tempoRatio <= b.durationSec + 1e-9)
        check("可用音频较短" in plan.reason)
        check(runCatching { MixPlanner.plan(a, b.copy(durationSec = 0.0)) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun usesMeasuredBarLength() {
        val track = track(duration = 24.0, beatsPerBar = 3)
        val plan = MixPlanner.plan(track, track)
        check(plan.transitionBars == 8 && plan.transitionDurationSec == 12.0 && plan.transitionStartSec == 12.0) { plan }
    }

    @Test
    fun handlesLateDownbeat() {
        val b = track(duration = 5.0).copy(downbeats = floatArrayOf(4.5f))
        val plan = MixPlanner.plan(track(), b)
        check(plan.transitionBars == 2 && plan.transitionStartSec == 60.0 && plan.bStartSec == 0.0) { plan }
        check("采用音频起点" in plan.reason)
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
}
