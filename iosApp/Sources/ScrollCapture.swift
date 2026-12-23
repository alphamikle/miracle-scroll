import ReplayKit
import SwiftUI

struct ScrollCapture: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        #if os(iOS) && canImport(ScreenCaptureKit) && !targetEnvironment(simulator)
        if #available(iOS 27, *) {
            DisplayCaptureSheet()
        } else {
            replayKitInstructions
        }
        #else
        replayKitInstructions
        #endif
    }

    private var replayKitInstructions: some View {
        CaptureInstructions(disableDismiss: false, dismiss: { dismiss() }) {
            #if targetEnvironment(simulator)
            Label("Screen capture is available on iPhone.", systemImage: "iphone")
                .foregroundStyle(.secondary)
            #else
            HStack(spacing: 12) {
                BroadcastPicker()
                    .frame(width: BroadcastPicker.side, height: BroadcastPicker.side)
                    .background(.quaternary, in: Circle())
                VStack(alignment: .leading, spacing: 3) {
                    Text("Screen Broadcast").font(.headline)
                    Text("Tap the recording button to open the system dialog.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
            #endif
        }
    }
}

struct CaptureInstructions<Controls: View>: View {
    let disableDismiss: Bool
    let dismiss: () -> Void
    @ViewBuilder let controls: () -> Controls

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    Text("Record a scrolling page")
                        .font(.title2.bold())
                        .accessibilityAddTraits(.isHeader)
                    Text("Approve capture, switch to the app you want, and scroll steadily. Stop from the system recording indicator, then return here to review the recording.")
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    controls()
                    Label("Video only. Your recording stays on this iPhone.", systemImage: "lock")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(24)
            }
            .navigationTitle("Capture Scroll")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done", action: dismiss).disabled(disableDismiss)
                }
            }
        }
        .interactiveDismissDisabled(disableDismiss)
    }
}

#if !targetEnvironment(simulator)
@available(iOS, introduced: 17, deprecated: 27)
private struct BroadcastPicker: UIViewRepresentable {
    static let side: CGFloat = 50

    func makeUIView(context: Context) -> RPSystemBroadcastPickerView {
        // ReplayKit lays out its internal button using the initial UIKit frame.
        let picker = RPSystemBroadcastPickerView(frame: CGRect(x: 0, y: 0, width: Self.side, height: Self.side))
        picker.preferredExtension = Bundle.main.bundleIdentifier.map { $0 + ".Broadcast" }
        picker.showsMicrophoneButton = false
        return picker
    }

    func updateUIView(_ uiView: RPSystemBroadcastPickerView, context: Context) {}
}
#endif
