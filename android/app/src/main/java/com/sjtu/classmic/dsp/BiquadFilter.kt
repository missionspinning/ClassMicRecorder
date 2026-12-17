package com.sjtu.classmic.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 基于 RBJ (Audio EQ Cookbook) 系数的双二阶滤波器（Direct Form II Transposed）。
 * 内部采用双精度浮点维护状态与系数，避免 48 kHz 下 100 Hz 低频极点的单精度量化误差。
 */
class BiquadFilter private constructor(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    /**
     * 处理单个归一化采样值。
     */
    fun processSample(input: Float): Float {
        val x = input.toDouble()
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y.toFloat()
    }

    /**
     * 原地批量处理采样缓冲区。
     */
    fun processInPlace(buffer: FloatArray, length: Int = buffer.size) {
        var lz1 = z1
        var lz2 = z2
        for (i in 0 until length) {
            val x = buffer[i].toDouble()
            val y = b0 * x + lz1
            lz1 = b1 * x - a1 * y + lz2
            lz2 = b2 * x - a2 * y
            buffer[i] = y.toFloat()
        }
        z1 = lz1
        z2 = lz2
    }

    /**
     * 计算理论幅度响应（dB），用于滤波器参数校验。
     */
    fun magnitudeResponseDb(freqHz: Double, sampleRate: Int): Double {
        val w = 2.0 * PI * freqHz / sampleRate
        val cosW = cos(w)
        val sinW = sin(w)
        val cos2W = cos(2.0 * w)
        val sin2W = sin(2.0 * w)

        val numRe = b0 + b1 * cosW + b2 * cos2W
        val numIm = -(b1 * sinW + b2 * sin2W)
        val denRe = 1.0 + a1 * cosW + a2 * cos2W
        val denIm = -(a1 * sinW + a2 * sin2W)

        val numMagSq = numRe * numRe + numIm * numIm
        val denMagSq = denRe * denRe + denIm * denIm
        val mag = sqrt(numMagSq / denMagSq.coerceAtLeast(1e-24))
        return 20.0 * log10(mag.coerceAtLeast(1e-12))
    }

    companion object {
        private const val BUTTERWORTH_Q = 0.7071067811865476

        private fun clampFreq(cutoffHz: Double, sampleRate: Int): Double {
            val nyquistSafe = sampleRate * 0.45
            return cutoffHz.coerceIn(10.0, nyquistSafe)
        }

        private fun normalize(
            b0: Double,
            b1: Double,
            b2: Double,
            a0: Double,
            a1: Double,
            a2: Double
        ): BiquadFilter {
            return BiquadFilter(
                b0 = b0 / a0,
                b1 = b1 / a0,
                b2 = b2 / a0,
                a1 = a1 / a0,
                a2 = a2 / a0
            )
        }

        /**
         * 二阶 Butterworth 高通滤波器（Q = 1/sqrt(2)）。
         */
        fun butterworthHighPass(cutoffHz: Double, sampleRate: Int): BiquadFilter {
            val f0 = clampFreq(cutoffHz, sampleRate)
            val w0 = 2.0 * PI * f0 / sampleRate
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * BUTTERWORTH_Q)

            val b0 = (1.0 + cosW0) / 2.0
            val b1 = -(1.0 + cosW0)
            val b2 = (1.0 + cosW0) / 2.0
            val a0 = 1.0 + alpha
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha

            return normalize(b0, b1, b2, a0, a1, a2)
        }

        /**
         * RBJ 参量峰值均衡器（Peaking EQ）。
         */
        fun peakingEq(
            centerHz: Double,
            sampleRate: Int,
            q: Double,
            gainDb: Double
        ): BiquadFilter {
            val f0 = clampFreq(centerHz, sampleRate)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f0 / sampleRate
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * q.coerceAtLeast(0.1))

            val b0 = 1.0 + alpha * a
            val b1 = -2.0 * cosW0
            val b2 = 1.0 - alpha * a
            val a0 = 1.0 + alpha / a
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha / a

            return normalize(b0, b1, b2, a0, a1, a2)
        }

        /**
         * RBJ 高频搁架均衡器（High-Shelf EQ）。
         */
        fun highShelf(
            shelfHz: Double,
            sampleRate: Int,
            gainDb: Double,
            slope: Double = 1.0
        ): BiquadFilter {
            val f0 = clampFreq(shelfHz, sampleRate)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f0 / sampleRate
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = (sinW0 / 2.0) * sqrt(((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0).coerceAtLeast(0.0))
            val beta = 2.0 * sqrt(a) * alpha

            val b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + beta)
            val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
            val b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - beta)
            val a0 = (a + 1.0) - (a - 1.0) * cosW0 + beta
            val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
            val a2 = (a + 1.0) - (a - 1.0) * cosW0 - beta

            return normalize(b0, b1, b2, a0, a1, a2)
        }
    }
}
