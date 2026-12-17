import AVFoundation
import Combine
import Foundation

@MainActor
final class DualTrackAudioPlayer: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published private(set) var currentSession: RecordingSessionItem?
    @Published private(set) var activeTrack: TrackKind = .clean
    @Published private(set) var isPlaying: Bool = false
    @Published private(set) var currentTime: TimeInterval = 0
    @Published private(set) var duration: TimeInterval = 0
    @Published var errorMessage: String?

    private var player: AVAudioPlayer?
    private var progressTimer: Timer?

    deinit {
        progressTimer?.invalidate()
    }

    func play(session: RecordingSessionItem, track: TrackKind? = nil) {
        let chosenTrack: TrackKind
        if let track, url(for: track, in: session) != nil {
            chosenTrack = track
        } else if session.cleanTrackURL != nil {
            chosenTrack = .clean
        } else {
            chosenTrack = .raw
        }

        if currentSession?.id == session.id, activeTrack == chosenTrack, player != nil {
            togglePlayPause()
            return
        }

        currentSession = session
        activeTrack = chosenTrack
        loadAndStart(at: 0, shouldAutoPlay: true)
    }

    func switchTrack(to newTrack: TrackKind) {
        guard let session = currentSession,
              newTrack != activeTrack,
              url(for: newTrack, in: session) != nil else {
            return
        }
        let savedTime = player?.currentTime ?? currentTime
        let wasPlaying = isPlaying
        activeTrack = newTrack
        loadAndStart(at: savedTime, shouldAutoPlay: wasPlaying)
    }

    func togglePlayPause() {
        guard let player else { return }
        if player.isPlaying {
            player.pause()
            isPlaying = false
            stopTimer()
        } else {
            activatePlaybackSession()
            if player.play() {
                isPlaying = true
                startTimer()
            }
        }
    }

    func seek(to time: TimeInterval) {
        guard let player else { return }
        let clamped = max(0, min(time, player.duration))
        player.currentTime = clamped
        currentTime = clamped
    }

    func stop() {
        stopTimer()
        player?.stop()
        player = nil
        isPlaying = false
        currentTime = 0
        duration = 0
        currentSession = nil
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.isPlaying = false
            self.currentTime = 0
            self.stopTimer()
        }
    }

    private func loadAndStart(at startTime: TimeInterval, shouldAutoPlay: Bool) {
        guard let session = currentSession,
              let targetURL = url(for: activeTrack, in: session) else {
            return
        }

        stopTimer()
        player?.stop()

        do {
            activatePlaybackSession()
            let newPlayer = try AVAudioPlayer(contentsOf: targetURL)
            newPlayer.delegate = self
            newPlayer.prepareToPlay()
            let safeSeek = max(0, min(startTime, newPlayer.duration))
            newPlayer.currentTime = safeSeek

            self.player = newPlayer
            self.duration = newPlayer.duration
            self.currentTime = safeSeek

            if shouldAutoPlay {
                if newPlayer.play() {
                    self.isPlaying = true
                    startTimer()
                }
            } else {
                self.isPlaying = false
            }
        } catch {
            self.isPlaying = false
            self.errorMessage = "无法播放音频: \(error.localizedDescription)"
        }
    }

    private func activatePlaybackSession() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [])
        try? session.setActive(true)
    }

    private func url(for track: TrackKind, in session: RecordingSessionItem) -> URL? {
        switch track {
        case .raw:
            return session.rawTrackURL
        case .clean:
            return session.cleanTrackURL
        }
    }

    private func startTimer() {
        stopTimer()
        progressTimer = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self, let player = self.player else { return }
                self.currentTime = player.currentTime
                self.isPlaying = player.isPlaying
            }
        }
    }

    private func stopTimer() {
        progressTimer?.invalidate()
        progressTimer = nil
    }
}
