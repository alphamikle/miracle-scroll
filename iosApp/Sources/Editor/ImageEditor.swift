import SwiftUI
import ScrollCore

struct ImageEditor: View {
    private let access: AccessPolicy
    private let onSave: @MainActor (CGImage) async throws -> Void
    private let onCancel: () -> Void
    private let onPremium: () -> Void

    @State private var session: EditorSession
    @State private var operation: Task<Void, Never>?
    @State private var activity = ""
    @State private var errorMessage: String?
    @State private var confirmed: TextRegion?

    init(image: CGImage, access: AccessPolicy, onSave: @escaping @MainActor (CGImage) async throws -> Void,
         onCancel: @escaping () -> Void, onPremium: @escaping () -> Void) {
        _session = State(initialValue: EditorSession(image: image))
        self.access = access
        self.onSave = onSave
        self.onCancel = onCancel
        self.onPremium = onPremium
    }

    var body: some View {
        let frame = session.frame
        let plan = frame.plan
        NavigationStack {
            VStack(spacing: 0) {
                EditorCanvas(session: session, selection: session.textArea?.rect, onText: propose)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .allowsHitTesting(operation == nil)
                    .overlay {
                        if operation != nil {
                            ProgressView(activity)
                                .padding()
                                .scrollGlass(in: RoundedRectangle(cornerRadius: 24))
                        }
                    }
                if let area = session.textArea {
                    areaControls(area)
                        .disabled(session.dragging)
                } else {
                    EditorControls(session: session, access: access, onPremium: onPremium)
                        .disabled(session.dragging)
                }
            }
            .disabled(operation != nil)
            .navigationTitle("Edit Screenshot")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        session.cancel(operation: operation, close: onCancel)
                    }
                    .disabled(session.textArea != nil && session.dragging)
                }
                ToolbarItem(placement: .principal) {
                    if session.textArea != nil {
                        Text("Select Text").font(.headline)
                    } else if plan.keptHeight > 0 {
                        Text(verbatim: "\(frame.image.width) × \(plan.keptHeight)")
                            .font(.subheadline.weight(.medium).monospacedDigit())
                            .lineLimit(1)
                            .minimumScaleFactor(0.75)
                            .accessibilityLabel("\(frame.image.width) by \(plan.keptHeight) pixels")
                    } else {
                        Text("Empty crop").foregroundStyle(.red).font(.caption)
                    }
                }
                ToolbarItemGroup(placement: .confirmationAction) {
                    if let area = session.textArea {
                        Button("Confirm") { confirm(area.rect) }
                            .disabled(operation != nil || session.dragging)
                    } else {
                        Button("Undo", systemImage: "arrow.uturn.backward", action: session.undo)
                            .labelStyle(.iconOnly)
                            .disabled(!session.canUndo || operation != nil || session.dragging)
                        Button("Redo", systemImage: "arrow.uturn.forward", action: session.redo)
                            .labelStyle(.iconOnly)
                            .disabled(!session.canRedo || operation != nil || session.dragging)
                        Button("Save") { save(frame.image, plan: plan) }
                            .disabled(plan.keptHeight == 0 || operation != nil || session.dragging)
                    }
                }
            }
        }
        .task(id: ObjectIdentifier(frame.image), priority: .utility) {
            let snaps = await EditorPixels.buildIndex(frame.image)
            if !Task.isCancelled, session.frame.image === frame.image { session.snaps = snaps }
        }
        .onDisappear { operation?.cancel() }
        .sheet(item: $confirmed) { region in
            LineEditor(image: frame.image, region: region) { edited in
                session.replaceImage(edited)
                confirmed = nil
                session.textArea = nil
            }
            .presentationDetents(region.lines.count == 1 ? [.medium, .large] : [.large])
        }
        .alert("Couldn’t complete edit", isPresented: Binding(
            get: { errorMessage != nil }, set: { if !$0 { errorMessage = nil } }
        )) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(errorMessage ?? "")
        }
    }

    private func areaControls(_ area: TextArea) -> some View {
        VStack(spacing: 4) {
            Text("Drag the box to move it or a corner to resize it. Pinch to zoom.")
                .font(.subheadline)
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)
            HStack {
                Button("Reset", systemImage: "arrow.counterclockwise") {
                    session.textArea?.rect = area.original
                    session.navigate(.textArea)
                }
                Spacer()
                Text("\(Int(area.rect.width)) × \(Int(area.rect.height)) px")
                    .font(.caption.monospacedDigit())
                Spacer()
                Button("Fit selection", systemImage: "viewfinder") { session.navigate(.textArea) }
                    .labelStyle(.iconOnly)
                    .frame(width: 44, height: 44)
            }
        }
        .padding(.horizontal)
        .padding(.vertical, 6)
        .scrollGlass(in: RoundedRectangle(cornerRadius: 26))
        .padding(8)
    }

    private func propose(_ point: CGPoint) {
        let frame = session.frame
        guard operation == nil, access.canEditText, session.textArea == nil,
              let limit = frame.textLimit(at: point) else { return }
        activity = "Finding text…"
        operation = Task {
            defer { operation = nil }
            let target = try? await TextEditing.recognize(frame.image, at: point, limit: limit)
            guard !Task.isCancelled else { return }
            session.textArea = TextArea(limit: limit, at: point, suggested: target?.rect)
            session.navigate(.textArea)
        }
    }

    private func confirm(_ rect: CGRect) {
        let frame = session.frame
        guard operation == nil, access.canEditText,
              frame.textLimit(at: rect.origin)?.contains(rect) == true else { return }
        activity = "Reading text…"
        operation = Task {
            defer { operation = nil }
            do {
                let region = try await TextEditing.confirm(frame.image, bounds: rect)
                try Task.checkCancellation()
                guard session.textArea?.rect == rect else { return }
                confirmed = region
            } catch {
                if !Task.isCancelled { errorMessage = error.localizedDescription }
            }
        }
    }

    private func save(_ image: CGImage, plan: CropPlan) {
        guard operation == nil else { return }
        activity = "Preparing image…"
        operation = Task {
            defer { operation = nil }
            let result = await EditorPixels.export(image, plan: plan)
            guard !Task.isCancelled else { return }
            if let result {
                activity = "Saving copy…"
                do { try await onSave(result) }
                catch { if !Task.isCancelled { errorMessage = error.localizedDescription } }
            }
            else { errorMessage = "Couldn’t prepare this image. Try a smaller crop." }
        }
    }
}

