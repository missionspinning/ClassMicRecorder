import SwiftUI
import UIKit

struct RecorderView: View {
    @ObservedObject var recorder: AudioRecorderManager
    @FocusState private var isTitleFocused: Bool

    private var isLockedWhileActive: Bool {
        recorder.state != .idle
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    courseTitleCard
                    statusAndTimerCard
                    WaveformView(
                        samples: recorder.waveformSamples,
                        isRecording: recorder.state == .recording,
                        isPaused: recorder.state == .paused
                    )
                    DualLevelMeterView(
                        showRaw: recorder.settings.recordingMode.includesRawTrack,
                        rawDB: recorder.rawLevelDB,
                        showClean: recorder.settings.recordingMode.includesCleanTrack,
                        cleanDB: recorder.cleanLevelDB
                    )
                    if let banner = recorder.statusBanner {
                        bannerView(text: banner)
                    }
                    controlsSection
                    hardwareParametersCard
                    Spacer(minLength: 16)
                }
                .padding(.horizontal, 16)
                .padding(.top, 12)
            }
            .background(Color(.systemGroupedBackground))
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("课堂拾音")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("完成") {
                        isTitleFocused = false
                    }
                }
            }
            .alert(
                "录音提示",
                isPresented: Binding(
                    get: { recorder.errorMessage != nil },
                    set: { isPresented in
                        if !isPresented { recorder.errorMessage = nil }
                    }
                )
            ) {
                Button("确定", role: .cancel) {
                    recorder.errorMessage = nil
                }
            } message: {
                Text(recorder.errorMessage ?? "")
            }
        }
    }

    private var courseTitleCard: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("课程与周次标题")
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
            TextField("例如：最优化方法 第04周", text: $recorder.settings.courseTitle)
                .textFieldStyle(.roundedBorder)
                .focused($isTitleFocused)
                .disabled(isLockedWhileActive)
        }
        .padding(12)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color(.secondarySystemGroupedBackground))
        )
    }

    private var statusAndTimerCard: some View {
        VStack(spacing: 8) {
            HStack {
                HStack(spacing: 6) {
                    Circle()
                        .fill(statusDotColor)
                        .frame(width: 9, height: 9)
                    Text(statusText)
                        .font(.subheadline.weight(.semibold))
                }
                Spacer()
                Label(recorder.availableDiskSpaceText, systemImage: "internaldrive")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Text(formatDuration(recorder.elapsedSeconds))
                .font(.system(size: 42, weight: .semibold, design: .monospaced))
                .foregroundStyle(.primary)

            HStack(spacing: 6) {
                Image(systemName: "mic.fill")
                    .font(.caption2)
                Text(recorder.activeHardwareSummary)
                    .font(.caption)
                    .lineLimit(1)
            }
            .foregroundStyle(.secondary)
        }
        .padding(14)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color(.secondarySystemGroupedBackground))
        )
    }

    private var controlsSection: some View {
        HStack(spacing: 20) {
            switch recorder.state {
            case .idle:
                Button {
                    isTitleFocused = false
                    recorder.startRecording()
                } label: {
                    HStack(spacing: 10) {
                        Image(systemName: "record.circle.fill")
                            .font(.title2)
                        Text("开始双轨录制")
                            .font(.headline)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
                    .background(Color.red)
                    .foregroundStyle(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

            case .recording:
                Button {
                    recorder.pauseRecording()
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "pause.fill")
                        Text("暂停")
                            .font(.headline)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
                    .background(Color.orange)
                    .foregroundStyle(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

                Button {
                    recorder.stopRecording()
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "stop.fill")
                        Text("停止保存")
                            .font(.headline)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
                    .background(Color.red)
                    .foregroundStyle(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

            case .paused:
                Button {
                    recorder.resumeRecording()
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "play.fill")
                        Text("继续录制")
                            .font(.headline)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
                    .background(Color.accentColor)
                    .foregroundStyle(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

                Button {
                    recorder.stopRecording()
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "stop.fill")
                        Text("停止保存")
                            .font(.headline)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
                    .background(Color.red)
                    .foregroundStyle(.white)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                }
            }
        }
    }

    private var hardwareParametersCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("拾音与降噪参数")
                    .font(.subheadline.weight(.semibold))
                Spacer()
                if isLockedWhileActive {
                    Text("录制中仅支持调整降噪强度")
                        .font(.caption2)
                        .foregroundStyle(.orange)
                }
            }

            VStack(spacing: 10) {
                parameterRow(title: "音频会话模式") {
                    Picker("音频会话模式", selection: $recorder.settings.sessionPreset) {
                        ForEach(AudioSessionPreset.allCases) { preset in
                            Text(preset.displayName).tag(preset)
                        }
                    }
                    .pickerStyle(.menu)
                    .disabled(isLockedWhileActive)
                }

                Divider()

                parameterRow(title: "硬件麦克风方向") {
                    Picker("硬件麦克风方向", selection: $recorder.settings.micDirection) {
                        ForEach(recorder.availableDirections) { dir in
                            Text(dir.displayName).tag(dir)
                        }
                    }
                    .pickerStyle(.menu)
                    .disabled(isLockedWhileActive)
                }

                Divider()

                parameterRow(title: "波束指向模式") {
                    Picker("波束指向模式", selection: $recorder.settings.polarPattern) {
                        ForEach(recorder.availablePolarPatterns) { pattern in
                            Text(pattern.displayName).tag(pattern)
                        }
                    }
                    .pickerStyle(.menu)
                    .disabled(isLockedWhileActive)
                }

                Divider()

                parameterRow(title: "录制轨道模式") {
                    Picker("录制轨道模式", selection: $recorder.settings.recordingMode) {
                        ForEach(RecordingMode.allCases) { mode in
                            Text(mode.displayName).tag(mode)
                        }
                    }
                    .pickerStyle(.menu)
                    .disabled(isLockedWhileActive)
                }

                Divider()

                parameterRow(title: "采样率") {
                    Picker("采样率", selection: $recorder.settings.sampleRate) {
                        ForEach(SampleRateOption.allCases) { rate in
                            Text(rate.displayName).tag(rate)
                        }
                    }
                    .pickerStyle(.menu)
                    .disabled(isLockedWhileActive)
                }

                if recorder.settings.recordingMode.includesCleanTrack {
                    Divider()

                    parameterRow(title: "清晰轨封装") {
                        Picker("清晰轨封装", selection: $recorder.settings.cleanFormat) {
                            ForEach(CleanTrackFormat.allCases) { fmt in
                                Text(fmt.displayName).tag(fmt)
                            }
                        }
                        .pickerStyle(.menu)
                        .disabled(isLockedWhileActive)
                    }

                    Divider()

                    VStack(alignment: .leading, spacing: 6) {
                        Text("辅轨谱减降噪强度")
                            .font(.subheadline)
                        Picker("辅轨谱减降噪强度", selection: $recorder.settings.denoiseStrength) {
                            ForEach(DenoiseStrength.allCases) { strength in
                                Text(strength.displayName).tag(strength)
                            }
                        }
                        .pickerStyle(.segmented)
                    }
                }
            }
        }
        .padding(14)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color(.secondarySystemGroupedBackground))
        )
    }

    private func parameterRow<Content: View>(
        title: String,
        @ViewBuilder content: () -> Content
    ) -> some View {
        HStack {
            Text(title)
                .font(.subheadline)
            Spacer()
            content()
        }
    }

    private func bannerView(text: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(.orange)
            Text(text)
                .font(.caption)
                .foregroundStyle(.primary)
            Spacer()
        }
        .padding(10)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color.orange.opacity(0.14))
        )
    }

    private var statusDotColor: Color {
        switch recorder.state {
        case .idle:
            return .secondary
        case .recording:
            return .red
        case .paused:
            return .orange
        }
    }

    private var statusText: String {
        switch recorder.state {
        case .idle:
            return "就绪"
        case .recording:
            return "正在双轨拾音"
        case .paused:
            return "已暂停"
        }
    }

    private func formatDuration(_ seconds: TimeInterval) -> String {
        let total = max(0, Int(seconds))
        let hrs = total / 3600
        let mins = (total % 3600) / 60
        let secs = total % 60
        return String(format: "%02d:%02d:%02d", hrs, mins, secs)
    }
}
