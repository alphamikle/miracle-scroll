#if os(iOS) && canImport(ScreenCaptureKit) && !targetEnvironment(simulator)
import AVFoundation
@preconcurrency import ScreenCaptureKit
import SwiftUI

@available(iOS 27, *)
@MainActor
final class DisplayCapture: NSObject, ObservableObject {
    let lifecycle = ScreenCaptureLifecycle()
    private let picker = SCContentSharingPicker.shared
    private var pickerID: UUID?
    private var stream: SCStream?
    private var output: SCRecordingOutput?
    private var finalizationTimeout: Task<Void, Never>?

    func presentPicker() {
        guard let id = lifecycle.begin() else { return }
        guard picker.isAvailable else {
            lifecycle.fail(id, message: "Screen capture isn’t available. Check screen recording access for Miracle Scroll.")
            return
        }
        pickerID = id
        var configuration = SCContentSharingPickerConfiguration()
        configuration.showsMicrophoneControl = false
        configuration.showsCameraControl = false
        picker.defaultConfiguration = configuration
        picker.add(self)
        picker.isActive = true
        picker.present()
    }

    func stop() async {
        guard let stream, let id = lifecycle.phase.id, lifecycle.beginFinishing(id) else { return }
        armFinalizationTimeout(for: id)
        do {
            // ScreenCaptureKit also finalizes the attached recording output.
            try await stream.stopCapture()
        } catch {
            if self.stream === stream, !Self.userStopped(error) {
                finishWithError(id, message: error.localizedDescription)
            }
        }
    }

    private func start(_ filter: SCContentFilter) async {
        guard let id = pickerID, lifecycle.phase == .choosing(id) else { return }
        do {
            guard let movie = try lifecycle.selectDisplay(for: id) else { return }
            let configuration = SCStreamConfiguration()
            configuration.capturesAudio = false
            let stream = SCStream(filter: filter, configuration: configuration, delegate: self)
            let recording = SCRecordingOutputConfiguration()
            recording.outputURL = movie
            let output = SCRecordingOutput(configuration: recording, delegate: self)
            try stream.addRecordingOutput(output)
            self.stream = stream
            self.output = output
            try await stream.startCapture()
        } catch {
            if lifecycle.phase.id == id { finishWithError(id, message: error.localizedDescription) }
        }
    }

    private func armFinalizationTimeout(for id: UUID) {
        guard finalizationTimeout == nil else { return }
        finalizationTimeout = Task { [weak self] in
            do {
                try await Task.sleep(for: .seconds(15))
                guard let self, self.lifecycle.phase == .finishing(id) else { return }
                self.finishWithError(id, message: "The recording didn’t finish saving. Try another capture.")
            } catch {}
        }
    }

    private func releaseSession() {
        finalizationTimeout?.cancel()
        finalizationTimeout = nil
        picker.remove(self)
        picker.isActive = false
        pickerID = nil
        output = nil
        if let stream {
            self.stream = nil
            Task { try? await stream.stopCapture() }
        }
    }

    private func finishWithError(_ id: UUID, message: String) {
        releaseSession()
        lifecycle.fail(id, message: message)
    }

    private static func userStopped(_ error: Error) -> Bool {
        let error = error as NSError
        return error.domain == SCStreamErrorDomain && error.code == SCStreamError.userStopped.rawValue
    }
}

@available(iOS 27, *)
extension DisplayCapture: SCContentSharingPickerObserver, SCStreamDelegate, SCRecordingOutputDelegate {
    nonisolated func contentSharingPicker(_ picker: SCContentSharingPicker, didUpdateWith filter: SCContentFilter,
                                         for stream: SCStream?) {
        guard stream == nil else { return }
        Task { @MainActor in await start(filter) }
    }

    nonisolated func contentSharingPicker(_ picker: SCContentSharingPicker, didCancelFor stream: SCStream?) {
        guard stream == nil else { return }
        Task { @MainActor in
            guard let id = pickerID, lifecycle.phase == .choosing(id) else { return }
            releaseSession()
            lifecycle.cancelPicker(id)
        }
    }

    nonisolated func contentSharingPickerStartDidFailWithError(_ error: Error) {
        Task { @MainActor in
            guard let id = pickerID, lifecycle.phase == .choosing(id) else { return }
            finishWithError(id, message: error.localizedDescription)
        }
    }

    nonisolated func recordingOutputDidStartRecording(_ recordingOutput: SCRecordingOutput) {
        Task { @MainActor in
            guard recordingOutput === output, let id = lifecycle.phase.id else { return }
            lifecycle.didStartRecording(id)
        }
    }

    nonisolated func recordingOutputDidFinishRecording(_ recordingOutput: SCRecordingOutput) {
        Task { @MainActor in
            guard recordingOutput === output, let id = lifecycle.phase.id else { return }
            releaseSession()
            lifecycle.complete(id)
        }
    }

    nonisolated func recordingOutput(_ recordingOutput: SCRecordingOutput, didFailWithError error: Error) {
        Task { @MainActor in
            guard recordingOutput === output, let id = lifecycle.phase.id else { return }
            finishWithError(id, message: error.localizedDescription)
        }
    }

    nonisolated func stream(_ stream: SCStream, didStopWithError error: Error) {
        Task { @MainActor in
            guard stream === self.stream, let id = lifecycle.phase.id else { return }
            if Self.userStopped(error) {
                self.stream = nil
                _ = lifecycle.beginFinishing(id)
                armFinalizationTimeout(for: id)
            } else {
                finishWithError(id, message: error.localizedDescription)
            }
        }
    }
}

@available(iOS 27, *)
struct DisplayCaptureSheet: View {
    @StateObject private var capture = DisplayCapture()

    var body: some View {
        DisplayCaptureControls(capture: capture, lifecycle: capture.lifecycle)
    }
}

@available(iOS 27, *)
private struct DisplayCaptureControls: View {
    let capture: DisplayCapture
    @ObservedObject var lifecycle: ScreenCaptureLifecycle
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        CaptureInstructions(disableDismiss: lifecycle.phase != .idle, dismiss: { dismiss() }) {
            switch lifecycle.phase {
            case .idle:
                Button("Start Screen Capture", systemImage: "record.circle", action: capture.presentPicker)
                    .buttonStyle(.borderedProminent)
            case .choosing:
                ProgressView("Waiting for permission…")
            case .starting:
                ProgressView("Starting capture…")
            case .recording:
                Button("Stop Capture", systemImage: "stop.circle", role: .destructive) {
                    Task { await capture.stop() }
                }
                .buttonStyle(.bordered)
            case .finishing:
                ProgressView("Saving recording…")
            case .ready:
                Label("Recording ready", systemImage: "checkmark.circle")
            }
            if let error = lifecycle.errorMessage {
                Text(error).font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}
#endif
