package dev.havenmab.automix

import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class VocalModelTest {
    @Test
    fun missingAssetLeavesHpssScoresUsableForPlanning() {
        val model = VocalModel.open { throw FileNotFoundException(VocalModel.ASSET_NAME) }
        assertNull(model)
        val rate = MixFeatures.SAMPLE_RATE
        val pcm = FloatArray(12 * rate) { i ->
            if (i >= 6 * rate) (0.25 * sin(2 * PI * 500 * i / rate)).toFloat() else 0f
        }
        val beats = FloatArray(24) { it * 0.5f }
        val downbeats = FloatArray(6) { it * 2.0f }
        val frames = MixFeatures.analyze(pcm).frames
        val bars = MixFeatures.aggregateBars(frames, beats, downbeats, 12.0)
        val withFallback = MixFeatures.withModelVocalScores(bars, null)
        assertEquals(bars, withFallback)
        assertTrue(withFallback[3].vocalScore > 0.55)
        val a = MixPlanner.Track(120.0, beats, downbeats, emptyList(), null, 12.0)
        val b = a.copy(bars = withFallback)
        val plan = MixPlanner.plan(a, b)
        assertEquals(6.0, checkNotNull(plan.vocalStartBSec), 1e-9)
        assertTrue(plan.transitionDurationSec > 0.0)
        assertTrue(plan.bSourceStartSec + plan.transitionDurationSec <= b.durationSec)
    }

    @Test
    fun transforms6144SamplesIntoStereoComplexPlanes() {
        val size = VocalStft.FFT_SIZE
        val frames = size * 2
        val bin = 77
        val time = 5
        val center = time * VocalStft.HOP
        val start = center - size / 2
        val samples = FloatArray(2 * frames) { i ->
            val phase = 2 * PI * bin * ((i / 2) - start) / size
            (if (i % 2 == 0) 0.25 * cos(phase) else 0.5 * sin(phase)).toFloat()
        }
        val plane = VocalStft.BINS * VocalStft.FRAMES
        val buffer = FloatBuffer.allocate(4 * plane)
        VocalStft().fill(samples, 0, frames, buffer)
        val index = bin * VocalStft.FRAMES + time
        assertEquals(size / 16.0, buffer.get(index).toDouble(), 0.001)
        assertEquals(0.0, buffer.get(plane + index).toDouble(), 0.001)
        assertEquals(0.0, buffer.get(2 * plane + index).toDouble(), 0.001)
        assertEquals(-size / 8.0, buffer.get(3 * plane + index).toDouble(), 0.001)
    }

    @Test
    fun uvrMdxScoresModulatedVoiceHigherThanPadAndDrums() {
        val modelPath = System.getenv("AUTOMIX_VOCAL_MODEL")
        assumeTrue("测试环境未配置 MDX 权重和桌面 ONNX Runtime", !modelPath.isNullOrBlank())
        val model = VocalModel.open { File(checkNotNull(modelPath)).inputStream() }
        assertNotNull("MDX 权重或测试环境的 ONNX Runtime 无法加载", model)
        val rate = VocalModel.SAMPLE_RATE
        val chunk = 6 * rate
        val samples = FloatArray(4 * chunk + 2)
        synthesizeVoice(samples, chunk, rate)
        synthesizeBacking(samples, chunk, rate)
        samples[samples.lastIndex] = 0.5f

        checkNotNull(model).use {
            val result = checkNotNull(it.analyze(AudioDecoder.Pcm(samples, rate, 2), startSec = 24.0))
            val (voice, backing) = result.chunks
            assertEquals(2, result.chunks.size)
            assertEquals(24.0, voice.startSec, 1e-9)
            assertEquals(30.0, voice.endSec, 1e-9)
            assertEquals(voice.endSec, backing.startSec, 1e-9)
            assertEquals(36.0, backing.endSec, 1e-9)
            println("MDX QDQ16 12 秒窗口推理 ${result.inferenceMs} ms，人声 ${voice.score}，伴奏 ${backing.score}")
            assertTrue("人声 ${voice.score}，伴奏 ${backing.score}", voice.score > backing.score + 0.15)
        }
    }

    private fun synthesizeVoice(samples: FloatArray, frames: Int, rate: Int) {
        var phase = 0.0
        for (frame in 0 until frames) {
            val seconds = frame.toDouble() / rate
            val syllable = seconds % 0.61
            val vowel = 0.5 + 0.5 * sin(2 * PI * 0.81 * seconds)
            val frequency = 195 + 23 * sin(2 * PI * 0.53 * seconds) + 5 * sin(2 * PI * 5.4 * seconds)
            phase += 2 * PI * frequency / rate
            val attack = (syllable / 0.035).coerceIn(0.0, 1.0)
            val decay = ((0.52 - syllable) / 0.16).coerceIn(0.0, 1.0)
            val envelope = attack * decay
            var sample = 0.0
            for (harmonic in 1..22) {
                val hz = frequency * harmonic
                val formants = 0.8 * resonance(hz, 370 + 360 * vowel, 125.0) +
                    0.7 * resonance(hz, 1910 - 850 * vowel, 180.0) +
                    0.6 * resonance(hz, 2570 + 270 * vowel, 280.0)
                sample += (0.2 + formants) * sin(phase * harmonic) / harmonic
            }
            samples[2 * frame] = (0.68 * sample * envelope).toFloat()
            samples[2 * frame + 1] = samples[2 * frame]
        }
    }

    private fun resonance(hz: Double, center: Double, width: Double): Double {
        val distance = (hz - center) / width
        return exp(-0.5 * distance * distance)
    }

    private fun synthesizeBacking(samples: FloatArray, frames: Int, rate: Int) {
        for (frame in 0 until frames) {
            val seconds = frame.toDouble() / rate
            val beat = seconds % 0.5
            val kick = 0.26 * exp(-35 * beat) * sin(2 * PI * (52 * beat + 0.9 * (1 - exp(-40 * beat))))
            val cymbal = 0.06 * exp(-45 * (seconds % 0.25)) * sin(2 * PI * 7253 * seconds)
            val index = 2 * (frame + frames)
            samples[index] = (kick + cymbal + 0.12 * sin(2 * PI * 261.63 * seconds) +
                0.10 * sin(2 * PI * 329.63 * seconds) + 0.08 * sin(2 * PI * 392.0 * seconds)).toFloat()
            samples[index + 1] = (kick - cymbal + 0.12 * sin(2 * PI * 262.0 * seconds + 0.8) +
                0.10 * sin(2 * PI * 330.03 * seconds + 1.2) + 0.08 * sin(2 * PI * 392.45 * seconds)).toFloat()
        }
    }
}
