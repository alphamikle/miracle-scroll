import SwiftUI
import AVKit
import ScrollCore

struct CaptureDetail: View {
    let item: Capture
    let created: (Capture) -> Void
    let deleted: () -> Void
    @EnvironmentObject private var store: PremiumStore
    @State private var image: CGImage?
    @State private var player: AVPlayer?
    @State private var editing = false
    @State private var makingVideo = false
    @State private var premium = false
    @State private var editorPremium = false
    @State private var working = false
    @State private var saved = false
    @State private var confirming = false
    @State private var issue: String?

    var body: some View {
        Group {
            if let image {
                ZoomImage(image: image)
                    .accessibilityLabel("Screenshot, \(image.width) by \(image.height) pixels")
            } else if let player {
                VideoPlayer(player: player)
            } else { ProgressView() }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(uiColor: .secondarySystemBackground))
        .navigationTitle(item.label).navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(working)
        .toolbar {
            ToolbarItemGroup(placement: .primaryAction) {
                if image != nil { Button("Edit") { editing = true } }
                Menu {
                    Button("Save to Photos", systemImage: "square.and.arrow.down", action: export)
                    if image != nil {
                        Button("Make Scrolling Video", systemImage: "film") {
                            if store.access.canExportVideo { makingVideo = true }
                            else { premium = true }
                        }
                    }
                    Button("Delete", systemImage: "trash", role: .destructive) { confirming = true }
                } label: { Label("More", systemImage: "ellipsis.circle") }
                ShareLink(item: item.url)
            }
        }
        .disabled(working)
        .overlay {
            if working { ProgressView("Saving…").padding(24).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16)) }
        }
        .confirmationDialog("Delete from your library?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                do { try LocalLibrary.delete(item); deleted() } catch { issue = error.localizedDescription }
            }
        }
        .task(id: item.url) {
            image = nil
            player = nil
            if item.isVideo { player = AVPlayer(url: item.url) }
            else {
                do { image = try LocalLibrary.load(item.url) }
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
        .alert("Saved to Photos", isPresented: $saved) { Button("Done") {} }
        .alert("Couldn’t finish", isPresented: .exists($issue)) { Button("OK") {} } message: { Text(issue ?? "") }
    }

    private func export() {
        working = true
        Task {
            defer { working = false }
            do { try await LocalLibrary.export(item); saved = true }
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
