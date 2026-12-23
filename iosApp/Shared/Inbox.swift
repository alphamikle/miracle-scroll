import Foundation
import UniformTypeIdentifiers

enum Inbox {
    private static let captureName = "ScrollCapture"

    static func isCapture(_ file: URL) -> Bool {
        file.deletingPathExtension().lastPathComponent == captureName &&
            CaptureDraft.Format(rawValue: file.pathExtension) != nil
    }

    static var root: URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.app.miraclescroll.shared")?
            .appendingPathComponent("Inbox", isDirectory: true)
    }

    static func save(_ providers: [NSItemProvider]) async throws {
        guard let root, !providers.isEmpty else { throw CocoaError(.fileNoSuchFile) }
        let fileManager = FileManager.default
        try fileManager.createDirectory(at: root, withIntermediateDirectories: true)
        let id = UUID().uuidString
        let draft = root.appendingPathComponent("." + id)
        try fileManager.createDirectory(at: draft, withIntermediateDirectories: false)
        defer { try? fileManager.removeItem(at: draft) }
        let video = providers.count == 1 && providers[0].hasItemConformingToTypeIdentifier(UTType.movie.identifier)
        let expected = video ? UTType.movie : UTType.image
        for (i, provider) in providers.enumerated() {
            try Task.checkCancellation()
            guard let type = provider.registeredTypeIdentifiers.compactMap({ UTType($0) }).first(where: { $0.conforms(to: expected) }) else {
                throw CocoaError(.fileReadUnsupportedScheme)
            }
            let name = String(format: "%05d", i)
            let url = draft.appendingPathComponent(name).appendingPathExtension(type.preferredFilenameExtension ?? (video ? "mov" : "png"))
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { file, error in
                    do {
                        guard let file else { throw error ?? CocoaError(.fileReadUnknown) }
                        try FileManager.default.copyItem(at: file, to: url)
                        continuation.resume()
                    } catch { continuation.resume(throwing: error) }
                }
            }
        }
        try Task.checkCancellation()
        try fileManager.moveItem(at: draft, to: root.appendingPathComponent(id))
    }

    static func next(in root: URL? = root) -> URL? {
        guard let root else { return nil }
        let folders = try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: [.creationDateKey],
            options: .skipsHiddenFiles).sorted {
                (try? $0.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast <
                ((try? $1.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast)
            }
        for folder in folders ?? [] {
            guard let contents = try? FileManager.default.contentsOfDirectory(atPath: folder.path) else { continue }
            if !contents.isEmpty { return folder }
            try? FileManager.default.removeItem(at: folder)
        }
        return nil
    }

    static func nextCapture(in root: URL? = root) -> URL? {
        guard let root, let folders = try? FileManager.default.contentsOfDirectory(
            at: root, includingPropertiesForKeys: [.creationDateKey], options: .skipsHiddenFiles
        ) else { return nil }
        return folders.sorted {
            (try? $0.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast <
            (try? $1.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast
        }.first {
            let folder = $0
            return CaptureDraft.Format.allCases.contains {
                FileManager.default.fileExists(atPath: folder.appendingPathComponent(captureName)
                    .appendingPathExtension($0.rawValue).path)
            }
        }
    }

    struct CaptureDraft {
        enum Format: String, CaseIterable {
            case quickTime = "mov"
            case mpeg4 = "mp4"
        }

        private let staging: URL
        private let destination: URL
        let movie: URL

        init(in root: URL? = Inbox.root, format: Format = .quickTime) throws {
            guard let root else { throw CocoaError(.fileNoSuchFile) }
            let files = FileManager.default
            try files.createDirectory(at: root, withIntermediateDirectories: true)
            let expired = Date.now.addingTimeInterval(-86_400)
            if let folders = try? files.contentsOfDirectory(at: root, includingPropertiesForKeys: [.creationDateKey]) {
                for folder in folders where folder.lastPathComponent.hasPrefix(".capture-") {
                    if let created = try? folder.resourceValues(forKeys: [.creationDateKey]).creationDate,
                       created < expired {
                        try? files.removeItem(at: folder)
                    }
                }
            }
            let id = UUID().uuidString
            staging = root.appendingPathComponent(".capture-" + id, isDirectory: true)
            destination = root.appendingPathComponent(id, isDirectory: true)
            movie = staging.appendingPathComponent(captureName).appendingPathExtension(format.rawValue)
            try files.createDirectory(at: staging, withIntermediateDirectories: false)
        }

        func publish() throws {
            let values = try movie.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
            guard values.isRegularFile == true, (values.fileSize ?? 0) > 0 else {
                throw CocoaError(.fileReadCorruptFile)
            }
            try FileManager.default.moveItem(at: staging, to: destination)
        }

        func discard() {
            try? FileManager.default.removeItem(at: staging)
        }
    }
}

/// Own a shared batch until the enclosing sheet has finished dismissing.
/// Quick Look can temporarily cover the review screen without ending the import.
struct InboxQueue {
    private(set) var active: URL?

    mutating func claim(in root: URL? = Inbox.root) -> URL? {
        guard active == nil, let folder = Inbox.nextCapture(in: root) ?? Inbox.next(in: root) else { return nil }
        active = folder
        return folder
    }

    mutating func finish() {
        guard let active else { return }
        try? FileManager.default.removeItem(at: active)
        self.active = nil
    }
}
