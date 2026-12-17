package com.sjtu.classmic.dsp

import com.sjtu.classmic.model.AudioMeters
import com.sjtu.classmic.model.DenoiseStrength
import com.sjtu.classmic.model.RecordingMode
import kotlin.math.abs

/**
 * 双轨实时音频处理管线：
 * - 主轨 (ASR 高保真轨)：100 Hz Butterworth 高通 + 平滑软削波，不施加噪声门。
 * - 辅轨 (清晰回听轨)：120 Hz Butterworth 高通 + 人声双段 EQ (2200 Hz +2.5 dB / 6500 Hz -3.0 dB)
 *   + 512 点 OLA 自适应维纳谱减 + 温和 AGC (-18 dBFS) / 3:1 动态压缩 / -1 dBFS 防爆音限幅。
 */
class DualTrackDspPipeline(
    val sampleRate: Int,
    initialStrength: DenoiseStrength = DenoiseStrength.STANDARD,
    asrHighPassHz: Double = 100.0
) {
    // 主轨滤波器（默认 100 Hz，平板贴桌抗震可选 140 Hz）
    private val asrHighPass = BiquadFilter.butterworthHighPass(asrHighPassHz, sampleRate)

    // 辅轨级联滤波器与降噪器
    private val cleanHighPass = BiquadFilter.butterworthHighPass(120.0, sampleRate)
    private val cleanPresenceEq = BiquadFilter.peakingEq(
        centerHz = 2200.0,
        sampleRate = sampleRate,
        q = 1.0,
        gainDb = 2.5
    )
    private val cleanShelfEq = BiquadFilter.highShelf(
        shelfHz = 6500.0,
        sampleRate = sampleRate,
        gainDb = -3.0,
        slope = 1.0
    )
    private val denoiser = WienerSpectralDenoiser(initialStrength)
    private val agcCompressor = GentleAgcCompressor(sampleRate)

    // 预分配复用浮点/短整型工作区，减少实时线程 GC
    private var asrFloatWork = FloatArray(0)
    private var cleanFloatWork = FloatArray(0)
    private var asrShortOut = ShortArray(0)
    private var cleanShortOut = ShortArray(0)

    data class ProcessedFrame(
        val asrPcm: ShortArray?,
        val cleanPcm: ShortArray?,
        val sampleCount: Int,
        val meters: AudioMeters
    )

    fun setDenoiseStrength(strength: DenoiseStrength) {
        denoiser.strength = strength
    }

    fun reset() {
        asrHighPass.reset()
        cleanHighPass.reset()
        cleanPresenceEq.reset()
        cleanShelfEq.reset()
        denoiser.reset()
        agcCompressor.reset()
    }

    private fun ensureCapacity(count: Int) {
        if (asrFloatWork.size < count) {
            asrFloatWork = FloatArray(count)
            cleanFloatWork = FloatArray(count)
            asrShortOut = ShortArray(count)
            cleanShortOut = ShortArray(count)
        }
    }

    fun processBlock(
        inputPcm: ShortArray,
        sampleCount: Int,
        mode: RecordingMode
    ): ProcessedFrame {
        ensureCapacity(sampleCount)

        // 归一化 16-bit PCM 至 [-1.0, 1.0]
        for (i in 0 until sampleCount) {
            val normalized = inputPcm[i] / 32768.0f
            asrFloatWork[i] = normalized
            cleanFloatWork[i] = normalized
        }

        var asrDb = -60f
        var cleanDb = -60f

        if (mode.includesAsrRaw) {
            asrHighPass.processInPlace(asrFloatWork, sampleCount)
            DynamicProcessor.softClipInPlace(asrFloatWork, sampleCount)
            asrDb = DynamicProcessor.computeRmsDbfs(asrFloatWork, sampleCount)
            floatToShort(asrFloatWork, asrShortOut, sampleCount)
        }

        if (mode.includesCleanListen) {
            cleanHighPass.processInPlace(cleanFloatWork, sampleCount)
            cleanPresenceEq.processInPlace(cleanFloatWork, sampleCount)
            cleanShelfEq.processInPlace(cleanFloatWork, sampleCount)
            denoiser.processInPlace(cleanFloatWork, sampleCount)
            agcCompressor.processInPlace(cleanFloatWork, sampleCount)
            cleanDb = DynamicProcessor.computeRmsDbfs(cleanFloatWork, sampleCount)
            floatToShort(cleanFloatWork, cleanShortOut, sampleCount)
        }

        // 从当前块抽取 32 个包络柱用于实时波形显示（优先取降噪轨，否则取主轨）
        val sourceForWave = if (mode.includesCleanListen) cleanFloatWork else asrFloatWork
        val waveform = extractWaveformBars(sourceForWave, sampleCount, barCount = 32)

        return ProcessedFrame(
            asrPcm = if (mode.includesAsrRaw) asrShortOut else null,
            cleanPcm = if (mode.includesCleanListen) cleanShortOut else null,
            sampleCount = sampleCount,
            meters = AudioMeters(
                asrDbfs = if (mode.includesAsrRaw) asrDb else -90f,
                cleanDbfs = if (mode.includesCleanListen) cleanDb else -90f,
                waveform = waveform
            )
        )
    }

    private fun floatToShort(src: FloatArray, dst: ShortArray, count: Int) {
        for (i in 0 until count) {
            val clamped = src[i].coerceIn(-1.0f, 1.0f)
            val scaled = (clamped * 32767.0f).toInt().coerceIn(-32768, 32767)
            dst[i] = scaled.toShort()
        }
    }

    private fun extractWaveformBars(buffer: FloatArray, count: Int, barCount: Int): List<Float> {
        if (count <= 0) return List(barCount) { 0f }
        val step = (count / barCount).coerceAtLeast(1)
        val bars = ArrayList<Float>(barCount)
        for (b in 0 until barCount) {
            val start = b * step
            if (start >= count) {
                bars.add(0f)
                continue
            }
            val end = minOf(start + step, count)
            var peak = 0f
            for (i in start until end) {
                val a = abs(buffer[i])
                if (a > peak) peak = a
            }
            bars.add(peak.coerceIn(0f, 1f))
        }
        return bars
    }
}
