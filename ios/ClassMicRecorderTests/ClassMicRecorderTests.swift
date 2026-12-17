import Accelerate
import XCTest
@testable import ClassMicRecorder

final class ClassMicRecorderTests: XCTestCase {

    // MARK: - 1. Biquad High-Pass & EQ Frequency Response Tests

    func test100HzHighPassAttenuationAndPassband() {
        let sampleRate = 48_000.0
        let filter40 = BiquadFilter.makeHighPass(sampleRate: sampleRate, cutoffHz: 100.0)
        let gain40dB = measureSteadyStateGainDB(
            filter: filter40,
            frequencyHz: 40.0,
            sampleRate: sampleRate
        )
        XCTAssertLessThan(gain40dB, -12.0, "40 Hz 应被 100 Hz 二阶高通衰减超过 12 dB，实测 \(gain40dB) dB")

        let filter1k = BiquadFilter.makeHighPass(sampleRate: sampleRate, cutoffHz: 100.0)
        let gain1kdB = measureSteadyStateGainDB(
            filter: filter1k,
            frequencyHz: 1_000.0,
            sampleRate: sampleRate
        )
        XCTAssertLessThan(abs(gain1kdB), 0.5, "1,000 Hz 通带误差应小于 0.5 dB，实测 \(gain1kdB) dB")
    }

    func test120HzHighPassAttenuationAndPassband() {
        let sampleRate = 16_000.0
        let filter40 = BiquadFilter.makeHighPass(sampleRate: sampleRate, cutoffHz: 120.0)
        let gain40dB = measureSteadyStateGainDB(
            filter: filter40,
            frequencyHz: 40.0,
            sampleRate: sampleRate
        )
        XCTAssertLessThan(gain40dB, -12.0, "40 Hz 应被 120 Hz 高通衰减超过 12 dB，实测 \(gain40dB) dB")

        let filter1k = BiquadFilter.makeHighPass(sampleRate: sampleRate, cutoffHz: 120.0)
        let gain1kdB = measureSteadyStateGainDB(
            filter: filter1k,
            frequencyHz: 1_000.0,
            sampleRate: sampleRate
        )
        XCTAssertLessThan(abs(gain1kdB), 0.5, "1,000 Hz 通带误差应小于 0.5 dB，实测 \(gain1kdB) dB")
    }

    func testVoiceClarityEQFiltersAreFiniteAndAccurate() {
        let sampleRate = 48_000.0
        let peaking = BiquadFilter.makePeakingEQ(sampleRate: sampleRate, centerHz: 2200.0, q: 1.0, gainDb: 2.5)
        let peakGain = measureSteadyStateGainDB(filter: peaking, frequencyHz: 2200.0, sampleRate: sampleRate)
        XCTAssertEqual(peakGain, 2.5, accuracy: 0.25)

        let shelf = BiquadFilter.makeHighShelf(sampleRate: sampleRate, cutoffHz: 6500.0, slope: 1.0, gainDb: -3.0)
        let highGain = measureSteadyStateGainDB(filter: shelf, frequencyHz: 14_000.0, sampleRate: sampleRate)
        XCTAssertLessThan(highGain, -2.0)
    }

    // MARK: - 2. vDSP 512-pt OLA Spectral Denoiser Stability & SNR Tests

