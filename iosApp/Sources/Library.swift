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

        func discard() {
            try? FileManager.default.removeItem(at: draft)
            try? FileManager.default.removeItem(at: LocalLibrary.original(item))
        }

        @MainActor func publish(authorized: () -> Bool) throws -> Capture {
            do {
                try Task.checkCancellation()
                guard authorized() else { throw LibraryIssue.changed }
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
            let orphan = url.pathExtension == "source" &&
                !manager.fileExists(atPath: url.deletingPathExtension().appendingPathExtension("png").path)
            if orphan || url.pathExtension == "pending" { try? manager.removeItem(at: url) }
        }
    }

    static func stage(_ image: CGImage, access: AccessPolicy, in directory: URL = folder) async throws -> Pending {
        try Task.checkCancellation()
        let output = try Watermarks.render(image, access: access)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let id = UUID().uuidString
        let capture = Capture(url: directory.appendingPathComponent(id + ".png"), date: Date())
        let pending = Pending(item: capture, draft: directory.appendingPathComponent(id + ".pending"))
        do {
            try encode(output, to: pending.draft)
            if output !== image { try encode(image, to: original(capture)) }
            return pending
        } catch {
            pending.discard()
            throw error
        }
    }

    private static func encode(_ image: CGImage, to url: URL) throws {
        try Task.checkCancellation()
        guard let writer = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil)
        else { throw CocoaError(.fileWriteUnknown) }
        CGImageDestinationAddImage(writer, image, nil)
        guard CGImageDestinationFinalize(writer) else { throw CocoaError(.fileWriteOutOfSpace) }
    }

    static func original(_ item: Capture) -> URL {
        item.url.deletingPathExtension().appendingPathExtension("source")
    }

    static func delete(_ item: Capture) throws {
        try FileManager.default.removeItem(at: item.url)
        try? FileManager.default.removeItem(at: original(item))
    }

    static func storeMovie(_ file: URL) throws -> Capture {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appendingPathComponent(UUID().uuidString + ".mp4")
        try FileManager.default.moveItem(at: file, to: url)
        return Capture(url: url, date: Date())
    }

    static func load(_ file: URL) throws -> CGImage {
        guard let source = CGImageSourceCreateWithURL(file as CFURL, nil),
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
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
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
