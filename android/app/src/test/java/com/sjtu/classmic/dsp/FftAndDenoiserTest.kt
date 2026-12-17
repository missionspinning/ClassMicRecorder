package com.sjtu.classmic.dsp

import com.sjtu.classmic.model.DenoiseStrength
import com.sjtu.classmic.model.RecordingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

class FftAndDenoiserTest {

    @Test
    fun fft512_roundTripReconstructionError_isLessThan1eMinus5() {
        val fft = Fft512()
        val rng = Random(42L)
        val origReal = FloatArray(Fft512.SIZE) { i ->
            (0.6 * sin(2.0 * PI * 19 * i / Fft512.SIZE) + 0.3 * (rng.nextFloat() * 2f - 1f)).toFloat()
        }
        val origImag = FloatArray(Fft512.SIZE) { i ->
            (0.25 * sin(2.0 * PI * 7 * i / Fft512.SIZE)).toFloat()
        }

        val workReal = origReal.copyOf()
        val workImag = origImag.copyOf()

        fft.forward(workReal, workImag)
        fft.inverse(workReal, workImag)

        var maxErr = 0f
        for (i in 0 until Fft512.SIZE) {
            val errR = abs(workReal[i] - origReal[i])
            val errI = abs(workImag[i] - origImag[i])
            if (errR > maxErr) maxErr = errR
            if (errI > maxErr) maxErr = errI
        }

        assertTrue("512-pt FFT/IFFT max error should be < 1e-5, actual = $maxErr", maxErr < 1e-5f)
    }

    @Test
    fun sqrtHannWindow_satisfiesConstantOverlapAddCondition() {
        val fft = Fft512()
        val w = fft.sqrtHannWindow
        for (n in 0 until Fft512.HOP_SIZE) {
            val sumSq = w[n] * w[n] + w[n + Fft512.HOP_SIZE] * w[n + Fft512.HOP_SIZE]
            assertTrue("50% OLA window power sum must equal 1.0 at $n, got $sumSq", abs(sumSq - 1.0f) < 1e-6f)
        }
    }

    @Test
    fun wienerDenoiser_improvesWhiteNoiseSnr_andProducesFiniteSamples() {
        val sampleRate = 16_000
        val denoiser = WienerSpectralDenoiser(DenoiseStrength.STANDARD)
        val rng = Random(2026L)

        // 先输入 1.0 秒纯稳态白噪声让慢速噪声谱收敛
        val noiseWarmupLen = sampleRate
        val noiseWarmup = FloatArray(noiseWarmupLen) { (rng.nextGaussian() * 0.08).toFloat() }
        val noiseOut = noiseWarmup.copyOf()
        denoiser.processInPlace(noiseOut)

        // 确保全部输出有限且无 NaN/Inf
        for (s in noiseOut) {
            assertTrue("Warmup output contains non-finite value: $s", s.isFinite())
        }

        // 统计后半段（稳定后）白噪声能量衰减（预期接近增益地板 0.18，约 -14 dB）
        var rawNoisePower = 0.0
        var denoisedNoisePower = 0.0
        val evalStart = sampleRate / 2
        for (i in evalStart until noiseWarmupLen) {
            rawNoisePower += noiseWarmup[i] * noiseWarmup[i]
            denoisedNoisePower += noiseOut[i] * noiseOut[i]
        }
        val noiseReductionDb = 10.0 * log10(rawNoisePower / denoisedNoisePower.coerceAtLeast(1e-12))
        assertTrue(
            "Stationary white noise attenuation should be > 8 dB, actual = $noiseReductionDb dB",
            noiseReductionDb > 8.0
        )

        // 再输入 0.5 秒 1000 Hz 语音模拟正弦 + 相同稳态白噪声，检验整体 SNR 显著提升
        val signalLen = sampleRate / 2
        val cleanRef = FloatArray(signalLen) { i ->
            (0.35 * sin(2.0 * PI * 1000.0 * i / sampleRate)).toFloat()
        }
        val noisyMix = FloatArray(signalLen) { i ->
            cleanRef[i] + (rng.nextGaussian() * 0.08).toFloat()
        }
        val processedMix = noisyMix.copyOf()
        denoiser.processInPlace(processedMix)

        for (s in processedMix) {
            assertTrue("Processed mix contains non-finite value: $s", s.isFinite())
        }

        // 因流式 512 点 50% OLA 存在 Fft512.SIZE (512 采样点) 对齐延迟，使用净残留噪声功率评估输入/输出 SNR 改善
        val delay = Fft512.SIZE
        var inputErrSq = 0.0
        var outputErrSq = 0.0
        var sigSq = 0.0
        for (i in delay until signalLen) {
            val s = cleanRef[i - delay]
            sigSq += s * s
            val inNoise = noisyMix[i - delay] - s
            val outResidual = processedMix[i] - s
            inputErrSq += inNoise * inNoise
            outputErrSq += outResidual * outResidual
        }
        val inputSnrDb = 10.0 * log10(sigSq / inputErrSq)
        val outputSnrDb = 10.0 * log10(sigSq / outputErrSq)
        assertTrue(
            "Output SNR ($outputSnrDb dB) should noticeably exceed input SNR ($inputSnrDb dB)",
            outputSnrDb > inputSnrDb + 4.0
        )
    }