    func testSpectralDenoiserStabilityAndSNRImprovement() {
        let sampleRate = 16_000.0
        let denoiser = SpectralDenoiser(alpha: 1.2, gainFloor: 0.18)

        // Build test signal:
        // [0.0s - 0.5s]: stationary white-ish noise only (8000 samples)
        // [0.5s - 1.2s]: 800 Hz + 1600 Hz simulated speech + same noise (11200 samples)
        // [1.2s - 1.5s]: noise only (4800 samples)
        let nWarmupNoise = 8_000
        let nSpeech = 11_200
        let nTailNoise = 4_800
        let totalCount = nWarmupNoise + nSpeech + nTailNoise

        var rngState: UInt64 = 0x1234_5678_9ABC_DEF0
        func nextDeterministicUniform() -> Float {
            rngState = rngState &* 6364136223846793005 &+ 1442695040888963407
            let upper = UInt32(truncatingIfNeeded: rngState >> 32)
            return (Float(upper) / Float(UInt32.max)) * 2.0 - 1.0
        }

        var noiseOnly = [Float](repeating: 0.0, count: totalCount)
        var noisyInput = [Float](repeating: 0.0, count: totalCount)
        for i in 0..<totalCount {
            let n = nextDeterministicUniform() * 0.04
            noiseOnly[i] = n
            if i >= nWarmupNoise && i < nWarmupNoise + nSpeech {
                let t = Double(i) / sampleRate
                let speech = Float(0.22 * sin(2.0 * Double.pi * 800.0 * t) + 0.12 * sin(2.0 * Double.pi * 1600.0 * t))
                noisyInput[i] = speech + n
            } else {
                noisyInput[i] = n
            }
        }

        // Feed in realistic chunk sizes (non-power-of-two friendly)
        var denoised: [Float] = []
        var offset = 0
        let chunkSize = 512
        while offset < noisyInput.count {
            let end = min(offset + chunkSize, noisyInput.count)
            let chunk = Array(noisyInput[offset..<end])
            denoised.append(contentsOf: denoiser.process(chunk))
            offset = end
        }
        denoised.append(contentsOf: denoiser.flush())

        XCTAssertEqual(denoised.count, noisyInput.count, "Flush 后输出长度应与输入匹配")
        XCTAssertFalse(denoised.contains { !$0.isFinite }, "降噪输出不得包含 NaN 或 Inf")

        // Compare noise power in tail silence region vs speech region
        let tailStart = nWarmupNoise + nSpeech + 512
        let tailEnd = denoised.count - 256
        let inputTailRMS = computeRMS(Array(noisyInput[tailStart..<tailEnd]))
        let outputTailRMS = computeRMS(Array(denoised[tailStart..<tailEnd]))
        XCTAssertLessThan(
            outputTailRMS,
            inputTailRMS * 0.55,
            "尾段底噪 RMS 应明显低于输入底噪（输入 \(inputTailRMS)，输出 \(outputTailRMS)）"
        )

        let speechMidStart = nWarmupNoise + 1024
        let speechMidEnd = nWarmupNoise + nSpeech - 1024
        let outputSpeechRMS = computeRMS(Array(denoised[speechMidStart..<speechMidEnd]))
        let outputSNR = 20.0 * log10(max(outputSpeechRMS, 1e-6) / max(outputTailRMS, 1e-6))
        let inputSpeechRMS = computeRMS(Array(noisyInput[speechMidStart..<speechMidEnd]))
        let inputSNR = 20.0 * log10(max(inputSpeechRMS, 1e-6) / max(inputTailRMS, 1e-6))

        XCTAssertGreaterThan(
            outputSNR,
            inputSNR + 4.0,
            "输出分段 SNR 应提升超过 4 dB（输入 SNR: \(inputSNR) dB，输出 SNR: \(outputSNR) dB）"
        )
    }

    func testDualTrackSoftClipperAndAGCLimiter() {
        let processor = DualTrackProcessor(sampleRate: 48_000.0, denoiseStrength: .standard)
        var loudBurst = [Float](repeating: 0.0, count: 4096)
        for i in loudBurst.indices {
            loudBurst[i] = 2.4 * sin(2.0 * Float.pi * 1000.0 * Float(i) / 48_000.0)
        }

        let result = processor.process(monoInput: loudBurst, mode: .dualTrack)
        XCTAssertEqual(result.rawSamples.count, loudBurst.count)
        XCTAssertFalse(result.cleanSamples.isEmpty, "辅轨输出不应为空")
        XCTAssertFalse(result.rawSamples.contains { !$0.isFinite || abs($0) >= 1.0 }, "主轨软削波输出绝对值必须严格小于 1.0")
        XCTAssertFalse(result.cleanSamples.contains { !$0.isFinite || abs($0) > 0.90 }, "辅轨 -1 dBFS 限幅不应超过 0.90")
    }

