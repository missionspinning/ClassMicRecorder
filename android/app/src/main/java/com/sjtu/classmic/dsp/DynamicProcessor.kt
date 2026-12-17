package com.sjtu.classmic.dsp

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 动态范围处理工具集合：
 * 1. 主轨无损感软削波限幅器（|x|>0.9 采用连续平滑 tanh 限幅）
 * 2. 辅轨温和 AGC（目标 -18 dBFS）+ 3:1 动态压缩 + 防咳嗽爆音限幅（-1 dBFS）
 */
object DynamicProcessor {
    private const val SOFT_CLIP_KNEE = 0.9f
    private const val SOFT_CLIP_HEADROOM = 0.1f

    /**
     * 对主轨干声执行平滑软削波。|x| <= 0.9 时保持完全不变，|x| > 0.9 时平滑压缩至 (-1, 1)。
     */
    fun softClipInPlace(buffer: FloatArray, length: Int = buffer.size) {
        for (i in 0 until length) {
            val x = buffer[i]
            if (!x.isFinite()) {
                buffer[i] = 0f
                continue
            }
            val ax = abs(x)
            if (ax > SOFT_CLIP_KNEE) {
                val excess = (ax - SOFT_CLIP_KNEE) / SOFT_CLIP_HEADROOM
                val clipped = sign(x) * (SOFT_CLIP_KNEE + SOFT_CLIP_HEADROOM * tanh(excess.toDouble()).toFloat())
                buffer[i] = clipped.coerceIn(-0.9999f, 0.9999f)
            }
        }
    }

    /**
     * 计算缓冲区 RMS 电平（dBFS），静音下限钳位至 -90 dBFS。
     */
    fun computeRmsDbfs(buffer: FloatArray, length: Int = buffer.size): Float {
        if (length <= 0) return -90f
        var sumSq = 0.0
        for (i in 0 until length) {
            val v = buffer[i]
            if (v.isFinite()) {
                sumSq += v * v
            }
        }
        val rms = sqrt(sumSq / length)
        if (rms <= 1e-5) return -90f
        return (20.0 * log10(rms)).toFloat().coerceIn(-90f, 0f)
    }
}

/**
 * 辅轨温和自动增益控制（AGC）+ 3:1 动态压缩 + 防爆音峰值限幅器。
 */
class GentleAgcCompressor(sampleRate: Int) {
    // 目标 RMS：-18 dBFS
    private val targetRmsLinear = 10.0.pow(-18.0 / 20.0).toFloat()
    // 静音噪底门限：低于 -52 dBFS 时不再继续大幅抬升增益，防止放大底噪
    private val noiseGateRmsLinear = 10.0.pow(-52.0 / 20.0).toFloat()
    // 压缩阈值：-14 dBFS，压缩比 3:1
    private val compThresholdDb = -14.0f
    private val compRatio = 3.0f
    // 防爆音峰值天花板：-1 dBFS (~0.89125)
    private val peakCeilingLinear = 10.0.pow(-1.0 / 20.0).toFloat()
    // AGC 最大增益限制（+14 dB ~ 5.01x），避免空闲时背景噪声过冲
    private val maxAgcGain = 5.0f

    private val rmsAlpha = kotlin.math.exp(-1.0 / (0.28 * sampleRate)).toFloat()
    private val gainAttackAlpha = kotlin.math.exp(-1.0 / (0.04 * sampleRate)).toFloat()
    private val gainReleaseAlpha = kotlin.math.exp(-1.0 / (0.65 * sampleRate)).toFloat()
    private val limiterReleaseAlpha = kotlin.math.exp(-1.0 / (0.05 * sampleRate)).toFloat()

    private var rmsSqEnv = 1e-6f
    private var currentAgcGain = 1.0f
    private var currentLimiterGain = 1.0f

    fun reset() {
        rmsSqEnv = 1e-6f
        currentAgcGain = 1.0f
        currentLimiterGain = 1.0f
    }

    fun processInPlace(buffer: FloatArray, length: Int = buffer.size) {
        for (i in 0 until length) {
            val raw = if (buffer[i].isFinite()) buffer[i] else 0f

            // 1. 慢速 RMS 跟踪与温和 AGC
            rmsSqEnv = rmsAlpha * rmsSqEnv + (1.0f - rmsAlpha) * (raw * raw)
            val rms = sqrt(rmsSqEnv)
            val desiredGain = if (rms > noiseGateRmsLinear) {
                (targetRmsLinear / rms).coerceIn(0.4f, maxAgcGain)
            } else {
                // 安静段落缓慢回落到温和增益，防止空教室底噪被拉高
                min(currentAgcGain, 1.5f)
            }

            val agcAlpha = if (desiredGain < currentAgcGain) gainAttackAlpha else gainReleaseAlpha
            currentAgcGain = agcAlpha * currentAgcGain + (1.0f - agcAlpha) * desiredGain

            var sample = raw * currentAgcGain

            // 2. 3:1 动态压缩（高于 -14 dBFS）
            val absSample = abs(sample)
            if (absSample > 1e-6f) {
                val sampleDb = (20.0 * log10(absSample.toDouble())).toFloat()
                if (sampleDb > compThresholdDb) {
                    val compressedDb = compThresholdDb + (sampleDb - compThresholdDb) / compRatio
                    val compGain = 10.0.pow(((compressedDb - sampleDb) / 20.0).toDouble()).toFloat()
                    sample *= compGain
                }
            }

            // 3. -1 dBFS 防咳嗽爆音峰值限幅
            val postAbs = abs(sample)
            val neededLimitGain = if (postAbs > peakCeilingLinear) {
                peakCeilingLinear / postAbs
            } else {
                1.0f
            }

            currentLimiterGain = if (neededLimitGain < currentLimiterGain) {
                neededLimitGain // 瞬间压制爆音防止削波
            } else {
                limiterReleaseAlpha * currentLimiterGain + (1.0f - limiterReleaseAlpha) * 1.0f
            }

            sample *= currentLimiterGain
            // 绝对硬钳位保护（正常情况下已由 limiter 压在 -1 dBFS 内）
            buffer[i] = sample.coerceIn(-peakCeilingLinear, peakCeilingLinear)
        }
    }
}
