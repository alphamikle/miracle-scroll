import PhotosUI
import SwiftUI

struct WatermarkSettings: View {
    var onSaved: () -> Void = {}
    @Environment(\.dismiss) private var dismiss
    @State private var profile = WatermarkProfile()
    @State private var loaded = false
    @State private var importing = false
    @State private var errorMessage: String?

    var body: some View {
        Form {
            Section {
                Toggle("Add Watermarks", isOn: $profile.enabled)
                if profile.enabled {
                    Toggle("Top", isOn: $profile.showTop)
                    Toggle("Bottom", isOn: $profile.showBottom)
                    if profile.showTop || profile.showBottom {
                        Toggle("Use Same Logo and Text", isOn: $profile.linked)
                    }
                }
            }
            if profile.upper != nil || profile.lower != nil {
                Section("Preview") {
                    if let preview = try? Watermarks.compose(Self.sample, profile: profile) {
                        Image(decorative: preview, scale: 1)
                            .resizable()
                            .scaledToFit()
                            .accessibilityLabel("Watermark preview")
                    } else {
                        Text("Preview unavailable").foregroundStyle(.secondary)
                    }
                }
                if profile.linked {
                    editor("Logo and Text", content: $profile.top)
                } else {
                    if profile.showTop { editor("Top Watermark", content: $profile.top) }
                    if profile.showBottom { editor("Bottom Watermark", content: $profile.bottom) }
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .disabled(!loaded || importing)
        .navigationTitle("Watermarks")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                if importing {
                    ProgressView()
                } else {
                    Button("Save") {
                        do {
                            try profile.save()
                            onSaved()
                            dismiss()
                        } catch {
                            errorMessage = error.localizedDescription
                        }
                    }
                    .disabled(!loaded || !profile.canSave)
                }
            }
        }
        .task {
            guard !loaded else { return }
            do {
                profile = try WatermarkProfile.load()
                loaded = true
            } catch {
                errorMessage = error.localizedDescription
            }
        }
        .alert("Watermarks", isPresented: Binding(
            get: { errorMessage != nil }, set: { if !$0 { errorMessage = nil } }
        )) {
            Button("OK") { if !loaded { dismiss() } }
        } message: {
            Text(errorMessage ?? "")
        }
    }

    private func editor(_ title: String, content: Binding<WatermarkProfile.Content>) -> some View {
        Section {
            TextField("Watermark text", text: content.text, axis: .vertical)
                .lineLimit(1...3)
                .onChange(of: content.wrappedValue.text) { _, value in
                    if value.count > 4096 { content.wrappedValue.text = String(value.prefix(4096)) }
                }
            LogoPicker(logo: content.logo, importing: $importing, errorMessage: $errorMessage)
            if content.wrappedValue.logo != nil {
                Button("Use Default Logo") { content.wrappedValue.logo = nil }
            }
        } header: {
            Text(title)
        } footer: {
            if content.wrappedValue.isBlank {
                Text("Enter watermark text to save.").foregroundStyle(.red)
            } else {
                Text("The watermark shows up to three lines of text.")
            }
        }
    }

    private static let sample: CGImage = {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let size = CGSize(width: 1080, height: 384)
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { drawing in
            UIColor.secondarySystemBackground.setFill()
            drawing.fill(CGRect(origin: .zero, size: size))
            UIColor.tertiaryLabel.setFill()
            for (index, width) in [500, 920, 860, 620].enumerated() {
                let rect = CGRect(x: 64, y: 72 + index * 68, width: width, height: 32)
                UIBezierPath(roundedRect: rect, cornerRadius: 16).fill()
            }
        }.cgImage!
    }()
}

private struct LogoPicker: View {
    @Binding var logo: Data?
    @Binding var importing: Bool
    @Binding var errorMessage: String?
    @State private var selection: PhotosPickerItem?

    var body: some View {
        PhotosPicker(selection: $selection, matching: .images) {
            HStack {
                if let logo, let image = UIImage(data: logo) {
                    Image(uiImage: image)
                        .resizable()
                        .scaledToFit()
                        .frame(width: 36, height: 36)
                        .accessibilityHidden(true)
                } else {
                    Image(systemName: "photo")
                }
                Text(logo == nil ? "Choose Logo" : "Replace Logo")
            }
        }
        .task(id: selection) {
            guard let selection else { return }
            importing = true
            defer {
                importing = false
                self.selection = nil
            }
            do {
                guard let data = try await selection.loadTransferable(type: Data.self)
                else { throw Watermarks.Failure.logo }
                let result = try await Self.resize(data)
                try Task.checkCancellation()
                logo = result
            } catch {
                if !Task.isCancelled { errorMessage = error.localizedDescription }
            }
        }
    }

    nonisolated private static func resize(_ data: Data) async throws -> Data {
        try Watermarks.resizedLogo(data)
    }
}
