package com.sjtu.classmic.dsp

import com.sjtu.classmic.model.DenoiseStrength
import kotlin.math.max
import kotlin.math.min

/**
 * 纯 Kotlin 实时频域自适应维纳谱减降噪器。
 * - 512 点平方根汉宁窗 + 50% 重叠相加 (WOLA)
 * - 慢速非对称噪声功率谱追踪，防止远处教师语音被误当成背景噪声消除
 * - 温和过减系数（标准档 alpha=1.2）与最小增益地板（标准档 floor=0.18）防止水声抽帧
 */
class WienerSpectralDenoiser(
    initialStrength: DenoiseStrength = DenoiseStrength.STANDARD
) {
    private val fft = Fft512()
    private val frameSize = Fft512.SIZE
    private val hopSize = Fft512.HOP_SIZE
    private val numBins = Fft512.HALF_BINS

    @Volatile
    var strength: DenoiseStrength = initialStrength

    // 环形/移位分析与合成缓冲
    private val inputRing = FloatArray(frameSize)
    private val outputAccum = FloatArray(frameSize)
    private var hopFillCount = 0

    // 预分配 FFT 工作数组，避免热路径堆分配
    private val fftReal = FloatArray(frameSize)
    private val fftImag = FloatArray(frameSize)

    // 噪声功率谱估计与平滑增益状态
    private val noisePower = FloatArray(numBins)
    private val smoothedGain = FloatArray(numBins) { 1.0f }
    private var frameCounter = 0L

    fun reset() {
        inputRing.fill(0f)
        outputAccum.fill(0f)
        fftReal.fill(0f)
        fftImag.fill(0f)
        noisePower.fill(0f)
        smoothedGain.fill(1.0f)
        hopFillCount = 0
        frameCounter = 0L
    }

    /**
     * 原地流式处理任意长度的音频采样块。
     * 注意：因 512 点 50% OLA 架构存在 512 个样本（Fft512.SIZE）的固有窗口对齐延迟。
     */
    fun processInPlace(buffer: FloatArray, length: Int = buffer.size) {
        for (i in 0 until length) {
            val outSample = outputAccum[hopFillCount]
            inputRing[hopFillCount + hopSize] = buffer[i]
            buffer[i] = if (outSample.isFinite()) outSample else 0f

            hopFillCount++
            if (hopFillCount == hopSize) {
                // 先将已输出完毕的前半段移出并清零后半段，再把当前帧叠加到对齐窗口
                System.arraycopy(outputAccum, hopSize, outputAccum, 0, hopSize)
                outputAccum.fill(0f, hopSize, frameSize)
                processFrame()
                // 输入缓冲区向左移动 hopSize
                System.arraycopy(inputRing, hopSize, inputRing, 0, hopSize)
                hopFillCount = 0
            }
        }
    }

    private fun processFrame() {
        val window = fft.sqrtHannWindow
        for (i in 0 until frameSize) {
            fftReal[i] = inputRing[i] * window[i]
            fftImag[i] = 0f
        }

        fft.forward(fftReal, fftImag)

        val currentStrength = strength
        val alpha = currentStrength.overSubtractionAlpha
        val gainFloor = currentStrength.gainFloor
        val isWarmup = frameCounter < WARMUP_FRAMES

        // 更新噪声估计并计算维纳增益（0..N/2）
        for (k in 0 until numBins) {
            val re = fftReal[k]
            val im = fftImag[k]
            val power = re * re + im * im

            if (frameCounter == 0L) {
                noisePower[k] = power
            } else if (isWarmup) {
                val n = (frameCounter + 1).toFloat()
                noisePower[k] += (power - noisePower[k]) / n
            } else {
                val prevNoise = noisePower[k]
                // 语音明显高于噪声基底时极慢更新，低于噪声基底时较快跟踪下降
                val rate = when {
                    power < prevNoise -> NOISE_DECAY_RATE
                    power < prevNoise * SPEECH_RATIO_THRESHOLD -> NOISE_SLOW_RISE_RATE
                    else -> NOISE_SPEECH_HOLD_RATE
                }
                noisePower[k] = prevNoise + rate * (power - prevNoise)
            }

            val nPow = max(noisePower[k] * NOISE_BIAS_COMPENSATION, EPSILON)
            val cleanPower = max(power - alpha * nPow, 0f)
            val wienerGain = cleanPower / (cleanPower + nPow + EPSILON)
            val boundedGain = max(wienerGain, gainFloor)

            // 时域指数平滑增益，消除水声抽帧感
            val finalGain = min(
                1.0f,
                GAIN_SMOOTH_ALPHA * smoothedGain[k] + (1.0f - GAIN_SMOOTH_ALPHA) * boundedGain
            )
            smoothedGain[k] = finalGain

            fftReal[k] = re * finalGain
            fftImag[k] = im * finalGain
        }

        // 保持共轭对称（正负频率一致增益），确保逆变换结果为实数
        for (k in 1 until frameSize / 2) {
            val mirrorIdx = frameSize - k
            val gain = smoothedGain[k]
            fftReal[mirrorIdx] *= gain
            fftImag[mirrorIdx] *= gain
        }

        fft.inverse(fftReal, fftImag)

        // 合成加窗并重叠相加
        for (i in 0 until frameSize) {
            val synthesized = fftReal[i] * window[i]
            outputAccum[i] += if (synthesized.isFinite()) synthesized else 0f
        }

        frameCounter++
    }

    companion object {
        private const val EPSILON = 1e-10f
        private const val WARMUP_FRAMES = 8L
        private const val SPEECH_RATIO_THRESHOLD = 3.0f
        private const val NOISE_DECAY_RATE = 0.08f
        private const val NOISE_SLOW_RISE_RATE = 0.025f
        private const val NOISE_SPEECH_HOLD_RATE = 0.0002f
        private const val NOISE_BIAS_COMPENSATION = 2.2f
        private const val GAIN_SMOOTH_ALPHA = 0.45f
    }
}
