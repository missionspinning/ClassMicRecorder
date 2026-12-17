import AVFoundation
import Combine
import Foundation

struct AudioMeterSnapshot {
    let rawLevelDB: Float
    let cleanLevelDB: Float
    let waveformPeak: Float
    let elapsedSeconds: TimeInterval
}

/// Non-UI real-time audio processing pipeline confined to a dedicated serial queue.
private final class RecordingPipeline {
    let targetFormat: AVAudioFormat
    let recordingMode: RecordingMode
    let cleanFormat: CleanTrackFormat

    private let queue = DispatchQueue(label: "com.sjtu.classmic.pipeline", qos: .userInitiated)
    private let processor: DualTrackProcessor
    private var converter: AVAudioConverter?
    private var rawWriter: WavFileWriter?
    private var cleanWavWriter: WavFileWriter?
    private var cleanM4AFile: AVAudioFile?

    private var isPausedFlag: Bool = false
    private var isStopped: Bool = false
    private var totalFramesWritten: Int64 = 0
    private var lastUIPushTime: CFAbsoluteTime = 0

    var onMeterUpdate: ((AudioMeterSnapshot) -> Void)?
    var onError: ((String) -> Void)?

    init(
        rawURL: URL?,
        cleanURL: URL?,
        sampleRate: Int,
        recordingMode: RecordingMode,
        cleanFormat: CleanTrackFormat,
        denoiseStrength: DenoiseStrength
    ) throws {
        guard let targetFmt = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: Double(sampleRate),
            channels: 1,
            interleaved: false
        ) else {
            throw NSError(
                domain: "com.sjtu.classmic",
                code: -10,
                userInfo: [NSLocalizedDescriptionKey: "无法创建目标音频格式"]
            )
        }

        self.targetFormat = targetFmt
        self.recordingMode = recordingMode
        self.cleanFormat = cleanFormat
        self.processor = DualTrackProcessor(
            sampleRate: Double(sampleRate),
            denoiseStrength: denoiseStrength
        )

        if let rawURL, recordingMode.includesRawTrack {
            self.rawWriter = try WavFileWriter(url: rawURL, sampleRate: sampleRate, channels: 1)
        }

