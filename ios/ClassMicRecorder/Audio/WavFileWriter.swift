import Foundation

struct WavHeaderInfo: Equatable {
    let chunkID: String
    let riffSize: UInt32
    let format: String
    let subchunk1ID: String
    let subchunk1Size: UInt32
    let audioFormat: UInt16
    let numChannels: UInt16
    let sampleRate: UInt32
    let byteRate: UInt32
    let blockAlign: UInt16
    let bitsPerSample: UInt16
    let subchunk2ID: String
    let dataSize: UInt32
}

/// Crash-safe 16-bit PCM mono WAV writer that flushes RIFF/data header lengths every 5 seconds
/// so recorded audio remains playable even if the app is terminated or battery runs out.
final class WavFileWriter {
    enum WriterError: LocalizedError {
        case cannotCreateFile(URL)
        case invalidHeaderData

        var errorDescription: String? {
            switch self {
            case .cannotCreateFile(let url):
                return "无法创建录音文件: \(url.lastPathComponent)"
            case .invalidHeaderData:
                return "无效的 WAV 文件头"
            }
        }
    }

    let url: URL
    let sampleRate: Int
    let channels: Int

    private var fileHandle: FileHandle?
    private var dataByteCount: UInt64 = 0
    private var samplesSinceHeaderFlush: Int = 0
    private let flushIntervalSamples: Int
    private var isClosed: Bool = false

    init(url: URL, sampleRate: Int, channels: Int = 1) throws {
        self.url = url
        self.sampleRate = sampleRate
        self.channels = channels
        self.flushIntervalSamples = max(sampleRate * 5, 1)

        if FileManager.default.fileExists(atPath: url.path) {
            try FileManager.default.removeItem(at: url)
        }
        guard FileManager.default.createFile(atPath: url.path, contents: nil) else {
            throw WriterError.cannotCreateFile(url)
        }

        let handle = try FileHandle(forWritingTo: url)
        self.fileHandle = handle
        let initialHeader = Self.makeHeaderData(
            sampleRate: UInt32(sampleRate),
            channels: UInt16(channels),
            dataSize: 0
        )
        try handle.write(contentsOf: initialHeader)
        try handle.synchronize()
    }

    deinit {
        try? close()
    }

    func write(samples: [Float]) throws {
        guard !isClosed, let handle = fileHandle, !samples.isEmpty else { return }

        var pcm = [Int16](repeating: 0, count: samples.count)
        for i in samples.indices {
            let x = samples[i]
            if !x.isFinite {
                pcm[i] = 0
            } else {
                let clamped = max(-1.0, min(1.0, x))
                let scaled = (clamped * 32767.0).rounded()
                pcm[i] = Int16(max(-32768.0, min(32767.0, scaled)))
            }
        }

        let leSamples = pcm.map { $0.littleEndian }
        let data = leSamples.withUnsafeBytes { Data($0) }

        try handle.write(contentsOf: data)
        dataByteCount += UInt64(data.count)
        samplesSinceHeaderFlush += samples.count

        if samplesSinceHeaderFlush >= flushIntervalSamples {
            try flushHeader()
            samplesSinceHeaderFlush = 0
        }
    }

    func flushHeader() throws {
        guard !isClosed, let handle = fileHandle else { return }
        let safeDataSize = UInt32(min(dataByteCount, UInt64(UInt32.max - 36)))
        let riffSize = safeDataSize &+ 36

        try handle.seek(toOffset: 4)
        try handle.write(contentsOf: Self.uint32Data(riffSize))
        try handle.seek(toOffset: 40)
        try handle.write(contentsOf: Self.uint32Data(safeDataSize))
        try handle.synchronize()
        try handle.seekToEnd()
    }

    func close() throws {
        guard !isClosed else { return }
        defer {
            isClosed = true
            fileHandle = nil
        }
        try flushHeader()
        try fileHandle?.close()
    }

    static func makeHeaderData(sampleRate: UInt32, channels: UInt16, dataSize: UInt32) -> Data {
        let bitsPerSample: UInt16 = 16
        let blockAlign: UInt16 = channels * (bitsPerSample / 8)
        let byteRate: UInt32 = sampleRate * UInt32(blockAlign)
        let riffSize: UInt32 = dataSize &+ 36

        var data = Data(capacity: 44)
        data.append(contentsOf: "RIFF".utf8)
        data.append(uint32Data(riffSize))
        data.append(contentsOf: "WAVE".utf8)
        data.append(contentsOf: "fmt ".utf8)
        data.append(uint32Data(16))
        data.append(uint16Data(1)) // PCM
        data.append(uint16Data(channels))
        data.append(uint32Data(sampleRate))
        data.append(uint32Data(byteRate))
        data.append(uint16Data(blockAlign))
        data.append(uint16Data(bitsPerSample))
        data.append(contentsOf: "data".utf8)
        data.append(uint32Data(dataSize))
        return data
    }

    static func readHeader(at url: URL) throws -> WavHeaderInfo {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        guard let header = try handle.read(upToCount: 44), header.count == 44 else {
            throw WriterError.invalidHeaderData
        }

        func ascii(_ range: Range<Int>) -> String {
            String(data: header.subdata(in: range), encoding: .ascii) ?? ""
        }

        func u16(_ offset: Int) -> UInt16 {
            header.subdata(in: offset..<(offset + 2)).withUnsafeBytes {
                UInt16(littleEndian: $0.load(as: UInt16.self))
            }
        }

        func u32(_ offset: Int) -> UInt32 {
            header.subdata(in: offset..<(offset + 4)).withUnsafeBytes {
                UInt32(littleEndian: $0.load(as: UInt32.self))
            }
        }

        return WavHeaderInfo(
            chunkID: ascii(0..<4),
            riffSize: u32(4),
            format: ascii(8..<12),
            subchunk1ID: ascii(12..<16),
            subchunk1Size: u32(16),
            audioFormat: u16(20),
            numChannels: u16(22),
            sampleRate: u32(24),
            byteRate: u32(28),
            blockAlign: u16(32),
            bitsPerSample: u16(34),
            subchunk2ID: ascii(36..<40),
            dataSize: u32(40)
        )
    }

    private static func uint16Data(_ value: UInt16) -> Data {
        var le = value.littleEndian
        return Data(bytes: &le, count: 2)
    }

    private static func uint32Data(_ value: UInt32) -> Data {
        var le = value.littleEndian
        return Data(bytes: &le, count: 4)
    }
}
