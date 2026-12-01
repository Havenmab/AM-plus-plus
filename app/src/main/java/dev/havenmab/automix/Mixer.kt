package dev.havenmab.automix

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** 离线渲染交叉淡化、低频交接或滤波交接。 */
object Mixer {

    const val SR = 44100
    internal const val ALIGNMENT_DOWNBEATS = 3
    private const val BRIDGE_HIGH_FADE_SEC = 0.4
    private const val FILTER_RAMP_SEC = 0.2
    private const val FILTERED_OVERLAP_HZ = 3200.0

    internal class Preview(val plan: MixPlan, bDurationSec: Double) {
        private val speed = if (plan.transitionType.sequential) 1.0 else
            aSpeed(plan.tempoRatio, plan.stretchTarget, plan.transitionMode)
        private val leadInFrames = (minOf(
            if (plan.transitionType == TransitionType.ECHO_OUT) maxOf(2.0, plan.typeParams.echoBeatSec) else 2.0,
            plan.transitionStartSec / speed
        ) * SR).toInt()
        private val leadIn = leadInFrames.toDouble() / SR
        private val aLeadStart = (plan.transitionStartSec - leadIn * speed).coerceAtLeast(0.0)
        private val fadeSec = plan.transitionDurationSec
        private val overlapSec = if (plan.transitionType.sequential) 0.0 else fadeSec
        private val tailSec = (bDurationSec - plan.bSourceStartSec - overlapSec).coerceIn(0.0, 1.0)
        val bOutputStartSec = leadIn +
            if (plan.transitionType == TransitionType.ECHO_OUT) plan.typeParams.echoTailFrames.toDouble() / SR else 0.0

        // A 用源时间取解码窗口，Mixer 只在映射到拉伸后的 PCM 时除以速率。
        val aDecodeStartSec = (aLeadStart - 0.15).coerceAtLeast(0.0)
        val aDecodeDurationSec = plan.transitionStartSec - aDecodeStartSec + overlapSec * speed + 0.15
        val bDecodeStartSec = plan.bSourceStartSec
        val bDecodeDurationSec = overlapSec + tailSec
        val bRequestedFrames = (bDecodeDurationSec * SR).roundToInt()

        fun render(a: AudioDecoder.Pcm, b: AudioDecoder.Pcm, bassHandoffAt: Double? = plan.bassHandoffAt): ShortArray =
            Mixer.render(
                // 规划给出的起点已经对齐，试听直接使用该源时间。
                a, aLeadStart - aDecodeStartSec, b, bDecodeStartSec,
                leadIn, fadeSec, speed, plan.curve, bassHandoffAt ?: plan.bassHandoffAt, tailSec,
                bPcmStartSec = bDecodeStartSec, stretchTarget = plan.stretchTarget,
                transitionMode = plan.transitionMode, splitBass = bassHandoffAt != null,
                bGainDb = plan.bGainDb, preMixLufs = plan.preMixLufs,
                harmonicOverlap = plan.harmonicOverlap, transitionType = plan.transitionType, typeParams = plan.typeParams,
                crossover = plan.crossover?.let { bassHandoffAt ?: it }, held = plan.held, midTiltDb = plan.midTiltDb,
                tailRiseAt = plan.tailRiseAt
            )

        fun downbeatAlignment(aDownbeats: FloatArray, bDownbeats: FloatArray): DownbeatAlignment {
            // 从各自的源起点向后找重拍，再把延迟换算到同一试听时间轴。
            val aDown = downbeatsFrom(aDownbeats, plan.transitionStartSec, overlapSec * speed, plan.aDownbeatStride,
                plan.aDownbeatPhase)
            val bDown = downbeatsFrom(bDownbeats, plan.bSourceStartSec, overlapSec, plan.bDownbeatStride)
            val pairs = List(ALIGNMENT_DOWNBEATS) { index ->
                DownbeatPair(aDown.getOrNull(index)?.let { leadIn + it / speed },
                    bDown.getOrNull(index)?.let { leadIn + it })
            }
            return DownbeatAlignment(pairs, plan.bSourceStartSec)
        }