        if let cleanURL, recordingMode.includesCleanTrack {
            switch cleanFormat {
            case .wav:
                self.cleanWavWriter = try WavFileWriter(url: cleanURL, sampleRate: sampleRate, channels: 1)
            case .m4a:
                let aacSettings: [String: Any] = [
                    AVFormatIDKey: kAudioFormatMPEG4AAC,
                    AVSampleRateKey: Double(sampleRate),
                    AVNumberOfChannelsKey: 1,
                    AVEncoderBitRateKey: 128_000
                ]
                self.cleanM4AFile = try AVAudioFile(
                    forWriting: cleanURL,
                    settings: aacSettings,
                    commonFormat: .pcmFormatFloat32,
                    interleaved: false
                )
            }
        }
    }

    func setPaused(_ paused: Bool) {
        queue.async { [weak self] in
            guard let self else { return }
            self.isPausedFlag = paused
            if paused {
                try? self.rawWriter?.flushHeader()
                try? self.cleanWavWriter?.flushHeader()
            }
        }
    }

    func updateDenoiseStrength(_ strength: DenoiseStrength) {
        queue.async { [weak self] in
            self?.processor.updateDenoiseStrength(strength)
        }
    }

    func enqueue(buffer: AVAudioPCMBuffer) {
        guard let copied = Self.copyBuffer(buffer) else { return }
        queue.async { [weak self] in
            self?.processOnQueue(buffer: copied)
        }
    }

    private static func copyBuffer(_ src: AVAudioPCMBuffer) -> AVAudioPCMBuffer? {
        let frameCount = src.frameLength
        guard frameCount > 0,
              let dst = AVAudioPCMBuffer(pcmFormat: src.format, frameCapacity: frameCount) else {
            return nil
        }
        dst.frameLength = frameCount
        let srcList = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: src.audioBufferList))
        let dstList = UnsafeMutableAudioBufferListPointer(dst.mutableAudioBufferList)
        let bufferCount = min(srcList.count, dstList.count)
        for idx in 0..<bufferCount {
            let byteCount = min(Int(srcList[idx].mDataByteSize), Int(dstList[idx].mDataByteSize))
            if let sData = srcList[idx].mData, let dData = dstList[idx].mData, byteCount > 0 {
                memcpy(dData, sData, byteCount)
                dstList[idx].mDataByteSize = UInt32(byteCount)
            }
        }
        return dst
    }

    func finishAndClose(completion: @escaping () -> Void) {
        queue.async { [weak self] in
            guard let self else {
                completion()
                return
            }
            if !self.isStopped {
                self.isStopped = true
                if self.recordingMode.includesCleanTrack {
                    let tail = self.processor.flushCleanTail()
                    if !tail.isEmpty {
                        self.writeCleanSamples(tail)
                    }
                }
                try? self.rawWriter?.close()
                try? self.cleanWavWriter?.close()
                self.rawWriter = nil
                self.cleanWavWriter = nil
                self.cleanM4AFile = nil
            }
            completion()
        }
    }

    private func processOnQueue(buffer: AVAudioPCMBuffer) {
        guard !isStopped, !isPausedFlag, buffer.frameLength > 0 else { return }

        guard let monoSamples = extractMonoFloat32(from: buffer), !monoSamples.isEmpty else {
            return
        }

        let processed = processor.process(monoInput: monoSamples, mode: recordingMode)

        do {
            if recordingMode.includesRawTrack, !processed.rawSamples.isEmpty {
                try rawWriter?.write(samples: processed.rawSamples)
            }
            if recordingMode.includesCleanTrack, !processed.cleanSamples.isEmpty {
                writeCleanSamples(processed.cleanSamples)
            }
        } catch {
            onError?("写入音频文件失败: \(error.localizedDescription)")
        }

        let frameIncrement = recordingMode.includesRawTrack
            ? processed.rawSamples.count
            : monoSamples.count
        totalFramesWritten += Int64(frameIncrement)

        let now = CFAbsoluteTimeGetCurrent()
        if now - lastUIPushTime >= 0.05 {
            lastUIPushTime = now
            let elapsed = Double(totalFramesWritten) / targetFormat.sampleRate
            let snapshot = AudioMeterSnapshot(
                rawLevelDB: processed.rawLevelDB,
                cleanLevelDB: processed.cleanLevelDB,
                waveformPeak: processed.waveformPeak,
                elapsedSeconds: elapsed
            )
            onMeterUpdate?(snapshot)
        }
    }

    private func writeCleanSamples(_ samples: [Float]) {
        do {
            if let wavWriter = cleanWavWriter {
                try wavWriter.write(samples: samples)
            } else if let m4aFile = cleanM4AFile {
                let count = AVAudioFrameCount(samples.count)
                guard let outBuffer = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: count),
                      let channel = outBuffer.floatChannelData?[0] else {
                    return
                }
                outBuffer.frameLength = count
                samples.withUnsafeBufferPointer { srcPtr in
                    if let base = srcPtr.baseAddress {
                        channel.update(from: base, count: samples.count)
                    }
                }
                try m4aFile.write(from: outBuffer)
            }
        } catch {
            onError?("写入降噪辅轨失败: \(error.localizedDescription)")
        }
    }

    private func extractMonoFloat32(from buffer: AVAudioPCMBuffer) -> [Float]? {
        let srcFormat = buffer.format
        if srcFormat.sampleRate == targetFormat.sampleRate,
           srcFormat.channelCount == 1,
           srcFormat.commonFormat == .pcmFormatFloat32,
           let ptr = buffer.floatChannelData?[0] {
            return Array(UnsafeBufferPointer(start: ptr, count: Int(buffer.frameLength)))
        }

        if converter == nil || converter?.inputFormat != srcFormat {
            converter = AVAudioConverter(from: srcFormat, to: targetFormat)
        }
        guard let activeConverter = converter else { return nil }

        let ratio = targetFormat.sampleRate / max(srcFormat.sampleRate, 1.0)
        let outCapacity = AVAudioFrameCount(ceil(Double(buffer.frameLength) * ratio)) + 32
        guard let outBuffer = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: outCapacity) else {
            return nil
        }

        var didSupplyInput = false
        var conversionError: NSError?
        let status = activeConverter.convert(to: outBuffer, error: &conversionError) { _, outStatus in
            if didSupplyInput {
                outStatus.pointee = .noDataNow
                return nil
            }
            didSupplyInput = true
            outStatus.pointee = .haveData
            return buffer
        }

        if status == .error || conversionError != nil {
            return nil
        }

        guard outBuffer.frameLength > 0, let outPtr = outBuffer.floatChannelData?[0] else {
            return nil
        }
        return Array(UnsafeBufferPointer(start: outPtr, count: Int(outBuffer.frameLength)))
    }
}

