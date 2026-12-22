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
    @State private var line: SelectedLine?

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
                EditorCanvas(session: session, selection: line?.target.rect, onText: recognize)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .allowsHitTesting(operation == nil)
                    .overlay {
                        if operation != nil {
                            ProgressView(activity)
                                .padding()
                                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16))
                        }
                    }
                Divider()
                EditorControls(session: session, access: access, onPremium: onPremium)
                    .disabled(session.dragging)
            }
            .disabled(operation != nil)
            .navigationTitle("Edit Screenshot")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        operation?.cancel()
                        onCancel()
                    }
                }
                ToolbarItem(placement: .principal) {
                    if plan.keptHeight > 0 {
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
                    Button("Undo", systemImage: "arrow.uturn.backward", action: session.undo)
                        .labelStyle(.iconOnly)
                        .disabled(!session.canUndo || operation != nil || session.dragging)
                    if session.canRedo {
                        Button("Redo", systemImage: "arrow.uturn.forward", action: session.redo)
                            .labelStyle(.iconOnly)
                            .disabled(operation != nil || session.dragging)
                    }
                    Button("Save") { save(frame.image, plan: plan) }
                        .disabled(plan.keptHeight == 0 || operation != nil || session.dragging)
                }
            }
        }
        .task(id: ObjectIdentifier(frame.image), priority: .utility) {
            let snaps = await EditorPixels.buildIndex(frame.image)
            if !Task.isCancelled, session.frame.image === frame.image { session.snaps = snaps }
        }
        .onDisappear { operation?.cancel() }
        .sheet(item: $line) { selection in
            LineEditor(image: frame.image, target: selection.target) { edited in
                session.replaceImage(edited)
                line = nil
            }
            .presentationDetents([.medium, .large])
        }
        .alert("Couldn’t complete edit", isPresented: Binding(
            get: { errorMessage != nil }, set: { if !$0 { errorMessage = nil } }
        )) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(errorMessage ?? "")
        }
    }

    private func recognize(_ point: CGPoint) {
        guard operation == nil, access.canEditText else { return }
        let frame = session.frame
        activity = "Reading text…"
        operation = Task {
            defer { operation = nil }
            do {
                let target = try await TextEditing.recognize(frame.image, at: point)
                try Task.checkCancellation()
                guard frame.plan.keptRows.contains(where: {
                    target.rect.minY >= CGFloat($0.top) && target.rect.maxY <= CGFloat($0.bottom)
                }) else {
                    errorMessage = "The line crosses a crop or cutout. Adjust its edges to include the entire line."
                    return
                }
                line = SelectedLine(target: target)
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

private struct SelectedLine: Identifiable {
    let id = UUID()
    let target: TextTarget
}

private struct LineEditor: View {
    let image: CGImage
    let target: TextTarget
    let apply: (CGImage) -> Void
    @Environment(\.dismiss) private var dismiss
    @FocusState private var focused: Bool
    @State private var draft = ""
    @State private var operation: Task<Void, Never>?
    @State private var failure: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Original line") {
                    if let preview = image.cropping(to: target.rect.insetBy(dx: -4, dy: -4).integral) {
                        Image(decorative: preview, scale: 1)
                            .resizable().scaledToFit().frame(maxHeight: 64)
                    }
                    Text(target.text).foregroundStyle(.secondary)
                }
                Section {
                    TextField("Replacement", text: $draft)
                        .focused($focused)
                        .submitLabel(.done)
                        .onSubmit(replace)
                        .disabled(operation != nil)
                    if let failure { Text(failure).foregroundStyle(.red) }
                } header: {
                    Text("New text")
                } footer: {
                    Text("Leave blank to erase the line.")
                }
            }
            .navigationTitle("Edit Line")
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
                    else { Button("Apply", action: replace).disabled(draft == target.text) }
                }
            }
        }
        .interactiveDismissDisabled(operation != nil)
        .onAppear {
            draft = target.text
            focused = true
        }
        .onDisappear { operation?.cancel() }
    }

    private func replace() {
        guard draft != target.text, operation == nil else { return }
        failure = nil
        operation = Task {
            defer { operation = nil }
            do {
                let result = try await TextEditing.replace(image, target: target, with: draft)
                try Task.checkCancellation()
                apply(result)
            } catch {
                if !Task.isCancelled { failure = error.localizedDescription }
            }
        }
    }
}
