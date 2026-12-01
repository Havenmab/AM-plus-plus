package dev.havenmab.automix.eval

import dev.havenmab.automix.AudioDecoder
import dev.havenmab.automix.MixCurve
import dev.havenmab.automix.MixPlan
import dev.havenmab.automix.MixPlanner
import dev.havenmab.automix.Mixer
import dev.havenmab.automix.RenderIntegrity
import dev.havenmab.automix.StructureAnalysis
import dev.havenmab.automix.TempoRelation
import dev.havenmab.automix.TransitionScorer
import dev.havenmab.automix.TransitionType
import dev.havenmab.automix.TransitionTypeParams
import dev.havenmab.automix.eval.SyntheticFixtures.RATE
import dev.havenmab.automix.eval.SyntheticFixtures.framesAt
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import org.junit.Test

class TransitionLibraryTest {
    @Test
    fun filterSweepReducesTheOutgoingHighFrequencyRatio() {
        val low = SyntheticFixtures.tone(7.0, 160.0, 0.2)
        val high = SyntheticFixtures.tone(7.0, 4300.0, 0.25)
        val a = SyntheticFixtures.stereo(FloatArray(low.samples.size) { low.samples[it] + high.samples[it] })
        val b = a
        val mixed = render(plan(TransitionType.FILTER_SWEEP, duration = 4.0), channel(a, 0), channel(b, 1))
        val ratios = (0..5).map { index -> highFrequencyRatio(mixed, 2.15 + index * 0.65, 0.2) }
        val bEarly = highFrequencyRatio(mixed, 2.8, 0.2, channel = 1)
        val bOpen = highFrequencyRatio(mixed, 6.2, 0.2, channel = 1)
        val gaps = RenderIntegrity.scan(mixed).gaps
        val peak = MixMetrics.peak(mixed)
        val ratioText = ratios.joinToString(",") { number(it, 4) }
        val line = "FILTER_SWEEP A-high/total=[$ratioText] B-high/total=${number(bEarly, 4)}→${number(bOpen, 4)} " +
            "gaps=${gaps.size} peak=${number(peak)}"
        check(ratios.zipWithNext().all { (first, second) -> second < first } &&
            ratios.last() < ratios.first() * 0.05 && bOpen < bEarly * 0.8 && gaps.isEmpty() && peak <= 0.891) { line }
        println(line)
    }

    @Test
    fun echoOutDecaysBeforeBEnters() {
        val a = channel(SyntheticFixtures.tone(4.0, 440.0, 0.65), 0)
        val b = channel(SyntheticFixtures.tone(4.0, 660.0, 0.5), 1)
        val plan = plan(TransitionType.ECHO_OUT, duration = 3.5)
        val preview = Mixer.Preview(plan, b.seconds())
        val mixed = render(plan, a, b)
        val bStart = preview.bOutputStartSec
        val trail = channelPeak(mixed, bStart - 0.2, bStart, 0)
        val first = channelPeak(mixed, 2.1, 2.3, 0)
        val second = channelPeak(mixed, 2.6, 2.8, 0)
        val jumps = RenderIntegrity.scan(mixed).jumpFrames
        val db = 20 * log10(trail)
        val line = "ECHO_OUT first=${number(first)} feedback=${number(second / first)} tail=${number(db, 2)}dBFS " +
            "B=${number(bStart)}s jumps=${jumps.size}"
        check(bStart == 5.5 && first > 0.25 && abs(second / first - 0.5) < 0.01 && db < -40 &&
            channelPeak(mixed, 0.0, bStart, 1) == 0.0 && channelPeak(mixed, bStart + 0.02, bStart + 0.2, 1) > 0.4 &&
            channelPeak(mixed, bStart, bStart + 0.2, 0) == 0.0 && jumps.isEmpty()) { line }
        println(line)
    }

