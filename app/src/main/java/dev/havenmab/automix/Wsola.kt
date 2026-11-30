package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Granular overlap-add time stretch (pitch preserving).
 * Fixed 50% synthesis overlap with a Hann window, input hop = output hop * factor.
 * No similarity search: for the small ratios used here (+/-10%) this is more stable
 * than a mis-tuned WSOLA search, and cannot introduce pitch drift.
 */
object Wsola {

    private const val GRAIN = 2048
    private val win = FloatArray(GRAIN) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (GRAIN - 1))).toFloat()
    }

    fun stretch(pcm: AudioDecoder.Pcm, factor: Double): AudioDecoder.Pcm {
        if (abs(factor - 1.0) < 1e-3) return pcm
        val ch = pcm.channels
        val inFrames = pcm.frames
        val outFrames = (inFrames * factor).roundToInt()

        val out = FloatArray(outFrames * ch)
        val wsum = FloatArray(outFrames)

        val hopOut = GRAIN / 2
        // consume input faster when the output must be shorter (factor < 1)
        val hopIn = hopOut / factor

        var k = 0
        while (true) {
            val outPos = k * hopOut
            if (outPos >= outFrames) break
            val inPosD = k * hopIn
            val inPos = inPosD.toInt()
            if (inPos >= inFrames) break
            var i = 0
            while (i < GRAIN) {
                val o = outPos + i
                if (o >= outFrames) break
                val s = inPos + i
                if (s >= inFrames) break
                val w = win[i]
                for (c in 0 until ch) out[o * ch + c] += pcm.samples[s * ch + c] * w
                wsum[o] += w
                i++
            }
            k++
        }

        for (i in 0 until outFrames) {
            val w = wsum[i]
            if (w > 1e-4f) for (c in 0 until ch) out[i * ch + c] /= w
        }
        return AudioDecoder.Pcm(out, pcm.sampleRate, ch)
    }
}