package com.sjtu.classmic.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 纯 Kotlin 实现的 512 点基-2 Cooley-Tukey 迭代 FFT / IFFT 引擎。
 * 预计算位反转查找表与旋转因子，实时音频线程零堆分配。
 */
class Fft512 {
    companion object {
        const val SIZE = 512
        const val HOP_SIZE = 256
        const val HALF_BINS = SIZE / 2 + 1 // 257 个非冗余频点 (0..256)
        private const val LOG2_SIZE = 9
    }

    private val bitReverseTable = IntArray(SIZE)
    private val cosTable = FloatArray(SIZE / 2)
    private val sinTable = FloatArray(SIZE / 2)

    /**
     * 平方根周期性汉宁窗：分析窗与合成窗均乘以此窗，
     * 其乘积为周期性 Hann 窗，50% OLA 下严格满足恒定重叠相加条件（和为 1.0）。
     */
    val sqrtHannWindow = FloatArray(SIZE)

    init {
        for (i in 0 until SIZE) {
            var rev = 0
            var x = i
            for (bit in 0 until LOG2_SIZE) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitReverseTable[i] = rev
        }

        for (k in 0 until SIZE / 2) {
            val angle = -2.0 * PI * k / SIZE
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }

        for (n in 0 until SIZE) {
            val hann = 0.5 * (1.0 - cos(2.0 * PI * n / SIZE))
            sqrtHannWindow[n] = sqrt(hann).toFloat()
        }
    }

    /**
     * 原地执行正向 FFT。
     */
    fun forward(real: FloatArray, imag: FloatArray) {
        transform(real, imag, inverse = false)
    }

    /**
     * 原地执行逆向 IFFT（含 1/N 归一化）。
     */
    fun inverse(real: FloatArray, imag: FloatArray) {
        transform(real, imag, inverse = true)
    }

    private fun transform(real: FloatArray, imag: FloatArray, inverse: Boolean) {
        require(real.size >= SIZE && imag.size >= SIZE) {
            "FFT buffer size must be at least $SIZE"
        }

        // 位反转重排
        for (i in 0 until SIZE) {
            val j = bitReverseTable[i]
            if (i < j) {
                val tmpR = real[i]
                val tmpI = imag[i]
                real[i] = real[j]
                imag[i] = imag[j]
                real[j] = tmpR
                imag[j] = tmpI
            }
        }

        // 蝶形迭代计算
        var halfLen = 1
        while (halfLen < SIZE) {
            val step = halfLen shl 1
            val twiddleStep = SIZE / step
            for (groupStart in 0 until SIZE step step) {
                var twiddleIdx = 0
                for (pair in 0 until halfLen) {
                    val evenIdx = groupStart + pair
                    val oddIdx = evenIdx + halfLen

                    val cosVal = cosTable[twiddleIdx]
                    val sinVal = if (inverse) -sinTable[twiddleIdx] else sinTable[twiddleIdx]

                    val oddR = real[oddIdx]
                    val oddI = imag[oddIdx]
                    val prodR = oddR * cosVal - oddI * sinVal
                    val prodI = oddR * sinVal + oddI * cosVal

                    val evenR = real[evenIdx]
                    val evenI = imag[evenIdx]

                    real[evenIdx] = evenR + prodR
                    imag[evenIdx] = evenI + prodI
                    real[oddIdx] = evenR - prodR
                    imag[oddIdx] = evenI - prodI

                    twiddleIdx += twiddleStep
                }
            }
            halfLen = step
        }

        if (inverse) {
            val scale = 1.0f / SIZE
            for (i in 0 until SIZE) {
                real[i] *= scale
                imag[i] *= scale
            }
        }
    }
}