        private fun downbeatsFrom(times: FloatArray, start: Double, duration: Double, stride: Int, phase: Int = 0): List<Double> =
            times.asSequence().map { it.toDouble() - start }.filter { it >= 0.0 && it < duration }
                .distinct().sorted().filterIndexed { index, _ -> index % stride == phase }.take(ALIGNMENT_DOWNBEATS).toList()
    }

    internal data class DownbeatPair(val aSec: Double?, val bSec: Double?) {
        val deltaMs: Double? get() = if (aSec != null && bSec != null) (aSec - bSec) * 1000 else null
    }

    internal data class DownbeatAlignment(val pairs: List<DownbeatPair>, val bStartSec: Double) {
        fun statusLine(): String {
            val (a, b) = pairs[0]
            return "align: aDown=${seconds(a)} bDown=${seconds(b)} bStart=${seconds(bStartSec)} delta=${delta(pairs[0])}"
        }

        fun secondStatusLine(): String {
            val (a, b) = pairs[1]
            return "align2: aBeat=${seconds(a)} bBeat=${seconds(b)} delta2=${delta(pairs[1])}"
        }

        private fun seconds(value: Double?) = value?.let { String.format(Locale.ROOT, "%.3fs", it) } ?: "—"
        private fun delta(pair: DownbeatPair) = pair.deltaMs?.let {
            String.format(Locale.ROOT, "%+.2fms", if (abs(it) < 0.005) 0.0 else it)
        } ?: "—"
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
        preMixLufs: Double = Double.NEGATIVE_INFINITY,
        harmonicOverlap: HarmonicOverlap = HarmonicOverlap.FULL,
        transitionType: TransitionType = if (transitionMode == TransitionMode.BRIDGE) TransitionType.BRIDGE else TransitionType.CROSSFADE,
        typeParams: TransitionTypeParams = TransitionTypeParams(),
        crossover: Double? = null,
        held: Double = 0.0,
        midTiltDb: Double = 0.0,
        tailRiseAt: Double = 0.5
    ): ShortArray {
        val sequential = transitionType.sequential
        val speed = if (sequential) 1.0 else aSpeed(tempoRatio, stretchTarget, transitionMode)
        val aAudio = Wsola.stretch(a, 1.0 / speed)
        var aPhase = (aStartSec + alignOffsetSec).coerceAtLeast(0.0) * SR / speed
        var bFrame = ((bSourceStartSec - bPcmStartSec) * SR).roundToInt()
        val requestedLead = (leadInSec * SR).roundToInt()
        // A 解码提前结束时，顺序播放直接从最后一个有效帧接到 B。
        val leadInFrames = if (transitionType == TransitionType.NO_MIX) {
            minOf(requestedLead, ceil(aAudio.frames - aPhase).toInt().coerceAtLeast(0))
        } else requestedLead
        val echo = if (transitionType == TransitionType.ECHO_OUT) EchoTail(typeParams) else null
        val bStartFrame = leadInFrames + (echo?.tailFrames ?: 0)
        val requestedBFrames = (((if (sequential) 0.0 else transSec) + tailSec) * SR).roundToInt()
        require(requestedBFrames == 0 || bFrame in 0 until b.frames) { "B 的解码窗口不含计划起点" }
        // B 只从淡入点开始读。解码在曲尾结束时，按实有采样结束试听。
        val bFrames = if (requestedBFrames > 0) minOf(requestedBFrames, b.frames - bFrame) else 0
        val outFrames = bStartFrame + bFrames
        val fadeFrames = minOf(transSec * SR, bFrames.toDouble())
        val out = ShortArray(outFrames * 2)
        val bridge = transitionType == TransitionType.BRIDGE
        val tailRide = transitionType == TransitionType.TAIL_RIDE
        val curves = crossover?.takeIf { fadeFrames > 0.0 && !sequential }?.let { buildCrossfadeCurves(it, held) }
        val sweep = if (transitionType == TransitionType.FILTER_SWEEP && fadeFrames > 0.0) FilterSweep(typeParams) else null
        val seam = if (curves != null && !tailRide) ThreeBandMixer(
            curves.crossover, splitBass || bridge || harmonicOverlap == HarmonicOverlap.BASS_HANDOFF, midTiltDb
        ) else null
        // 手动构建且未指定交接点的旧计划仍可使用原有滤波、分频接法。
        val filtered = seam == null && (transitionType == TransitionType.CROSSFADE || bridge) &&
            harmonicOverlap == HarmonicOverlap.FILTERED
        val useBassCrossover = curves == null && !tailRide && !sequential && transitionType != TransitionType.FILTER_SWEEP && !filtered &&
            (splitBass || transitionType == TransitionType.BASS_SWAP || harmonicOverlap == HarmonicOverlap.BASS_HANDOFF)
        val filterRamp = if (filtered) minOf(FILTER_RAMP_SEC * SR, fadeFrames / 4.0) else 0.0
        val requestedHandoff = (bassHandoffAt ?: 0.5).coerceIn(0.0, 1.0) * fadeFrames
        val handoffFrame = if (filterRamp > 0.0) {
            requestedHandoff.coerceIn(filterRamp, fadeFrames - filterRamp)
        } else {
            requestedHandoff
        }
        val lowHalfWidth = minOf(fadeFrames / 8.0, handoffFrame, fadeFrames - handoffFrame)
        val lowStart = if (bridge) handoffFrame.roundToInt().toDouble() else handoffFrame - lowHalfWidth
        val lowEnd = if (bridge) lowStart else handoffFrame + lowHalfWidth
        // 桥接的中高频交叉以换手点为中心，最长 400 毫秒。
        val highWidth = if (bridge) minOf(BRIDGE_HIGH_FADE_SEC * SR, fadeFrames) else fadeFrames
        val highStart = if (bridge) (handoffFrame - highWidth / 2.0).coerceIn(0.0, fadeFrames - highWidth) else 0.0
        val highEnd = highStart + highWidth
        val equalPower = useBassCrossover || filtered || bridge || curve == MixCurve.EQUAL_POWER
        val bands = if (useBassCrossover) BandMixer() else null
        val filteredBands = if (filterRamp > 0.0) FilteredMixer() else null
        val bGain = amplitudeGain(bGainDb)
        val loudness = if (!tailRide && preMixLufs.isFinite()) LoudnessControl(SR, preMixLufs) else null
        val limiter = LookAheadLimiter(SR)
        val cutRamp = (typeParams.cutFadeMs * SR / 1000.0).roundToInt().coerceAtLeast(2)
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
            val progress = fadeProgress(fadeFrame, 0.0, fadeFrames)
            curves?.progress(progress)
            val gainA = curves?.a ?: if (equalPower) cos(inTrans * PI / 2) else 1.0 - inTrans
            val gainB = curves?.b ?: if (equalPower) sin(inTrans * PI / 2) else inTrans
            val headroom = curves?.headroom(progress) ?: 1.0

            val aL = sample(aAudio, aPhase, 0)
            val aR = sample(aAudio, aPhase, 1)
            aPhase += 1.0

            var bL = 0.0
            var bR = 0.0
            if (i >= bStartFrame) {
                val index = bFrame * b.channels
                bL = b.samples[index] * bGain
                bR = b.samples[index + minOf(1, b.channels - 1)] * bGain
                bFrame++
            }

            val left: Double
            val right: Double
            when {
                sequential -> {
                    val dryGain = when {
                        fadeFrame >= 0 -> 0.0
                        transitionType == TransitionType.NO_MIX -> 1.0
                        // 每侧使用独立的斜坡，切点前后的两个采样各自保留极小的增益。
                        else -> smoothFadeProgress(-fadeFrame, 0.0, cutRamp.toDouble())
                    }
                    val inGain = if (transitionType == TransitionType.NO_MIX) 1.0 else
                        smoothFadeProgress(i - bStartFrame + 1, 0.0, cutRamp.toDouble())
                    echo?.process(fadeFrame, aL, aR, cutRamp)
                    left = aL * dryGain + bL * inGain + (echo?.left ?: 0.0)
                    right = aR * dryGain + bR * inGain + (echo?.right ?: 0.0)
                }
                tailRide -> {
                    val aGain = if (fadeFrame < fadeFrames) 1.0 else 0.0
                    val tailGain = tailRideGain(progress, tailRiseAt) * headroom
                    left = aL * aGain + bL * tailGain
                    right = aR * aGain + bR * tailGain
                }
                seam != null -> {
                    sweep?.progress(progress)
                    seam.process(aL, aR, bL, bR, progress, gainA, gainB, sweep)
                    left = seam.left * headroom
                    right = seam.right * headroom
                }
                sweep != null -> {
                    sweep.progress(progress)
                    left = sweep.mix(0, aL.toDouble(), bL, gainA, gainB)
                    right = sweep.mix(1, aR.toDouble(), bR, gainA, gainB)
                }
                filteredBands != null -> {
                    // A 的中低频先退出，B 的随后恢复。重叠部分只通过高通。
                    val dryA = 1.0 - smoothFadeProgress(fadeFrame, handoffFrame - filterRamp, handoffFrame)
                    val dryB = smoothFadeProgress(fadeFrame, handoffFrame, handoffFrame + filterRamp)
                    left = filteredBands.mix(0, aL, bL, dryA, dryB, gainA, gainB)
                    right = filteredBands.mix(1, aR, bR, dryA, dryB, gainA, gainB)
                }
                bands != null -> {
                    val lowB = fadeProgress(fadeFrame, lowStart, lowEnd)
                    left = bands.mix(0, aL, bL, lowB, gainA, gainB)
                    right = bands.mix(1, aR, bR, lowB, gainA, gainB)
                }
                else -> {
                    left = aL * gainA + bL * gainB
                    right = aR * gainA + bR * gainB
                }
            }
            val gain = loudness?.gain(left, right) ?: 1.0
            writeLimited(left * gain, right * gain)
        }
        // 取出前视缓冲中的末尾采样，保持原有的输出长度和拍点。
        repeat(limiter.lookAheadFrames) { writeLimited(0.0, 0.0) }
        check(written == out.size) { "限幅器输出采样数与渲染长度不符" }
        return out
    }

    private class ThreeBandMixer(private val crossover: Double, private val splitBass: Boolean, private val midTiltDb: Double) {
        private val aLeft = Lr4ThreeBand(SR)
        private val aRight = Lr4ThreeBand(SR)
        private val bLeft = Lr4ThreeBand(SR)
        private val bRight = Lr4ThreeBand(SR)
        private val lowStart = crossover - 0.06
        private val lowEnd = crossover + 0.06
        private val lowFloorPower = amplitudeGain(-48.0) // -24 dB 幅度对应的功率比。
        private val meterStep = 1.0 - exp(-1.0 / (0.04 * SR))
        private var aPower = 0.0
        private var bPower = 0.0
        private var sharedPower = 0.0
        var left = 0.0
            private set
        var right = 0.0
            private set

        fun process(
            aL: Float, aR: Float, bL: Double, bR: Double, progress: Double,
            gainA: Double, gainB: Double, sweep: FilterSweep?
        ) {
            aLeft.process(aL.toDouble())
            aRight.process(aR.toDouble())
            bLeft.process(bL)
            bRight.process(bR)

            var lowA = gainA
            var lowB = gainB
            if (splitBass) {
                val turn = smoothStep(((progress - lowStart) / (lowEnd - lowStart)).coerceIn(0.0, 1.0))
                lowA = sqrt(1.0 - (1.0 - lowFloorPower) * turn)
                lowB = sqrt(lowFloorPower + (1.0 - lowFloorPower) * turn)
                if (progress > lowEnd) lowA *= smoothStep((1.0 - progress) / (1.0 - lowEnd))
                if (progress < lowStart) lowB *= smoothStep(progress / lowStart)
                // 两轨同相时移除叠加产生的额外能量，保留单次等功率换手。
                aPower += meterStep * (aLeft.low * aLeft.low + aRight.low * aRight.low - aPower)
                bPower += meterStep * (bLeft.low * bLeft.low + bRight.low * bRight.low - bPower)
                sharedPower += meterStep * (aLeft.low * bLeft.low + aRight.low * bRight.low - sharedPower)
                val power = lowA * lowA * aPower + lowB * lowB * bPower
                if (power > 0.0 && sharedPower > 0.0) {
                    val level = sqrt(power / (power + 2.0 * lowA * lowB * sharedPower))
                    lowA *= level
                    lowB *= level
                }
            }
            val highA = gainA * amplitudeGain(-9.0 * ((progress - crossover) / (1.0 - crossover)).coerceAtLeast(0.0))
            val midB = gainB * amplitudeGain(midTiltDb * (1.0 - progress / crossover).coerceAtLeast(0.0))
            val aLeftUpper = aLeft.mid * gainA + aLeft.high * highA
            val bLeftUpper = bLeft.mid * midB + bLeft.high * gainB
            val aRightUpper = aRight.mid * gainA + aRight.high * highA
            val bRightUpper = bRight.mid * midB + bRight.high * gainB
            // 扫频型在中高频额外扫动，低频仍在同一重拍处换手。
            left = aLeft.low * lowA + bLeft.low * lowB +
                (sweep?.mix(0, aLeftUpper, bLeftUpper, 1.0, 1.0) ?: (aLeftUpper + bLeftUpper))
            right = aRight.low * lowA + bRight.low * lowB +
                (sweep?.mix(1, aRightUpper, bRightUpper, 1.0, 1.0) ?: (aRightUpper + bRightUpper))
        }
    }

    private fun tailRideGain(t: Double, riseAt: Double): Double {
        if (t >= 1.0) return 1.0
        val quietGain = 0.03162277660168379 // -30 dB
        return if (t <= riseAt && riseAt > 0.0) quietGain * smoothStep(t / riseAt) else
            quietGain + (1.0 - quietGain) * smoothStep((t - riseAt) / (1.0 - riseAt))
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

    private class FilteredMixer {
        private val a = Array(2) { HighPass() }
        private val b = Array(2) { HighPass() }

        fun mix(
            channel: Int, aSample: Float, bSample: Double, dryA: Double, dryB: Double, gainA: Double, gainB: Double
        ): Double {
            val aHigh = a[channel].process(aSample.toDouble())
            val bHigh = b[channel].process(bSample)
            val aSignal = aSample * dryA + aHigh * (1.0 - dryA)
            val bSignal = bSample * dryB + bHigh * (1.0 - dryB)
            return aSignal * gainA + bSignal * gainB
        }
    }

    /** 两个不同 Q 值的二阶节构成四阶 Butterworth 高通。 */
    private class HighPass {
        private val k = tan(PI * FILTERED_OVERLAP_HZ / SR)
        private val first = section(PI / 8.0)
        private val second = section(3.0 * PI / 8.0)

        fun process(sample: Double): Double = second.process(first.process(sample))

        private fun section(poleAngle: Double): Biquad {
            val kOverQ = 2.0 * k * cos(poleAngle)
            val norm = 1.0 / (1.0 + kOverQ + k * k)
            val a1 = 2.0 * (k * k - 1.0) * norm
            val a2 = (1.0 - kOverQ + k * k) * norm
            return Biquad(norm, -2.0 * norm, norm, a1, a2)
        }
    }

    private fun aSpeed(ratio: Double, target: StretchTarget, mode: TransitionMode): Double =
        if (target == StretchTarget.A_ONLY && mode == TransitionMode.STRETCH) ratio else 1.0

    private fun fadeProgress(frame: Int, start: Double, end: Double): Double = when {
        frame < start -> 0.0
        frame >= end -> 1.0
        else -> (frame - start) / (end - start)
    }

    private fun smoothFadeProgress(frame: Int, start: Double, end: Double): Double {
        return smoothStep(fadeProgress(frame, start, end))
    }

    private fun smoothStep(t: Double): Double = t * t * (3.0 - 2.0 * t)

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
