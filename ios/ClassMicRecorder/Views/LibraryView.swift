import SwiftUI
import UIKit

struct LibraryView: View {
    @ObservedObject var library: RecordingLibraryManager
    @ObservedObject var player: DualTrackAudioPlayer
    let isRecorderBusy: Bool

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                List {
                    Section {
                        HStack(alignment: .top, spacing: 10) {
                            Image(systemName: "folder.badge.person.crop")
                                .foregroundStyle(Color.accentColor)
                                .font(.title3)
                            VStack(alignment: .leading, spacing: 3) {
                                Text("文件已开放系统共享")
                                    .font(.subheadline.weight(.semibold))
                                Text("可在“文件 App → 我的 iPhone → 课堂拾音”直接查看全部双轨文件，或点击下方分享图标一键上传 Google Drive / AirDrop。")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .padding(.vertical, 4)
                    }

                    if library.sessions.isEmpty {
                        Section {
                            VStack(spacing: 8) {
                                Image(systemName: "waveform.slash")
                                    .font(.largeTitle)
                                    .foregroundStyle(.secondary)
                                Text("暂无课堂录音")
                                    .font(.headline)
                                Text("切换到“拾音”页录制课程后，主轨与降噪辅轨会自动配对显示在此处。")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .multilineTextAlignment(.center)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 32)
                        }
                    } else {
                        Section("已录制场次 (\(library.sessions.count))") {
                            ForEach(library.sessions) { session in
                                sessionRow(session)
                            }
                            .onDelete { offsets in
                                for index in offsets {
                                    let target = library.sessions[index]
                                    if player.currentSession?.id == target.id {
                                        player.stop()
                                    }
                                    library.delete(session: target)
                                }
                            }
                        }
                    }
                }
                .refreshable {
                    library.reload()
                }

                if let activeSession = player.currentSession {
                    miniPlayerBar(session: activeSession)
                }
            }
            .navigationTitle("双轨录音库")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        library.reload()
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                }
            }
            .alert(
                "播放提示",
                isPresented: Binding(
                    get: { player.errorMessage != nil },
                    set: { isPresented in
                        if !isPresented { player.errorMessage = nil }
                    }
                )
            ) {
                Button("确定", role: .cancel) {
                    player.errorMessage = nil
                }
            } message: {
                Text(player.errorMessage ?? "")
            }
        }
    }

    private func sessionRow(_ session: RecordingSessionItem) -> some View {
        let isCurrent = player.currentSession?.id == session.id

        return VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(session.title)
                        .font(.headline)
                        .foregroundStyle(isCurrent ? Color.accentColor : .primary)
                    Text(session.timestampText)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                if !session.shareURLs.isEmpty {
                    ShareLink(items: session.shareURLs) {
                        Image(systemName: "square.and.arrow.up")
                            .font(.body)
                            .padding(6)
                    }
                    .buttonStyle(.borderless)
                }
            }

            HStack(spacing: 8) {
                if session.rawTrackURL != nil {
                    trackBadge(text: "主轨 WAV", color: .blue)
                }
                if let cleanURL = session.cleanTrackURL {
                    let ext = cleanURL.pathExtension.uppercased()
                    trackBadge(text: "降噪 \(ext)", color: .teal)
                }
                Spacer()
                Text("\(formatDuration(session.durationSeconds)) · \(formatBytes(session.totalBytes))")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)
            }

            HStack(spacing: 10) {
                Button {
                    if isRecorderBusy {
                        player.errorMessage = "当前正在录音中，请先停止录音后再进行对比试听。"
                    } else {
                        player.play(session: session)
                    }
                } label: {
                    Label(
                        isCurrent && player.isPlaying ? "暂停试听" : "对比试听",
                        systemImage: isCurrent && player.isPlaying ? "pause.circle.fill" : "play.circle.fill"
                    )
                    .font(.subheadline.weight(.medium))
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.small)

                if isCurrent && session.availableTracks.count > 1 {
                    Button {
                        let next: TrackKind = (player.activeTrack == .clean) ? .raw : .clean
                        player.switchTrack(to: next)
                    } label: {
                        Label(
                            player.activeTrack == .clean ? "切至原声轨" : "切至降噪轨",
                            systemImage: "arrow.left.arrow.right"
                        )
                        .font(.caption.weight(.medium))
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                }
            }
        }
        .padding(.vertical, 4)
    }

    private func miniPlayerBar(session: RecordingSessionItem) -> some View {
        VStack(spacing: 8) {
            Divider()
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(session.title)
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(1)
                    Text("当前轨道: \(player.activeTrack.displayName)")
                        .font(.caption)
                        .foregroundStyle(player.activeTrack == .clean ? .teal : .blue)
                }
                Spacer()

                if session.availableTracks.count > 1 {
                    Picker(
                        "试听轨道",
                        selection: Binding(
                            get: { player.activeTrack },
                            set: { newTrack in
                                player.switchTrack(to: newTrack)
                            }
                        )
                    ) {
                        ForEach(session.availableTracks) { track in
                            Text(track == .raw ? "原声轨" : "降噪轨").tag(track)
                        }
                    }
                    .pickerStyle(.segmented)
                    .frame(width: 150)
                }

                Button {
                    player.togglePlayPause()
                } label: {
                    Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                        .font(.title3)
                        .frame(width: 36, height: 36)
                }
            }

            HStack(spacing: 8) {
                Text(formatDuration(player.currentTime))
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
                Slider(
                    value: Binding(
                        get: { player.currentTime },
                        set: { newVal in player.seek(to: newVal) }
                    ),
                    in: 0...max(player.duration, 0.1)
                )
                Text(formatDuration(player.duration))
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 10)
        .background(Color(.secondarySystemGroupedBackground))
    }

    private func trackBadge(text: String, color: Color) -> some View {
        Text(text)
            .font(.caption2.weight(.semibold))
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(color.opacity(0.14))
            .foregroundStyle(color)
            .clipShape(Capsule())
    }

    private func formatDuration(_ seconds: TimeInterval) -> String {
        let total = max(0, Int(seconds))
        let hrs = total / 3600
        let mins = (total % 3600) / 60
        let secs = total % 60
        if hrs > 0 {
            return String(format: "%d:%02d:%02d", hrs, mins, secs)
        }
        return String(format: "%02d:%02d", mins, secs)
    }

    private func formatBytes(_ bytes: Int64) -> String {
        let formatter = ByteCountFormatter()
        formatter.allowedUnits = [.useMB, .useKB]
        formatter.countStyle = .file
        return formatter.string(fromByteCount: bytes)
    }
}
