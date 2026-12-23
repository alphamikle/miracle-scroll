import SwiftUI
import AVKit
import ScrollCore

struct CaptureDetail: View {
    let item: Capture
    let created: (Capture) -> Void
    let deleted: () -> Void
    @EnvironmentObject private var store: PremiumStore
    @State private var image: CGImage?
    @State private var document: TileDocument?
    @State private var player: AVPlayer?
    @State private var editing = false
    @State private var makingVideo = false
    @State private var premium = false
    @State private var editorPremium = false
    @State private var working = false
    @State private var saved: SaveConfirmation?
    @State private var confirming = false
    @State private var issue: String?

    var body: some View {
        Group {
            if let image {
                ZoomImage(image: image)
                    .accessibilityLabel("Screenshot, \(image.width) by \(image.height) pixels")
            } else if let document {
                TileViewer(document: document).id(item.url)
                    .accessibilityLabel("Screenshot, \(document.width) by \(document.height) pixels")
            } else if let player {
                VideoPlayer(player: player)
            } else { ProgressView() }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(uiColor: .secondarySystemBackground))
        .navigationTitle(item.label).navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(working)
        .toolbar {
            if let dimensions {
                ToolbarItem(placement: .principal) {
                    VStack(spacing: 1) {
                        Text(item.label).font(.headline)
                        Text(dimensions).font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                    }
                    .lineLimit(1).minimumScaleFactor(0.75)
                    .accessibilityElement(children: .combine)
                }
            }
            ToolbarItemGroup(placement: .primaryAction) {
                if image != nil { Button("Edit") { editing = true } }
                Menu {
                    if image != nil {
                        Button("Make Scrolling Video", systemImage: "film") {
                            if store.access.canExportVideo { makingVideo = true }
                            else { premium = true }
                        }
                    }
                    Button("Delete", systemImage: "trash", role: .destructive) { confirming = true }
                } label: { Label("More", systemImage: "ellipsis.circle") }
            }
            ToolbarItemGroup(placement: .bottomBar) {
                Button(action: export) {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 7) {
                            Image(systemName: "square.and.arrow.down")
                            Text("Save to Photos").font(.subheadline.weight(.semibold))
                        }.fixedSize()
                        Image(systemName: "square.and.arrow.down")
                    }
                }
                .accessibilityLabel("Save to Photos")
                Spacer()
                ShareLink(item: item.url)
            }
        }
        .disabled(working)
        .overlay {
            if working { ProgressView("Saving…").padding(24).scrollGlass(in: RoundedRectangle(cornerRadius: 24)) }
        }
        .confirmationDialog("Delete from your library?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                do { try LocalLibrary.delete(item); deleted() } catch { issue = error.localizedDescription }
            }
        }
        .task(id: item.url) {
            document = nil
            image = nil
            player = nil
            if item.isVideo { player = AVPlayer(url: item.url) }
            else {
                do {
                    document = try TileDocument(item.url)
                    if document == nil { image = try LocalLibrary.load(item.url) }
                }
                catch { issue = error.localizedDescription }
            }
        }
        .onDisappear { player?.pause() }
        .sheet(isPresented: $premium) { PremiumSheet() }
        .fullScreenCover(isPresented: $editing) {
            if let image {
                ImageEditor(image: (try? LocalLibrary.load(LocalLibrary.original(item))) ?? image,
                            access: store.access, onSave: edit, onCancel: { editing = false },
                            onPremium: { editorPremium = true })
                    .sheet(isPresented: $editorPremium) { PremiumSheet() }
            }
        }
        .fullScreenCover(isPresented: $makingVideo) {
            if let image, store.access.canExportVideo {
                VideoStudio(image: image, onSave: { url in
                    makingVideo = false
                    do { created(try LocalLibrary.storeMovie(url)) } catch { issue = error.localizedDescription }
                }, onCancel: { makingVideo = false })
            }
        }
        .onChange(of: store.isPremium) { _, active in
            if !active && (editing || makingVideo) {
                editing = false
                makingVideo = false
                issue = LibraryIssue.changed.localizedDescription
            }
        }
        .saveFeedback($saved)
        .alert("Couldn’t finish", isPresented: .exists($issue)) { Button("OK") {} } message: { Text(issue ?? "") }
    }

    private var dimensions: String? {
        if let image { return "\(image.width) × \(image.height) px" }
        if let document { return "\(document.width) × \(document.height) px" }
        return nil
    }

    private func export() {
        guard !working else { return }
        saved = nil
        working = true
        Task {
            defer { working = false }
            do { try await LocalLibrary.export(item); saved = SaveConfirmation("Saved to Photos") }
            catch { issue = error.localizedDescription }
        }
    }

    private func edit(_ edited: CGImage) async throws {
        let unlocked = store.isPremium
        let pending = try await LocalLibrary.stage(edited, access: store.access)
        let item = try pending.publish { store.isPremium == unlocked }
        editing = false
        created(item)
    }
}

