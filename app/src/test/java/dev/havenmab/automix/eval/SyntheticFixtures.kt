package dev.havenmab.automix.eval

import dev.havenmab.automix.AudioDecoder
import dev.havenmab.automix.Mixer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

internal object SyntheticFixtures {
    const val RATE = Mixer.SR
    private const val CHANNELS = 2
    private const val SEED = 31991

    data class TimeSpan(val startSec: Double, val endSec: Double)
    data class ClickTrack(val pcm: AudioDecoder.Pcm, val beats: FloatArray, val downbeats: FloatArray)
    data class DrumFill(val pcm: AudioDecoder.Pcm, val attacks: IntArray)
    data class Segment(val name: String, val span: TimeSpan)
    data class Song(val pcm: AudioDecoder.Pcm, val segments: List<Segment>)

    fun clickTrack(bpm: Double, bars: Int): ClickTrack {
        require(bpm.isFinite() && bpm > 0 && bars > 0)
        val beatSec = 60.0 / bpm
        val frames = framesAt(bars * 4 * beatSec)
        val samples = FloatArray(frames * CHANNELS)
        val beats = FloatArray(bars * 4)
        for (beat in beats.indices) {
            val center = framesAt(beat * beatSec)
            beats[beat] = (center.toDouble() / RATE).toFloat()
            val amplitude = if (beat % 4 == 0) 0.72 else 0.26
            // 对称短脉冲的峰值在真值拍点上，持续低于一毫秒。
            val radius = framesAt(0.0004)
            for (offset in -radius..radius) {
                val frame = center + offset
                if (frame !in 0 until frames) continue
                val level = 0.5 + 0.5 * cos(PI * offset / radius)
                val sample = (amplitude * level * cos(2 * PI * 1800 * offset / RATE)).toFloat()
                samples[CHANNELS * frame] = sample
                samples[CHANNELS * frame + 1] = sample
            }
        }
        return ClickTrack(stereo(samples), beats, FloatArray(bars) { beats[4 * it] })
    }

    fun vocalish(seconds: Double): AudioDecoder.Pcm {
        var phase = 0.0
        return monoToStereo(seconds) { time ->
            val syllable = time % 0.61
            val envelope = (syllable / 0.035).coerceIn(0.0, 1.0) * ((0.52 - syllable) / 0.16).coerceIn(0.0, 1.0)
            val fundamental = 196.0 + 16 * sin(2 * PI * 0.53 * time) + 5 * sin(2 * PI * 5.4 * time)
            val vowel = 0.5 + 0.5 * sin(2 * PI * 0.81 * time)
            phase += 2 * PI * fundamental / RATE
            var sample = 0.0
            for (harmonic in 1..18) {
                val hz = fundamental * harmonic
                val formants = 0.8 * resonance(hz, 380 + 360 * vowel, 125.0) +
                    0.65 * resonance(hz, 1900 - 760 * vowel, 240.0)
                sample += (0.16 + formants) * sin(phase * harmonic) / harmonic
            }
            0.4 * envelope * sample
        }
    }

    fun padWithDrums(seconds: Double): AudioDecoder.Pcm {
        val noise = Random(SEED)
        return monoToStereo(seconds) { time ->
            val beat = time % 0.5
            val eighth = time % 0.25
            val kick = 0.22 * exp(-35 * beat) * sin(2 * PI * (52 * beat + 0.8 * (1 - exp(-40 * beat))))
            val hat = 0.045 * exp(-80 * eighth) * noise.nextDouble(-1.0, 1.0)
            val pad = 0.060 * sin(2 * PI * 130.81 * time) + 0.042 * sin(2 * PI * 164.81 * time) +
                0.035 * sin(2 * PI * 196.0 * time)
            kick + hat + pad
        }
    }

