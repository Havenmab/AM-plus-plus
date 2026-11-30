package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/** 离线渲染一段交叉淡化，可按规划位置交接两首歌的低频。 */
object Mixer {

    const val SR = 44100

    internal class Preview(val plan: MixPlan, bDurationSec: Double) {
        private val speed = if (plan.stretchTarget == StretchTarget.A_ONLY) plan.tempoRatio else 1.0
        private val leadIn = minOf(2.0, plan.transitionStartSec / speed)
        private val aLeadStart = (plan.transitionStartSec - leadIn * speed).coerceAtLeast(0.0)
        private val fadeSec = plan.transitionDurationSec
        private val tailSec = (bDurationSec - plan.bSourceStartSec - fadeSec).coerceIn(0.0, 1.0)

        // A 用源时间取解码窗口，Mixer 只在映射到拉伸后的 PCM 时除以速率。
        val aDecodeStartSec = (aLeadStart - 0.15).coerceAtLeast(0.0)
        val aDecodeDurationSec = plan.transitionStartSec - aDecodeStartSec + fadeSec * speed + 0.15
        val bDecodeStartSec = plan.bSourceStartSec
        val bDecodeDurationSec = fadeSec + tailSec

        fun render(a: AudioDecoder.Pcm, b: AudioDecoder.Pcm, bassHandoffAt: Double?): ShortArray =
            Mixer.render(
                a, aLeadStart - aDecodeStartSec - plan.alignOffsetSec, b, bDecodeStartSec,
                leadIn, fadeSec, speed, plan.curve, bassHandoffAt, tailSec,
                bPcmStartSec = bDecodeStartSec, stretchTarget = plan.stretchTarget, alignOffsetSec = plan.alignOffsetSec
            )
    }

    /** aStartSec 是应用对齐偏移前、A 相对解码窗口的试听起点。 */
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
        bPcmStartSec: Double = 0.0,
        stretchTarget: StretchTarget = StretchTarget.NONE,
        alignOffsetSec: Double = 0.0
    ): ShortArray {
        val speed = if (stretchTarget == StretchTarget.A_ONLY) tempoRatio else 1.0
        val aAudio = Wsola.stretch(a, 1.0 / speed)
        val total = leadInSec + transSec + tailSec
        val outFrames = (total * SR).toInt()
        val out = ShortArray(outFrames * 2)
        var aPhase = (aStartSec + alignOffsetSec).coerceAtLeast(0.0) * SR / speed
        var bFrame = ((bSourceStartSec - bPcmStartSec) * SR).roundToInt()
        val leadInFrames = (leadInSec * SR).roundToInt()
        val fadeFrames = transSec * SR
        val lowPass = (1.0 - exp(-2.0 * PI * 200.0 / SR)).toFloat()
        val handoffStart = (bassHandoffAt?.minus(0.125) ?: 0.0).coerceAtLeast(0.0)
        val handoffEnd = (bassHandoffAt?.plus(0.125) ?: 1.0).coerceAtMost(1.0)
        var aLowL = 0f
        var aLowR = 0f
        var bLowL = 0f
        var bLowR = 0f

        for (i in 0 until outFrames) {
            val inTrans = when {
                i < leadInFrames -> 0.0
                fadeFrames == 0.0 -> 1.0
                else -> ((i - leadInFrames) / fadeFrames).coerceAtMost(1.0)
            }
            val gainA = if (curve == MixCurve.LINEAR) (1.0 - inTrans).toFloat() else cos(inTrans * PI / 2).toFloat()
            val gainB = if (curve == MixCurve.LINEAR) inTrans.toFloat() else sin(inTrans * PI / 2).toFloat()

            var aL = sample(aAudio, aPhase, 0)
            var aR = sample(aAudio, aPhase, 1)
            aPhase += 1.0

            var bL = 0f; var bR = 0f
            if (i >= leadInFrames && bFrame in 0 until b.frames) {
                val index = bFrame * b.channels
                bL = b.samples[index]
                bR = b.samples[index + minOf(1, b.channels - 1)]
                bFrame++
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
        if (pos < 0 || pos >= frames) return 0f
        val i0 = pos.toInt()
        val frac = (pos - i0).toFloat()
        val c = if (pcm.channels > ch) ch else 0
        val a = pcm.samples[i0 * pcm.channels + c]
        val b = pcm.samples[minOf(i0 + 1, frames - 1) * pcm.channels + c]
        return a + (b - a) * frac
    }

    private fun pack(v: Float): Short {
        // 直接限幅，避免在正常电平下改变音色。
        return (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }
}
