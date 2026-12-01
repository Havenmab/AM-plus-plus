package dev.havenmab.automix.eval

import dev.havenmab.automix.AudioDecoder
import dev.havenmab.automix.MixCurve
import dev.havenmab.automix.MixFeatures
import dev.havenmab.automix.MixPlan
import dev.havenmab.automix.MixPlanner
import dev.havenmab.automix.Mixer
import dev.havenmab.automix.StretchTarget
import dev.havenmab.automix.StructureAnalysis
import dev.havenmab.automix.TempoRelation
import dev.havenmab.automix.TransitionMode
import dev.havenmab.automix.TransitionType
import dev.havenmab.automix.amplitudeGain
import dev.havenmab.automix.buildCrossfadeCurves
import dev.havenmab.automix.eval.SyntheticFixtures.RATE
import dev.havenmab.automix.eval.SyntheticFixtures.framesAt
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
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

    @Test
    fun e10FoldsDoubleTimeInBothDirectionsAndAlignsTheSharedDownbeats() {
        val slow = clickWithBed(70.0, bars = 8, offset = 0.4)
        val fast = clickWithBed(140.0, bars = 16, offset = 0.4)
        var passed = true
        val metrics = listOf(slow to fast, fast to slow).mapIndexed { index, (aSong, bSong) ->
            val aBpm = if (index == 0) 70.0 else 140.0
            val bBpm = if (index == 0) 140.0 else 70.0
            val a = track(aSong.pcm, aBpm, aSong.beats, aSong.downbeats)
            val b = track(bSong.pcm, bBpm, bSong.beats, bSong.downbeats).copy(firstAudibleSec = 0.46)
            val plan = MixPlanner.plan(a, b)
            val alignment = MixMetrics.alignError(render(plan, aSong.pcm, bSong.pcm, separateChannels = true),
                a.downbeats, b.downbeats, plan)
            passed = passed && plan.tempoRelation == TempoRelation.LOCKED && plan.tempoRatio == 1.0 &&
                plan.transitionMode == TransitionMode.STRETCH && alignment.withinTenMs()
            "${aBpm.toInt()}→${bBpm.toInt()} ${plan.tempoRelation} ×${number(plan.tempoRatio)} ${alignment.formatMs()}"
        }
        report("E10", metrics.joinToString(" · "), passed)
    }

    @Test
    fun e11ClassifiesTempoAndCutsAtFar() {
        val pcm = SyntheticFixtures.tone(24.0, 1000.0, 0.2)
        val a = track(pcm, 120.0)
        fun plan(bpm: Double, previous: TransitionMode = TransitionMode.STRETCH) =
            MixPlanner.plan(a, a.copy(bpm = bpm), previousMode = previous)
        val stretched = plan(130.0)
        val drifting = plan(150.0)
        val far = MixPlanner.plan(a, a.copy(bpm = 180.0), manualType = TransitionType.FILTER_SWEEP)
        val renderedCut = render(far, pcm, pcm, separateChannels = true)
        val overlapFrames = (0 until renderedCut.size / 2).count { renderedCut[2 * it] != 0.toShort() && renderedCut[2 * it + 1] != 0.toShort() }
        val metrics = listOf(130 to stretched, 150 to drifting, 180 to far).joinToString(" · ") { (bpm, result) ->
            "120→$bpm ${result.tempoRelation} ×${number(result.tempoRatio, 6)} ${result.transitionType}"
        }
        report("E11", "$metrics overlap=$overlapFrames frames",
            plan(121.8).tempoRelation == TempoRelation.LOCKED && plan(123.6).tempoRelation == TempoRelation.NEAR &&
                plan(130.0, TransitionMode.BRIDGE).tempoRelation == TempoRelation.DRIFTING &&
                stretched.tempoRelation == TempoRelation.STRETCHABLE && abs(stretched.tempoRatio - 130.0 / 120.0) < 1e-6 &&
                drifting.tempoRelation == TempoRelation.DRIFTING && drifting.stretchTarget == StretchTarget.NONE &&
                drifting.tempoRatio == 1.0 && drifting.transitionDurationSec > 0.0 &&
                far.tempoRelation == TempoRelation.FAR && far.transitionType == TransitionType.HARD_CUT &&
                far.transitionDurationSec == 0.0 && overlapFrames == 0)
    }

    @Test
    fun e12RidesANaturalTailAndWaitsForHalfLevel() {
        val dryA = SyntheticFixtures.tone(34.0, 440.0, 0.24)
        val bPcm = SyntheticFixtures.withSilentIntro(SyntheticFixtures.tone(32.0, 660.0, 0.22), 2.0)
        val aPcm = SyntheticFixtures.stereo(FloatArray(dryA.samples.size) { i ->
            (dryA.samples[i] * amplitudeGain(-2.0 * (i / 2 / RATE.toDouble() - 24.0).coerceAtLeast(0.0))).toFloat()
        })
        val a = track(aPcm, 120.0)
        val b = track(bPcm, 120.0)
        val plan = MixPlanner.plan(a, b)
        val normal = MixPlanner.plan(a, b.copy(firstAudibleSec = 0.0, rmsWindows = listOf(MixFeatures.RmsWindow(0.0, 34.0, 0.2))))
        val mixed = render(plan, aPcm, bPcm, separateChannels = true)
        val from = Mixer.Preview(plan, b.durationSec).bOutputStartSec
        val rise = from + plan.transitionDurationSec * plan.tailRiseAt
        val aFall = levelDb(channelRms(mixed, rise - 0.1, 0.2, 0) / channelRms(mixed, from, 0.2, 0))
        val bSteady = channelRms(mixed, from + plan.transitionDurationSec + 0.2, 0.2, 1)
        val bBefore = levelDb(channelRms(mixed, rise - 0.3, 0.2, 1) / bSteady)
        val bAfter = levelDb(channelRms(mixed, rise + 3.0, 0.2, 1) / bSteady)
        report("E12", "type=${plan.transitionType} startsHot=${b.profile.startsHot} endsHot=${a.profile.endsHot} " +
            "slope=${number(a.profile.outroSlope)}dB/s lead=${number(b.profile.leadIn)}s length=${number(plan.transitionDurationSec)}s " +
            "rise=${number(rise - from)}s A=${number(aFall)}dB B=${number(bBefore)}→${number(bAfter)}dB",
            plan.transitionType == TransitionType.TAIL_RIDE && normal.transitionType != TransitionType.TAIL_RIDE &&
                !b.profile.startsHot && !a.profile.endsHot && abs(a.profile.outroSlope + 2.0) <= 0.05 &&
                abs(b.profile.leadIn - 2.0) <= 0.01 && plan.bSourceStartSec == 0.0 &&
                plan.transitionDurationSec in 24.0..25.0 && aFall in -6.3..-5.7 && bBefore <= -29.0 &&
                bAfter >= -18.0 && MixMetrics.findGaps(mixed).isEmpty())
    }

    @Test
    fun e13HoldsBothTracksAroundTheCrossover() {
        val pcm = SyntheticFixtures.tone(20.0, 1000.0, 0.18)
        val downbeats = FloatArray(10) { 2f * it }
        val a = track(pcm, 120.0, downbeats = downbeats)
        val b = track(pcm, 120.0, downbeats = downbeats, introEnd = 8.0)
        val plan = MixPlanner.plan(a, b)
        val cross = checkNotNull(plan.crossover)
        val mixed = render(plan, pcm, pcm, separateChannels = true)
        val at = Mixer.Preview(plan, b.durationSec).bOutputStartSec + cross * plan.transitionDurationSec
        val deltas = (0..3).map {
            val start = at - 0.2 + it * 0.1
            abs(levelDb(channelRms(mixed, start, 0.1, 0) / channelRms(mixed, start, 0.1, 1)))
        }
        val curves = buildCrossfadeCurves(cross, plan.held)
        val target = sqrt(0.5)
        val flat = listOf(curves.lead, cross, curves.trail).all {
            curves.progress(it)
            abs(curves.a - target) <= 1e-12 && abs(curves.b - target) <= 1e-12
        }
        val adjacent = MixPlanner.plan(a, b.copy(key = MixFeatures.Key(7, true)))
        val clashing = MixPlanner.plan(a, b.copy(key = MixFeatures.Key(6, true)))
        report("E13", "held=${plan.held}/${adjacent.held}/${clashing.held} " +
            "RMS delta ±200ms=${deltas.joinToString(prefix = "[", postfix = "]") { number(it) }}dB",
            plan.held == 0.5 && adjacent.held == 0.2 && clashing.held == 0.0 &&
                curves.lead == cross * 0.5 && curves.trail == cross + (1.0 - cross) * 0.5 &&
                flat && deltas.all { it <= 2.0 })
    }

    @Test
    fun e14HandsOffBassOnceWithoutAnEnergyHoleOrPeak() {
        val pcm = SyntheticFixtures.tone(18.0, 60.0, 0.25)
        val downbeats = FloatArray(9) { 2f * it }
        val a = track(pcm, 120.0, downbeats = downbeats)
        val b = track(pcm, 120.0, downbeats = downbeats, introEnd = 8.0)
        val plan = MixPlanner.plan(a, b)
        val preview = Mixer.Preview(plan, b.durationSec)
        val from = preview.bOutputStartSec
        val at = from + checkNotNull(plan.crossover) * plan.transitionDurationSec
        val isolated = render(plan, pcm, pcm, separateChannels = true)
        val coherent = render(plan, pcm, pcm)
        val block = 0.05
        val windows = (0 until (plan.transitionDurationSec / block).toInt()).map { from + it * block }
        fun rmsPair(out: ShortArray, start: Double) = listOf(channelRms(out, start, block, 0), channelRms(out, start, block, 1))
        fun spread(out: ShortArray): Double {
            val power = windows.map { start -> rmsPair(out, start).sumOf { it * it } }
            return 10 * log10(power.max() / power.min())
        }
        val isolatedSpread = spread(isolated)
        val coherentSpread = spread(coherent)
        val both = windows.maxOf { rmsPair(isolated, it).min() } / (0.25 * sqrt(0.5))
        val before = levelDb(channelRms(isolated, at - 0.75, block, 1) / channelRms(isolated, at - 0.75, block, 0))
        val after = levelDb(channelRms(isolated, at + 0.75, block, 0) / channelRms(isolated, at + 0.75, block, 1))
        // 60 Hz 仍有少量中频分支泄漏，输出侧的读数允许四分之一 dB 的偏差。
        report("E14", "low range separated=${number(isolatedSpread)}dB coherent=${number(coherentSpread)}dB " +
            "weaker channel at most ${number(both * 100, 1)}% off-side=${number(before)}/${number(after)}dB",
            isolatedSpread <= 1.5 && coherentSpread <= 1.5 && both < 0.72 && before <= -23.75 && after <= -23.75)
    }

    @Test
    fun e15ReducesOutgoingHighFrequencyEnergyAfterTheCrossover() {
        val pcm = SyntheticFixtures.tone(18.0, 9000.0, 0.20)
        val downbeats = FloatArray(9) { 2f * it }
        val a = track(pcm, 120.0, downbeats = downbeats)
        val b = track(pcm, 120.0, downbeats = downbeats, introEnd = 8.0)
        val plan = MixPlanner.plan(a, b)
        val mixed = render(plan, pcm, pcm, separateChannels = true)
        val start = Mixer.Preview(plan, b.durationSec).bOutputStartSec
        val at = start + checkNotNull(plan.crossover) * plan.transitionDurationSec
        val high = (0..5).map { at + it * (start + plan.transitionDurationSec - at - 0.15) / 5.0 }
            .map { levelDb(channelRms(mixed, it, 0.1, 0)) }
        report("E15", "A high=${high.joinToString(prefix = "[", postfix = "]") { number(it, 2) }}dBFS",
            high.zipWithNext().all { (left, right) -> right < left })
    }

    @Test
    fun e16SnapsToAnOutgoingDownbeatAndAdjustsWithinTwelvePercent() {
        val key = MixFeatures.Key(0, true)
        fun flat(duration: Double, downbeats: FloatArray, rms: Double, from: Double = 0.0) = MixPlanner.Track(
            120.0, floatArrayOf(), downbeats, emptyList(), key, duration,
            rmsWindows = listOf(MixFeatures.RmsWindow(from, duration, rms)), analyzedFromSec = from, medianRms = 0.1,
            loudness = MixFeatures.LoudnessAnalysis(levelDb(rms), emptyList())
        )
        val downbeats = FloatArray(6) { 48f + 2f * it }
        val b = flat(12.0, FloatArray(6) { 2f * it }, 0.1)
        val loudA = flat(60.0, downbeats, 0.22, from = 48.0)
        val quietA = flat(60.0, downbeats, 0.02, from = 48.0)
        val loud = MixPlanner.plan(loudA, b)
        val quiet = MixPlanner.plan(quietA, b)
        val oneBar = flat(3.0, floatArrayOf(0f, 1.76f), 0.1)
        val adjusted = MixPlanner.plan(oneBar, flat(2.4, floatArrayOf(), 0.1))
        fun position(plan: MixPlan) = checkNotNull(plan.crossover)
        fun error(plan: MixPlan, a: MixPlanner.Track): Double {
            val source = plan.transitionStartSec + plan.transitionDurationSec * position(plan) * plan.tempoRatio
            return a.downbeats.minOf { abs(it - source) } * 1000.0
        }
        val errors = listOf(error(loud, loudA), error(quiet, quietA), error(adjusted, oneBar))
        val change = (adjusted.transitionDurationSec / 2.0 - 1.0) * 100.0
        report("E16", "loud=${number(position(loud))} quiet=${number(position(quiet))} " +
            "one bar +${number(change, 2)}% errors=${errors.formatMs()}",
            position(loud) < position(quiet) && errors.all { it <= 10.0 } &&
                adjusted.transitionBars == 1 && change > 0.0 && change <= 12.0 && position(adjusted) in 0.15..0.85)
    }

    @Test
    fun e17AddsAHeadroomBellAndPreservesThePeakCeiling() {
        val pcm = SyntheticFixtures.tone(14.0, 1000.0, 0.999)
        val downbeats = FloatArray(7) { 2f * it }
        val a = track(pcm, 120.0, downbeats = downbeats)
        val b = track(pcm, 120.0, downbeats = downbeats, introEnd = 8.0)
        val plan = MixPlanner.plan(a, b)
        val curves = buildCrossfadeCurves(checkNotNull(plan.crossover), plan.held)
        val center = levelDb(curves.headroom(curves.crossover))
        val mixed = render(plan, pcm, pcm)
        val peak = MixMetrics.peak(mixed)
        report("E17", "bell=${number(center)}dB peak=${number(peak, 6)}",
            curves.headroom(0.0) == 1.0 && curves.headroom(1.0) == 1.0 &&
                abs(center + 1.5) <= 1e-9 && peak <= 0.891 && MixMetrics.findJumps(mixed).isEmpty())
    }

    @Test
    fun e18UsesWholeTrackMedianAndWindowedMidBandFeatures() {
        val sampleRate = MixFeatures.SAMPLE_RATE
        val duration = 8.0
        val pcm = FloatArray((duration * sampleRate).toInt()) { i ->
            val t = i.toDouble() / sampleRate
            val amplitude = if (t < 2.0) 0.1 else if (t < 6.0) 0.3 else 0.4
            val frequency = if (t < 2.0) 60.0 else 1000.0
            (amplitude * sin(2 * PI * frequency * t)).toFloat()
        }
        val downbeats = floatArrayOf(0f, 2f, 4f, 6f)
        fun profile(from: Int, to: Int): MixPlanner.Track {
            val range = MixFeatures.SampleWindow(from * sampleRate, to * sampleRate)
            val analysis = MixFeatures.analyzeWindow(pcm, 1, range)
            val bars = MixFeatures.aggregateBars(analysis.frames, floatArrayOf(), downbeats, duration, from.toDouble(), to.toDouble())
            return MixPlanner.Track(120.0, floatArrayOf(), downbeats, bars, MixFeatures.Key(0, true), duration,
                rmsWindows = analysis.rmsWindows, medianRms = analysis.medianRms,
                analyzedFromSec = from.toDouble(), analyzedToSec = to.toDouble())
        }
        val a = profile(6, 8)
        val b = profile(0, 2)
        val plan = MixPlanner.plan(a, b)
        val leadSamples = FloatArray(sampleRate) { if (it < 3 * sampleRate / 10) 0f else 0.2f }
        val leadIn = MixFeatures.firstAudibleSec(leadSamples)
        report("E18", "global RMS median=${number(checkNotNull(a.medianRms), 4)} " +
            "startsHot=${b.profile.startsHot} endsHot=${a.profile.endsHot} " +
            "mid tilt=${number(plan.midTiltDb)}dB lead boundary=${number(leadIn)}s",
            a.medianRms == b.medianRms && abs(checkNotNull(a.medianRms) - 0.3 * sqrt(0.5)) < 0.002 &&
                a.rmsWindows.first().startSec == 6.0 && b.rmsWindows.last().endSec == 2.0 &&
                !b.profile.startsHot && a.profile.endsHot && plan.midTiltDb == 3.0 && leadIn == 0.3)
    }

    private fun channelRms(pcm: ShortArray, from: Double, duration: Double, channel: Int): Double {
        val start = framesAt(from)
        val count = framesAt(duration)
        var power = 0.0
        for (frame in start until start + count) {
            val value = pcm[2 * frame + channel] / 32768.0
            power += value * value
        }
        return sqrt(power / count)
    }

    private fun levelDb(ratio: Double): Double = 20 * log10(ratio)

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
