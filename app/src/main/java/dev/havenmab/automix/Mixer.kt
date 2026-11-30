package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Offline renderer for one transition: A tail fading out while B (optionally tempo-shifted)
 * fades in with an equal-power curve; optional low/high shelf swap for the bass handoff.
 */
object Mixer {

    const val SR = 44100

    fun render(
        a: AudioDecoder.Pcm,
        aStartSec: Double,
        b: AudioDecoder.Pcm,
        bStartSec: Double,
        leadInSec: Double,
        transSec: Double,
        ratio: Double,
        bassSwap: Boolean,
        tailSec: Double = 1.0
    ): ShortArray {
        val total = leadInSec + transSec + tailSec
        val outFrames = (total * SR).toInt()
        val out = ShortArray(outFrames * 2)
        var aPhase = aStartSec * SR
        var bPhase = bStartSec * SR
        var hpA = 0f; var hpPrevA = 0f; var hpCoefA = 0.995f
        var lpB = 0f; var lpCoefB = 0.02f

        for (i in 0 until outFrames) {
            val t = i.toDouble() / SR
            val inTrans = when {
                t < leadInSec -> 0.0
                t > leadInSec + transSec -> 1.0
                else -> (t - leadInSec) / transSec
            }
            val gainA = cos(inTrans * PI / 2).toFloat()
            val gainB = sin(inTrans * PI / 2).toFloat()

            val aL = sample(a, aPhase, 0) * gainA
            val aR = sample(a, aPhase, 1) * gainA
            aPhase += 1.0

            var bL = 0f; var bR = 0f
            if (t >= leadInSec) {
                bL = sample(b, bPhase, 0) * gainB
                bR = sample(b, bPhase, 1) * gainB
                bPhase += ratio
            }

            var l = aL; var r = aR
            if (bassSwap) {
                // A loses its low end as B comes in (one-pole highpass, cutoff rising).
                val cutA = 20.0 + 800.0 * inTrans
                hpCoefA = (1.0 - 2.0 * PI * cutA / SR).toFloat().coerceIn(0.5f, 0.999f)
                val yA = hpCoefA * (hpA + l - hpPrevA)
                hpPrevA = l; hpA = yA
                l = yA; r = hpCoefA * (hpA + r - hpPrevA); hpA = l
                // B opens up from a low-passed entry.
                val cutB = 200.0 + (22000.0 - 200.0) * inTrans
                lpCoefB = (1.0 - kotlin.math.exp(-2.0 * PI * cutB / SR)).toFloat()
                lpB += lpCoefB * (bL - lpB); val bLf = lpB
                lpB += lpCoefB * (bR - lpB); val bRf = lpB
                bL = bLf; bR = bRf
            }

            out[i * 2] = pack(l + bL)
            out[i * 2 + 1] = pack(r + bR)
        }
        return out
    }

    private fun sample(pcm: AudioDecoder.Pcm, pos: Double, ch: Int): Float {
        val frames = pcm.frames
        if (pos < 0 || pos >= frames - 1) return 0f
        val i0 = pos.toInt()
        val frac = (pos - i0).toFloat()
        val c = if (pcm.channels > ch) ch else 0
        val a = pcm.samples[i0 * pcm.channels + c]
        val b = pcm.samples[(i0 + 1) * pcm.channels + c]
        return a + (b - a) * frac
    }

    private fun pack(v: Float): Short {
        val x = tanh(v.toDouble() * 1.1).toFloat()
        return (x.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }
}
