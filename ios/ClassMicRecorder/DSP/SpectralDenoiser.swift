import Accelerate
import Foundation

/// Real-time 512-point Hann-windowed 50% overlap-add adaptive Wiener spectral denoiser
/// accelerated via Apple Accelerate vDSP.
final class SpectralDenoiser {
    let fftSize: Int = 512
    let hopSize: Int = 256
    private let log2N: vDSP_Length = 9
    private let halfFFTSize: Int = 256
    private let binCount: Int = 257

    private let fftSetup: FFTSetup
    private let rootHannWindow: [Float]
    private var inverseScale: Float = 1.0 / 1024.0

    private var inputBuffer: [Float] = []
    private var overlapOutputBuffer: [Float]

    private var frameBuffer: [Float]
    private var realBuffer: [Float]
    private var imagBuffer: [Float]
    private var powerBuffer: [Float]
    private var noisePSD: [Float]
    private var previousGain: [Float]

    private var frameCounter: Int = 0
    private let warmupFrames: Int = 15

    var alpha: Float = 1.2
    var gainFloor: Float = 0.18

    init(alpha: Float = 1.2, gainFloor: Float = 0.18) {
        self.alpha = alpha
        self.gainFloor = gainFloor

        guard let setup = vDSP_create_fftsetup(log2N, FFTRadix(kFFTRadix2)) else {
            fatalError("Failed to allocate vDSP FFTSetup for size 512")
        }
        self.fftSetup = setup

        // Periodic root-Hann window satisfies exact COLA = 1.0 at 50% overlap (hop = 256).
        var window = [Float](repeating: 0.0, count: fftSize)
        for n in 0..<fftSize {
            window[n] = sin(Float.pi * Float(n) / Float(fftSize))
        }
        self.rootHannWindow = window

        self.overlapOutputBuffer = [Float](repeating: 0.0, count: fftSize)
        self.frameBuffer = [Float](repeating: 0.0, count: fftSize)
        self.realBuffer = [Float](repeating: 0.0, count: halfFFTSize)
        self.imagBuffer = [Float](repeating: 0.0, count: halfFFTSize)
        self.powerBuffer = [Float](repeating: 0.0, count: binCount)
        self.noisePSD = [Float](repeating: 1e-8, count: binCount)
        self.previousGain = [Float](repeating: 1.0, count: binCount)

        self.inverseScale = calibrateInverseScale()
    }

    deinit {
        vDSP_destroy_fftsetup(fftSetup)
    }

    func reset() {
        inputBuffer.removeAll(keepingCapacity: true)
        for i in overlapOutputBuffer.indices { overlapOutputBuffer[i] = 0.0 }
        for i in noisePSD.indices { noisePSD[i] = 1e-8 }
        for i in previousGain.indices { previousGain[i] = 1.0 }
        frameCounter = 0
    }

    /// Processes an arbitrary-length chunk of mono Float32 samples and emits
    /// stabilized, denoised samples. Note that OLA buffering introduces a fixed
    /// hop-aligned delay of up to 256 samples on the first chunk.
    func process(_ input: [Float]) -> [Float] {
        guard !input.isEmpty else { return [] }
        inputBuffer.append(contentsOf: input)

        var output: [Float] = []
        output.reserveCapacity(input.count)

        var readOffset = 0
        while inputBuffer.count - readOffset >= fftSize {
            processSingleFrame(startIndex: readOffset)
            output.append(contentsOf: overlapOutputBuffer[0..<hopSize])

            // Shift OLA accumulator left by hopSize (256)
            for i in 0..<hopSize {
                overlapOutputBuffer[i] = overlapOutputBuffer[i + hopSize]
                overlapOutputBuffer[i + hopSize] = 0.0
            }
            readOffset += hopSize
        }

        if readOffset > 0 {
            inputBuffer.removeFirst(readOffset)
        }
        return output
    }

    /// Flushes remaining buffered audio at the end of a recording session.
    func flush() -> [Float] {
        guard !inputBuffer.isEmpty else { return [] }
        let remainingCount = inputBuffer.count
        let padCount = (fftSize - (remainingCount % hopSize)) % hopSize + hopSize
        let zeros = [Float](repeating: 0.0, count: padCount)
        var flushed = process(zeros)
        if flushed.count > remainingCount {
            flushed = Array(flushed.prefix(remainingCount))
        }
        reset()
        return flushed
    }

    private func calibrateInverseScale() -> Float {
        var testFrame = [Float](repeating: 0.0, count: fftSize)
        let probeIndex = 123
        testFrame[probeIndex] = 1.0

        var rBuf = [Float](repeating: 0.0, count: halfFFTSize)
        var iBuf = [Float](repeating: 0.0, count: halfFFTSize)
        for k in 0..<halfFFTSize {
            rBuf[k] = testFrame[2 * k]
            iBuf[k] = testFrame[2 * k + 1]
        }

        rBuf.withUnsafeMutableBufferPointer { rPtr in
            iBuf.withUnsafeMutableBufferPointer { iPtr in
                var split = DSPSplitComplex(realp: rPtr.baseAddress!, imagp: iPtr.baseAddress!)
                vDSP_fft_zrip(fftSetup, &split, 1, log2N, FFTDirection(FFT_FORWARD))
                vDSP_fft_zrip(fftSetup, &split, 1, log2N, FFTDirection(FFT_INVERSE))
            }
        }

        for k in 0..<halfFFTSize {
            testFrame[2 * k] = rBuf[k]
            testFrame[2 * k + 1] = iBuf[k]
        }

        let peak = testFrame[probeIndex]
        if peak.isFinite && abs(peak) > 1.0 {
            return 1.0 / peak
        }
        return 1.0 / Float(2 * fftSize)
    }