@MainActor
final class AudioRecorderManager: ObservableObject {
    enum RecorderState: Equatable {
        case idle
        case recording
        case paused
    }

    @Published var settings = RecordingSettings() {
        didSet {
            if settings.denoiseStrength != oldValue.denoiseStrength {
                pipeline?.updateDenoiseStrength(settings.denoiseStrength)
            }
        }
    }

    @Published private(set) var state: RecorderState = .idle
    @Published private(set) var elapsedSeconds: TimeInterval = 0
    @Published private(set) var rawLevelDB: Float = -80.0
    @Published private(set) var cleanLevelDB: Float = -80.0
    @Published private(set) var waveformSamples: [Float] = Array(repeating: 0.0, count: 96)

    @Published private(set) var availableDirections: [MicDirectionOption] = [.auto]
    @Published private(set) var availablePolarPatterns: [PolarPatternOption] = [.auto]
    @Published private(set) var activeHardwareSummary: String = "正在检测麦克风..."
    @Published private(set) var availableDiskSpaceText: String = "--"

    @Published var statusBanner: String?
    @Published var errorMessage: String?

    var onRecordingCompleted: (() -> Void)?

    private let audioEngine = AVAudioEngine()
    private var pipeline: RecordingPipeline?
    private var observers: [NSObjectProtocol] = []
    private var diskSpaceTimer: Timer?

    init() {
        registerNotifications()
        refreshHardwareCapabilities()
        refreshDiskSpace()
        startDiskSpaceTimer()
    }

    deinit {
        for observer in observers {
            NotificationCenter.default.removeObserver(observer)
        }
        diskSpaceTimer?.invalidate()
    }

    func refreshHardwareCapabilities() {
        let session = AVAudioSession.sharedInstance()
        let inputs = session.availableInputs ?? []

        if let builtInMic = inputs.first(where: { $0.portType == .builtInMic }) {
            let dataSources = builtInMic.dataSources ?? []
            var directions: [MicDirectionOption] = [.auto]
            for ds in dataSources {
                if let option = MicDirectionOption.from(orientation: ds.orientation),
                   !directions.contains(option) {
                    directions.append(option)
                }
            }
            availableDirections = directions

            let matchedSource = matchingDataSource(in: dataSources, for: settings.micDirection)
                ?? builtInMic.selectedDataSource
                ?? dataSources.first

            var patterns: [PolarPatternOption] = [.auto]
            if let supported = matchedSource?.supportedPolarPatterns {
                for p in supported {
                    if let opt = PolarPatternOption.from(pattern: p), !patterns.contains(opt) {
                        patterns.append(opt)
                    }
                }
            }
            availablePolarPatterns = patterns

            if !availableDirections.contains(settings.micDirection) {
                settings.micDirection = .auto
            }
            if !availablePolarPatterns.contains(settings.polarPattern) {
                settings.polarPattern = .auto
            }

            let sourceName = matchedSource?.dataSourceName ?? builtInMic.portName
            let patternText = matchedSource?.selectedPolarPattern?.rawValue ?? "默认指向"
            activeHardwareSummary = "\(sourceName) · \(patternText)"
        } else {
            availableDirections = [.auto]
            availablePolarPatterns = [.auto]
            settings.micDirection = .auto
            settings.polarPattern = .auto
            let portName = session.currentRoute.inputs.first?.portName ?? "系统默认输入"
            activeHardwareSummary = "\(portName) (标准路由)"
        }
    }

