import AVFoundation
import Foundation

enum AudioSessionPreset: String, CaseIterable, Identifiable {
    case measurement
    case videoRecording

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .measurement:
            return "测量保真 (measurement)"
        case .videoRecording:
            return "远场增益 (videoRecording)"
        }
    }

    var shortName: String {
        switch self {
        case .measurement:
            return "保真模式"
        case .videoRecording:
            return "远场模式"
        }
    }

    var avMode: AVAudioSession.Mode {
        switch self {
        case .measurement:
            return .measurement
        case .videoRecording:
            return .videoRecording
        }
    }
}

enum MicDirectionOption: String, CaseIterable, Identifiable {
    case auto
    case back
    case front
    case bottom

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .auto:
            return "自动"
        case .back:
            return "后置麦 (对准讲台)"
        case .front:
            return "前置麦"
        case .bottom:
            return "底部麦"
        }
    }

    var avOrientation: AVAudioSession.Orientation? {
        switch self {
        case .auto:
            return nil
        case .back:
            return .back
        case .front:
            return .front
        case .bottom:
            return .bottom
        }
    }

    static func from(orientation: AVAudioSession.Orientation?) -> MicDirectionOption? {
        guard let orientation else { return nil }
        switch orientation {
        case .back:
            return .back
        case .front:
            return .front
        case .bottom:
            return .bottom
        default:
            return nil
        }
    }
}

enum PolarPatternOption: String, CaseIterable, Identifiable {
    case auto
    case cardioid
    case subcardioid
    case omnidirectional

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .auto:
            return "自动"
        case .cardioid:
            return "心形指向 (Cardioid)"
        case .subcardioid:
            return "亚心形 (Subcardioid)"
        case .omnidirectional:
            return "全向 (Omni)"
        }
    }

    var avPolarPattern: AVAudioSession.PolarPattern? {
        switch self {
        case .auto:
            return nil
        case .cardioid:
            return .cardioid
        case .subcardioid:
            return .subcardioid
        case .omnidirectional:
            return .omnidirectional
        }
    }

    static func from(pattern: AVAudioSession.PolarPattern?) -> PolarPatternOption? {
        guard let pattern else { return nil }
        switch pattern {
        case .cardioid:
            return .cardioid
        case .subcardioid:
            return .subcardioid
        case .omnidirectional:
            return .omnidirectional
        default:
            return nil
        }
    }
}

enum SampleRateOption: Int, CaseIterable, Identifiable {
    case hz48000 = 48000
    case hz16000 = 16000

    var id: Int { rawValue }

    var displayName: String {
        switch self {
        case .hz48000:
            return "48,000 Hz (高保真)"
        case .hz16000:
            return "16,000 Hz (轻量)"
        }
    }
}

enum CleanTrackFormat: String, CaseIterable, Identifiable {
    case wav
    case m4a

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .wav:
            return "WAV (无损)"
        case .m4a:
            return "M4A (AAC 128k)"
        }
    }

    var fileExtension: String {
        rawValue
    }
}

enum RecordingMode: String, CaseIterable, Identifiable {
    case dualTrack
    case rawOnly
    case cleanOnly

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .dualTrack:
            return "双轨同步录制"
        case .rawOnly:
            return "仅转录干声轨"
        case .cleanOnly:
            return "仅降噪清晰轨"
        }
    }

    var includesRawTrack: Bool {
        self == .dualTrack || self == .rawOnly
    }

    var includesCleanTrack: Bool {
        self == .dualTrack || self == .cleanOnly
    }
}

enum DenoiseStrength: String, CaseIterable, Identifiable {
    case light
    case standard
    case strong

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .light:
            return "轻度"
        case .standard:
            return "标准"
        case .strong:
            return "增强"
        }
    }

    var overSubtractionAlpha: Float {
        switch self {
        case .light:
            return 1.0
        case .standard:
            return 1.2
        case .strong:
            return 1.5
        }
    }

    var gainFloor: Float {
        switch self {
        case .light:
            return 0.25
        case .standard:
            return 0.18
        case .strong:
            return 0.12
        }
    }
}

struct RecordingSettings {
    var courseTitle: String = "课堂录音"
    var sessionPreset: AudioSessionPreset = .measurement
    var micDirection: MicDirectionOption = .back
    var polarPattern: PolarPatternOption = .cardioid
    var sampleRate: SampleRateOption = .hz48000
    var recordingMode: RecordingMode = .dualTrack
    var cleanFormat: CleanTrackFormat = .wav
    var denoiseStrength: DenoiseStrength = .standard
}

enum TrackKind: String, CaseIterable, Identifiable {
    case raw
    case clean

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .raw:
            return "原声高通轨"
        case .clean:
            return "降噪清晰轨"
        }
    }
}

struct RecordingSessionItem: Identifiable, Hashable {
    let id: String
    let title: String
    let timestampText: String
    let createdAt: Date
    let rawTrackURL: URL?
    let cleanTrackURL: URL?
    let durationSeconds: TimeInterval
    let totalBytes: Int64

    var availableTracks: [TrackKind] {
        var tracks: [TrackKind] = []
        if rawTrackURL != nil { tracks.append(.raw) }
        if cleanTrackURL != nil { tracks.append(.clean) }
        return tracks
    }

    var shareURLs: [URL] {
        [rawTrackURL, cleanTrackURL].compactMap { $0 }
    }
}
