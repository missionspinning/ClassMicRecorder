import Accelerate
import Foundation

struct ProcessedAudioChunk {
    let rawSamples: [Float]
    let cleanSamples: [Float]
    let rawLevelDB: Float
    let cleanLevelDB: Float
    let waveformPeak: Float
}

/// Real-time dual-track DSP pipeline:
/// - Primary ASR track: 100 Hz 2nd-order Butterworth HPF + soft-clip safety limiter
/// - Clean Listen track: 120 Hz HPF + 2.2 kHz Peaking (+2.5 dB) + 6.5 kHz High-Shelf (-3.0 dB)
///   + 512-pt vDSP adaptive Wiener spectral denoiser + gentle AGC/3:1 compressor (-1 dBFS limiter)
final class DualTrackProcessor {
    let sampleRate: Double

    // Primary ASR track DSP
    private let rawHighPass: BiquadFilter

    // Clean Listen track DSP
    private let cleanHighPass: BiquadFilter
    private let presencePeakingEQ: BiquadFilter
    private let hissHighShelf: BiquadFilter
    private let spectralDenoiser: SpectralDenoiser
    private let agcCompressor: AGCCompressor

    init(sampleRate: Double, denoiseStrength: DenoiseStrength = .standard) {
        self.sampleRate = sampleRate
        self.rawHighPass = BiquadFilter.makeHighPass(sampleRate: sampleRate, cutoffHz: 100.0)
        self.cleanHighPass = BiquadFilter.makeHighPass(sampleRate: sampleRate, cutoffHz: 120.0)
        self.presencePeakingEQ = BiquadFilter.makePeakingEQ(
            sampleRate: sampleRate,
            centerHz: 2200.0,
            q: 1.0,
            gainDb: 2.5
        )
        self.hissHighShelf = BiquadFilter.makeHighShelf(
            sampleRate: sampleRate,
            cutoffHz: 6500.0,
            slope: 1.0,
            gainDb: -3.0
        )
        self.spectralDenoiser = SpectralDenoiser(
            alpha: denoiseStrength.overSubtractionAlpha,
            gainFloor: denoiseStrength.gainFloor
        )
        self.agcCompressor = AGCCompressor(sampleRate: sampleRate)
    }

    func updateDenoiseStrength(_ strength: DenoiseStrength) {
        spectralDenoiser.alpha = strength.overSubtractionAlpha
        spectralDenoiser.gainFloor = strength.gainFloor
    }

    func reset() {
        rawHighPass.reset()
        cleanHighPass.reset()
        presencePeakingEQ.reset()
        hissHighShelf.reset()
        spectralDenoiser.reset()
        agcCompressor.reset()
    }

    func process(
        monoInput: [Float],
        mode: RecordingMode
    ) -> ProcessedAudioChunk {
        guard !monoInput.isEmpty else {
            return ProcessedAudioChunk(
                rawSamples: [],
                cleanSamples: [],
                rawLevelDB: -80.0,
                cleanLevelDB: -80.0,
                waveformPeak: 0.0
            )
        }

        var rawOut: [Float] = []
        var rawDB: Float = -80.0
        var peak: Float = 0.0

        if mode.includesRawTrack {
            rawOut = monoInput
            rawHighPass.processInPlace(&rawOut)
            Self.applySoftClipper(&rawOut, threshold: 0.9)
            rawDB = Self.computeDBFS(rawOut)
            peak = Self.computePeak(rawOut)
        }

        var cleanOut: [Float] = []
        var cleanDB: Float = -80.0

        if mode.includesCleanTrack {
            var stage = monoInput
            cleanHighPass.processInPlace(&stage)
            presencePeakingEQ.processInPlace(&stage)
            hissHighShelf.processInPlace(&stage)
            cleanOut = spectralDenoiser.process(stage)
            if !cleanOut.isEmpty {
                agcCompressor.processInPlace(&cleanOut)
                cleanDB = Self.computeDBFS(cleanOut)
                if !mode.includesRawTrack {
                    peak = Self.computePeak(cleanOut)
                }
            }
        }

        return ProcessedAudioChunk(
            rawSamples: rawOut,
            cleanSamples: cleanOut,
            rawLevelDB: rawDB,
            cleanLevelDB: cleanDB,
            waveformPeak: peak
        )
    }

    func flushCleanTail() -> [Float] {
        var tail = spectralDenoiser.flush()
        if !tail.isEmpty {
            agcCompressor.processInPlace(&tail)
        }
        return tail
    }

    static func applySoftClipper(_ samples: inout [Float], threshold: Float = 0.9) {
        let headroom = max(1e-4, 1.0 - threshold)
        for i in samples.indices {
            let x = samples[i]
            if !x.isFinite {
                samples[i] = 0.0
                continue
            }
            let absX = abs(x)
            if absX > threshold {
                let shaped = threshold + headroom * tanh((absX - threshold) / headroom)
                samples[i] = x >= 0 ? min(0.9999, shaped) : -min(0.9999, shaped)
            }
        }
    }

    static func computeDBFS(_ samples: [Float]) -> Float {
        guard !samples.isEmpty else { return -80.0 }
        var meanSquare: Float = 0.0
        vDSP_measqv(samples, 1, &meanSquare, vDSP_Length(samples.count))
        let rms = sqrt(max(1e-12, meanSquare.isFinite ? meanSquare : 1e-12))
        let db = 20.0 * log10(rms)
        return max(-80.0, min(0.0, db))
    }

    static func computePeak(_ samples: [Float]) -> Float {
        guard !samples.isEmpty else { return 0.0 }
        var maxVal: Float = 0.0
        vDSP_maxmgv(samples, 1, &maxVal, vDSP_Length(samples.count))
        return maxVal.isFinite ? min(1.0, maxVal) : 0.0
    }
}
