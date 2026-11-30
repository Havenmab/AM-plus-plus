package dev.havenmab.automix

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** 离线渲染一段交叉淡化，可按规划位置交接两首歌的低频。 */
object Mixer {

    const val SR = 44100
    private const val BRIDGE_HIGH_FADE_SEC = 0.4

    internal class Preview(val plan: MixPlan, bDurationSec: Double) {
        private val speed = aSpeed(plan.tempoRatio, plan.stretchTarget, plan.transitionMode)
        private val leadInFrames = (minOf(2.0, plan.transitionStartSec / speed) * SR).toInt()
        private val leadIn = leadInFrames.toDouble() / SR
        private val aLeadStart = (plan.transitionStartSec - leadIn * speed).coerceAtLeast(0.0)
        private val fadeSec = plan.transitionDurationSec
        private val tailSec = (bDurationSec - plan.bSourceStartSec - fadeSec).coerceIn(0.0, 1.0)

        // A 用源时间取解码窗口，Mixer 只在映射到拉伸后的 PCM 时除以速率。
        val aDecodeStartSec = (aLeadStart - 0.15).coerceAtLeast(0.0)
        val aDecodeDurationSec = plan.transitionStartSec - aDecodeStartSec + fadeSec * speed + 0.15
        val bDecodeStartSec = plan.bSourceStartSec
        val bDecodeDurationSec = fadeSec + tailSec

        fun render(a: AudioDecoder.Pcm, b: AudioDecoder.Pcm, bassHandoffAt: Double? = plan.bassHandoffAt): ShortArray =
            Mixer.render(
                // 规划给出的起点已经对齐，试听直接使用该源时间。
                a, aLeadStart - aDecodeStartSec, b, bDecodeStartSec,
                leadIn, fadeSec, speed, plan.curve, bassHandoffAt ?: plan.bassHandoffAt, tailSec,
                bPcmStartSec = bDecodeStartSec, stretchTarget = plan.stretchTarget,
                transitionMode = plan.transitionMode, splitBass = bassHandoffAt != null,
                bGainDb = plan.bGainDb, preMixLufs = plan.preMixLufs
            )

        fun downbeatAlignment(aDownbeats: FloatArray, bDownbeats: FloatArray): DownbeatAlignment {
            // 两边都取过渡内最早实际播放的重拍，统一换算到试听第一帧后的时间。
            val aDown = firstDownbeat(aDownbeats, plan.transitionStartSec, fadeSec * speed)
            val bDown = firstDownbeat(bDownbeats, bDecodeStartSec, fadeSec)
            return DownbeatAlignment(aDown?.let { (it - aLeadStart) / speed }, bDown?.let { leadIn + it - bDecodeStartSec })
        }

        private fun firstDownbeat(times: FloatArray, start: Double, duration: Double): Double? {
            var nearest = Double.POSITIVE_INFINITY
            for (time in times) {
                val seconds = time.toDouble()
                if (seconds >= start - 1e-9 && seconds < start + duration && seconds < nearest) nearest = seconds
            }
            return nearest.takeIf { it.isFinite() }
        }
    }

    internal data class DownbeatAlignment(val aDownSec: Double?, val bDownSec: Double?) {
        val deltaMs: Double? get() = if (aDownSec != null && bDownSec != null) (aDownSec - bDownSec) * 1000 else null

