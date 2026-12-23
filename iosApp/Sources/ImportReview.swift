import PhotosUI
import QuickLook
import SwiftUI
import AVKit
import ScrollCore
import UniformTypeIdentifiers

private struct SourceFile: Transferable {
    let url: URL
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { try receive($0.file, movie: true) }
        FileRepresentation(importedContentType: .image) { try receive($0.file, movie: false) }
    }
    static func receive(_ file: URL, movie: Bool) throws -> SourceFile {
        let ext = file.pathExtension.isEmpty ? (movie ? "mov" : "png") : file.pathExtension
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension(ext)
        try FileManager.default.copyItem(at: file, to: url)
        return SourceFile(url: url)
    }
}

struct ImportReview: View {
    let input: Batch
    let created: (Capture) -> Void
    @EnvironmentObject private var store: PremiumStore
    @Environment(\.dismiss) private var dismiss
    @State private var files: [URL] = []
    @State private var preview: URL?
    @State private var picks: [PhotosPickerItem] = []
    @State private var initialized = false
    @State private var picking = false
    @State private var browsing = false
    @State private var showPremium = false
    @State private var manual = false
    @State private var selectionCount = 0
    @State private var prepared: MediaEngine.PreparedScreenshots?
    @State private var sortRevision = 0
    @State private var arranging = false
    @State private var status: String?
    @State private var conversion: Conversion?
    @State private var opened = false
    @State private var panels: [UIImage] = []
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @State private var work: Task<Void, Never>?
    @State private var failure: String?
    @State private var restricted = false
    @State private var player: AVPlayer?
    @State private var duration: Double?
    @State private var trim: ClosedRange<Double>?
    private var display: CGSize { UIScreen.main.nativeBounds.size }

