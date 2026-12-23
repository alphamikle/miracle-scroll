import SwiftUI
import ScrollCore
import Photos
import AVFoundation
import UniformTypeIdentifiers
import ImageIO

struct Capture: Identifiable, Hashable {
    let url: URL
    var id: URL { url }
    let date: Date
    var isVideo: Bool { url.pathExtension == "mp4" }
    var label: String { isVideo ? "Scrolling video" : "Screenshot" }
}

enum LocalLibrary {
    static var folder: URL {
        URL.applicationSupportDirectory.appending(path: "Library", directoryHint: .isDirectory)
    }

    static func entries(in directory: URL = folder) throws -> [Capture] {
        let manager = FileManager.default
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        return try manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey],
            options: .skipsHiddenFiles).filter { ["png", "mp4"].contains($0.pathExtension) }.map {
                let date = try $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
                return Capture(url: $0, date: date ?? .distantPast)
            }.sorted { $0.date > $1.date }
    }

    struct Pending {
        let item: Capture
        let draft: URL
        let width: Int
        let height: Int
        var preview: CGImage?
        let tiled: Bool

        init(in directory: URL, width: Int, height: Int, tiled: Bool = false) throws {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let id = UUID().uuidString
            item = Capture(url: directory.appendingPathComponent(id + ".png"), date: Date())
            draft = directory.appendingPathComponent(id + ".pending")
            self.width = width
            self.height = height
            self.tiled = tiled
        }

        func discard() {
            let manager = FileManager.default
            try? manager.removeItem(at: draft)
            guard !manager.fileExists(atPath: item.url.path) else { return }
            try? manager.removeItem(at: LocalLibrary.original(item))
            try? manager.removeItem(at: LocalLibrary.tiles(item.url))
        }

        @MainActor func publish(authorized: () -> Bool) throws -> Capture {
            do {
                try Task.checkCancellation()
                guard authorized() else { throw LibraryIssue.changed }
                // Sidecars are staged under the same private UUID. Moving the PNG
                // last makes the complete capture visible to entries(in:).
                if tiled {
                    let folder = LocalLibrary.tiles(item.url)
                    guard FileManager.default.fileExists(atPath: folder.appendingPathComponent("size.txt").path),
                          FileManager.default.fileExists(atPath: folder.appendingPathComponent("overview.png").path)
                    else { throw LibraryIssue.missing }
                }
                try FileManager.default.moveItem(at: draft, to: item.url)
                return item
            } catch {
                discard()
                throw error
            }
        }
    }

    static func cleanup(in directory: URL = folder) {
        let manager = FileManager.default
        guard let entries = try? manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) else { return }
        for url in entries where UUID(uuidString: url.deletingPathExtension().lastPathComponent) != nil {
            let orphan = ["source", "tiles"].contains(url.pathExtension) &&
                !manager.fileExists(atPath: url.deletingPathExtension().appendingPathExtension("png").path)
            if orphan || url.pathExtension == "pending" { try? manager.removeItem(at: url) }
        }
    }

    static func stage(_ image: CGImage, access: AccessPolicy, in directory: URL = folder, preview: Bool = false) async throws -> Pending {
        try Task.checkCancellation()
        // Import previews use a single compression pass for the PNG and the
        // editable original. Editor exports retain their existing encoder.
        if preview, let staged = try stageOpaqueScreenshot(image, access: access, in: directory) {
            return staged
        }
        try Task.checkCancellation()
        let output = try Watermarks.render(image, access: access)
        guard canLoadUntiled(width: output.width, height: output.height) else { throw ImportIssue.tooLarge }
        var pending = try Pending(in: directory, width: output.width, height: output.height)
        if preview { pending.preview = overview(output) }
        do {
            try encode(output, to: pending.draft)
            if output !== image { try encode(image, to: original(pending.item)) }
            return pending
        } catch {
            pending.discard()
            throw error
        }
    }

    // The reveal uses the exact watermarked output without reopening a large PNG.
    private static func overview(_ image: CGImage) -> CGImage? {
        guard let context = overviewContext(width: image.width, height: image.height) else { return nil }
        context.draw(image, in: CGRect(x: 0, y: 0, width: context.width, height: context.height))
        return context.makeImage()
    }

    static func overviewContext(width: Int, height: Int) -> CGContext? {
        let ratio = min(1, 1440 / CGFloat(max(width, height)))
        let w = max(1, Int((CGFloat(width) * ratio).rounded()))
        let h = max(1, Int((CGFloat(height) * ratio).rounded()))
        let context = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8,
                                bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        context?.interpolationQuality = .medium
        return context
    }

    static func encode(_ image: CGImage, to url: URL) throws {
        try Task.checkCancellation()
        guard let writer = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil)
        else { throw CocoaError(.fileWriteUnknown) }
        CGImageDestinationAddImage(writer, image, nil)
        guard CGImageDestinationFinalize(writer) else { throw CocoaError(.fileWriteOutOfSpace) }
    }

    static func original(_ item: Capture) -> URL {
        item.url.deletingPathExtension().appendingPathExtension("source")
    }

    static let tileHeight = 1024

    static func tiles(_ url: URL) -> URL {
        url.deletingPathExtension().appendingPathExtension("tiles")
    }

    static func canLoadUntiled(width: Int, height: Int) -> Bool {
        width > 0 && height > 0 && width <= (56 << 20) / height
    }

    static func needsTiles(width: Int, height: Int) -> Bool {
        height <= 0 || height > 32768 || width > (48 << 20) / height
    }

    static func delete(_ item: Capture) throws {
        try FileManager.default.removeItem(at: item.url)
        try? FileManager.default.removeItem(at: original(item))
        try? FileManager.default.removeItem(at: tiles(item.url))
    }

    static func storeMovie(_ file: URL) throws -> Capture {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appendingPathComponent(UUID().uuidString + ".mp4")
        try FileManager.default.moveItem(at: file, to: url)
        return Capture(url: url, date: Date())
    }

    // ImageIO can decode the entire PNG even when asked for a thumbnail.
    // Check dimensions independently of the sidecar, which may be missing.
    private static func boundedSource(_ url: URL) -> CGImageSource? {
        let options = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithURL(url as CFURL, options),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, options) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0 else { return nil }
        if needsTiles(width: width, height: height) {
            // Legacy screenshots can be taller than 32K. Allow the old 48 MP
            // canvas plus up to 8 MP for the two watermark bands.
            guard canLoadUntiled(width: width, height: height),
                  !FileManager.default.fileExists(atPath: tiles(url).path),
                  (try? hasTileMarker(url)) == false else { return nil }
        }
        return source
    }

    static func load(_ file: URL) throws -> CGImage {
        guard let source = boundedSource(file),
              let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { throw CocoaError(.fileReadCorruptFile) }
        return image
    }

    static func thumbnail(_ url: URL, size: Int = 580) async -> UIImage? {
        if UTType(filenameExtension: url.pathExtension)?.conforms(to: .movie) == true {
            let generator = AVAssetImageGenerator(asset: AVURLAsset(url: url))
            generator.appliesPreferredTrackTransform = true
            generator.maximumSize = CGSize(width: size, height: size)
            guard let image = try? await generator.image(at: .zero).image else { return nil }
            return UIImage(cgImage: image)
        }
        let folder = tiles(url)
        let useOverview = url.pathExtension == "png" && FileManager.default.fileExists(atPath: folder.path)
        let input = useOverview ? folder.appendingPathComponent("overview.png") : url
        guard let source = boundedSource(input),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: size
              ] as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }

    static func export(_ item: Capture) async throws {
        let permission = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard permission == .authorized || permission == .limited else { throw LibraryIssue.permission }
        try await PHPhotoLibrary.shared().performChanges {
            let change = PHAssetCreationRequest.forAsset()
            change.addResource(with: item.isVideo ? .video : .photo, fileURL: item.url, options: nil)
        }
    }
}

enum LibraryIssue: LocalizedError {
    case permission, missing, changed, unavailable
    var errorDescription: String? {
        switch self {
        case .permission: "Allow Miracle Scroll to add photos in Settings, or share the file instead."
        case .missing: "The selected file couldn’t be opened. Try downloading it from iCloud first."
        case .changed: "Premium access changed. Review your selection and try again."
        case .unavailable: "Choose at least two overlapping screenshots of the same size."
        }
    }
}

struct Thumbnail: View {
    let file: URL
    @State private var image: UIImage?
    var body: some View {
        Rectangle().fill(Color(uiColor: .tertiarySystemFill))
            .overlay(alignment: .top) {
                if let image {
                    Image(uiImage: image).resizable().scaledToFill()
                } else { ProgressView().frame(maxHeight: .infinity) }
            }.clipped()
            .task(id: file) { image = await LocalLibrary.thumbnail(file) }
    }
}
