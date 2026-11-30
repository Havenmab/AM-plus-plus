package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** 离线渲染一段交叉淡化，可按规划位置交接两首歌的低频。 */
object Mixer {

    const val SR = 44100

    /** bSourceStartSec 为歌曲时间，bPcmStartSec 为解码窗口第一帧对应的歌曲时间。 */
    fun render(
        a: AudioDecoder.Pcm,
        aStartSec: Double,
        b: AudioDecoder.Pcm,
        bSourceStartSec: Double,
        leadInSec: Double,
        transSec: Double,
        tempoRatio: Double,
        curve: MixCurve,
        bassHandoffAt: Double?,
        tailSec: Double = 1.0,
        bPcmStartSec: Double = 0.0
    ): ShortArray {
        val bAudio = Wsola.stretch(b, 1.0 / tempoRatio)
        val total = leadInSec + transSec + tailSec
        val outFrames = (total * SR).toInt()
        val out = ShortArray(outFrames * 2)
        var aPhase = aStartSec * SR
        var bPhase = (bSourceStartSec - bPcmStartSec) * SR / tempoRatio
        val lowPass = (1.0 - exp(-2.0 * PI * 200.0 / SR)).toFloat()
        val handoffStart = (bassHandoffAt?.minus(0.125) ?: 0.0).coerceAtLeast(0.0)
        val handoffEnd = (bassHandoffAt?.plus(0.125) ?: 1.0).coerceAtMost(1.0)
        var aLowL = 0f
        var aLowR = 0f
        var bLowL = 0f
        var bLowR = 0f

        for (i in 0 until outFrames) {
            val t = i.toDouble() / SR
            val inTrans = when {
                t < leadInSec -> 0.0
                t > leadInSec + transSec -> 1.0
                else -> (t - leadInSec) / transSec
            }
            val gainA = if (curve == MixCurve.LINEAR) (1.0 - inTrans).toFloat() else cos(inTrans * PI / 2).toFloat()
            val gainB = if (curve == MixCurve.LINEAR) inTrans.toFloat() else sin(inTrans * PI / 2).toFloat()

            var aL = sample(a, aPhase, 0)
            var aR = sample(a, aPhase, 1)
            aPhase += 1.0

            var bL = 0f; var bR = 0f
            if (t >= leadInSec) {
                bL = sample(bAudio, bPhase, 0)
                bR = sample(bAudio, bPhase, 1)
                bPhase += 1.0
            }

            if (bassHandoffAt != null) {
                // 交接点前后平滑移动低频增益，左右声道各自保留滤波状态。
                val x = ((inTrans - handoffStart) / (handoffEnd - handoffStart)).coerceIn(0.0, 1.0).toFloat()
                val handoff = x * x * (3f - 2f * x)
                aLowL += lowPass * (aL - aLowL)
                aLowR += lowPass * (aR - aLowR)
                bLowL += lowPass * (bL - bLowL)
                bLowR += lowPass * (bR - bLowR)
                aL -= handoff * aLowL
                aR -= handoff * aLowR
                bL -= (1f - handoff) * bLowL
                bR -= (1f - handoff) * bLowR
            }

            out[i * 2] = pack(aL * gainA + bL * gainB)
            out[i * 2 + 1] = pack(aR * gainA + bR * gainB)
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
        // 直接限幅，避免在正常电平下改变音色。
        return (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }
}
