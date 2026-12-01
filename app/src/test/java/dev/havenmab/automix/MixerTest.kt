package dev.havenmab.automix

import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class MixerTest {
    private val rate = Mixer.SR

    @Test
    fun reportsStereoGapsAndSameChannelJumps() {
        val samples = ShortArray(2 * rate / 20) { if (it % 2 == 0) 20000 else -20000 }
        val first = rate / 100
        val second = 2 * first
        samples.fill(0, 2 * first, 2 * second)
        samples.fill(0, 2 * (samples.size / 2 - first), samples.size)
        val report = RenderIntegrity.scan(samples)
        check(report.gaps == listOf(RenderIntegrity.Gap(first, first), RenderIntegrity.Gap(samples.size / 2 - first, first)))
        check(report.jumpFrames == listOf(first, second, samples.size / 2 - first))
        check(report.statusLine() == "render: gaps=2@0.010s(0.010s),0.040s(0.010s) jumps=3@0.010s,0.020s,0.040s")
    }

    @Test
    fun continuousEightSecondFadeRecoversAShortBDecodeAtTheCacheBoundary() {
        val plan = MixPlan(
            12.0, 0.46, 4, 8.0, 1.08, null, MixCurve.LINEAR, "", StretchTarget.A_ONLY,
            preMixLufs = -23.0
        )
        val preview = Mixer.Preview(plan, 20.0)
        fun tone(from: Double, seconds: Double, hz: Int): AudioDecoder.Pcm = AudioDecoder.Pcm(
            FloatArray(2 * (seconds * rate).roundToInt()) { i ->
                (0.3 * sin(2 * PI * hz * (from + (i / 2).toDouble() / rate))).toFloat()
            }, rate, 2
        )
        val cache = PreviewPcm(0, tone(0.0, 8.4, 611))
        val a = tone(preview.aDecodeStartSec, preview.aDecodeDurationSec, 439)
        val b = cache.read(preview.bDecodeStartSec, preview.bDecodeDurationSec) { from, seconds ->
            tone(from, if (from > 8.0) seconds - 0.1 else seconds, 611)
        }
        val mix = preview.render(a, b)
        val report = RenderIntegrity.scan(mix, minimumGapSec = 0.005)
        check(report.gaps.isEmpty() && report.jumpFrames.isEmpty()) { report.statusLine() }
        check(mix.size == 2 * 11 * rate)
    }

    @Test
    fun alignsThreeDownbeatsOfTheSameSongAfterTrimmingTheIntro() {
        val downbeats = floatArrayOf(0.40f, 2.40f, 4.40f, 6.40f, 8.40f, 10.40f, 12.40f, 14.40f, 16.40f,
            18.40f, 20.52f, 22.56f, 24.56f, 26.56f, 28.56f, 30.56f, 32.56f)
        val a = MixPlanner.Track(120.0, floatArrayOf(), downbeats, emptyList(), MixFeatures.Key(0, true), 34.0)
        val b = a.copy(firstAudibleSec = 0.46, structure = StructureAnalysis.Result(introEndSec = 8.5))
        val plan = MixPlanner.plan(a, b)
        check(plan.tempoRatio == 1.0 && plan.bSourceStartSec == 0.46) { plan }
        val preview = Mixer.Preview(plan, b.durationSec)
        val alignment = preview.downbeatAlignment(downbeats, downbeats)
        val deltas = alignment.pairs.map { checkNotNull(it.deltaMs) }
        check(deltas.size == 3 && deltas.all { abs(it) < 10.0 }) { "前三个重拍偏差 $deltas，$plan" }
        check(alignment.statusLine() == "align: aDown=3.940s bDown=3.940s bStart=0.460s delta=+0.00ms")
        check(alignment.secondStatusLine() == "align2: aBeat=5.940s bBeat=5.940s delta2=+0.00ms")

        val pulseFrames = downbeats.map { (it.toDouble() * rate).roundToInt() }
        val source = FloatArray((a.durationSec * rate).roundToInt())
        pulseFrames.forEach { source[it] = 0.6f }
        // 同一组源采样分置左右声道，便于在混音缓冲中分别找到两个峰。
        fun window(start: Double, duration: Double, channel: Int): AudioDecoder.Pcm {
            val from = (start * rate).roundToInt()
            val frames = (duration * rate).roundToInt()
            val samples = FloatArray(2 * frames)
            for (i in 0 until frames) samples[2 * i + channel] = source[from + i]
            return AudioDecoder.Pcm(samples, rate, 2)
        }
        val mix = preview.render(
            window(preview.aDecodeStartSec, preview.aDecodeDurationSec, 0),
            window(preview.bDecodeStartSec, preview.bDecodeDurationSec, 1)
        )
        for (pair in alignment.pairs) {
            val frame = (checkNotNull(pair.bSec) * rate).roundToInt()
            val search = (frame - rate / 50)..(frame + rate / 50)
            val aPeak = search.maxBy { abs(mix[2 * it].toInt()) }
            val bPeak = search.maxBy { abs(mix[2 * it + 1].toInt()) }
            check(abs(mix[2 * aPeak].toInt()) > 1000 && abs(mix[2 * bPeak + 1].toInt()) > 1000)
            check(abs(aPeak - bPeak) * 1000.0 / rate < 10.0)
        }
    }

    @Test
    fun retriesTheWholeWindowWhenTheUncachedPrefixIsShort() {
        fun pcm(from: Int, frames: Int) = AudioDecoder.Pcm(FloatArray(frames * 2) { (from + it / 2).toFloat() }, rate, 2)
        val cache = PreviewPcm(PreviewPcm.frame(0.5), pcm(rate / 2, rate))
        val reads = mutableListOf<Pair<Double, Double>>()
        val samples = cache.read(0.0, 1.0) { from, duration ->
            reads.add(from to duration)
            pcm(0, if (duration == 0.5) 4 * rate / 10 else rate)
        }
        check(reads == listOf(0.0 to 0.5, 0.0 to 1.0))
        check(samples.samples.contentEquals(pcm(0, rate).samples))
    }

    @Test
    fun endsAtTheLastAvailableBFrameWithoutZeroPadding() {
        val a = mono(FloatArray(rate * 2) { 0.2f })
        val b = mono(FloatArray(rate / 2) { 0.4f })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.1, 0.8, 1.0, MixCurve.LINEAR, null, 0.2)
        check(mix.size == 2 * (rate / 10 + b.frames))
        check(RenderIntegrity.scan(mix, minimumGapSec = 0.005).gaps.isEmpty())
        check(abs(mix.last() / 32767.0 - 0.4) < 0.001)
    }

    @Test
    fun rejectsABufferStartingAfterThePlannedBSourceTime() {
        val a = mono(FloatArray(rate) { 0.2f })
        val b = mono(FloatArray(rate) { 0.4f })
        val error = runCatching {
            Mixer.render(a, 0.0, b, 0.46, 0.0, 0.5, 1.0, MixCurve.LINEAR, null, 0.0, bPcmStartSec = 0.56)
        }.exceptionOrNull()
        check(error is IllegalArgumentException && error.message == "B 的解码窗口不含计划起点")
    }

    @Test
    fun reusesTheDecodedVocalWindowAndReadsOnlyMissingFrames() {
        fun pcm(from: Int, count: Int) = AudioDecoder.Pcm(FloatArray(count * 2) { i ->
            ((from + i / 2) * if (i % 2 == 0) 1 else -1).toFloat()
        }, rate, 2)
        val cache = PreviewPcm(100, pcm(100, 200))
        val reads = ArrayList<Pair<Int, Int>>()
        fun decode(from: Double, duration: Double): AudioDecoder.Pcm {
            val first = (from * rate).roundToInt()
            val count = (duration * rate).roundToInt()
            reads.add(first to count)
            return pcm(first, count)
        }
        val contained = cache.read(120.0 / rate, 50.0 / rate, ::decode)
        check(reads.isEmpty() && contained.samples.contentEquals(pcm(120, 50).samples))
        val spanning = cache.read(80.0 / rate, 250.0 / rate, ::decode)
        check(reads == listOf(80 to 20, 300 to 30))
        check(spanning.samples.contentEquals(pcm(80, 250).samples))
    }

    @Test
    fun mixesTheFirstIntroSamplesDuringTheFade() {
        val a = mono(FloatArray(rate))
        val b = mono(FloatArray(rate) { if (it < rate / 5) 0.4f else 0.1f })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.1, 0.4, 1.0, MixCurve.LINEAR, null, 0.1)
        check(mix[rate / 20 * 2] == 0.toShort())
        check(abs(mix[rate / 5 * 2] - (32767 * 0.1)) < 2)
        check(abs(mix[rate / 2 * 2] - (32767 * 0.1)) < 2)
    }

    @Test
    fun readsFromThePlannedSourceTimeWithinADecodeWindow() {
        val a = mono(FloatArray(rate))
        val b = mono(FloatArray(rate) { if (it < rate / 4) 0.0f else 0.3f })
        val mix = Mixer.render(
            a, 0.0, b, 2.25, 0.0, 0.4, 1.0, MixCurve.LINEAR, null, 0.1,
            bPcmStartSec = 2.0
        )
        check(abs(mix[rate / 10 * 2] - (32767 * 0.075)) < 2)
    }

    @Test
    fun preservesAPitchAtBothTempoLimits() {
        val a = mono(FloatArray(rate * 2) { i -> (0.5 * sin(2.0 * PI * 440 * i / rate)).toFloat() })
        val b = mono(FloatArray(rate))
        for (ratio in listOf(0.92, 1.08)) {
            val mix = Mixer.render(
                a, 0.0, b, 0.0, 0.0, 1.0, ratio, MixCurve.EQUAL_POWER, null, 0.0,
                stretchTarget = StretchTarget.A_ONLY
            )
            val cycles = (rate / 4 + 1 until rate * 3 / 4).count { i ->
                mix[i * 2 - 2] <= 0 && mix[i * 2] > 0
            }
            check(abs(cycles * 2.0 - 440) < 4) { "速度 $ratio，主频约 ${cycles * 2} Hz" }
        }
    }

    @Test
    fun keepsBAtOriginalSpeedAndUsesAAlignmentOffset() {
        val a = mono(FloatArray(rate * 2) { if (it < rate / 4) 0.0f else 0.3f })
        val b = mono(FloatArray(rate) { i -> (0.5 * sin(2.0 * PI * 440 * i / rate)).toFloat() })
        val aligned = Mixer.render(a, 0.25, b, 0.0, 0.0, 0.5, 1.0, MixCurve.LINEAR, null, 0.5, alignOffsetSec = -0.125)
        check(aligned[0] == 0.toShort())
        val ratio = 128.0 / 120.0
        val mix = Mixer.render(
            a, 0.25, b, 0.0, 0.0, 0.5, ratio, MixCurve.LINEAR, null, 0.5,
            stretchTarget = StretchTarget.A_ONLY, alignOffsetSec = -0.125
        )
        for (frame in rate / 2 until rate) {
            check(mix[frame * 2] == (b.samples[frame] * 32767).toInt().toShort())
        }
    }

    @Test
    fun cutsDirectlyWhenTheVocalMarginLeavesNoFade() {
        val a = mono(FloatArray(rate) { 0.25f })
        val b = mono(FloatArray(rate) { 0.5f })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.1, 0.0, 1.0, MixCurve.LINEAR, null, 0.1)
        check(mix[0] == (0.25f * 32767).toInt().toShort())
        check(mix[rate / 10 * 2] == (0.5f * 32767).toInt().toShort())
    }

    @Test
    fun previewMixesBothSourcesAtThePlannedTimeAfterStretchingA() {
        val plan = MixPlan(
            transitionStartSec = 8.0, bSourceStartSec = 6.0, transitionBars = 2,
            transitionDurationSec = 4.0, tempoRatio = 1.08, bassHandoffAt = null,
            curve = MixCurve.LINEAR, reason = "", stretchTarget = StretchTarget.A_ONLY,
            alignOffsetSec = -0.3
        )
        val preview = Mixer.Preview(plan, 12.0)
        val a = AudioDecoder.Pcm(FloatArray((preview.aDecodeDurationSec * rate).toInt() * 2) { i ->
            val time = preview.aDecodeStartSec + (i / 2).toDouble() / rate
            if (i % 2 == 0 && time >= plan.transitionStartSec) (0.4 * sin(2 * PI * 440 * time)).toFloat() else 0f
        }, rate, 2)
        val b = AudioDecoder.Pcm(FloatArray((preview.bDecodeDurationSec * rate).toInt() * 2) { i ->
            if (i % 2 == 1) (0.4 * sin(2 * PI * 660 * (i / 2).toDouble() / rate)).toFloat() else 0f
        }, rate, 2)
        val mix = preview.render(a, b, null)
        check(mix.size == 7 * rate * 2)
        fun rms(channel: Int, from: Double, to: Double): Double {
            val frames = (from * rate).toInt() until (to * rate).toInt()
            return sqrt(frames.map { frame ->
                val sample = mix[frame * 2 + channel] / 32767.0
                sample * sample
            }.average())
        }
        check(rms(0, 1.7, 1.9) < 0.0056 && rms(1, 1.7, 1.9) == 0.0)
        check(rms(0, 2.1, 2.2) > 0.15 && rms(1, 2.1, 2.2) > 0.0056)
        // 两首歌分置左右声道，独立验证两路音频在淡化中点同时可听。
        val aMid = rms(0, 3.9, 4.1)
        val bMid = rms(1, 3.9, 4.1)
        check(aMid in 0.13..0.15 && bMid in 0.13..0.15) { "A RMS=$aMid, B RMS=$bMid" }
        check(rms(0, 6.1, 6.2) == 0.0 && rms(1, 6.1, 6.2) > 0.25)
    }

    @Test
    fun alignsTheFirstDownbeatsInTheRenderedPreviewAtPointNineTwoSpeed() {
        val speed = 0.92
        val aDownbeats = FloatArray(10) { it * 2f }
        val bDownbeats = FloatArray(5) { (0.875 + it * 2.0 / speed).toFloat() }
        val a = MixPlanner.Track(120.0, floatArrayOf(), aDownbeats, emptyList(), null, 19.0)
        val b = MixPlanner.Track(110.4, floatArrayOf(), bDownbeats, emptyList(), null, 10.0, firstAudibleSec = 0.25)
        val plan = MixPlanner.plan(a, b)
        check(abs(plan.tempoRatio - speed) < 1e-9 && "A 与 B 的重拍对齐" in plan.reason) { plan }
        check(abs(plan.alignOffsetSec + 0.625 * speed) < 1e-9) { plan }
        val preview = Mixer.Preview(plan, b.durationSec)
        val alignment = preview.downbeatAlignment(aDownbeats, bDownbeats)
        check(abs(checkNotNull(alignment.pairs.first().deltaMs)) < 10.0) { alignment.statusLine() }
        check(abs(checkNotNull(alignment.pairs.first().bSec) - 2.625) < 1e-9) { alignment.statusLine() }

        fun pulses(downbeats: FloatArray, start: Double, duration: Double, channel: Int): AudioDecoder.Pcm {
            val samples = FloatArray((duration * rate).roundToInt() * 2)
            for (time in downbeats) {
                val index = 2 * ((time - start) * rate).roundToInt() + channel
                if (index in samples.indices) samples[index] = 0.65f
            }
            return AudioDecoder.Pcm(samples, rate, 2)
        }
        val pcmA = pulses(aDownbeats, preview.aDecodeStartSec, preview.aDecodeDurationSec, 0)
        val pcmB = pulses(bDownbeats, preview.bDecodeStartSec, preview.bDecodeDurationSec, 1)
        val mix = preview.render(pcmA, pcmB, bassHandoffAt = null)
        val expected = (2.625 * rate).roundToInt()
        val search = (expected - rate / 20)..(expected + rate / 20)
        val aPeak = search.maxBy { abs(mix[2 * it].toInt()) }
        val bPeak = search.maxBy { abs(mix[2 * it + 1].toInt()) }
        check(abs(mix[2 * aPeak].toInt()) > 1000 && abs(mix[2 * bPeak + 1].toInt()) > 1000)
        val renderedDeltaMs = (aPeak - bPeak) * 1000.0 / rate
        check(abs(renderedDeltaMs) < 10.0) { "渲染后的重拍偏差 $renderedDeltaMs ms" }
        println("${alignment.statusLine()} renderedDelta=${renderedDeltaMs}ms")
    }

    @Test
    fun keepsCoherent60HzWithinHalfADecibelThroughoutTheFade() {
        val amplitude = 0.35
        val pcm = mono(FloatArray(2 * rate) { i -> (amplitude * sin(2 * PI * 60 * i / rate)).toFloat() })
        val mix = Mixer.render(pcm, 0.0, pcm, 0.0, 0.5, 1.0, 1.0, MixCurve.EQUAL_POWER, 0.5, 0.0)
        val gains = (0 until 10).map { i ->
            val start = 0.5 + i / 10.0
            db(rms(mix, start, start + 0.1) / (amplitude / sqrt(2.0)))
        }
        check(gains.max() - gains.min() < 0.5 && gains.all { abs(it) < 0.5 }) { gains }
    }

    @Test
    fun rampsBassLinearlyAroundTheHandoff() {
        val a = mono(FloatArray(2 * rate) { 0.2f })
        val b = mono(FloatArray(2 * rate) { 0.4f })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.5, 1.0, 1.0, MixCurve.EQUAL_POWER, 0.5, 0.0)
        val frame = ((0.5 + 0.4375) * rate).roundToInt()
        check(abs(mix[frame * 2] / 32767.0 - 0.25) < 0.001)
    }

    @Test
    fun requiresTheBassCrossoverEvenWhenTheOptionalSettingIsOff() {
        val a = mono(FloatArray(2 * rate) { 0.2f })
        val b = mono(FloatArray(2 * rate) { 0.4f })
        val mix = Mixer.render(
            a, 0.0, b, 0.0, 0.5, 1.0, 1.0, MixCurve.LINEAR, null, 0.0,
            splitBass = false, harmonicOverlap = HarmonicOverlap.BASS_HANDOFF
        )
        check(abs(mix[2 * (0.75 * rate).roundToInt()] / 32767.0 - 0.2) < 0.001)
        check(abs(mix[2 * (1.25 * rate).roundToInt()] / 32767.0 - 0.4) < 0.001)
    }

    @Test
    fun filteredPreviewOverlapsOnlyHighFrequenciesAndPreservesTheEndpoints() {
        val plan = MixPlan(
            transitionStartSec = 2.0, transitionBars = 2, transitionDurationSec = 2.0,
            tempoRatio = 1.0, bassHandoffAt = null, curve = MixCurve.LINEAR, reason = "",
            harmonicOverlap = HarmonicOverlap.FILTERED
        )
        val preview = Mixer.Preview(plan, 3.0)
        val frequenciesA = listOf(75, 750, 6000)
        val frequenciesB = listOf(125, 1000, 7000)
        fun tones(seconds: Double, channel: Int, frequencies: List<Int>): AudioDecoder.Pcm {
            val samples = FloatArray((seconds * rate).roundToInt() * 2)
            for (frame in 0 until samples.size / 2) {
                samples[2 * frame + channel] = (0.16 * frequencies.sumOf { sin(2 * PI * it * frame / rate) }).toFloat()
            }
            return AudioDecoder.Pcm(samples, rate, 2)
        }
        val a = tones(preview.aDecodeDurationSec, 0, frequenciesA)
        val b = tones(preview.bDecodeDurationSec, 1, frequenciesB)
        val mix = preview.render(a, b, bassHandoffAt = null)
        val fadeStartSample = 2 * rate * 2
        val fadeEndSample = 4 * rate * 2
        check(mix.size == 5 * rate * 2)

        for (sample in 0 until fadeStartSample + 2) {
            check(mix[sample] == (a.samples[sample] * 32767f).toInt().toShort())
        }
        for (sample in fadeEndSample until mix.size) {
            check(mix[sample] == (b.samples[sample - fadeStartSample] * 32767f).toInt().toShort())
        }

        fun amplitude(channel: Int, hz: Int, center: Double): Double {
            val first = ((center - 0.02) * rate).roundToInt()
            val end = ((center + 0.02) * rate).roundToInt()
            var real = 0.0
            var imaginary = 0.0
            for (frame in first until end) {
                val phase = 2 * PI * hz * frame / rate
                val sample = mix[2 * frame + channel] / 32767.0
                real += sample * cos(phase)
                imaginary += sample * sin(phase)
            }
            return 2 * sqrt(real * real + imaginary * imaginary) / (end - first)
        }

        for (hz in frequenciesA.take(2)) {
            check(amplitude(0, hz, 2.5) > 0.12)
            check(amplitude(0, hz, 3.0) < 0.015)
            check(amplitude(0, hz, 3.5) < 0.005)
        }
        for (hz in frequenciesB.take(2)) {
            check(amplitude(1, hz, 2.5) < 0.005)
            check(amplitude(1, hz, 3.0) < 0.015)
            check(amplitude(1, hz, 3.5) > 0.12)
        }
        check(amplitude(0, frequenciesA.last(), 3.0) > 0.09)
        check(amplitude(1, frequenciesB.last(), 3.0) > 0.09)
    }

    @Test
    fun filteredTransferSmoothsTheHandoffAtEitherFadeEndpoint() {
        val a = mono(FloatArray(rate) { 0.3f })
        val b = mono(FloatArray(rate) { -0.3f })
        for (handoff in listOf(0.0, 1.0)) {
            val mix = Mixer.render(
                a, 0.0, b, 0.0, 0.1, 0.4, 1.0, MixCurve.EQUAL_POWER, handoff, 0.1,
                harmonicOverlap = HarmonicOverlap.FILTERED
            )
            val largestStep = (1 until mix.size / 2).maxOf { frame -> abs(mix[2 * frame] - mix[2 * frame - 2]) }
            check(largestStep < 12) { "handoff=$handoff, sample step=$largestStep" }
        }
    }

    @Test
    fun keepsUncorrelated1kHzPairAtConstantPowerInTheMiddle() {
        val amplitude = 0.35
        // 同频的正弦与余弦在整周期内正交，避免相干叠加抬高中点电平。
        val a = mono(FloatArray(2 * rate) { i -> (amplitude * sin(2 * PI * 1000 * i / rate)).toFloat() })
        val b = mono(FloatArray(2 * rate) { i -> (amplitude * cos(2 * PI * 1000 * i / rate)).toFloat() })
        val mix = Mixer.render(a, 0.0, b, 0.0, 0.5, 1.0, 1.0, MixCurve.LINEAR, 0.5, 0.0)
        val middleDb = db(rms(mix, 0.95, 1.05) / (amplitude / sqrt(2.0)))
        check(abs(middleDb) < 0.2) { "中点增益 $middleDb dB" }
    }

    @Test
    fun lr4HasTheExpectedResponseAtBothSampleRates() {
        for (sampleRate in listOf(44100, 48000)) {
            val (low30, high30) = crossoverGains(sampleRate, 30.0)
            check(abs(low30) < 0.1 && high30 < -40.0) { "${sampleRate} Hz 下 30 Hz 的增益：$low30 / $high30 dB" }
            val (low120, high120) = crossoverGains(sampleRate, 120.0)
            check(abs(low120 + 6.02) < 0.05 && abs(high120 + 6.02) < 0.05) { "$low120 / $high120 dB" }
            val (low1000, high1000) = crossoverGains(sampleRate, 1000.0)
            check(low1000 < -40.0 && abs(high1000) < 0.1) { "${sampleRate} Hz 下 1 kHz 的增益：$low1000 / $high1000 dB" }
        }
    }

    @Test
    fun previewBridgeSwapsBassInOneSampleAndFadesHighsOnlyNearIt() {
        val plan = MixPlan(
            transitionStartSec = 2.0, transitionBars = 2, transitionDurationSec = 4.0,
            tempoRatio = 1.0, bassHandoffAt = 0.375, curve = MixCurve.LINEAR, reason = "",
            transitionMode = TransitionMode.BRIDGE
        )
        val preview = Mixer.Preview(plan, 5.0)
        val a = AudioDecoder.Pcm(FloatArray((preview.aDecodeDurationSec * rate).toInt() * 2) { i ->
            if (i % 2 == 0) 0.2f else (0.3 * sin(2 * PI * 1000 * (i / 2) / rate)).toFloat()
        }, rate, 2)
        val b = AudioDecoder.Pcm(FloatArray((preview.bDecodeDurationSec * rate).toInt() * 2) { i ->
            if (i % 2 == 0) 0.4f else 0f
        }, rate, 2)
        val mix = preview.render(a, b)
        val cut = (3.5 * rate).roundToInt()
        check(abs(mix[(cut - 1) * 2] / 32767.0 - 0.2) < 0.001)
        check(abs(mix[cut * 2] / 32767.0 - 0.4) < 0.001)
        check(rms(mix, 3.19, 3.29, channel = 1) in 0.20..0.22)
        check(rms(mix, 3.46, 3.54, channel = 1) in 0.14..0.16)
        check(rms(mix, 3.71, 3.81, channel = 1) < 0.001)
    }

    @Test
    fun matchesTheIntegratedLufsOfBothTracksInTheRenderedPreview() {
        val frames = rate * 12
        fun tone(hz: Int, amplitude: Double) = AudioDecoder.Pcm(FloatArray(2 * frames) { i ->
            (amplitude * sin(2 * PI * hz * (i / 2) / rate)).toFloat()
        }, rate, 2)
        val a = tone(1000, 0.2)
        val b = tone(2500, 0.05)
        fun track(pcm: AudioDecoder.Pcm) = MixPlanner.Track(
            120.0, floatArrayOf(), floatArrayOf(), emptyList(), null, pcm.seconds(),
            loudness = MixFeatures.loudness(pcm.samples, pcm.channels, rate)
        )
        val plan = MixPlanner.plan(track(a), track(b))
        val preview = Mixer.Preview(plan, b.seconds())
        val mix = preview.render(a, b, bassHandoffAt = null)
        fun measure(from: Double, to: Double): Double {
            val first = (from * rate).roundToInt() * 2
            val samples = FloatArray(((to - from) * rate).roundToInt() * 2) { mix[first + it] / 32767f }
            return MixFeatures.loudness(samples, 2, rate).integratedLufs
        }
        val end = mix.size.toDouble() / (2 * rate)
        val difference = measure(0.1, 0.9) - measure(end - 0.9, end - 0.1)
        check(plan.bGainDb > 8.0 && abs(difference) < 0.5) { "输出响度差 $difference LU，$plan" }
    }

    @Test
    fun limiterStartsBeforeAnOvershootAndPreservesTheLastFrame() {
        val frames = rate / 2
        val peak = rate / 8
        val pcm = AudioDecoder.Pcm(FloatArray(2 * frames) { i ->
            when (i) {
                2 * peak + 1 -> 1.5f
                2 * frames - 1 -> -1.5f
                else -> 0.25f
            }
        }, rate, 2)
        val mix = renderSolo(pcm)
        check(mix.size == pcm.samples.size)
        check(mix.maxOf { abs(it.toInt()) } / 32767.0 <= 0.891)
        check(mix[2 * peak + 1] / 32767.0 in 0.890..0.891 && mix.last() / 32767.0 in -0.891..-0.890)
        fun leftGain(frame: Int): Double = mix[2 * frame] / (32767.0 * 0.25)
        val ahead = (0.005 * rate).roundToInt()
        check(abs(leftGain(peak - ahead - 1) - 1.0) < 0.001)
        check(leftGain(peak - ahead / 2) in 0.75..0.85)
        check(leftGain(peak) in 0.59..0.60)
        check(leftGain(peak + ahead) < leftGain(peak + rate / 10) && leftGain(peak + rate / 10) < 0.9)
    }

    @Test
    fun limiterLeavesMinusSixDbfsSineAtUnityAndSoftensTheKnee() {
        val amplitude = amplitudeGain(-6.0)
        val pcm = mono(FloatArray(rate) { (amplitude * sin(2 * PI * 1000 * it / rate)).toFloat() })
        val mix = renderSolo(pcm)
        for (frame in pcm.samples.indices) {
            check(mix[2 * frame] == (pcm.samples[frame] * 32767f).toInt().toShort())
        }
        val knee = renderSolo(mono(FloatArray(rate / 10) { 0.85f }))
        check(knee.last() / 32767.0 in 0.83..0.849)
    }

    @Test
    fun renderAppliesSlowLoudnessControlBeforePeakLimiting() {
        val pcm = mono(FloatArray(2 * rate) { frame ->
            val amplitude = if (frame in (2 * rate / 5) until (8 * rate / 5)) 0.2 else 0.1
            (amplitude * sin(2 * PI * 1000 * frame / rate)).toFloat()
        })
        val original = renderSolo(pcm)
        val monitored = renderSolo(pcm, -20.0)
        fun reduction(from: Double, to: Double): Double = db(rms(monitored, from, to) / rms(original, from, to))
        check(abs(reduction(0.7, 0.8)) < 0.01)
        check(reduction(0.8, 0.81) in -0.1..0.0)
        check(reduction(1.09, 1.11) in -2.0..-1.8)
        check(reduction(1.5, 1.6) in -3.0..-2.6)
    }

    private fun renderSolo(pcm: AudioDecoder.Pcm, referenceLufs: Double = Double.NEGATIVE_INFINITY): ShortArray =
        Mixer.render(
            pcm, 0.0, mono(floatArrayOf()), 0.0, pcm.seconds(), 0.0, 1.0, MixCurve.LINEAR, null, 0.0,
            preMixLufs = referenceLufs
        )

    private fun crossoverGains(sampleRate: Int, hz: Double): Pair<Double, Double> {
        val crossover = Lr4Crossover(sampleRate)
        var input = 0.0
        var low = 0.0
        var high = 0.0
        for (frame in 0 until sampleRate) {
            val value = sin(2 * PI * hz * frame / sampleRate)
            crossover.process(value)
            if (frame >= sampleRate / 2) {
                input += value * value
                low += crossover.low * crossover.low
                high += crossover.high * crossover.high
            }
        }
        return db(sqrt(low / input)) to db(sqrt(high / input))
    }

    private fun rms(mix: ShortArray, from: Double, to: Double, channel: Int = 0): Double {
        val first = (from * rate).roundToInt()
        val end = (to * rate).roundToInt()
        var energy = 0.0
        for (frame in first until end) {
            val sample = mix[frame * 2 + channel] / 32767.0
            energy += sample * sample
        }
        return sqrt(energy / (end - first))
    }

    private fun db(gain: Double): Double = 20.0 * log10(gain)

    private fun mono(samples: FloatArray): AudioDecoder.Pcm = AudioDecoder.Pcm(samples, rate, 1)
}