    // Conversion panels only need the final order, after duplicates have been removed.
    private var panelSources: [URL] { !input.video && status != nil ? [] : files }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ScrollView {
                    VStack(spacing: 20) {
                        if files.isEmpty {
                            ContentUnavailableView(input.video ? "Choose a recording" : "Choose screenshots",
                                systemImage: input.video ? "video" : "photo.stack",
                                description: Text(input.video
                                    ? "Choose a recording of one page scrolling vertically."
                                    : "Choose two or more overlapping screenshots. We’ll find the order."))
                                .frame(minHeight: 235)
                        } else if input.video {
                            if let player {
                                RecordingPreview(player: player, poster: panels.first, seconds: duration)
                                if let trim, let duration {
                                    trimControls(trim, duration: duration, player: player)
                                }
                            }
                        } else {
                            ScreenshotReel(files: files, manual: manual, sortRevision: sortRevision,
                                           sort: { run { try await sort() } },
                                           move: move, reorder: reorder, remove: removePage,
                                           inspect: { preview = $0 }, arranging: $arranging)
                        }
                        sourceActions
                    }
                    .padding(.top, 12).padding(.bottom, 18)
                }
                .scrollBounceBehavior(.basedOnSize)
                footer
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .disabled(work != nil)
            .navigationTitle(input.video ? "Screen Recording" : "Join Screenshots")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { if let work { work.cancel() } else { dismiss() } }
                        .accessibilityHidden(conversion != nil)
                }
            }
            .accessibilityHidden(conversion != nil)
            .quickLookPreview($preview, in: files)
            .photosPicker(isPresented: $picking, selection: $picks, maxSelectionCount: input.video ? 1 : nil,
                          selectionBehavior: .ordered, matching: input.video ? .videos : .images, preferredItemEncoding: .current)
            .onChange(of: picks) { _, values in
                guard !values.isEmpty else { return }
                picks = []
                run {
                    try validateCount(values.count)
                    var staged: [URL] = []
                    do {
                        for item in values {
                            try Task.checkCancellation()
                            guard let source = try await item.loadTransferable(type: SourceFile.self) else { throw LibraryIssue.missing }
                            staged.append(source.url)
                        }
                    } catch { staged.forEach(remove); throw error }
                    try await accept(staged)
                }
            }
            .fileImporter(isPresented: $browsing, allowedContentTypes: input.video ? [.movie] : [.image],
                          allowsMultipleSelection: !input.video) { result in
                run {
                    let selection = try result.get()
                    try validateCount(selection.count)
                    let urls = try await copyFiles(selection, movie: input.video)
                    try await accept(urls)
                }
            }
            .alert(restricted ? "Premium import" : "Couldn’t create screenshot", isPresented: .exists($failure)) {
                if restricted { Button("View Premium") { showPremium = true } }
                Button("OK", role: .cancel) {}
            } message: { Text(failure ?? "") }
            .sheet(isPresented: $showPremium) { PremiumSheet() }
            .task(id: panelSources) {
                panels = []
                let sources = panelSources
                guard !sources.isEmpty else { return }
                let images = await SourcePreviews.load(sources, video: input.video)
                guard !Task.isCancelled, sources == panelSources else { return }
                panels = images
            }
            .task {
                guard !initialized else { return }
                initialized = true
                if let folder = input.folder {
                    run {
                        let urls = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil).sorted { $0.path < $1.path }
                        try await accept(urls, allowTrim: input.liveCapture)
                    }
                } else { picking = true }
            }
            .onDisappear {
                guard preview == nil, !picking, !browsing, !showPremium, !arranging else { return }
                work?.cancel()
                player?.pause()
                prepared = nil
                files.forEach(remove)
            }
        }
        .accessibilityHidden(conversion != nil)
        .allowsHitTesting(conversion == nil)
        .overlay {
            if let conversion {
                ConversionScene(conversion: conversion, panels: panels,
                                cancel: { work?.cancel() }, open: openResult)
                    .transition(.opacity)
            }
        }
        .interactiveDismissDisabled(work != nil || conversion != nil)
        .animation(.easeOut(duration: reduced ? 0.12 : 0.24), value: conversion != nil)
    }

    @ViewBuilder
    private var footer: some View {
        if let status {
            ProgressView(status).padding().frame(maxWidth: .infinity).background(.bar)
        } else if !files.isEmpty {
            Button { run(preparing: false) { try await create() } } label: {
                Label("Create Screenshot", systemImage: "sparkles")
                    .foregroundStyle(colorScheme == .dark ? Night.sky : .white)
                    .bold().frame(maxWidth: .infinity).padding(.vertical, 2)
            }
            .disabled(work != nil || (!input.video && files.count < 2))
            .buttonStyle(.borderedProminent).controlSize(.large).padding().background(.bar)
        }
    }

    private func trimControls(_ range: ClosedRange<Double>, duration: Double, player: AVPlayer) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Keep only the scroll").font(.headline)
            Text("Trim away app switching and the stop controls.")
                .font(.subheadline).foregroundStyle(.secondary)
            Label("Start", systemImage: "scissors")
            Slider(value: Binding(get: { trim?.lowerBound ?? range.lowerBound }, set: { value in
                let end = trim?.upperBound ?? range.upperBound
                let start = min(value, end - min(0.2, duration))
                trim = max(0, start)...end
                seek(player, to: max(0, start))
            }), in: 0...duration)
            .accessibilityLabel("Start of scroll")
            Label("End", systemImage: "scissors")
            Slider(value: Binding(get: { trim?.upperBound ?? range.upperBound }, set: { value in
                let start = trim?.lowerBound ?? range.lowerBound
                let end = max(value, start + min(0.2, duration))
                trim = start...min(duration, end)
                seek(player, to: min(duration, end))
            }), in: 0...duration)
            .accessibilityLabel("End of scroll")
            Text("Selected \((range.upperBound - range.lowerBound).formatted(.number.precision(.fractionLength(1)))) seconds")
                .font(.subheadline).foregroundStyle(.secondary).monospacedDigit()
        }
        .padding(.horizontal, 20)
    }

    private func seek(_ player: AVPlayer, to seconds: Double) {
        player.pause()
        player.seek(to: CMTime(seconds: seconds, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
    }

    private var sourceActions: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { sourceButtons }
            VStack(spacing: 12) { sourceButtons }
        }.padding(.horizontal, 18)
    }

    @ViewBuilder
    private var sourceButtons: some View {
        sourceButton("Photos", icon: "photo.on.rectangle", action: { picking = true })
        sourceButton("Files", icon: "folder", action: { browsing = true })
    }

    private func sourceButton(_ title: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: icon).font(.body.weight(.medium))
                .fixedSize(horizontal: true, vertical: false)
                .frame(maxWidth: .infinity, minHeight: 48)
                .background(Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
        }
        .buttonStyle(MiraclePress()).foregroundStyle(.tint)
        .accessibilityLabel(input.video && !files.isEmpty ? "Replace from \(title)" : "Choose from \(title)")
    }

    private func reorder(_ from: IndexSet, _ to: Int) {
        prepared = nil
        files.move(fromOffsets: from, toOffset: to)
        manual = true
    }

    private func openResult() {
        guard !opened, let result = conversion?.result else { return }
        opened = true
        created(result.item)
    }

    private func remove(_ url: URL) { try? FileManager.default.removeItem(at: url) }

    private func removePage(_ index: Int) {
        guard files.indices.contains(index) else { return }
        withAnimation(reduced ? nil : .snappy) {
            prepared = nil
            remove(files.remove(at: index))
            selectionCount = files.isEmpty ? 0 : max(files.count, selectionCount - 1)
            manual = true
        }
    }

    private func move(_ index: Int, _ direction: Int) {
        guard files.indices.contains(index), files.indices.contains(index + direction) else { return }
        withAnimation(reduced ? .easeOut(duration: 0.15) : .snappy(duration: 0.32)) {
            prepared = nil
            files.swapAt(index, index + direction)
            manual = true
        }
    }

    private func validateCount(_ added: Int) throws {
        if !input.video && store.access.screenshotCount(count: Int32(clamping: selectionCount + added)) != nil { throw ImportIssue.count }
    }

    private func run(preparing: Bool = true, _ operation: @escaping @MainActor () async throws -> Void) {
        guard work == nil, conversion == nil else { return }
        status = preparing ? "Reading files…" : nil
        work = Task { @MainActor in
            defer {
                if conversion?.result == nil { conversion = nil }
                work = nil
                status = nil
            }
            do { try await operation() }
            catch {
                if !Task.isCancelled {
                    restricted = (error as? ImportIssue)?.requiresPremium == true
                    failure = error.localizedDescription
                }
            }
        }
    }

    private func accept(_ urls: [URL], allowTrim: Bool = false) async throws {
        guard !Task.isCancelled else { urls.forEach(remove); return }
        if input.video {
            guard urls.count == 1, let url = urls.first else { throw LibraryIssue.missing }
            player?.pause()
            files.forEach(remove)
            files = [url]
            duration = nil
            trim = nil
            panels = []
            player = AVPlayer(url: url)
            let time = try await AVURLAsset(url: url).load(.duration).seconds
            guard time > 0, let micros = Int64(exactly: ceil(time * 1e6)) else { throw ImportIssue.unreadableVideo }
            duration = time
            if allowTrim {
                trim = 0...time
            } else if store.access.videoDuration(microseconds: micros) != nil {
                throw ImportIssue.duration
            }
        } else {
            prepared = nil
            selectionCount += urls.count
            files.append(contentsOf: urls)
            if files.count >= 2 { try await sort() }
        }
    }

    private func sort() async throws {
        status = "Finding overlaps…"
        prepared = nil
        let batch = try await MediaEngine.prepareScreenshots(files, access: store.access, display: display)
        try Task.checkCancellation()
        let retained = Set(batch.files)
        for url in files where !retained.contains(url) { remove(url) }
        withAnimation(reduced ? .easeOut(duration: 0.15) : .snappy(duration: 0.34)) {
            files = batch.files
            prepared = batch
            manual = false
            sortRevision += 1
        }
    }

    private func create() async throws {
        player?.pause()
        let access = store.access
        let attempt = Conversion(video: input.video, count: files.count)
        conversion = attempt
        let update: (Double) -> Void = { value in
            Task { @MainActor in
                guard let current = conversion, value >= current.progress + 0.005 || value == 1 else { return }
                conversion?.advance(value, for: attempt.id)
            }
        }
        let pending: LocalLibrary.Pending
        if input.video, let url = files.first {
            let range = trim.map {
                CMTimeRange(start: CMTime(seconds: $0.lowerBound, preferredTimescale: 1_000_000),
                            end: CMTime(seconds: $0.upperBound, preferredTimescale: 1_000_000))
            }
            pending = try await MediaEngine.stageRecording(url, access: access, timeRange: range, progress: update)
        } else {
            let image: CGImage
            do {
                defer { prepared?.discardPixels() }
                try validateCount(0)
                image = try await MediaEngine.stitch(files, manual: manual, access: access, display: display,
                                                     prepared: prepared, progress: update)
            }
            try Task.checkCancellation()
            conversion?.saving = true
            guard store.isPremium == access.canCustomizeWatermark else { throw LibraryIssue.changed }
            pending = try await LocalLibrary.stage(image, access: access, preview: true)
        }
        let item = try pending.publish { store.isPremium == access.canCustomizeWatermark }
        conversion?.result = .init(item: item, preview: pending.preview,
                                   width: pending.width, height: pending.height)
    }
}

private func copyFiles(_ files: [URL], movie: Bool) async throws -> [URL] {
    var staged: [URL] = []
    do {
        for url in files {
            try Task.checkCancellation()
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            staged.append(try SourceFile.receive(url, movie: movie).url)
        }
        return staged
    } catch {
        for url in staged { try? FileManager.default.removeItem(at: url) }
        throw error
    }
}
