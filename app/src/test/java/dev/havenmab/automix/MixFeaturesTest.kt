package dev.havenmab.automix

import org.junit.Test

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class MixFeaturesTest {
    private val RATE = MixFeatures.SAMPLE_RATE

    @Test
    fun windowFramesMatchTheWholeTrackOnTheAbsoluteTimeline() {
        val pcm = FloatArray(2 * (4 * RATE + 137)) { i ->
            val frame = i / 2
            tone(frame, if (frame < 2 * RATE) 110.0 else 550.0, 0.22) + tone(frame, 1300.0, 0.03 * (1 + i % 2))
        }
        val whole = MixFeatures.analyze(pcm, 2)
        for (range in listOf(MixFeatures.SampleWindow(0, 2 * RATE + 71), MixFeatures.SampleWindow(RATE + 137, pcm.size / 2))) {
            val actual = MixFeatures.analyzeWindow(pcm, 2, range)
            val expected = whole.frames.filter { it.timeSec >= range.startSec && it.timeSec < range.endSec }
            check(actual.frames.isNotEmpty() && actual.frames.size == expected.size)
            for ((a, b) in actual.frames.zip(expected)) {
                check(a.timeSec == b.timeSec)
                check(abs(a.rms - b.rms) < 1e-3 && abs(a.spectralFlux - b.spectralFlux) < 1e-3)
                check(abs(a.vocalScore - b.vocalScore) < 1e-3 && abs(a.bassRatio - b.bassRatio) < 1e-3)
            }
            check(actual.loudness.integratedLufs == whole.loudness.integratedLufs)
            check(actual.loudness.shortTerm == whole.loudness.shortTerm.filter {
                val center = (it.startSec + it.endSec) * 0.5
                center >= range.startSec && center < range.endSec
            })
            val bars = MixFeatures.aggregateBars(actual.frames, floatArrayOf(), floatArrayOf(2f, 4f),
                pcm.size / (2.0 * RATE), range.startSec, range.endSec)
            check(bars.first().startSec == range.startSec && bars.last().endSec == range.endSec)
            val rms = MixFeatures.rmsWindows(pcm, 2, range)
            check(rms.first().startSec == range.startSec && rms.last().endSec == range.endSec)
        }
        val longTrack = 180 * RATE
        check(MixFeatures.analysisWindow(longTrack, true) == MixFeatures.SampleWindow(120 * RATE, longTrack))
        check(MixFeatures.analysisWindow(longTrack, false) == MixFeatures.SampleWindow(0, 60 * RATE))
    }

    @Test
    fun hpssOnlyRunsForFramesWithoutModelScores() {
        val pcm = FloatArray(4 * RATE) { tone(it, 550.0, 0.24) }
        val range = MixFeatures.analysisWindow(pcm.size, false)
        var hpssCalls = 0
        fun analyze(chunks: List<VocalModel.Chunk>): MixFeatures.Analysis {
            hpssCalls = 0
            return MixFeatures.analyzeWindow(pcm, 1, range, chunks) { hpssCalls++ }
        }
        fun bars(analysis: MixFeatures.Analysis, chunks: List<VocalModel.Chunk> = emptyList()) =
            MixFeatures.aggregateBars(analysis.frames, floatArrayOf(), floatArrayOf(0f, 2f), 4.0, modelChunks = chunks)

        val complete = listOf(VocalModel.Chunk(0.0, 4.0, 0.0))
        val modeled = analyze(complete)
        check(hpssCalls == 0 && bars(modeled, complete).all { it.vocalScore == 0.0 })

        val fallback = analyze(emptyList())
        check(hpssCalls == fallback.frames.size && bars(fallback).all { it.vocalScore > 0.95 })

        val partial = listOf(VocalModel.Chunk(0.0, 3.0, 0.2))
        val mixed = analyze(partial)
        check(hpssCalls == mixed.frames.count { it.timeSec >= 3.0 })
        check(mixed.frames.zip(fallback.frames).all { (a, b) ->
            if (a.timeSec >= 3.0) abs(a.vocalScore - b.vocalScore) < 1e-3 else a.vocalScore == 0.0
        })
        val mixedBars = bars(mixed, partial)
        check(abs(mixedBars.first().vocalScore - 0.2) < 1e-9)
        check(mixedBars.last().vocalScore in 0.575..0.6) { mixedBars }
    }

    @Test
    fun combinesSixSecondScoresAcrossFourAndEightSecondBars() {
        fun bar(from: Double, to: Double) = MixFeatures.Bar(from, to, 0.2, 0.0, 0.4, 0.0)
        val chunks = listOf(VocalModel.Chunk(0.0, 6.0, 0.8), VocalModel.Chunk(6.0, 12.0, 0.2))
        val four = MixFeatures.withModelVocalScores(listOf(bar(0.0, 4.0), bar(4.0, 8.0)), chunks)
        check(abs(four[0].vocalScore - 0.8) < 1e-9 && abs(four[1].vocalScore - 0.5) < 1e-9)
        val eight = MixFeatures.withModelVocalScores(listOf(bar(0.0, 8.0), bar(8.0, 16.0), bar(16.0, 24.0)), chunks)
        check(abs(eight[0].vocalScore - 0.65) < 1e-9 && abs(eight[1].vocalScore - 0.30) < 1e-9)
        check(eight[2].vocalScore == 0.4)
    }

    @Test
    fun findsIntroBeforeAnyBeatAndKeepsQuietAudio() {
        val intro = FloatArray(RATE) { i -> tone(i, 220.0, 0.003) }
        check(MixFeatures.firstAudibleSec(intro) == 0.0)
        val silence = FloatArray(RATE / 2)
        val start = MixFeatures.firstAudibleSec(silence + intro)
        check(start in 0.49..0.50) { start }
        check(MixFeatures.firstAudibleSec(silence) == 0.0)
    }

    fun run() {
        val tests = listOf(::detectsVocalBars, ::groupsBeatPulses, ::estimatesMajorAndMinor, ::handlesSilence)
        tests.forEach { it() }
        println("MixFeaturesTest 通过 ${tests.size} 项")
    }

    @Test
    fun detectsVocalBars() {
        val random = Random(2026)
        val pcm = FloatArray(8 * RATE) { i ->
            when (i / (2 * RATE)) {
                0 -> 0f
                1 -> tone(i, 80.0, 0.25)
                2 -> tone(i, 550.0, 0.25) + tone(i, 1400.0, 0.1)
                else -> random.nextFloat() * 0.4f - 0.2f
            }
        }
        val analysis = MixFeatures.analyze(pcm)
        val beats = FloatArray(16) { it * 0.5f }
        val downbeats = floatArrayOf(4f, 0f, 6f, 2f, 2f, 8f, Float.NaN)
        val bars = MixFeatures.aggregateBars(analysis.frames, beats, downbeats, 8.0)
        check(bars.map { it.startSec } == listOf(0.0, 2.0, 4.0, 6.0))
        check(bars.map { it.vocalScore >= 0.55 } == listOf(false, false, true, false)) { "人声小节判断错误：$bars" }
        check(bars[1].bassRatio > 0.95 && bars[2].vocalScore > 0.95)
        check(bars[2].rms in 0.17..0.21 && bars[0].rms < 0.03) { bars }
    }

    @Test
    fun scoresTheSameToneByMidSideDominance() {
        val mono = FloatArray(RATE) { tone(it, 550.0, 0.3) }
        fun stereo(rightGain: Float): List<MixFeatures.Frame> {
            val pcm = FloatArray(2 * mono.size) { i -> mono[i / 2] * if (i % 2 == 0) 1f else rightGain }
            return MixFeatures.analyze(pcm, channels = 2).frames
        }
        check(MixFeatures.analyze(mono).frames.all { it.vocalScore > 0.95 })
        check(stereo(1f).all { it.vocalScore > 0.95 })
        check(stereo(0.5f).all { it.vocalScore in 0.79..0.81 })
        check(stereo(0f).all { it.vocalScore == 0.0 })
        check(stereo(-1f).all { it.vocalScore == 0.0 && it.rms > 0.2 })
    }

    @Test
    fun scoresCenteredBroadbandNoiseLow() {
        val random = Random(34)
        val pcm = FloatArray(2 * RATE) { random.nextFloat() * 0.6f - 0.3f }
        val frames = MixFeatures.analyze(pcm).frames
        check(frames.map { it.vocalScore }.average() < 0.35 && frames.all { it.vocalScore < 0.55 })
    }

    @Test
    fun hpssRejectsAShortMidbandAttackOverSustainedBass() {
        val pcm = FloatArray(2 * RATE) { i ->
            val attack = if (i in RATE until RATE + RATE / 100) {
                tone(i, 700.0, 0.4) + tone(i, 1400.0, 0.4) + tone(i, 2500.0, 0.4)
            } else 0f
            tone(i, 80.0, 0.05) + attack
        }
        val strongest = MixFeatures.analyze(pcm).frames.maxBy { it.rms }
        check(strongest.rms > 0.1 && strongest.vocalScore < 0.1) { strongest }
    }

    @Test
    fun groupsBeatPulses() {
        val pcm = FloatArray(6 * RATE) { i ->
            val withinBeat = i % (RATE / 2)
            if (withinBeat < 200) tone(withinBeat, 90.0, 0.8) else 0f
        }
        val frames = MixFeatures.analyze(pcm).frames
        val beats = FloatArray(12) { it * 0.5f }
        val bars = MixFeatures.aggregateBars(frames, beats, floatArrayOf(), 6.0)
        check(bars.map { it.endSec } == listOf(2.0, 4.0, 6.0))
        check(bars.all { it.vocalScore < 0.55 && it.spectralFlux > 0.0 })
        check(frames.any { it.spectralFlux == 0.0 } && frames.any { it.spectralFlux > 0.01 })
    }

    @Test
    fun estimatesMajorAndMinor() {
        val cMajor = FloatArray(2 * RATE) { i ->
            tone(i, 261.626, 0.32) + tone(i, 329.628, 0.14) + tone(i, 391.995, 0.24)
        }
        val aMinor = FloatArray(2 * RATE) { i ->
            tone(i, 220.0, 0.32) + tone(i, 261.626, 0.22) + tone(i, 329.628, 0.24)
        }
        check(MixFeatures.analyze(cMajor).key == MixFeatures.Key(0, true)) { "C 大调识别错误" }
        check(MixFeatures.analyze(aMinor).key == MixFeatures.Key(9, false)) { "A 小调识别错误" }
        val random = Random(17)
        val noise = FloatArray(RATE) { random.nextFloat() * 0.4f - 0.2f }
        check(MixFeatures.analyze(noise).key == null) { "宽带噪声没有稳定调性" }
    }

    @Test
    fun handlesSilence() {
        val pcm = FloatArray(RATE / 20)
        val analysis = MixFeatures.analyze(pcm)
        check(analysis.key == null && MixFeatures.analyze(floatArrayOf()).frames.isEmpty())
        check(analysis.frames.single() == MixFeatures.Frame(pcm.size / (2.0 * RATE), 0.0, 0.0, 0.0, 0.0))
        val bars = MixFeatures.aggregateBars(analysis.frames, floatArrayOf(), floatArrayOf(), 0.05)
        check(bars.single().endSec == 0.05 && bars.single().vocalScore == 0.0)
        check(MixFeatures.analyze(FloatArray(pcm.size * 2), channels = 2).frames.single().vocalScore == 0.0)
    }

    private fun tone(sample: Int, hz: Double, amplitude: Double): Float =
        (amplitude * sin(2.0 * PI * hz * sample / RATE)).toFloat()
}