    fun closeDrumHits(): DrumFill {
        val noise = Random(1336)
        val kickHz = 45.0 + 35 * noise.nextDouble()
        val snareLevel = 0.2 + 0.7 * noise.nextDouble()
        val kickLevel = 0.04 + 0.7 * noise.nextDouble()
        val hatLevel = 0.02 + 0.5 * noise.nextDouble()
        val metallicHz = DoubleArray(5) { 2500 + 10000 * noise.nextDouble() }
        val metallicPhase = DoubleArray(5) { noise.nextDouble() * 2 * PI }
        val first = noise.nextInt(1500, 3000)
        val spacing = noise.nextInt(1120, 1700)
        val attacks = IntArray(3) { first + it * spacing }
        val snareHz = 500.0 + 7500 * noise.nextDouble()
        val frames = RATE / 5
        val samples = FloatArray(2 * frames)
        var lastNoise = 0.0
        var olderNoise = 0.0
        for (frame in 0 until frames) {
            val time = frame.toDouble() / RATE
            val sinceAttack = frame - attacks.minBy { abs(it - frame) }
            val elapsed = sinceAttack.toDouble() / RATE
            val envelope = if (sinceAttack >= 0) minOf(1.0, sinceAttack / 2.0) * exp(-90 * elapsed) else 0.0
            val fade = (frame / 200.0).coerceIn(0.0, 1.0) * ((frames - 1 - frame) / 200.0).coerceIn(0.0, 1.0)
            val hat = 0.45 * noise.nextDouble(-1.0, 1.0) + 0.7 * lastNoise - 0.35 * olderNoise
            olderNoise = lastNoise
            lastNoise = hat
            val snare = envelope * (snareLevel * sin(2 * PI * (snareHz * elapsed + 0.35 * (1 - exp(-140 * elapsed)))) +
                hatLevel * hat)
            val kick = envelope * kickLevel * sin(2 * PI * (kickHz * elapsed + 1.5 * (1 - exp(-40 * elapsed))))
            val metallic = metallicHz.indices.sumOf { sin(2 * PI * metallicHz[it] * time + metallicPhase[it]) } *
                0.57 / metallicHz.size
            val bed = 0.2 * sin(2 * PI * 220 * time)
            samples[2 * frame] = (fade * (bed + metallic + snare + kick)).toFloat()
            samples[2 * frame + 1] = (fade * (bed + metallic * 0.7 - snare * 0.8 - kick)).toFloat()
        }
        // 保留响亮的鼓点，把源信号的最大相邻差限定在检测阈值以内。
        val step = (2 until samples.size).maxOf { abs(samples[it] - samples[it - 2]) }
        val scale = minOf(0.499f / step, 0.88f / samples.maxOf { abs(it) })
        for (i in samples.indices) samples[i] *= scale
        return DrumFill(stereo(samples), attacks)
    }

    fun withSilentIntro(pcm: AudioDecoder.Pcm, seconds: Double): AudioDecoder.Pcm {
        val prefix = framesAt(seconds) * CHANNELS
        return stereo(pcm.samples.copyInto(FloatArray(prefix + pcm.samples.size), destinationOffset = prefix))
    }

    fun withSilentTail(pcm: AudioDecoder.Pcm, seconds: Double): AudioDecoder.Pcm =
        stereo(pcm.samples.copyOf(pcm.samples.size + framesAt(seconds) * CHANNELS))

    fun fadeOutTail(pcm: AudioDecoder.Pcm, seconds: Double): AudioDecoder.Pcm {
        val fadeFrames = minOf(framesAt(seconds), pcm.frames)
        val samples = pcm.samples.copyOf()
        val start = pcm.frames - fadeFrames
        for (frame in start until pcm.frames) {
            val gain = (pcm.frames - 1 - frame).toFloat() / maxOf(1, fadeFrames - 1)
            for (channel in 0 until CHANNELS) samples[CHANNELS * frame + channel] *= gain
        }
        return stereo(samples)
    }

    fun join(vararg pieces: Pair<String, AudioDecoder.Pcm>): Song {
        val samples = FloatArray(pieces.sumOf { it.second.samples.size })
        var offset = 0
        val segments = pieces.map { (name, pcm) ->
            val start = offset / CHANNELS
            pcm.samples.copyInto(samples, destinationOffset = offset)
            offset += pcm.samples.size
            Segment(name, TimeSpan(start.toDouble() / RATE, (offset / CHANNELS).toDouble() / RATE))
        }
        return Song(stereo(samples), segments)
    }

    fun tone(seconds: Double, hz: Double, amplitude: Double): AudioDecoder.Pcm =
        monoToStereo(seconds) { amplitude * sin(2 * PI * hz * it) }

    fun stereo(samples: FloatArray): AudioDecoder.Pcm = AudioDecoder.Pcm(samples, RATE, CHANNELS)

    fun framesAt(seconds: Double): Int = (seconds * RATE).roundToInt()

    private fun monoToStereo(seconds: Double, sample: (Double) -> Double): AudioDecoder.Pcm {
        val samples = FloatArray(framesAt(seconds) * CHANNELS)
        for (frame in 0 until samples.size / CHANNELS) {
            val value = sample(frame.toDouble() / RATE).toFloat()
            samples[CHANNELS * frame] = value
            samples[CHANNELS * frame + 1] = value
        }
        return stereo(samples)
    }

    private fun resonance(hz: Double, center: Double, width: Double): Double {
        val distance = (hz - center) / width
        return exp(-0.5 * distance * distance)
    }
}
