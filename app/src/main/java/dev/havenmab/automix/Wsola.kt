package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * WSOLA time stretch (pitch preserving).
 *
 * Output frames are laid down every Hs; the input position for frame k is nominally k*Ha
 * with Ha = Hs/factor, then nudged within +/-SEARCH samples so that it best continues the
 * *natural* continuation of the previous frame (previous input position + Hs). That overlap
 * alignment is what keeps the timbre intact — plain OLA combs the spectrum.
 */
object Wsola {

    private const val FRAME = 1024
    private const val HS = FRAME / 2          // synthesis hop
    private const val SEARCH = 128            // +/- samples searched per frame
    private const val CORR_LEN = 512          // samples compared
    private const val CORR_STRIDE = 2

    private val win = FloatArray(FRAME) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (FRAME - 1))).toFloat()
    }

    fun stretch(pcm: AudioDecoder.Pcm, factor: Double): AudioDecoder.Pcm {
        if (abs(factor - 1.0) < 1e-3) return pcm
        val ch = pcm.channels
        val inFrames = pcm.frames
        val outFrames = (inFrames * factor).roundToInt().coerceAtLeast(FRAME * 2)
        val out = FloatArray(outFrames * ch)
        val wsum = FloatArray(outFrames)

        val ha = HS / factor                     // input advance per output frame

        // mid signal for the similarity test
        val mid = FloatArray(inFrames)
        for (i in 0 until inFrames) {
            var v = 0f
            for (c in 0 until ch) v += pcm.samples[i * ch + c]
            mid[i] = v / ch
        }

        var outPos = 0
        var k = 0
        var prevIn = 0
        var first = true

        while (outPos + FRAME <= outFrames) {
            val nominal = (k * ha).toInt().coerceIn(0, (inFrames - FRAME).coerceAtLeast(0))
            val chosen = if (first) nominal else {
                val natural = (prevIn + HS).coerceIn(0, (inFrames - FRAME).coerceAtLeast(0))
                val lo = (nominal - SEARCH).coerceAtLeast(0)
                val hi = (nominal + SEARCH).coerceAtMost((inFrames - FRAME).coerceAtLeast(0))
                var best = nominal.coerceIn(lo, hi)
                var bestScore = Float.NEGATIVE_INFINITY
                var p = lo
                while (p <= hi) {
                    var s = 0f
                    var e1 = 0f
                    var e2 = 0f
                    var i = 0
                    val overlap = minOf(CORR_LEN, inFrames - maxOf(natural, p))
                    while (i < overlap) {
                        val a = mid[natural + i]
                        val b = mid[p + i]
                        s += a * b; e1 += a * a; e2 += b * b
                        i += CORR_STRIDE
                    }
                    val score = if (e1 > 1e-9f && e2 > 1e-9f) s / kotlin.math.sqrt(e1 * e2) else s
                    if (score > bestScore) { bestScore = score; best = p }
                    p++
                }
                best
            }

            var i = 0
            while (i < FRAME) {
                val o = outPos + i
                val s = chosen + i
                if (o >= outFrames || s >= inFrames) break
                val w = win[i]
                for (c in 0 until ch) out[o * ch + c] += pcm.samples[s * ch + c] * w
                wsum[o] += w
                i++
            }

            prevIn = chosen
            outPos += HS
            k++
            first = false
        }

        for (i in 0 until outFrames) {
            val w = wsum[i]
            if (w > 1e-4f) for (c in 0 until ch) out[i * ch + c] /= w
        }
        return AudioDecoder.Pcm(out, pcm.sampleRate, ch)
    }
}