    @Test
    fun hardCutRampsBothSidesWithoutOverlap() {
        val a = constant(4.0, 0.62f, 0f)
        val b = constant(4.0, 0f, -0.62f)
        val mixed = render(plan(TransitionType.HARD_CUT), a, b)
        val cut = 2.0
        val jumps = MixMetrics.findJumps(mixed, threshold = 0.05).filter { abs(it - cut) <= 0.002 }
        val gaps = MixMetrics.findGaps(mixed, minMs = 1_000.0 / RATE)
        val line = "HARD_CUT at=${number(cut)}s ramps=2ms jumps=${jumps.size} gaps=${gaps.size}"
        check(jumps.isEmpty() && gaps.isEmpty() &&
            channelPeak(mixed, cut - 0.002, cut, 1) == 0.0 && channelPeak(mixed, cut, cut + 0.002, 0) == 0.0 &&
            channelPeak(mixed, cut - 0.0005, cut, 0) < 0.12 && channelPeak(mixed, cut, cut + 0.0005, 1) < 0.12) { line }
        println(line)
    }

    @Test
    fun manualNoMixJoinsTheLastFrameOfAToTheFirstFrameOfB() {
        val a = constant(4.0, 0.2f, 0f)
        val b = constant(3.0, 0f, 0.3f)
        val plan = MixPlanner.plan(track(a, 120.0), track(b, 128.0), manualType = TransitionType.NO_MIX)
        val mixed = render(plan, a, b)
        val cut = framesAt(Mixer.Preview(plan, b.seconds()).bOutputStartSec)
        val overlap = (0 until mixed.size / 2).count { mixed[2 * it].toInt() != 0 && mixed[2 * it + 1].toInt() != 0 }
        val gaps = MixMetrics.findGaps(mixed, minMs = 1_000.0 / RATE)
        val line = "NO_MIX aEnd=${number(plan.transitionStartSec)}s bSource=${number(plan.bSourceStartSec)}s " +
            "overlap=${overlap}frames gaps=${gaps.size}"
        check(plan.transitionType == TransitionType.NO_MIX && plan.tempoRatio == 1.0 &&
            plan.transitionStartSec == a.seconds() && plan.bSourceStartSec == 0.0 && plan.transitionDurationSec == 0.0 &&
            overlap == 0 && gaps.isEmpty() && mixed[2 * (cut - 1)] > 0 && mixed[2 * cut + 1] > 0) { line }
        val shortRead = render(plan, constant(3.95, 0.2f, 0f), b)
        val shortCut = cut - framesAt(0.05)
        check(shortRead[2 * (shortCut - 1)] > 0 && shortRead[2 * shortCut + 1] > 0 &&
            MixMetrics.findGaps(shortRead, minMs = 1_000.0 / RATE).isEmpty())
        println(line)
    }

    @Test
    fun scorerChoosesByTempoHarmonyAndAvailableIntro() {
        val base = TransitionScorer.Features(0.03, TempoRelation.NEAR, 1, false, 0.2, 8.0, 0.5, 2.0)
        fun choose(features: TransitionScorer.Features) = TransitionScorer.select(features).type
        val close = listOf(choose(base), choose(base.copy(bassRatio = 0.65)))
        val stable = List(20) { it * 0.5 }
        val unstable = List(20) { it * 0.5 + if (it % 2 == 0) 0.0 else 0.1 }
        val tempo = base.copy(tempoDifference = 0.17, tempoRelation = TempoRelation.DRIFTING)
        val rawSpeed = listOf(
            choose(tempo.copy(beatResidual = TransitionScorer.beatResidual(stable, 0.5))),
            choose(tempo.copy(beatResidual = TransitionScorer.beatResidual(unstable, 0.5))),
            choose(base.copy(tempoDifference = 0.30, tempoRelation = TempoRelation.FAR))
        )
        val distant = choose(base.copy(camelotDistance = 4))
        val short = listOf(choose(base.copy(introSec = 1.0)), choose(base.copy(introSec = 0.30)))
        val line = "SCORER similar=$close tempo=$rawSpeed key=$distant shortIntro=$short"
        check(close == listOf(TransitionType.CROSSFADE, TransitionType.BASS_SWAP) &&
            rawSpeed == listOf(TransitionType.BRIDGE, TransitionType.ECHO_OUT, TransitionType.HARD_CUT) &&
            distant == TransitionType.FILTER_SWEEP && short == listOf(TransitionType.ECHO_OUT, TransitionType.HARD_CUT)) { line }
        val a = SyntheticFixtures.clickTrack(120.0, 8)
        val b = SyntheticFixtures.clickTrack(120.0, 4)
        val aTrack = track(a.pcm, 120.0).copy(beats = a.beats, downbeats = a.downbeats)
        val bTrack = track(b.pcm, 120.0).copy(beats = b.beats, downbeats = b.downbeats)
        val hardCut = MixPlanner.plan(aTrack, bTrack.copy(structure = StructureAnalysis.Result(introEndSec = 0.30)))
        check(hardCut.transitionType == TransitionType.HARD_CUT && hardCut.transitionDurationSec == 0.0 &&
            a.downbeats.any { it.toDouble() == hardCut.transitionStartSec }) { hardCut }
        println(line)
    }

