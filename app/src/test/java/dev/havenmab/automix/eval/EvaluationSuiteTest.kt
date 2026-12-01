package dev.havenmab.automix.eval

import dev.havenmab.automix.AudioDecoder
import dev.havenmab.automix.MixCurve
import dev.havenmab.automix.MixFeatures
import dev.havenmab.automix.MixPlan
import dev.havenmab.automix.MixPlanner
import dev.havenmab.automix.Mixer
import dev.havenmab.automix.StretchTarget
import dev.havenmab.automix.StructureAnalysis
import dev.havenmab.automix.TransitionMode
import dev.havenmab.automix.amplitudeGain
import dev.havenmab.automix.eval.SyntheticFixtures.RATE
import dev.havenmab.automix.eval.SyntheticFixtures.framesAt
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class EvaluationSuiteTest {
    @Test
    fun e1SameSongAfterTrim() {
        val song = clickWithBed(120.0, bars = 12, offset = 0.4)
        val a = track(song.pcm, 120.0, song.beats, song.downbeats)
        // 固定 B 的混入点，保留混入点前的 0.40 秒重拍以检验裁剪。
        val b = a.copy(firstAudibleSec = 0.46, structure = StructureAnalysis.Result(introEndSec = 8.46))
        val plan = MixPlanner.plan(a, b)
        val normal = render(plan, song.pcm, song.pcm)
        val separated = render(plan, song.pcm, song.pcm, separateChannels = true)
        val alignment = MixMetrics.alignError(separated, a.downbeats, b.downbeats, plan)
        val gaps = MixMetrics.findGaps(normal)
        val peak = MixMetrics.peak(normal)
        report("E1", "bStart=${number(plan.bSourceStartSec)}s align=${alignment.formatMs()} gaps=${gaps.size} peak=${number(peak, 6)}",
            plan.tempoRatio == 1.0 && plan.bSourceStartSec == 0.46 && alignment.withinTenMs() && gaps.isEmpty() && peak <= 0.891)
    }

    @Test
    fun e2Stretches120To128() {
        val aSong = clickWithBed(120.0, bars = 12, offset = 0.4)
        val bSong = clickWithBed(128.0, bars = 10, offset = 0.4)
        val a = track(aSong.pcm, 120.0, aSong.beats, aSong.downbeats)
        val b = track(bSong.pcm, 128.0, bSong.beats, bSong.downbeats, introEnd = 8.0).copy(firstAudibleSec = 0.46)
        val plan = MixPlanner.plan(a, b)
        val mixed = render(plan, aSong.pcm, bSong.pcm, separateChannels = true)
        val alignment = MixMetrics.alignError(mixed, a.downbeats, b.downbeats, plan)
        report("E2", "mode=${plan.transitionMode} ratio=${number(plan.tempoRatio, 6)} align=${alignment.formatMs()}",
            plan.transitionMode == TransitionMode.STRETCH && abs(plan.tempoRatio - 128.0 / 120) <= 1e-5 && alignment.withinTenMs())
    }

    @Test
    fun e3Bridges120To140() {
        val aSong = clickWithBed(120.0, bars = 8, offset = 0.4)
        val bSong = clickWithBed(140.0, bars = 8, offset = 0.4)
        val a = track(aSong.pcm, 120.0, aSong.beats, aSong.downbeats)
        val b = track(bSong.pcm, 140.0, bSong.beats, bSong.downbeats)
        val plan = MixPlanner.plan(a, b)
        report("E3", "mode=${plan.transitionMode} ratio=${number(plan.tempoRatio)} bars=${plan.transitionBars}",
            plan.transitionMode == TransitionMode.BRIDGE && plan.tempoRatio == 1.0 && plan.transitionBars in 1..4)
    }

    @Test
    fun e4EndsBeforeTheFirstVocalAfterSixSecondsOfInstrumentalIntro() {
        val bSong = SyntheticFixtures.join(
            "intro" to SyntheticFixtures.padWithDrums(6.0),
            "vocal" to SyntheticFixtures.vocalish(14.0)
        )
        val vocalStart = bSong.segments.last().span.startSec
        val aPcm = SyntheticFixtures.padWithDrums(12.0)
        val a = track(aPcm, 120.0, downbeats = FloatArray(6) { 2f * it })
        val bDownbeats = FloatArray(10) { 2f * it }
        // 用已知段落标注小节人声分数，单独验证规划器的避让。
        val bars = bDownbeats.map { downbeat ->
            val start = downbeat.toDouble()
            MixFeatures.Bar(start, start + 2.0, 0.1, 0.0, if (start >= vocalStart) 1.0 else 0.0, 0.0)
        }
        val b = track(bSong.pcm, 120.0, downbeats = bDownbeats).copy(bars = bars)
        val plan = MixPlanner.plan(a, b)
        val limit = vocalStart - 0.15
        val aEnd = plan.transitionStartSec + plan.transitionDurationSec
        val bEnd = plan.bSourceStartSec + plan.transitionDurationSec
        val gaps = MixMetrics.findGaps(render(plan, aPcm, bSong.pcm))
        val gapPositions = gaps.joinToString(prefix = "[", postfix = "]") { "${number(it.startSec)}–${number(it.endSec)}s" }
        report("E4", "aStart=${number(plan.transitionStartSec)}s duration=${number(plan.transitionDurationSec)}s " +
            "aEnd=${number(aEnd)}s bStart=${number(plan.bSourceStartSec)}s bEnd=${number(bEnd)}s " +
            "vocalStart=${number(vocalStart)}s limit=${number(limit)}s " +
            "late=${number((bEnd - limit).coerceAtLeast(0.0))}s gaps=${gaps.size} gapPositions=$gapPositions",
            plan.vocalStartBSec == vocalStart && aEnd <= limit && bEnd <= limit && gaps.isEmpty())
    }

    @Test
    fun e5MovesFadeBeforeThreeSecondsOfTrailingSilence() {
        val audible = SyntheticFixtures.fadeOutTail(SyntheticFixtures.padWithDrums(13.0), 0.15)
        val aPcm = SyntheticFixtures.withSilentTail(audible, 3.0)
        val bPcm = SyntheticFixtures.padWithDrums(12.0)
        val b = track(bPcm, 120.0, introEnd = 4.0)
        val plan = MixPlanner.plan(track(aPcm, 120.0), b)
        val control = MixPlanner.plan(track(SyntheticFixtures.padWithDrums(16.0), 120.0), b)
        val end = plan.transitionStartSec + plan.transitionDurationSec * plan.tempoRatio
        val gaps = MixMetrics.findGaps(render(plan, aPcm, bPcm))
        report("E5", "aStart=${number(plan.transitionStartSec)}s control=${number(control.transitionStartSec)}s " +
            "aEnd=${number(end)}s audibleEnd=${number(audible.seconds())}s gaps=${gaps.size}",
            plan.transitionStartSec < control.transitionStartSec && end <= audible.seconds() + 1.0 / RATE && gaps.isEmpty())
    }

    @Test
    fun e6MatchesSixDecibelsWithinOneLu() {
        val aPcm = SyntheticFixtures.tone(14.0, 440.0, 0.23)
        val bPcm = SyntheticFixtures.tone(10.0, 440.0, 0.23 * amplitudeGain(-6.0))
        val a = track(aPcm, 120.0)
        val b = track(bPcm, 120.0, introEnd = 4.0)
        val plan = MixPlanner.plan(a, b)
        val mixed = render(plan, aPcm, bPcm)
        val inDelta = abs(checkNotNull(a.loudness).integratedLufs - checkNotNull(b.loudness).integratedLufs)
        val fadeStart = minOf(2.0, plan.transitionStartSec)
        val before = MixMetrics.shortTermLufs(mixed, fadeStart - 0.4)
        val after = MixMetrics.shortTermLufs(mixed, fadeStart + plan.transitionDurationSec)
        val delta = abs(after - before)
        report("E6", "inputDelta=${number(inDelta)}LU before=${number(before)}LUFS after=${number(after)}LUFS delta=${number(delta)}LU",
            abs(inDelta - 6.0) <= 0.01 && delta <= 1.0)
    }

    @Test
    fun e7LimitsHotInputWithoutDiscontinuities() {
        val aPcm = SyntheticFixtures.tone(12.0, 440.0, 0.999)
        val bPcm = SyntheticFixtures.tone(10.0, 440.0, 0.999)
        val plan = MixPlanner.plan(track(aPcm, 120.0), track(bPcm, 120.0, introEnd = 6.0))
        val mixed = render(plan, aPcm, bPcm)
        val inputPeak = aPcm.samples.maxOf { abs(it).toDouble() }
        val peak = MixMetrics.peak(mixed)
        val jumps = MixMetrics.findJumps(mixed)
        report("E7", "inputPeak=${number(inputPeak, 6)} peak=${number(peak, 6)} jumps=${jumps.size}",
            inputPeak >= 0.99 && peak <= 0.891 && jumps.isEmpty())
    }

    @Test
    fun e8SlowsDrumsWithoutJumpsOrOnsetDrift() {
        val fill = SyntheticFixtures.closeDrumHits()
        val speed = 0.92
        val b = SyntheticFixtures.tone(0.2, 196.0, 0.15)
        val mixed = Mixer.render(
            fill.pcm, 0.0, b, 0.0, leadInSec = 0.16, transSec = 0.01, tempoRatio = speed,
            curve = MixCurve.LINEAR, bassHandoffAt = null, tailSec = 0.05, stretchTarget = StretchTarget.A_ONLY
        )
        val source = ShortArray(fill.pcm.samples.size) { (fill.pcm.samples[it] * 32768).roundToInt().toShort() }
        val sourceJumps = MixMetrics.findJumps(source)
        val jumps = MixMetrics.findJumps(mixed)
        val offsets = fill.attacks.map { attack -> attackOffsetMs(source, mixed, attack, speed) }
        report("E8", "ratio=${number(speed, 2)} sourceJumps=${sourceJumps.size} jumps=${jumps.size} " +
            "onset=${offsets.formatMs()}",
            sourceJumps.isEmpty() && jumps.isEmpty() && offsets.all { it != null && abs(it) < 5.0 })
    }

    private fun attackOffsetMs(source: ShortArray, output: ShortArray, attack: Int, speed: Double): Double? {
        // 匹配鼓点头部的双声道差分，避免把尾音振幅峰值当作起音。
        val shape = IntArray(2 * framesAt(0.003)) { i -> source[2 * attack + i] - source[2 * attack + i - 2] }
        val shapeEnergy = shape.sumOf { it.toDouble() * it }
        val expected = (attack / speed).roundToInt()
        val radius = framesAt(0.01)
        var bestFrame = expected
        var bestScore = 0.0
        for (frame in expected - radius..expected + radius) {
            var energy = 0.0
            var cross = 0.0
            for ((i, sample) in shape.withIndex()) {
                val step = (output[2 * frame + i] - output[2 * frame + i - 2]).toDouble()
                energy += step * step
                cross += step * sample
            }
            val score = if (energy > 0.0) cross / sqrt(shapeEnergy * energy) else 0.0
            if (score > bestScore) {
                bestScore = score
                bestFrame = frame
            }
        }
        return if (bestScore >= 0.35) (bestFrame - expected) * 1000.0 / RATE else null
    }

    @Test
    fun e9FitsTheFirstFourDownbeatsAtFractionalTempo() {
        val aSong = clickWithBed(130.43, bars = 16, offset = 0.4)
        val bSong = clickWithBed(120.0, bars = 10, offset = 0.4)
        // 全曲 BPM 与尾奏不同。中间三拍的测量偏差也使局部中位数略偏，
        // 四个重拍的真值用于检验拟合能否修正这个速率差。
        val estimatedBeats = FloatArray(aSong.beats.size) { aSong.beats[it] + (it % 4) * 0.0055f }
        val a = track(aSong.pcm, 142.0, estimatedBeats, aSong.downbeats).copy(
            structure = StructureAnalysis.Result(outroStartSec = 6.0)
        )
        val b = track(bSong.pcm, 120.0, bSong.beats, bSong.downbeats, introEnd = 8.46).copy(firstAudibleSec = 0.46)
        val plan = MixPlanner.plan(a, b)
        val preview = Mixer.Preview(plan, b.durationSec)
        val predicted = preview.downbeatAlignment(a.downbeats, b.downbeats).pairs.map { it.deltaMs }
        val mixed = render(plan, aSong.pcm, bSong.pcm, separateChannels = true)
        val measured = MixMetrics.alignError(mixed, aSong.downbeats, bSong.downbeats, plan)
        report("E9", "mode=${plan.transitionMode} ratio=${number(plan.tempoRatio, 6)} " +
            "planned=${predicted.formatMs()} rendered=${measured.formatMs()}",
            plan.transitionMode == TransitionMode.STRETCH && abs(plan.tempoRatio - 120.0 / 130.43) <= 1e-5 &&
                predicted.withinTenMs() && measured.withinTenMs())
    }

    private fun clickWithBed(bpm: Double, bars: Int, offset: Double): SyntheticFixtures.ClickTrack {
        val click = SyntheticFixtures.clickTrack(bpm, bars)
        val delayed = SyntheticFixtures.withSilentIntro(click.pcm, offset)
        val bed = SyntheticFixtures.tone(delayed.seconds(), 220.0, 0.012)
        return SyntheticFixtures.ClickTrack(
            SyntheticFixtures.stereo(FloatArray(bed.samples.size) { bed.samples[it] + delayed.samples[it] }),
            FloatArray(click.beats.size) { click.beats[it] + offset.toFloat() },
            FloatArray(click.downbeats.size) { click.downbeats[it] + offset.toFloat() }
        )
    }

    private fun track(
        pcm: AudioDecoder.Pcm, bpm: Double, beats: FloatArray = floatArrayOf(),
        downbeats: FloatArray = floatArrayOf(), introEnd: Double? = null
    ): MixPlanner.Track {
        // 与生产分析入口的 22.05 kHz 整倍数降采样保持一致。
        val analysisPcm = FloatArray(pcm.frames / 2 * 2) { i -> pcm.samples[i / 2 * 4 + i % 2] }
        return MixPlanner.Track(
            bpm, beats, downbeats, emptyList(), MixFeatures.Key(0, true), pcm.seconds(),
            firstAudibleSec = MixFeatures.firstAudibleSec(analysisPcm, 2),
            rmsWindows = MixFeatures.rmsWindows(analysisPcm, 2),
            loudness = MixFeatures.loudness(analysisPcm, 2),
            structure = introEnd?.let { StructureAnalysis.Result(introEndSec = it) }
        )
    }

    private fun render(
        plan: MixPlan, a: AudioDecoder.Pcm, b: AudioDecoder.Pcm, separateChannels: Boolean = false
    ): ShortArray {
        val preview = Mixer.Preview(plan, b.seconds())
        fun window(pcm: AudioDecoder.Pcm, at: Double, duration: Double, channel: Int): AudioDecoder.Pcm {
            val start = framesAt(at)
            val end = minOf(start + framesAt(duration), pcm.frames)
            val samples = pcm.samples.copyOfRange(2 * start, 2 * end)
            if (separateChannels) for (i in 1 - channel until samples.size step 2) samples[i] = 0f
            return SyntheticFixtures.stereo(samples)
        }
        return preview.render(
            window(a, preview.aDecodeStartSec, preview.aDecodeDurationSec, 0),
            window(b, preview.bDecodeStartSec, preview.bDecodeDurationSec, 1)
        )
    }

    private fun List<Double?>.withinTenMs(): Boolean = size >= 3 && all { it != null && abs(it) <= 10.0 }

    private fun List<Double?>.formatMs(): String = joinToString(prefix = "[", postfix = "]ms") {
        if (it == null) "missing" else number(it, 2)
    }

    private fun number(value: Double, precision: Int = 3): String = String.format(Locale.ROOT, "%.${precision}f", value)

    private fun report(id: String, metrics: String, passed: Boolean) {
        val line = "$id ${if (passed) "ok" else "FAIL"}: $metrics"
        println(line)
        assertTrue(line, passed)
    }
}
