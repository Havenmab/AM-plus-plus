package dev.havenmab.automix

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * WSOLA time-stretch: changes duration without changing pitch.
 * Alignment is computed on the mid (mono) signal and applied to every channel,
 * so the stereo image stays coherent.
 */
object Wsola {

    private const val FRAME = 1024
    private const val HA = FRAME / 2          // analysis hop
    private const val SEARCH = 160            // +/- samples searched per frame
    private const val CORR = 320              // samples used for the similarity test

    private val hann = FloatArray(FRAME) { i ->
        (0.5 - 0.5 * cos(2.0 * Math.PI * i / (FRAME - 1))).toFloat()
    }

    fun stretch(pcm: AudioDecoder.Pcm, factor: Double): AudioDecoder.Pcm {
        if (abs(factor - 1.0) < 1e-3) return pcm
        val ch = pcm.channels
        val inFrames = pcm.frames
        val outFrames = (inFrames * factor).roundToInt().coerceAtLeast(FRAME * 2)
        val out = FloatArray(outFrames * ch)
        val wsum = FloatArray(outFrames)

        // mid signal for alignment
        val mid = FloatArray(inFrames)
        for (i in 0 until inFrames) {
            var v = 0f
            for (c in 0 until ch) v += pcm.samples[i * ch + c]
            mid[i] = v / ch
        }

        val hs = (HA * factor).roundToInt().coerceAtLeast(64)
        var outPos = 0
        var prevIn = 0                 // where the previous frame was taken from
        var first = true

        while (outPos + FRAME < outFrames) {
            val nominal = (outPos / factor).toInt()
            val best = if (first) {
                nominal.coerceIn(0, inFrames - FRAME - 1)
            } else {
                // search around nominal for the position that best continues the previous frame
                val natural = prevIn + HA
                val lo = (nominal - SEARCH).coerceAtLeast(0)
                val hi = (nominal + SEARCH).coerceAtMost(inFrames - FRAME - 1)
                var bestPos = nominal.coerceIn(lo, hi)
                var bestScore = Float.NEGATIVE_INFINITY
                var p = lo
                while (p <= hi) {
                    var s = 0f
                    val refStart = natural.coerceIn(0, inFrames - CORR - 1)
                    var k = 0
                    while (k < CORR) {
                        s += mid[refStart + k] * mid[p + k]
                        k += 16
                    }
                    if (s > bestScore) { bestScore = s; bestPos = p }
                    p += 8
                }
                bestPos
            }

            for (i in 0 until FRAME) {
                val w = hann[i]
                val src = best + i
                if (src >= inFrames) break
                val dst = outPos + i
                if (dst >= outFrames) break
                for (c in 0 until ch) out[dst * ch + c] += pcm.samples[src * ch + c] * w
                wsum[dst] += w
            }
            prevIn = best
            outPos += hs
            first = false
        }

        for (i in 0 until outFrames) {
            val w = wsum[i]
            if (w > 1e-4f) {
                for (c in 0 until ch) out[i * ch + c] /= w
            }
        }
        return AudioDecoder.Pcm(out, pcm.sampleRate, ch)
    }
}