    func startRecording() {
        guard state == .idle else { return }
        errorMessage = nil
        statusBanner = nil

        let handlePermission: (Bool) -> Void = { [weak self] granted in
            Task { @MainActor [weak self] in
                guard let self else { return }
                if granted {
                    self.beginSessionAndStartEngine()
                } else {
                    self.errorMessage = "未获得麦克风权限，请在“系统设置 → 隐私与安全性 → 麦克风”中开启权限。"
                }
            }
        }

        if #available(iOS 17.0, *) {
            AVAudioApplication.requestRecordPermission(completionHandler: handlePermission)
        } else {
            AVAudioSession.sharedInstance().requestRecordPermission(completionHandler: handlePermission)
        }
    }

    func pauseRecording() {
        guard state == .recording else { return }
        audioEngine.pause()
        pipeline?.setPaused(true)
        state = .paused
        statusBanner = "已暂停录制，已录数据与 WAV 文件头已安全保存。"
    }

    func resumeRecording() {
        guard state == .paused else { return }
        do {
            try AVAudioSession.sharedInstance().setActive(true)
            try audioEngine.start()
            pipeline?.setPaused(false)
            state = .recording
            statusBanner = nil
        } catch {
            errorMessage = "恢复录音失败: \(error.localizedDescription)"
        }
    }

    func stopRecording() {
        guard state != .idle else { return }

        audioEngine.inputNode.removeTap(onBus: 0)
        audioEngine.stop()

        let activePipeline = pipeline
        pipeline = nil
        state = .idle
        rawLevelDB = -80.0
        cleanLevelDB = -80.0

        activePipeline?.finishAndClose { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
                self.refreshDiskSpace()
                self.onRecordingCompleted?()
            }
        }
    }

    private func beginSessionAndStartEngine() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(
                .record,
                mode: settings.sessionPreset.avMode,
                options: []
            )
            try session.setPreferredSampleRate(Double(settings.sampleRate.rawValue))
            try session.setPreferredIOBufferDuration(0.02)

            configureBuiltInMicrophone(on: session)
            try session.setActive(true, options: .notifyOthersOnDeactivation)

            refreshHardwareCapabilities()

            let inputNode = audioEngine.inputNode
            inputNode.removeTap(onBus: 0)
            let hwFormat = inputNode.outputFormat(forBus: 0)
            guard hwFormat.sampleRate > 0, hwFormat.channelCount > 0 else {
                errorMessage = "当前音频输入硬件格式无效，请检查麦克风或重启设备。"
                return
            }

            let urls = buildOutputURLs()
            let newPipeline = try RecordingPipeline(
                rawURL: urls.rawURL,
                cleanURL: urls.cleanURL,
                sampleRate: settings.sampleRate.rawValue,
                recordingMode: settings.recordingMode,
                cleanFormat: settings.cleanFormat,
                denoiseStrength: settings.denoiseStrength
            )

            newPipeline.onMeterUpdate = { [weak self] snapshot in
                Task { @MainActor [weak self] in
                    guard let self, self.state == .recording else { return }
                    self.rawLevelDB = snapshot.rawLevelDB
                    self.cleanLevelDB = snapshot.cleanLevelDB
                    self.elapsedSeconds = snapshot.elapsedSeconds
                    self.waveformSamples.removeFirst()
                    self.waveformSamples.append(snapshot.waveformPeak)
                }
            }

            newPipeline.onError = { [weak self] message in
                Task { @MainActor [weak self] in
                    self?.errorMessage = message
                }
            }

            self.pipeline = newPipeline
            self.elapsedSeconds = 0
            self.waveformSamples = Array(repeating: 0.0, count: 96)

            inputNode.installTap(onBus: 0, bufferSize: 2048, format: hwFormat) { buffer, _ in
                newPipeline.enqueue(buffer: buffer)
            }

            audioEngine.prepare()
            try audioEngine.start()
            state = .recording
        } catch {
            audioEngine.inputNode.removeTap(onBus: 0)
            audioEngine.stop()
            pipeline = nil
            state = .idle
            errorMessage = "启动录音失败: \(error.localizedDescription)"
        }
    }

    private func configureBuiltInMicrophone(on session: AVAudioSession) {
        guard let builtInMic = (session.availableInputs ?? []).first(where: { $0.portType == .builtInMic }) else {
            return
        }

        let dataSources = builtInMic.dataSources ?? []
        if let targetSource = matchingDataSource(in: dataSources, for: settings.micDirection) {
            if let desiredPolar = settings.polarPattern.avPolarPattern,
               let supported = targetSource.supportedPolarPatterns,
               supported.contains(desiredPolar) {
                try? targetSource.setPreferredPolarPattern(desiredPolar)
            }
            try? builtInMic.setPreferredDataSource(targetSource)
        } else if let currentSource = builtInMic.selectedDataSource ?? dataSources.first,
                  let desiredPolar = settings.polarPattern.avPolarPattern,
                  let supported = currentSource.supportedPolarPatterns,
                  supported.contains(desiredPolar) {
            try? currentSource.setPreferredPolarPattern(desiredPolar)
            try? builtInMic.setPreferredDataSource(currentSource)
        }

        try? session.setPreferredInput(builtInMic)
    }

    private func matchingDataSource(
        in dataSources: [AVAudioSessionDataSourceDescription],
        for direction: MicDirectionOption
    ) -> AVAudioSessionDataSourceDescription? {
        guard let targetOrientation = direction.avOrientation else {
            return nil
        }
        return dataSources.first { $0.orientation == targetOrientation }
    }

    private func buildOutputURLs() -> (rawURL: URL?, cleanURL: URL?) {
        let docsDir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        let cleanTitle = Self.sanitizeFileName(settings.courseTitle)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyyMMdd_HHmmss"
        let stamp = formatter.string(from: Date())
        let baseName = "\(cleanTitle)_\(stamp)"

        let rawURL = settings.recordingMode.includesRawTrack
            ? docsDir.appendingPathComponent("\(baseName)_asr_raw.wav")
            : nil
        let cleanURL = settings.recordingMode.includesCleanTrack
            ? docsDir.appendingPathComponent("\(baseName)_clean_listen.\(settings.cleanFormat.fileExtension)")
            : nil
        return (rawURL, cleanURL)
    }

    private static func sanitizeFileName(_ rawTitle: String) -> String {
        let trimmed = rawTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        let fallback = trimmed.isEmpty ? "课堂录音" : trimmed
        let invalidChars = CharacterSet(charactersIn: "/\\:*?\"<>|\n\r\t")
        let cleaned = fallback.components(separatedBy: invalidChars).joined(separator: "_")
        return cleaned.isEmpty ? "课堂录音" : cleaned
    }

    private func registerNotifications() {
        let center = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()

        let interruptionObserver = center.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: session,
            queue: .main
        ) { [weak self] notification in
            let typeRaw = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            let optionsRaw = notification.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt
            Task { @MainActor [weak self] in
                self?.handleInterruption(typeRaw: typeRaw, optionsRaw: optionsRaw)
            }
        }

        let routeObserver = center.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: session,
            queue: .main
        ) { [weak self] notification in
            let reasonRaw = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            Task { @MainActor [weak self] in
                self?.handleRouteChange(reasonRaw: reasonRaw)
            }
        }

        observers = [interruptionObserver, routeObserver]
    }

    private func handleInterruption(typeRaw: UInt?, optionsRaw: UInt?) {
        guard let typeRaw,
              let type = AVAudioSession.InterruptionType(rawValue: typeRaw) else {
            return
        }

        switch type {
        case .began:
            if state == .recording {
                pauseRecording()
                statusBanner = "检测到系统音频中断（如来电或闹钟），已自动暂停并保护当前录音。"
            }
        case .ended:
            if state == .paused {
                if let optionsRaw,
                   AVAudioSession.InterruptionOptions(rawValue: optionsRaw).contains(.shouldResume) {
                    statusBanner = "音频中断已结束，点击“继续录制”即可接着录，或点击“停止保存”。"
                } else {
                    statusBanner = "音频中断已结束，可继续录制或点击“停止保存”。"
                }
            }
        @unknown default:
            break
        }
    }

    private func handleRouteChange(reasonRaw: UInt?) {
        refreshHardwareCapabilities()
        guard let reasonRaw,
              let reason = AVAudioSession.RouteChangeReason(rawValue: reasonRaw) else {
            return
        }

        if reason == .oldDeviceUnavailable, state == .recording {
            pauseRecording()
            statusBanner = "外接音频设备已断开，已自动暂停并安全刷新文件头，请确认后继续或保存。"
        }
    }

    private func startDiskSpaceTimer() {
        diskSpaceTimer = Timer.scheduledTimer(withTimeInterval: 10.0, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.refreshDiskSpace()
            }
        }
    }

    func refreshDiskSpace() {
        guard let docsDir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else {
            availableDiskSpaceText = "--"
            return
        }
        do {
            let values = try docsDir.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
            if let bytes = values.volumeAvailableCapacityForImportantUsage {
                let gb = Double(bytes) / 1_073_741_824.0
                if gb >= 1.0 {
                    availableDiskSpaceText = String(format: "%.1f GB 可用", gb)
                } else {
                    let mb = Double(bytes) / 1_048_576.0
                    availableDiskSpaceText = String(format: "%.0f MB 可用", mb)
                }
            }
        } catch {
            availableDiskSpaceText = "--"
        }
    }
}
