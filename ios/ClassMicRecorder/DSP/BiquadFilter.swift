import Foundation

/// Direct Form II Transposed second-order IIR filter (RBJ Audio EQ Cookbook).
/// Uses Double precision internally to guarantee stability for low-frequency cutoffs at 48 kHz.
final class BiquadFilter {
    private var b0: Double
    private var b1: Double
    private var b2: Double
    private var a1: Double
    private var a2: Double

    private var z1: Double = 0.0
    private var z2: Double = 0.0

    init(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
        let invA0 = 1.0 / a0
        self.b0 = b0 * invA0
        self.b1 = b1 * invA0
        self.b2 = b2 * invA0
        self.a1 = a1 * invA0
        self.a2 = a2 * invA0
    }

    static func makeHighPass(
        sampleRate: Double,
        cutoffHz: Double,
        q: Double = 0.7071067811865476
    ) -> BiquadFilter {
        let safeCutoff = max(10.0, min(cutoffHz, sampleRate * 0.45))
        let omega = 2.0 * Double.pi * safeCutoff / sampleRate
        let cosW = cos(omega)
        let sinW = sin(omega)
        let alpha = sinW / (2.0 * q)

        let b0 = (1.0 + cosW) * 0.5
        let b1 = -(1.0 + cosW)
        let b2 = (1.0 + cosW) * 0.5
        let a0 = 1.0 + alpha
        let a1 = -2.0 * cosW
        let a2 = 1.0 - alpha

        return BiquadFilter(b0: b0, b1: b1, b2: b2, a0: a0, a1: a1, a2: a2)
    }

    static func makePeakingEQ(
        sampleRate: Double,
        centerHz: Double,
        q: Double,
        gainDb: Double
    ) -> BiquadFilter {
        let safeFreq = max(10.0, min(centerHz, sampleRate * 0.45))
        let amplitude = pow(10.0, gainDb / 40.0)
        let omega = 2.0 * Double.pi * safeFreq / sampleRate
        let cosW = cos(omega)
        let sinW = sin(omega)
        let alpha = sinW / (2.0 * q)

        let b0 = 1.0 + alpha * amplitude
        let b1 = -2.0 * cosW
        let b2 = 1.0 - alpha * amplitude
        let a0 = 1.0 + alpha / amplitude
        let a1 = -2.0 * cosW
        let a2 = 1.0 - alpha / amplitude

        return BiquadFilter(b0: b0, b1: b1, b2: b2, a0: a0, a1: a1, a2: a2)
    }

    static func makeHighShelf(
        sampleRate: Double,
        cutoffHz: Double,
        slope: Double = 1.0,
        gainDb: Double
    ) -> BiquadFilter {
        let safeFreq = max(10.0, min(cutoffHz, sampleRate * 0.45))
        let amplitude = pow(10.0, gainDb / 40.0)
        let omega = 2.0 * Double.pi * safeFreq / sampleRate
        let cosW = cos(omega)
        let sinW = sin(omega)
        let inner = max(0.0, (amplitude + 1.0 / amplitude) * (1.0 / slope - 1.0) + 2.0)
        let alpha = sinW * 0.5 * sqrt(inner)
        let twoSqrtAAlpha = 2.0 * sqrt(amplitude) * alpha

        let b0 = amplitude * ((amplitude + 1.0) + (amplitude - 1.0) * cosW + twoSqrtAAlpha)
        let b1 = -2.0 * amplitude * ((amplitude - 1.0) + (amplitude + 1.0) * cosW)
        let b2 = amplitude * ((amplitude + 1.0) + (amplitude - 1.0) * cosW - twoSqrtAAlpha)
        let a0 = (amplitude + 1.0) - (amplitude - 1.0) * cosW + twoSqrtAAlpha
        let a1 = 2.0 * ((amplitude - 1.0) - (amplitude + 1.0) * cosW)
        let a2 = (amplitude + 1.0) - (amplitude - 1.0) * cosW - twoSqrtAAlpha

        return BiquadFilter(b0: b0, b1: b1, b2: b2, a0: a0, a1: a1, a2: a2)
    }

    func reset() {
        z1 = 0.0
        z2 = 0.0
    }

    func processInPlace(_ samples: inout [Float]) {
        for i in samples.indices {
            let input = Double(samples[i])
            let output = b0 * input + z1
            z1 = b1 * input - a1 * output + z2
            z2 = b2 * input - a2 * output
            samples[i] = output.isFinite ? Float(output) : 0.0
        }
    }
}
