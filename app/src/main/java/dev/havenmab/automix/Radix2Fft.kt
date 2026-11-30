package dev.havenmab.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 原地复数 FFT，旋转因子和位逆序索引可在帧之间复用。 */
internal class Radix2Fft(private val size: Int) {
    private val reversed = IntArray(size) { Integer.reverse(it) ushr Integer.numberOfLeadingZeros(size - 1) }
    private val cosines = DoubleArray(size / 2) { cos(2.0 * PI * it / size) }
    private val sines = DoubleArray(size / 2) { -sin(2.0 * PI * it / size) }

    fun reversedIndex(index: Int): Int = reversed[index]

    fun transformBitReversed(real: DoubleArray, imaginary: DoubleArray, inverse: Boolean = false) {
        val sign = if (inverse) -1.0 else 1.0
        var width = 2
        while (width <= size) {
            val half = width / 2
            val stride = size / width
            for (start in 0 until size step width) {
                for (j in 0 until half) {
                    val lo = start + j
                    val hi = lo + half
                    val twiddle = j * stride
                    val c = cosines[twiddle]
                    val s = sign * sines[twiddle]
                    val r = real[hi] * c - imaginary[hi] * s
                    val i = real[hi] * s + imaginary[hi] * c
                    real[hi] = real[lo] - r
                    imaginary[hi] = imaginary[lo] - i
                    real[lo] += r
                    imaginary[lo] += i
                }
            }
            width *= 2
        }
        if (inverse) {
            for (i in 0 until size) {
                real[i] = real[i] / size
                imaginary[i] = imaginary[i] / size
            }
        }
    }
}
