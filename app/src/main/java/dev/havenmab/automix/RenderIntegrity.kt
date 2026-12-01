package dev.havenmab.automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

internal object RenderIntegrity {
    data class Gap(val startFrame: Int, val frames: Int)
    data class Report(val gaps: List<Gap>, val jumpFrames: List<Int>) {
        fun statusLine(): String {
            val gapPositions = gaps.joinToString(",") {
                String.format(Locale.ROOT, "%.3fs(%.3fs)", it.startFrame.toDouble() / Mixer.SR, it.frames.toDouble() / Mixer.SR)
            }
            val jumpPositions = jumpFrames.joinToString(",", limit = 5, truncated = "…") {
                String.format(Locale.ROOT, "%.3fs", it.toDouble() / Mixer.SR)
            }
            return "render: gaps=${gaps.size}${if (gaps.isEmpty()) "" else "@$gapPositions"} " +
                "jumps=${jumpFrames.size}${if (jumpFrames.isEmpty()) "" else "@$jumpPositions"}"
        }
    }

    fun scan(samples: ShortArray, minimumGapSec: Double = 0.010): Report {
        val minimumFrames = ceil(minimumGapSec * Mixer.SR).toInt().coerceAtLeast(1)
        val gaps = mutableListOf<Gap>()
        val jumps = mutableListOf<Int>()
        var zeroStart = -1
        fun finishGap(end: Int) {
            if (zeroStart >= 0 && end - zeroStart >= minimumFrames) gaps.add(Gap(zeroStart, end - zeroStart))
            zeroStart = -1
        }

        // 双声道都为零才记静音。跳变比较同一声道的相邻两帧。
        val frames = samples.size / 2
        for (frame in 0 until frames) {
            val index = frame * 2
            if (samples[index].toInt() == 0 && samples[index + 1].toInt() == 0) {
                if (zeroStart < 0) zeroStart = frame
            } else if (zeroStart >= 0) {
                finishGap(frame)
            }
            if (frame > 0 && (abs(samples[index] - samples[index - 2]) > 16384 ||
                    abs(samples[index + 1] - samples[index - 1]) > 16384)
            ) jumps.add(frame)
        }
        finishGap(frames)
        return Report(gaps, jumps)
    }
}
