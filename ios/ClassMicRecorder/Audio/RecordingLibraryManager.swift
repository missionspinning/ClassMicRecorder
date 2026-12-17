import AVFoundation
import Combine
import Foundation

@MainActor
final class RecordingLibraryManager: ObservableObject {
    @Published private(set) var sessions: [RecordingSessionItem] = []

    private let fileManager = FileManager.default

    init() {
        reload()
    }

    var documentsDirectory: URL {
        fileManager.urls(for: .documentDirectory, in: .userDomainMask).first!
    }

    func reload() {
        let dir = documentsDirectory
        let resourceKeys: Set<URLResourceKey> = [.fileSizeKey, .creationDateKey, .contentModificationDateKey]
        guard let files = try? fileManager.contentsOfDirectory(
            at: dir,
            includingPropertiesForKeys: Array(resourceKeys),
            options: [.skipsHiddenFiles]
        ) else {
            sessions = []
            return
        }

        struct MutablePair {
            var rawURL: URL?
            var cleanURL: URL?
            var date: Date
            var bytes: Int64
        }

        var grouped: [String: MutablePair] = [:]

        for url in files {
            let ext = url.pathExtension.lowercased()
            guard ext == "wav" || ext == "m4a" else { continue }
            let name = url.lastPathComponent

            let sessionKey: String
            let isRaw: Bool
            if name.hasSuffix("_asr_raw.wav") {
                sessionKey = String(name.dropLast("_asr_raw.wav".count))
                isRaw = true
            } else if name.hasSuffix("_clean_listen.wav") {
                sessionKey = String(name.dropLast("_clean_listen.wav".count))
                isRaw = false
            } else if name.hasSuffix("_clean_listen.m4a") {
                sessionKey = String(name.dropLast("_clean_listen.m4a".count))
                isRaw = false
            } else {
                continue
            }

            let values = try? url.resourceValues(forKeys: resourceKeys)
            let fileSize = Int64(values?.fileSize ?? 0)
            let fileDate = values?.creationDate ?? values?.contentModificationDate ?? Date()

            var entry = grouped[sessionKey] ?? MutablePair(
                rawURL: nil,
                cleanURL: nil,
                date: fileDate,
                bytes: 0
            )
            if isRaw {
                entry.rawURL = url
            } else {
                entry.cleanURL = url
            }
            entry.bytes += fileSize
            if fileDate < entry.date {
                entry.date = fileDate
            }
            grouped[sessionKey] = entry
        }

        let displayFormatter = DateFormatter()
        displayFormatter.locale = Locale(identifier: "zh_CN")
        displayFormatter.dateFormat = "yyyy-MM-dd HH:mm:ss"

        let parsedItems: [RecordingSessionItem] = grouped.map { key, pair in
            let parsed = Self.parseTitleAndDate(from: key, fallbackDate: pair.date)
            let duration = Self.readDuration(url: pair.rawURL ?? pair.cleanURL)
            return RecordingSessionItem(
                id: key,
                title: parsed.title,
                timestampText: displayFormatter.string(from: parsed.date),
                createdAt: parsed.date,
                rawTrackURL: pair.rawURL,
                cleanTrackURL: pair.cleanURL,
                durationSeconds: duration,
                totalBytes: pair.bytes
            )
        }

        sessions = parsedItems.sorted { $0.createdAt > $1.createdAt }
    }

    func delete(session: RecordingSessionItem) {
        if let rawURL = session.rawTrackURL {
            try? fileManager.removeItem(at: rawURL)
        }
        if let cleanURL = session.cleanTrackURL {
            try? fileManager.removeItem(at: cleanURL)
        }
        reload()
    }

    private static func parseTitleAndDate(from sessionKey: String, fallbackDate: Date) -> (title: String, date: Date) {
        // Expected pattern: <courseTitle>_yyyyMMdd_HHmmss
        let parts = sessionKey.split(separator: "_", omittingEmptySubsequences: false)
        if parts.count >= 3 {
            let datePart = String(parts[parts.count - 2])
            let timePart = String(parts[parts.count - 1])
            let candidate = "\(datePart)_\(timePart)"

            let parser = DateFormatter()
            parser.locale = Locale(identifier: "en_US_POSIX")
            parser.dateFormat = "yyyyMMdd_HHmmss"
            if let parsedDate = parser.date(from: candidate) {
                let title = parts.dropLast(2).joined(separator: "_")
                return (title.isEmpty ? "课堂录音" : title, parsedDate)
            }
        }
        return (sessionKey, fallbackDate)
    }

    private static func readDuration(url: URL?) -> TimeInterval {
        guard let url else { return 0 }
        do {
            let audioFile = try AVAudioFile(forReading: url)
            let sampleRate = audioFile.processingFormat.sampleRate
            guard sampleRate > 0 else { return 0 }
            return Double(audioFile.length) / sampleRate
        } catch {
            return 0
        }
    }
}