    private func processSingleFrame(startIndex: Int) {
        // 1. Apply analysis root-Hann window using vDSP_vmul
        inputBuffer.withUnsafeBufferPointer { srcPtr in
            let frameSlicePtr = srcPtr.baseAddress!.advanced(by: startIndex)
            vDSP_vmul(frameSlicePtr, 1, rootHannWindow, 1, &frameBuffer, 1, vDSP_Length(fftSize))
        }

        // 2. Pack even/odd real samples into DSPSplitComplex
        for k in 0..<halfFFTSize {
            realBuffer[k] = frameBuffer[2 * k]
            imagBuffer[k] = frameBuffer[2 * k + 1]
        }

        realBuffer.withUnsafeMutableBufferPointer { rPtr in
            imagBuffer.withUnsafeMutableBufferPointer { iPtr in
                guard let rBase = rPtr.baseAddress, let iBase = iPtr.baseAddress else { return }
                var split = DSPSplitComplex(realp: rBase, imagp: iBase)

                // 3. Forward Real-to-Complex FFT
                vDSP_fft_zrip(fftSetup, &split, 1, log2N, FFTDirection(FFT_FORWARD))

                // 4. Compute power spectrum across 257 bins
                let dc = rBase[0]
                let nyq = iBase[0]
                powerBuffer[0] = dc * dc
                powerBuffer[halfFFTSize] = nyq * nyq

                for k in 1..<halfFFTSize {
                    let re = rBase[k]
                    let im = iBase[k]
                    powerBuffer[k] = re * re + im * im
                }

                // 5. Slow minimum-controlled noise floor tracking + Wiener spectral subtraction
                updateNoiseAndApplyGain(realPtr: rBase, imagPtr: iBase)

                // 6. Inverse Complex-to-Real FFT
                vDSP_fft_zrip(fftSetup, &split, 1, log2N, FFTDirection(FFT_INVERSE))
            }
        }

        // 7. Unpack split complex back to real frame
        for k in 0..<halfFFTSize {
            frameBuffer[2 * k] = realBuffer[k]
            frameBuffer[2 * k + 1] = imagBuffer[k]
        }

        // 8. Scale by inverse FFT factor and apply synthesis root-Hann window, then accumulate (OLA)
        var scale = inverseScale
        frameBuffer.withUnsafeMutableBufferPointer { framePtr in
            guard let frameBase = framePtr.baseAddress else { return }
            rootHannWindow.withUnsafeBufferPointer { winPtr in
                guard let winBase = winPtr.baseAddress else { return }
                vDSP_vsmul(frameBase, 1, &scale, frameBase, 1, vDSP_Length(fftSize))
                vDSP_vmul(frameBase, 1, winBase, 1, frameBase, 1, vDSP_Length(fftSize))
                overlapOutputBuffer.withUnsafeMutableBufferPointer { outPtr in
                    guard let outBase = outPtr.baseAddress else { return }
                    vDSP_vadd(outBase, 1, frameBase, 1, outBase, 1, vDSP_Length(fftSize))
                }
            }
        }
    }

    private func updateNoiseAndApplyGain(
        realPtr: UnsafeMutablePointer<Float>,
        imagPtr: UnsafeMutablePointer<Float>
    ) {
        frameCounter += 1
        let isWarmup = frameCounter <= warmupFrames
        let clampedFloor = max(0.05, min(0.8, gainFloor))
        let clampedAlpha = max(0.5, min(3.0, alpha))

        for k in 0..<binCount {
            let p = max(0.0, powerBuffer[k].isFinite ? powerBuffer[k] : 0.0)

            if frameCounter == 1 {
                noisePSD[k] = max(p, 1e-8)
            } else if isWarmup {
                noisePSD[k] = 0.8 * noisePSD[k] + 0.2 * p
            } else {
                let currentNoise = noisePSD[k]
                if p < currentNoise {
                    // Track drops cleanly without severe downward bias
                    noisePSD[k] = 0.92 * currentNoise + 0.08 * p
                } else if p < 3.0 * currentNoise {
                    // Gently adapt upward when signal stays near stationary noise floor
                    noisePSD[k] = 0.975 * currentNoise + 0.025 * p
                } else {
                    // Speech likely present: freeze noise floor almost completely
                    noisePSD[k] = 0.9998 * currentNoise + 0.0002 * p
                }
            }

            // Compensate downward bias of asymmetric minimum-controlled noise floor tracking
            let estNoise = max(noisePSD[k] * 2.0, 1e-12)
            let subtracted = p - clampedAlpha * estNoise
            let rawGain = p > 1e-12 ? max(clampedFloor, min(1.0, subtracted / p)) : clampedFloor
            let smoothGain = max(clampedFloor, min(1.0, 0.65 * previousGain[k] + 0.35 * rawGain))
            previousGain[k] = smoothGain

            if k == 0 {
                realPtr[0] *= smoothGain
            } else if k == halfFFTSize {
                imagPtr[0] *= smoothGain
            } else {
                realPtr[k] *= smoothGain
                imagPtr[k] *= smoothGain
            }
        }
    }
}
