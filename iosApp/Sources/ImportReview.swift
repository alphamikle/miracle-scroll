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
    @State private var picking = false
    @State private var browsing = false
    @State private var showPremium = false
    @State private var manual = false
    @State private var status: String?
    @State private var progress: Double?
    @State private var work: Task<Void, Never>?
    @State private var failure: String?
    @State private var restricted = false
    @State private var player: AVPlayer?
    private var display: CGSize { UIScreen.main.nativeBounds.size }

    var body: some View {
        NavigationStack {
            List {
                if files.isEmpty {
                    ContentUnavailableView(input.video ? "Choose a recording" : "Choose screenshots",
                        systemImage: input.video ? "video" : "photo.stack",
                        description: Text(input.video
                            ? "Use a screen recording with a steady vertical scroll."
                            : "Choose two or more overlapping screenshots. We’ll find the order."))
                        .listRowBackground(Color.clear)
                } else if input.video {
                    if let player {
                        VideoPlayer(player: player).frame(height: 300)
                    }
                } else {
                    Section {
                        ForEach(Array(files.enumerated()), id: \.element) { index, file in
                            HStack(spacing: 2) {
                                Text("\(index + 1)").monospacedDigit().foregroundStyle(.secondary).frame(width: 25)
                                Button {
                                    preview = file
                                } label: {
                                    Thumbnail(file: file)
                                        .frame(width: 72, height: 100)
                                        .clipShape(RoundedRectangle(cornerRadius: 8))
                                        .overlay(alignment: .bottomTrailing) {
                                            Image(systemName: "plus.magnifyingglass")
                                                .font(.caption.bold()).padding(5)
                                                .foregroundStyle(.primary)
                                                .background(.regularMaterial, in: Circle()).padding(3)
                                        }
                                }.accessibilityLabel("Preview screenshot \(index + 1)")
                                Spacer()
                                Button { move(index, -1) } label: {
                                    Image(systemName: "arrow.up").frame(width: 44, height: 44).contentShape(Rectangle())
                                }.accessibilityLabel("Move up").disabled(index == 0)
                                Button { move(index, 1) } label: {
                                    Image(systemName: "arrow.down").frame(width: 44, height: 44).contentShape(Rectangle())
                                }.accessibilityLabel("Move down").disabled(index == files.count - 1)
                                Button(role: .destructive) {
                                    remove(files.remove(at: index))
                                    manual = true
                                } label: {
                                    Image(systemName: "minus.circle").frame(width: 44, height: 44).contentShape(Rectangle())
                                }.accessibilityLabel("Remove")
                            }.labelStyle(.iconOnly).buttonStyle(.borderless).controlSize(.large)
                        }
                        .onMove { offsets, dest in files.move(fromOffsets: offsets, toOffset: dest); manual = true }
                    } header: {
                        HStack {
                            Text(manual ? "Manual order" : "Suggested order")
                            Spacer()
                            if files.count > 1 { Button("Auto-sort") { run { try await sort() } } }
                        }
                    } footer: { Text("Check the order from top to bottom. Each image should overlap the next one.") }
                }
                Section {
                    Button(input.video && !files.isEmpty ? "Replace from Photos" : "Choose from Photos",
                           systemImage: "photo.on.rectangle") { picking = true }
                    Button("Browse Files", systemImage: "folder") { browsing = true }
                }
            }
            .disabled(work != nil)
            .navigationTitle(input.video ? "Screen Recording" : "Join Screenshots")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { if let work { work.cancel() } else { dismiss() } }
                }
            }
            .safeAreaInset(edge: .bottom) {
                if let status {
                    Group {
                        if let progress { ProgressView(status, value: progress) }
                        else { ProgressView(status) }
                    }.padding().frame(maxWidth: .infinity).background(.bar)
                } else if !files.isEmpty {
                    Button { run { try await create() } } label: {
                        Text("Create Screenshot").bold().frame(maxWidth: .infinity)
                    }
                    .disabled(!input.video && files.count < 2)
                    .buttonStyle(.borderedProminent).controlSize(.large).padding().background(.bar)
                }
            }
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
            .interactiveDismissDisabled(work != nil)
            .task {
                guard files.isEmpty, work == nil, preview == nil else { return }
                if let folder = input.folder {
                    run {
                        let urls = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil).sorted { $0.path < $1.path }
                        try await accept(urls)
                    }
                } else { picking = true }
            }
            .onDisappear {
                guard preview == nil, !picking, !browsing, !showPremium else { return }
                work?.cancel()
                player?.pause()
                files.forEach(remove)
                if let folder = input.folder { try? FileManager.default.removeItem(at: folder) }
            }
        }
    }

    private func remove(_ url: URL) { try? FileManager.default.removeItem(at: url) }

    private func move(_ index: Int, _ direction: Int) {
        withAnimation { files.swapAt(index, index + direction); manual = true }
    }

    private func validateCount(_ added: Int) throws {
        if !input.video && store.access.screenshotCount(count: Int32(files.count + added)) != nil { throw ImportIssue.count }
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard work == nil else { return }
        status = "Reading files…"
        work = Task { @MainActor in
            defer { work = nil; progress = nil; status = nil }
            do { try await operation() }
            catch {
                if !Task.isCancelled {
                    restricted = (error as? ImportIssue)?.requiresPremium == true
                    failure = error.localizedDescription
                }
            }
        }
    }

    private func accept(_ urls: [URL]) async throws {
        guard !Task.isCancelled else { urls.forEach(remove); return }
        if input.video {
            guard urls.count == 1, let url = urls.first else { throw LibraryIssue.missing }
            player?.pause()
            files.forEach(remove)
            files = [url]
            player = AVPlayer(url: url)
            let time = try await AVURLAsset(url: url).load(.duration).seconds
            guard time.isFinite, time > 0, time < 1e10 else { throw ImportIssue.unreadableVideo }
            if store.access.videoDuration(microseconds: Int64(ceil(time * 1e6))) != nil { throw ImportIssue.duration }
        } else {
            files.append(contentsOf: urls)
            if files.count >= 2 { try await sort() }
        }
    }

    private func sort() async throws {
        status = "Finding overlaps…"
        let ordered = try await MediaEngine.ordered(files, access: store.access, display: display)
        try Task.checkCancellation()
        for url in files where !ordered.contains(url) { remove(url) }
        files = ordered
        manual = false
    }

    private func create() async throws {
        player?.pause()
        let access = store.access
        status = "Building screenshot…"
        let update: (Double) -> Void = { value in
            Task { @MainActor in if status == "Building screenshot…" { progress = value } }
        }
        let image: CGImage
        if input.video, let url = files.first {
            image = try await MediaEngine.recording(url, access: access, display: display, progress: update)
        } else {
            image = try await MediaEngine.stitch(files, manual: manual, access: access, display: display, progress: update)
        }
        try Task.checkCancellation()
        status = "Saving to library…"
        guard store.isPremium == access.canCustomizeWatermark else { throw LibraryIssue.changed }
        let pending = try await LocalLibrary.stage(image, access: access)
        let item = try pending.publish { store.isPremium == access.canCustomizeWatermark }
        created(item)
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