    // MARK: - 3. WavFileWriter Header Integrity & 5-Second Flush Tests

    func testWavFileWriterHeaderIntegrityAndPeriodicFlush() throws {
        let tempDir = FileManager.default.temporaryDirectory
        let testURL = tempDir.appendingPathComponent("test_wav_\(UUID().uuidString).wav")
        defer { try? FileManager.default.removeItem(at: testURL) }

        let sampleRate = 16_000
        let writer = try WavFileWriter(url: testURL, sampleRate: sampleRate, channels: 1)

        // Write 5.2 seconds of audio in 1-second chunks to trigger the 5-second automatic header flush
        let oneSecond = [Float](repeating: 0.25, count: sampleRate)
        for _ in 0..<5 {
            try writer.write(samples: oneSecond)
        }

        // Before calling close(), header must already reflect the flushed 5-second data size
        let midHeader = try WavFileWriter.readHeader(at: testURL)
        XCTAssertEqual(midHeader.chunkID, "RIFF")
        XCTAssertEqual(midHeader.format, "WAVE")
        XCTAssertEqual(midHeader.subchunk1ID, "fmt ")
        XCTAssertEqual(midHeader.subchunk1Size, 16)
        XCTAssertEqual(midHeader.audioFormat, 1)
        XCTAssertEqual(midHeader.numChannels, 1)
        XCTAssertEqual(midHeader.sampleRate, UInt32(sampleRate))
        XCTAssertEqual(midHeader.byteRate, UInt32(sampleRate * 2))
        XCTAssertEqual(midHeader.blockAlign, 2)
        XCTAssertEqual(midHeader.bitsPerSample, 16)
        XCTAssertEqual(midHeader.subchunk2ID, "data")
        XCTAssertEqual(midHeader.dataSize, UInt32(sampleRate * 5 * 2))
        XCTAssertEqual(midHeader.riffSize, midHeader.dataSize + 36)

        // Write an extra 0.2 seconds then close
        let extra = [Float](repeating: -0.25, count: sampleRate / 5)
        try writer.write(samples: extra)
        try writer.close()

        let finalHeader = try WavFileWriter.readHeader(at: testURL)
        let expectedSamples = sampleRate * 5 + (sampleRate / 5)
        let expectedDataBytes = UInt32(expectedSamples * 2)
        XCTAssertEqual(finalHeader.dataSize, expectedDataBytes)
        XCTAssertEqual(finalHeader.riffSize, expectedDataBytes + 36)

        let attrs = try FileManager.default.attributesOfItem(atPath: testURL.path)
        let fileSize = (attrs[.size] as? NSNumber)?.uint32Value
        XCTAssertEqual(fileSize, expectedDataBytes + 44)
    }

    // MARK: - Helpers

    private func measureSteadyStateGainDB(
        filter: BiquadFilter,
        frequencyHz: Double,
        sampleRate: Double
    ) -> Double {
        let totalSamples = Int(sampleRate * 0.6)
        let steadyStart = Int(sampleRate * 0.3)
        var signal = [Float](repeating: 0.0, count: totalSamples)
        for i in 0..<totalSamples {
            signal[i] = Float(sin(2.0 * Double.pi * frequencyHz * Double(i) / sampleRate))
        }

        let inputRMS = computeRMS(Array(signal[steadyStart..<totalSamples]))
        filter.processInPlace(&signal)
        let outputRMS = computeRMS(Array(signal[steadyStart..<totalSamples]))
        return 20.0 * log10(max(Double(outputRMS), 1e-9) / max(Double(inputRMS), 1e-9))
    }

    private func computeRMS(_ samples: [Float]) -> Float {
        guard !samples.isEmpty else { return 0.0 }
        var ms: Float = 0.0
        vDSP_measqv(samples, 1, &ms, vDSP_Length(samples.count))
        return sqrt(max(0.0, ms))
    }
}