        fun statusLine(): String {
            fun seconds(value: Double?) = value?.let { String.format(Locale.ROOT, "%.3fs", it) } ?: "—"
            val delta = deltaMs?.let { String.format(Locale.ROOT, "%+.2fms", it) } ?: "—"
            return "align: aDown=${seconds(aDownSec)} bDown=${seconds(bDownSec)} delta=$delta"
        }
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
        alignOffsetSec: Double = 0.0,
        transitionMode: TransitionMode = if (stretchTarget == StretchTarget.A_ONLY) TransitionMode.STRETCH else TransitionMode.CROSSFADE,
        splitBass: Boolean = bassHandoffAt != null || transitionMode == TransitionMode.BRIDGE,
        bGainDb: Double = 0.0,
        preMixLufs: Double = Double.NEGATIVE_INFINITY
    ): ShortArray {
        val speed = aSpeed(tempoRatio, stretchTarget, transitionMode)
        val aAudio = Wsola.stretch(a, 1.0 / speed)
        val total = leadInSec + transSec + tailSec
        val outFrames = (total * SR).toInt()
        val out = ShortArray(outFrames * 2)
        var aPhase = (aStartSec + alignOffsetSec).coerceAtLeast(0.0) * SR / speed
        var bFrame = ((bSourceStartSec - bPcmStartSec) * SR).roundToInt()
        val leadInFrames = (leadInSec * SR).roundToInt()
        val fadeFrames = transSec * SR
        val bridge = transitionMode == TransitionMode.BRIDGE
        val handoffFrame = (bassHandoffAt ?: 0.5).coerceIn(0.0, 1.0) * fadeFrames
        val lowHalfWidth = minOf(fadeFrames / 8.0, handoffFrame, fadeFrames - handoffFrame)
        val lowStart = if (bridge) handoffFrame.roundToInt().toDouble() else handoffFrame - lowHalfWidth
        val lowEnd = if (bridge) lowStart else handoffFrame + lowHalfWidth
        // 桥接的中高频交叉以换手点为中心，最长 400 毫秒。
        val highWidth = if (bridge) minOf(BRIDGE_HIGH_FADE_SEC * SR, fadeFrames) else fadeFrames
        val highStart = if (bridge) (handoffFrame - highWidth / 2.0).coerceIn(0.0, fadeFrames - highWidth) else 0.0
        val highEnd = highStart + highWidth
        val equalPower = splitBass || bridge || curve == MixCurve.EQUAL_POWER
        val bands = if (splitBass) BandMixer() else null
        val bGain = amplitudeGain(bGainDb)
        val loudness = if (preMixLufs.isFinite()) LoudnessControl(SR, preMixLufs) else null
        val limiter = LookAheadLimiter(SR)
        var written = 0

        fun writeLimited(left: Double, right: Double) {
            if (limiter.push(left, right)) {
                out[written++] = pack(limiter.leftOut)
                out[written++] = pack(limiter.rightOut)
            }
        }

        for (i in 0 until outFrames) {
            val fadeFrame = i - leadInFrames
            val inTrans = fadeProgress(fadeFrame, highStart, highEnd)
            val gainA = if (equalPower) cos(inTrans * PI / 2) else 1.0 - inTrans
            val gainB = if (equalPower) sin(inTrans * PI / 2) else inTrans

            val aL = sample(aAudio, aPhase, 0)
            val aR = sample(aAudio, aPhase, 1)
            aPhase += 1.0

            var bL = 0.0
            var bR = 0.0
            if (fadeFrame >= 0) {
                if (bFrame in 0 until b.frames) {
                    val index = bFrame * b.channels
                    bL = b.samples[index] * bGain
                    bR = b.samples[index + minOf(1, b.channels - 1)] * bGain
                }
                bFrame++
            }

            val left: Double
            val right: Double
            if (bands != null) {
                val lowB = fadeProgress(fadeFrame, lowStart, lowEnd)
                left = bands.mix(0, aL, bL, lowB, gainA, gainB)
                right = bands.mix(1, aR, bR, lowB, gainA, gainB)
            } else {
                left = aL * gainA + bL * gainB
                right = aR * gainA + bR * gainB
            }
            val gain = loudness?.gain(left, right) ?: 1.0
            writeLimited(left * gain, right * gain)
        }
        // 取出前视缓冲中的末尾采样，保持原有的输出长度和拍点。
        repeat(limiter.lookAheadFrames) { writeLimited(0.0, 0.0) }
        return out
    }

    private class BandMixer {
        private val a = Array(2) { Lr4Crossover(SR) }
        private val b = Array(2) { Lr4Crossover(SR) }

        fun mix(channel: Int, aSample: Float, bSample: Double, lowB: Double, highA: Double, highB: Double): Double {
            val aBand = a[channel]
            val bBand = b[channel]
            aBand.process(aSample.toDouble())
            bBand.process(bSample)
            val low = aBand.low * (1.0 - lowB) + bBand.low * lowB
            val high = aBand.high * highA + bBand.high * highB
            return low + high
        }
    }

    private fun aSpeed(ratio: Double, target: StretchTarget, mode: TransitionMode): Double =
        if (target == StretchTarget.A_ONLY && mode == TransitionMode.STRETCH) ratio else 1.0

    private fun fadeProgress(frame: Int, start: Double, end: Double): Double = when {
        frame < start -> 0.0
        frame >= end -> 1.0
        else -> (frame - start) / (end - start)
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

    private fun pack(v: Double): Short {
        return (v.toFloat() * 32767f).toInt().toShort()
    }
}