private struct ZoomImage: UIViewRepresentable {
    let image: CGImage
    func makeUIView(context: Context) -> Viewer { Viewer() }
    func updateUIView(_ view: Viewer, context: Context) { view.show(image) }

    final class Viewer: UIScrollView, UIScrollViewDelegate {
        let photo = UIImageView()
        private var last = CGSize.zero
        init() {
            super.init(frame: .zero)
            delegate = self
            addSubview(photo)
            let doubleTap = UITapGestureRecognizer(target: self, action: #selector(toggle(_:)))
            doubleTap.numberOfTapsRequired = 2
            addGestureRecognizer(doubleTap)
            contentInsetAdjustmentBehavior = .never
            showsHorizontalScrollIndicator = false
        }
        required init?(coder: NSCoder) { fatalError() }
        func show(_ image: CGImage) {
            guard photo.image?.cgImage !== image else { return }
            minimumZoomScale = 0.001
            maximumZoomScale = 5
            zoomScale = 1
            photo.image = UIImage(cgImage: image)
            photo.frame = CGRect(x: 0, y: 0, width: image.width, height: image.height)
            contentSize = photo.bounds.size
            last = .zero
            setNeedsLayout()
        }
        override func layoutSubviews() {
            super.layoutSubviews()
            guard bounds.width > 0, bounds.height > 0, photo.bounds.width > 0, last != bounds.size else { return }
            last = bounds.size
            let fit = bounds.width / photo.bounds.width
            maximumZoomScale = max(2, fit * 5)
            minimumZoomScale = min(fit, bounds.height / photo.bounds.height)
            zoomScale = fit
            scrollViewDidZoom(self)
        }
        func viewForZooming(in scrollView: UIScrollView) -> UIView? { photo }
        func scrollViewDidZoom(_ scrollView: UIScrollView) {
            let y = max(0, (bounds.height - photo.frame.height) / 2)
            let x = max(0, (bounds.width - photo.frame.width) / 2)
            contentInset = UIEdgeInsets(top: y, left: x, bottom: y, right: x)
        }
        @objc func toggle(_ gesture: UITapGestureRecognizer) {
            let fit = bounds.width / photo.bounds.width
            if zoomScale > fit * 1.05 { setZoomScale(fit, animated: true); return }
            let point = gesture.location(in: photo)
            let w = bounds.width / fit / 2, h = bounds.height / fit / 2
            zoom(to: CGRect(x: point.x - w/2, y: point.y - h/2, width: w, height: h), animated: true)
        }
    }
}

/// The shareable PNG is never decoded by the tall viewer. Only strips near
/// the viewport are resident, and work queued by a fling is cancellable.
struct TileDocument {
    let folder: URL
    let width: Int
    let height: Int

    init?(_ file: URL) throws {
        folder = LocalLibrary.tiles(file)
        guard FileManager.default.fileExists(atPath: folder.path) else { return nil }
        let size = try String(contentsOf: folder.appendingPathComponent("size.txt"), encoding: .utf8)
            .split(separator: " ").compactMap { Int($0) }
        guard size.count == 2, (96...8192).contains(size[0]), size[1] > 0, size[1] <= Int32.max
        else { throw LibraryIssue.missing }
        width = size[0]
        height = size[1]
    }

