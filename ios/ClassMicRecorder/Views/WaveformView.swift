import SwiftUI
import UIKit

struct WaveformView: View {
    let samples: [Float]
    let isRecording: Bool
    let isPaused: Bool

    var body: some View {
        Canvas { context, size in
            let midY = size.height / 2.0
            let count = max(samples.count, 1)
            let stepX = size.width / CGFloat(count)
            let barWidth = max(2.0, stepX * 0.62)

            // Center baseline
            var baseline = Path()
            baseline.move(to: CGPoint(x: 0, y: midY))
            baseline.addLine(to: CGPoint(x: size.width, y: midY))
            context.stroke(baseline, with: .color(.secondary.opacity(0.25)), lineWidth: 1)

            let barColor: Color = {
                if isRecording { return .accentColor }
                if isPaused { return .orange }
                return .secondary.opacity(0.45)
            }()

            for (index, amp) in samples.enumerated() {
                let normalized = CGFloat(max(0.03, min(1.0, pow(Double(amp), 0.6))))
                let barHeight = max(3.0, normalized * (size.height - 8.0))
                let x = CGFloat(index) * stepX + (stepX - barWidth) * 0.5
                let y = midY - barHeight * 0.5
                let rect = CGRect(x: x, y: y, width: barWidth, height: barHeight)
                let rounded = Path(roundedRect: rect, cornerRadius: barWidth * 0.5)
                context.fill(rounded, with: .color(barColor))
            }
        }
        .frame(height: 88)
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color(.secondarySystemGroupedBackground))
        )
    }
}

struct DualLevelMeterView: View {
    let showRaw: Bool
    let rawDB: Float
    let showClean: Bool
    let cleanDB: Float

    var body: some View {
        VStack(spacing: 8) {
            if showRaw {
                MeterBarRow(title: "主轨 (高保真)", dbValue: rawDB, tint: .blue)
            }
            if showClean {
                MeterBarRow(title: "辅轨 (降噪清晰)", dbValue: cleanDB, tint: .teal)
            }
        }
        .padding(12)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color(.secondarySystemGroupedBackground))
        )
    }
}

private struct MeterBarRow: View {
    let title: String
    let dbValue: Float
    let tint: Color

    private var normalizedFill: CGFloat {
        let clamped = max(-60.0, min(0.0, dbValue))
        return CGFloat((clamped + 60.0) / 60.0)
    }

    private var barColor: Color {
        if dbValue > -3.0 { return .red }
        if dbValue > -12.0 { return .orange }
        return tint
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(title)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                Text(String(format: "%.1f dBFS", dbValue))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(dbValue > -3.0 ? .red : .secondary)
            }

            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(Color.secondary.opacity(0.18))
                    Capsule()
                        .fill(barColor)
                        .frame(width: max(4, geo.size.width * normalizedFill))
                        .animation(.linear(duration: 0.06), value: normalizedFill)
                }
            }
            .frame(height: 8)
        }
    }
}