    @Test
    fun wienerDenoiser_cleanNonIntegerFreqSine_preservesWaveformWithOlaDelay() {
        // 先以极低噪声水平预热，再输入 437 Hz（非 FFT bin 对齐频率）纯正弦波，验证 50% OLA 完美对齐无颤音截断
        val sampleRate = 16_000
        val denoiser = WienerSpectralDenoiser(DenoiseStrength.STANDARD)
        val warmup = FloatArray(sampleRate / 4) { 1e-5f }
        denoiser.processInPlace(warmup)

        val testLen = sampleRate / 2
        val inputSine = FloatArray(testLen) { i ->
            (0.5 * sin(2.0 * PI * 437.0 * i / sampleRate)).toFloat()
        }
        val output = inputSine.copyOf()
        denoiser.processInPlace(output)

        val delay = Fft512.SIZE
        var refSq = 0.0
        var errSq = 0.0
        // 跳过前 2048 个样本让时域增益平滑收敛到 1.0
        for (i in 2048 until testLen) {
            val ref = inputSine[i - delay]
            val diff = output[i] - ref
            refSq += ref * ref
            errSq += diff * diff
        }
        val reconstructionSnrDb = 10.0 * log10(refSq / errSq.coerceAtLeast(1e-12))
        assertTrue(
            "437 Hz clean sine OLA reconstruction SNR should exceed 30 dB, actual = $reconstructionSnrDb dB",
            reconstructionSnrDb > 30.0
        )
    }

    @Test
    fun softClipAndDualTrackPipeline_respectDynamicBounds() {
        val clipTest = floatArrayOf(-1.5f, -0.95f, -0.5f, 0f, 0.5f, 0.95f, 2.0f)
        DynamicProcessor.softClipInPlace(clipTest)
        assertEquals(-0.5f, clipTest[2], 1e-6f)
        assertEquals(0.5f, clipTest[4], 1e-6f)
        for (v in clipTest) {
            assertTrue("Soft-clipped sample out of (-1, 1): $v", v > -1.0f && v < 1.0f)
        }

        val pipeline = DualTrackDspPipeline(
            sampleRate = 48_000,
            initialStrength = DenoiseStrength.STANDARD,
            asrHighPassHz = 140.0
        )
        val input = ShortArray(2048) { i ->
            val sine = sin(2.0 * PI * 1000.0 * i / 48_000.0)
            (sine * 32000.0).toInt().toShort()
        }
        val result = pipeline.processBlock(input, input.size, RecordingMode.DUAL_TRACK)
        val asr = result.asrPcm!!
        val clean = result.cleanPcm!!
        assertEquals(2048, asr.size)
        assertEquals(2048, clean.size)

        // 辅轨防爆音限幅阈值 -1 dBFS (~0.89125 * 32767 = 29203)
        val maxAllowedShort = (10.0.pow(-1.0 / 20.0) * 32767.0).toInt() + 2
        for (s in clean) {
            assertTrue("Clean track exceeded -1 dBFS ceiling: $s", abs(s.toInt()) <= maxAllowedShort)
        }
    }
}