    func visible(_ rect: CGRect) -> Range<Int> {
        let step = LocalLibrary.tileHeight
        let count = (height - 1) / step + 1
        let first = min(count, max(0, Int(rect.minY) / step - 1))
        return first..<min(count, max(first, Int(rect.maxY) / step + 2))
    }
}

private struct TileViewer: UIViewRepresentable {
    let document: TileDocument
    func makeUIView(context: Context) -> Viewer { Viewer(document) }
    func updateUIView(_ view: Viewer, context: Context) {}

    private actor Loader {
        func read(_ file: URL, limit: Int) throws -> CGImage? {
            try Task.checkCancellation()
            return autoreleasepool {
                guard let source = CGImageSourceCreateWithURL(file as CFURL, nil) else { return nil }
                return CGImageSourceCreateThumbnailAtIndex(source, 0, [
                    kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceShouldCacheImmediately: true,
                    kCGImageSourceThumbnailMaxPixelSize: limit
                ] as CFDictionary)
            }
        }
    }

    final class Viewer: UIScrollView, UIScrollViewDelegate {
        private let document: TileDocument
        private let page = UIView()
        private let loader = Loader()
        private var active = [Int: (image: UIImageView, work: Task<Void, Never>)]()
        private var previousWidth: CGFloat = 0
        private var resolution = 0

        init(_ document: TileDocument) {
            self.document = document
            super.init(frame: .zero)
            delegate = self
            contentInsetAdjustmentBehavior = .never
            page.frame = CGRect(x: 0, y: 0, width: document.width, height: document.height)
            addSubview(page)
            contentSize = page.bounds.size
            let double = UITapGestureRecognizer(target: self, action: #selector(toggle(_:)))
            double.numberOfTapsRequired = 2
            addGestureRecognizer(double)
        }
        required init?(coder: NSCoder) { fatalError() }

        func viewForZooming(in scrollView: UIScrollView) -> UIView? { page }

        @objc private func toggle(_ gesture: UITapGestureRecognizer) {
            if zoomScale > minimumZoomScale * 1.05 {
                setZoomScale(minimumZoomScale, animated: true)
                return
            }
            let touch = gesture.location(in: page)
            let width = bounds.width / minimumZoomScale / 2
            let height = bounds.height / minimumZoomScale / 2
            zoom(to: CGRect(x: touch.x - width / 2, y: touch.y - height / 2, width: width, height: height), animated: true)
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard bounds.width > 0, bounds.height > 0 else { return }
            if previousWidth != bounds.width {
                previousWidth = bounds.width
                let row = max(0, contentOffset.y / zoomScale)
                let fit = bounds.width / page.bounds.width
                maximumZoomScale = max(2, fit * 5)
                minimumZoomScale = fit
                zoomScale = fit
                contentOffset.y = min(row * fit, max(0, contentSize.height - bounds.height))
            }
            let visible = document.visible(convert(bounds, to: page))
            let native = max(document.width, LocalLibrary.tileHeight)
            let limit = min(native, zoomScale >= 0.6 ? native : zoomScale >= 0.3 ? 3072 : 1536)
            for index in active.keys where !visible.contains(index) || resolution != limit {
                let tile = active.removeValue(forKey: index)
                tile?.work.cancel()
                tile?.image.removeFromSuperview()
            }
            resolution = limit
            for index in visible where active[index] == nil {
                let y = index * LocalLibrary.tileHeight
                let tile = UIImageView(frame: CGRect(x: 0, y: y, width: document.width,
                                                    height: min(LocalLibrary.tileHeight, document.height - y)))
                page.addSubview(tile)
                let file = document.folder.appendingPathComponent("\(index).png")
                let work = Task { [loader, weak tile] in
                    guard let image = try? await loader.read(file, limit: limit), !Task.isCancelled else { return }
                    tile?.image = UIImage(cgImage: image)
                }
                active[index] = (tile, work)
            }
        }
    }
}
