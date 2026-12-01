package dev.havenmab.automix

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** 一段已经解码的 44.1 kHz 立体声试听 PCM，起点使用曲目采样坐标。 */
internal class PreviewPcm(val startFrame: Long, val pcm: AudioDecoder.Pcm) {
    val startSec: Double get() = seconds(startFrame)

    fun read(fromSec: Double, durationSec: Double, decode: (Double, Double) -> AudioDecoder.Pcm): AudioDecoder.Pcm {
        val from = frame(fromSec)
        val until = from + (durationSec * Mixer.SR).roundToInt()
        val sharedStart = maxOf(from, startFrame)
        val sharedEnd = minOf(until, startFrame + pcm.frames)
        if (sharedStart >= sharedEnd) return decode(fromSec, durationSec)
        if (from == startFrame && until == startFrame + pcm.frames) return pcm

        val prefixFrames = (sharedStart - from).toInt()
        val sharedFrames = (sharedEnd - sharedStart).toInt()
        val suffixFrames = (until - sharedEnd).toInt()
        // 新规划可能比人声窗口更长，只补解码未覆盖的采样。
        val prefix = if (prefixFrames > 0) decode(fromSec, seconds(prefixFrames.toLong())) else null
        // 短读时一次解码整个窗口，避免拼接处补零或让后续采样前移。
        if (prefix != null && prefix.frames < prefixFrames) return decode(fromSec, durationSec)
        val suffix = if (suffixFrames > 0) decode(seconds(sharedEnd), seconds(suffixFrames.toLong())) else null
        if (suffix != null && suffix.frames < suffixFrames) return decode(fromSec, durationSec)
        val samples = FloatArray(2 * (prefixFrames + sharedFrames + suffixFrames))
        prefix?.samples?.copyInto(samples, endIndex = minOf(prefix.samples.size, 2 * prefixFrames))
        val cachedOffset = (sharedStart - startFrame).toInt() * 2
        pcm.samples.copyInto(samples, 2 * prefixFrames, cachedOffset, cachedOffset + 2 * sharedFrames)
        suffix?.samples?.copyInto(samples, 2 * (prefixFrames + sharedFrames), endIndex = 2 * suffixFrames)
        return AudioDecoder.Pcm(samples, Mixer.SR, 2)
    }

    companion object {
        fun frame(seconds: Double): Long = (seconds * Mixer.SR).roundToLong()
        fun seconds(frame: Long): Double = frame.toDouble() / Mixer.SR
    }
}
