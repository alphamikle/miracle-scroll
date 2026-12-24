import SwiftUI
import ScrollCore

struct ImageEditor: View {
    private let access: AccessPolicy
    private let onSave: (@MainActor (CGImage) async throws -> Void)?
    private let onStage: (@MainActor (LocalLibrary.Pending, Bool) throws -> Void)?
    private let onCancel: () -> Void
    private let onPremium: () -> Void

    @State private var session: EditorSession
    @State private var operation: Task<Void, Never>?
    @State private var activity = ""
    @State private var errorMessage: String?
    @State private var confirmed: ConfirmedEdit?
    @State private var scanTask: Task<Void, Never>?
    @State private var scanProgress: Double?
    @State private var scanMessage: String?
    @State private var scanReviewRevision: UInt64?
    @State private var saveProgress: Double?
    @State private var picker: Task<Void, Never>?

    private struct ConfirmedEdit: Identifiable {
        let region: TextRegion
        let image: CGImage
        let rect: CGRect
        var id: UUID { region.id }
    }

    init(image: CGImage, access: AccessPolicy, onSave: @escaping @MainActor (CGImage) async throws -> Void,
         onCancel: @escaping () -> Void, onPremium: @escaping () -> Void) {
        _session = State(initialValue: EditorSession(image: image))
        self.access = access
        self.onSave = onSave
        self.onStage = nil
        self.onCancel = onCancel
        self.onPremium = onPremium
    }

    init(document: TileDocument, overview: CGImage, access: AccessPolicy,
         onStage: @escaping @MainActor (LocalLibrary.Pending, Bool) throws -> Void,
         onCancel: @escaping () -> Void, onPremium: @escaping () -> Void) {
        _session = State(initialValue: EditorSession(image: overview, tile: document))
        self.access = access
        self.onSave = nil
        self.onStage = onStage
        self.onCancel = onCancel
        self.onPremium = onPremium
    }

