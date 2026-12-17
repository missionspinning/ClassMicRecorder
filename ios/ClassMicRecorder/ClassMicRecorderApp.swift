import SwiftUI

@main
struct ClassMicRecorderApp: App {
    @StateObject private var recorder = AudioRecorderManager()
    @StateObject private var library = RecordingLibraryManager()
    @StateObject private var player = DualTrackAudioPlayer()

    var body: some Scene {
        WindowGroup {
            TabView {
                RecorderView(recorder: recorder)
                    .tabItem {
                        Label("拾音", systemImage: "mic.fill")
                    }

                LibraryView(
                    library: library,
                    player: player,
                    isRecorderBusy: recorder.state != .idle
                )
                .tabItem {
                    Label("录音库", systemImage: "waveform.and.magnifyingglass")
                }
            }
            .onAppear {
                recorder.onRecordingCompleted = {
                    library.reload()
                }
            }
        }
    }
}
