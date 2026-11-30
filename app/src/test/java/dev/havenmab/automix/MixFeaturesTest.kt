package dev.havenmab.automix

import org.junit.Test

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class MixFeaturesTest {
    private val RATE = MixFeatures.SAMPLE_RATE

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
        check(bars.map { it.hasVocals } == listOf(false, false, true, false)) { "人声小节判断错误：$bars" }
        check(bars[1].bassRatio > 0.95 && bars[2].vocalRatio > 0.95)
        check(bars[2].rms in 0.17..0.21 && bars[0].rms < 0.03) { bars }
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
        check(bars.all { !it.hasVocals && it.spectralFlux > 0.0 })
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
        check(bars.single().endSec == 0.05 && !bars.single().hasVocals)
    }

    private fun tone(sample: Int, hz: Double, amplitude: Double): Float =
        (amplitude * sin(2.0 * PI * hz * sample / RATE)).toFloat()
}