    var body: some View {
        let frame = session.frame
        let plan = frame.plan
        NavigationStack {
            VStack(spacing: 0) {
                EditorCanvas(session: session, selection: session.textArea?.rect, onText: propose, onColor: sample)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .allowsHitTesting(operation == nil)
                    .overlay {
                        if operation != nil {
                            Group {
                                if let saveProgress {
                                    ProgressView(activity, value: saveProgress).frame(minWidth: 170)
                                } else { ProgressView(activity) }
                            }
                                .padding()
                                .scrollGlass(in: RoundedRectangle(cornerRadius: 24))
                        }
                    }
                if let area = session.textArea {
                    areaControls(area)
                        .disabled(session.dragging)
                } else {
                    if session.category == .crop {
                        EditorControls(session: session, access: access, onPremium: onPremium)
                            .disabled(session.dragging)
                    }
                    CanvasControls(session: session, scanProgress: scanProgress,
                                   scanMessage: session.privacyReviewMessage(scanMessage, scanRevision: scanReviewRevision),
                                   scan: startScan, cancelScan: { scanTask?.cancel() })
                        .allowsHitTesting(!session.dragging)
                }
            }
            .disabled(operation != nil)
            .navigationTitle("Edit Screenshot")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        if let scanTask { scanTask.cancel() }
                        else if session.eyedropper { session.eyedropper = false }
                        else if session.objectText != nil { session.objectText = nil }
                        else { session.cancel(operation: operation, close: onCancel) }
                    }
                    .disabled(session.textArea != nil && session.dragging)
                }
                ToolbarItem(placement: .principal) {
                    if session.textArea != nil {
                        Text("Select Text").font(.headline)
                    } else if plan.keptHeight > 0 {
                        dimensions(width: frame.width, height: Int(plan.keptHeight))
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
                        Button("Save") { save(frame, plan: plan) }
                            .disabled(plan.keptHeight == 0 || operation != nil || scanProgress != nil ||
                                session.dragging || session.objectText != nil)
                    }
                }
            }
        }
        .task(id: ObjectIdentifier(frame.image), priority: .utility) {
            guard frame.tile == nil else { return }
            let snaps = await EditorPixels.buildIndex(frame.image)
            if !Task.isCancelled, session.frame.image === frame.image { session.snaps = snaps }
        }
        .onDisappear {
            operation?.cancel()
            scanTask?.cancel()
            picker?.cancel()
        }
        .sheet(item: $confirmed) { input in
            LineEditor(image: input.image, region: input.region) { edited in
                session.addTextPatch(edited, at: input.rect)
                confirmed = nil
                session.textArea = nil
            }
            .presentationDetents(input.region.lines.count == 1 ? [.medium, .large] : [.large])
        }
        .alert("Couldn’t complete edit", isPresented: Binding(
            get: { errorMessage != nil }, set: { if !$0 { errorMessage = nil } }
        )) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(errorMessage ?? "")
        }
    }

    private func dimensions(width: Int, height: Int) -> some View {
        Group {
            if height >= 10_000 {
                VStack(spacing: 0) {
                    Text(verbatim: "\(width) ×")
                    Text(verbatim: "\(height)")
                }
                .font(.caption2.weight(.medium).monospacedDigit())
            } else {
                Text(verbatim: "\(width) × \(height)")
                    .font(.subheadline.weight(.medium).monospacedDigit())
            }
        }
        .lineLimit(1)
        .minimumScaleFactor(0.65)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("\(width) by \(height) pixels")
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
        let area = CGRect(x: point.x - 540, y: point.y - 200, width: 1080, height: 400)
            .integral.intersection(limit)
        let relative = CGPoint(x: point.x - area.minX, y: point.y - area.minY)
        activity = "Finding text…"
        operation = Task {
            defer { operation = nil }
            let target = try? await recognize(frame, area: area, at: relative)
            guard !Task.isCancelled else { return }
            session.textArea = TextArea(limit: limit, at: point, suggested: target?.rect.offsetBy(dx: area.minX, dy: area.minY))
            session.navigate(.textArea)
        }
    }

    private func confirm(_ rect: CGRect) {
        let frame = session.frame
        guard operation == nil, access.canEditText,
              frame.textLimit(at: rect.origin)?.contains(rect) == true,
              !frame.objects.contains(where: { $0.tool.isRegion && $0.visualBounds.intersects(rect) }) else {
            errorMessage = "Choose a text area outside the privacy regions."
            return
        }
        activity = "Reading text…"
        operation = Task {
            defer { operation = nil }
            do {
                let (local, region) = try await readText(frame, area: rect)
                try Task.checkCancellation()
                guard session.textArea?.rect == rect else { return }
                confirmed = ConfirmedEdit(region: region, image: local, rect: rect)
            } catch {
                if !Task.isCancelled { errorMessage = error.localizedDescription }
            }
        }
    }

    private nonisolated func recognize(_ frame: EditorFrame, area: CGRect, at point: CGPoint) async throws -> TextTarget {
        let raster = EditorRaster(frame, objects: [])
        let local = try raster.raster(area, frame.read(area))
        return try await TextEditing.recognize(local, at: point)
    }

    private nonisolated func readText(_ frame: EditorFrame, area: CGRect) async throws -> (CGImage, TextRegion) {
        let raster = EditorRaster(frame, objects: [])
        let local = try raster.raster(area, frame.read(area))
        let bounds = CGRect(origin: .zero, size: area.size)
        return (local, try await TextEditing.confirm(local, bounds: bounds))
    }

    nonisolated static func scanPrivacy(_ frame: EditorFrame, level: Int,
                                        progress: @Sendable (Double) -> Void) async throws -> [CGRect] {
        // Scan the visible document under the privacy layer so rescans retain source matches.
        let raster = EditorRaster(frame, objects: frame.objects.filter { !$0.tool.isRegion })
        return try await PrivacyScanner.scan(width: frame.width, height: frame.height, level: level,
            read: { area in try raster.raster(area, frame.read(area)) }, progress: progress)
    }

    private func startScan(_ options: CanvasPrivacyOptions) {
        guard scanTask == nil else { return }
        let frame = session.frame
        let tool: CanvasTool = options.opaque ? .cover : .pixelate
        let style = session.look(tool)
        scanProgress = 0
        scanMessage = nil
        scanReviewRevision = nil
        scanTask = Task {
            defer {
                scanProgress = nil
                scanTask = nil
            }
            do {
                let areas = try await Self.scanPrivacy(frame, level: options.level) { value in
                    Task { @MainActor in if scanTask != nil { scanProgress = value } }
                }
                try Task.checkCancellation()
                let result = session.applyScanResults(areas, options: options, scanStyle: style)
                if let first = result.firstID, session.category == .redact || session.category == .select {
                    session.choose(.select)
                    if let region = session.selectedObject, region.id == first {
                        session.navigate(.point(region.frame.editorCenter))
                    }
                }
                scanMessage = result.message
                scanReviewRevision = session.revision
            } catch is CancellationError {
                scanMessage = "Scan cancelled"
            } catch {
                scanMessage = "Couldn’t finish the scan. Try again or add regions manually."
            }
        }
    }

    private func sample(_ point: CGPoint) {
        guard session.eyedropper else { return }
        session.eyedropper = false
        picker?.cancel()
        let frame = session.frame
        let area = CGRect(x: floor(point.x), y: floor(point.y), width: 1, height: 1)
        let target = session.colorTarget
        picker = Task {
            defer { picker = nil }
            do {
                let color = try await Self.samplePixel(frame, area: area)
                try Task.checkCancellation()
                if let color { session.applyColor(color, to: target) }
            } catch is CancellationError {
            } catch { errorMessage = "Couldn’t sample that pixel." }
        }
    }

    private nonisolated static func samplePixel(_ frame: EditorFrame, area: CGRect) async throws -> UInt32? {
        let photo = try EditorRaster(frame).tile(area, read: frame.read)
        return EditorRaster.color(photo)
    }

    private func save(_ frame: EditorFrame, plan: CropPlan) {
        guard operation == nil, scanTask == nil else { return }
        let saveAccess = access
        activity = "Preparing image…"
        operation = Task {
            defer {
                operation = nil
                saveProgress = nil
            }
            do {
                let rows = plan.keptRows.map { Int($0.top)..<Int($0.bottom) }
                if let document = frame.tile, let onStage {
                    saveProgress = 0
                    let raster = EditorRaster(frame)
                    let staged = Task.detached(priority: .userInitiated) {
                        try document.stageEdited(rows: rows, access: saveAccess, render: { rect, photo in
                            try raster.raster(rect, photo)
                        }, progress: { value in
                            Task { @MainActor in if operation != nil { saveProgress = value } }
                        })
                    }
                    let pending = try await withTaskCancellationHandler {
                        try await staged.value
                    } onCancel: {
                        staged.cancel()
                    }
                    do {
                        try Task.checkCancellation()
                        try onStage(pending, saveAccess.canCustomizeWatermark)
                    } catch {
                        pending.discard()
                        throw error
                    }
                } else if let onSave {
                    let result: CGImage
                    if frame.objects.isEmpty && frame.patches.isEmpty {
                        guard let kept = await EditorPixels.export(frame.image, plan: plan) else {
                            throw TextEditingError.imageUnavailable
                        }
                        result = kept
                    } else {
                        result = try await Self.flatten(frame, rows: rows)
                    }
                    try Task.checkCancellation()
                    activity = "Saving copy…"
                    try await onSave(result)
                }
            } catch is CancellationError {
            } catch { errorMessage = error.localizedDescription }
        }
    }

    private nonisolated static func flatten(_ frame: EditorFrame, rows: [Range<Int>]) async throws -> CGImage {
        try EditorRaster(frame).editedImage(frame, rows: rows)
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