    private fun plan(type: TransitionType, duration: Double = 0.0) = MixPlan(
        transitionStartSec = 2.0, transitionBars = 0, transitionDurationSec = duration, tempoRatio = 1.0,
        bassHandoffAt = null, curve = MixCurve.LINEAR, reason = "", transitionType = type,
        typeParams = TransitionTypeParams()
    )

    private fun track(pcm: AudioDecoder.Pcm, bpm: Double) =
        MixPlanner.Track(bpm, floatArrayOf(), floatArrayOf(), emptyList(), null, pcm.seconds())

    private fun render(plan: MixPlan, a: AudioDecoder.Pcm, b: AudioDecoder.Pcm): ShortArray {
        val preview = Mixer.Preview(plan, b.seconds())
        fun window(pcm: AudioDecoder.Pcm, start: Double, duration: Double): AudioDecoder.Pcm {
            val frame = framesAt(start)
            val end = minOf(pcm.frames, frame + framesAt(duration))
            return SyntheticFixtures.stereo(pcm.samples.copyOfRange(frame * 2, end * 2))
        }
        return preview.render(
            window(a, preview.aDecodeStartSec, preview.aDecodeDurationSec),
            window(b, preview.bDecodeStartSec, preview.bDecodeDurationSec)
        )
    }

    private fun constant(seconds: Double, left: Float, right: Float): AudioDecoder.Pcm =
        SyntheticFixtures.stereo(FloatArray(2 * framesAt(seconds)) { if (it % 2 == 0) left else right })

    private fun channel(pcm: AudioDecoder.Pcm, active: Int): AudioDecoder.Pcm =
        SyntheticFixtures.stereo(FloatArray(pcm.samples.size) { if (it % 2 == active) pcm.samples[it] else 0f })

    private fun channelPeak(pcm: ShortArray, start: Double, end: Double, channel: Int): Double =
        (framesAt(start) until framesAt(end)).maxOf { abs(pcm[2 * it + channel].toInt()) } / 32768.0

    private fun highFrequencyRatio(pcm: ShortArray, start: Double, length: Double, channel: Int = 0): Double {
        // 对每轨的独立声道做双级一阶高通，比较同窗的高频能量与总能量。
        val pole = exp(-2 * PI * 1700 / RATE)
        var slow = 0.0
        var slowHigh = 0.0
        var highPower = 0.0
        var totalPower = 0.0
        val first = framesAt(start)
        for (frame in (first - 256).coerceAtLeast(0) until framesAt(start + length)) {
            val sample = pcm[2 * frame + channel].toDouble()
            slow = pole * slow + (1.0 - pole) * sample
            val high = sample - slow
            slowHigh = pole * slowHigh + (1.0 - pole) * high
            if (frame >= first) {
                val filtered = high - slowHigh
                highPower += filtered * filtered
                totalPower += sample * sample
            }
        }
        return highPower / totalPower
    }

    private fun number(value: Double, digits: Int = 3) = String.format(Locale.ROOT, "%.${digits}f", value)
}