private extension EditorPixels {
    static func buildIndex(_ image: CGImage) async -> SnapRows? { scan(image) }
    static func export(_ image: CGImage, plan: CropPlan) async -> CGImage? { render(image, plan: plan) }
}

private struct LineEditor: View {
    let image: CGImage
    let region: TextRegion
    let apply: (CGImage) -> Void
    @Environment(\.dismiss) private var dismiss
    @FocusState private var focused: Bool
    @State private var draft = ""
    @State private var operation: Task<Void, Never>?
    @State private var failure: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Original text") {
                    if let preview = image.cropping(to: region.bounds) {
                        Image(decorative: preview, scale: 1)
                            .resizable().scaledToFit().frame(maxHeight: 64)
                    }
                    Text(region.text).foregroundStyle(.secondary)
                }
                Section {
                    Group {
                        if region.lines.count == 1 {
                            TextField("Replacement", text: $draft)
                                .submitLabel(.done)
                                .onSubmit(replace)
                        } else {
                            TextField("Replacement", text: $draft, axis: .vertical)
                                .lineLimit(2...8)
                        }
                    }
                    .focused($focused)
                    .disabled(operation != nil)
                    if let failure { Text(failure).foregroundStyle(.red) }
                } header: {
                    Text("New text")
                } footer: {
                    if region.lines.count == 1 {
                        Text("Leave blank to erase the line.")
                    } else {
                        Text("Use Return to separate up to \(region.lines.count) lines. Omitted lines will be erased.")
                    }
                }
            }
            .navigationTitle("Edit Text")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        operation?.cancel()
                        dismiss()
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    if operation != nil { ProgressView() }
                    else { Button("Apply", action: replace).disabled(draft == region.text) }
                }
            }
        }
        .interactiveDismissDisabled(operation != nil)
        .onAppear {
            draft = region.text
            focused = true
        }
        .onDisappear { operation?.cancel() }
    }

    private func replace() {
        guard draft != region.text, operation == nil else { return }
        failure = nil
        operation = Task {
            defer { operation = nil }
            do {
                let result = try await TextEditing.replace(image, region: region, with: draft)
                try Task.checkCancellation()
                apply(result)
            } catch {
                if !Task.isCancelled { failure = error.localizedDescription }
            }
        }
    }
}
