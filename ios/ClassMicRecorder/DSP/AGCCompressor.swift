import Accelerate
import Foundation

/// Gentle automatic gain control (target -18 dBFS), 3:1 soft compressor above target,
/// and -1 dBFS brick-wall soft limiter to prevent cough or desk-bump clipping.
final class AGCCompressor {
    private let targetRMS: Float = pow(10.0, -18.0 / 20.0)   // ~0.12589 (-18 dBFS)
    private let limitLinear: Float = pow(10.0, -1.0 / 20.0) // ~0.89125 (-1 dBFS)
    private let noiseGateRMS: Float = pow(10.0, -52.0 / 20.0)
    private let maxMakeupGain: Float = pow(10.0, 18.0 / 20.0) // +18 dB max boost
    private let minGain: Float = 0.25
    private let compressionRatio: Float = 3.0

    private var envelopeRMS: Float = 0.02
    private var currentGain: Float = 1.0

    private let attackCoeff: Float
    private let releaseCoeff: Float

    init(sampleRate: Double) {
        let attackTime = 0.015
        let releaseTime = 0.250
        self.attackCoeff = Float(exp(-1.0 / max(1.0, sampleRate * attackTime)))
        self.releaseCoeff = Float(exp(-1.0 / max(1.0, sampleRate * releaseTime)))
    }

    func reset() {
        envelopeRMS = 0.02
        currentGain = 1.0
    }

    func processInPlace(_ samples: inout [Float]) {
        guard !samples.isEmpty else { return }

        var meanSquare: Float = 0.0
        vDSP_measqv(samples, 1, &meanSquare, vDSP_Length(samples.count))
        let blockRMS = sqrt(max(0.0, meanSquare.isFinite ? meanSquare : 0.0))

        // Update envelope with smooth block-rate step
        let coeff = blockRMS > envelopeRMS ? attackCoeff : releaseCoeff
        let blockWeight = pow(coeff, Float(samples.count))
        envelopeRMS = blockWeight * envelopeRMS + (1.0 - blockWeight) * blockRMS

        var desiredGain: Float = currentGain
        if envelopeRMS > noiseGateRMS {
            if envelopeRMS > targetRMS {
                // 3:1 compression above -18 dBFS
                let ratioExp = (1.0 / compressionRatio) - 1.0
                desiredGain = pow(envelopeRMS / targetRMS, ratioExp)
            } else {
                desiredGain = min(maxMakeupGain, targetRMS / max(envelopeRMS, 1e-6))
            }
        } else {
            // In near-silence, gently relax gain toward unity instead of boosting floor noise
            desiredGain = 1.0
        }

        desiredGain = max(minGain, min(maxMakeupGain, desiredGain))
        let gainStep = (desiredGain - currentGain) / Float(samples.count)

        let softThreshold = limitLinear * 0.85
        let headroom = limitLinear - softThreshold

        for i in samples.indices {
            currentGain += gainStep
            var y = samples[i] * currentGain
            if !y.isFinite {
                y = 0.0
            }
            let absY = abs(y)
            if absY > softThreshold {
                let excess = (absY - softThreshold) / max(headroom, 1e-5)
                let limited = softThreshold + headroom * tanh(excess)
                y = y >= 0 ? min(limitLinear, limited) : -min(limitLinear, limited)
            }
            samples[i] = y
        }
    }
}
