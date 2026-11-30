package dev.havenmab.automix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

class LoudnessTest {
    @Test
    fun calibratesThe400MsCurveAndIntegratedLoudness() {
        for (rate in listOf(22050, 44100, 48000)) {
            val tone = FloatArray(rate) { i -> (0.1 * sin(2 * PI * 1000 * i / rate)).toFloat() }
            val stereo = FloatArray(tone.size * 2) { tone[it / 2] }
            val quiet = MixFeatures.loudness(stereo, 2, rate)
            val doubled = MixFeatures.loudness(FloatArray(stereo.size) { 2 * stereo[it] }, 2, rate)
            assertEquals(-20.0, quiet.integratedLufs, 1.0)
            assertEquals(6.0206, doubled.integratedLufs - quiet.integratedLufs, 0.01)
            val mono = MixFeatures.loudness(tone, 1, rate)
            assertEquals(3.0103, quiet.integratedLufs - mono.integratedLufs, 0.01)
            assertEquals(7, quiet.shortTerm.size)
            assertEquals(0.4, quiet.shortTerm.first().endSec, 1e-9)
            assertEquals(0.1, quiet.shortTerm[1].startSec, 1e-9)
            assertTrue(quiet.shortTerm.all { it.lufs in -21.0..-19.0 })
        }
    }

    @Test
    fun appliesBothGatesInThePowerDomain() {
        val absolute = doubleArrayOf(Loudness.powerAt(-69.0), Loudness.powerAt(-71.0), 0.0)
        assertEquals(-69.0, Loudness.integrated(absolute), 1e-9)
        val relative = doubleArrayOf(Loudness.powerAt(-20.0), Loudness.powerAt(-38.0))
        assertEquals(-20.0, Loudness.integrated(relative), 1e-9)
        val passed = doubleArrayOf(Loudness.powerAt(-20.0), Loudness.powerAt(-24.0))
        assertEquals(Loudness.lufs(passed.average()), Loudness.integrated(passed), 1e-9)
    }

    @Test
    fun distinguishesKWeightedBassFromMidrangeAndHandlesSilence() {
        val rate = 48000
        fun measure(hz: Int): Double {
            val samples = FloatArray(rate) { i -> (0.1 * sin(2 * PI * hz * i / rate)).toFloat() }
            return MixFeatures.loudness(samples, sampleRate = rate).integratedLufs
        }
        assertTrue(measure(1000) - measure(30) > 8.0)
        assertTrue(measure(8000) - measure(1000) > 2.0)
        val silent = MixFeatures.loudness(FloatArray(rate), sampleRate = rate)
        assertEquals(Double.NEGATIVE_INFINITY, silent.integratedLufs, 0.0)
        assertTrue(silent.shortTerm.all { it.lufs == Double.NEGATIVE_INFINITY })
        assertTrue(MixFeatures.loudness(FloatArray(rate / 4), sampleRate = rate).shortTerm.isEmpty())
    }

    @Test
    fun easesSixDbBurstTowardThreeDbOfReductionAndRecovers() {
        val rate = 44100
        val reference = -20.0
        val amplitude = 0.1
        val control = LoudnessControl(rate, reference)
        val gains = DoubleArray(3 * rate) { frame ->
            val envelope = if (frame in (rate * 2 / 5) until (rate * 8 / 5)) 2.0 else 1.0
            val sample = amplitude * envelope * sin(2 * PI * 1000 * frame / rate)
            20 * log10(control.gain(sample, sample))
        }
        val firstCorrection = rate * 4 / 5
        assertEquals(0.0, gains[firstCorrection - 1], 1e-9)
        assertTrue(gains[firstCorrection] in -0.001..0.0)
        assertEquals(-1.896, gains[firstCorrection + rate * 3 / 10], 0.01)
        assertTrue(gains.min() in -3.0..-2.8)
        assertTrue(gains.last() > -0.2)
    }
}
