import Foundation
import UniformTypeIdentifiers

enum Inbox {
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
}

/// Own a shared batch until the enclosing sheet has finished dismissing.
/// Quick Look can temporarily cover the review screen without ending the import.
struct InboxQueue {
    private(set) var active: URL?

    mutating func claim(in root: URL? = Inbox.root) -> URL? {
        guard active == nil, let folder = Inbox.next(in: root) else { return nil }
        active = folder
        return folder
    }

    mutating func finish() {
        guard let active else { return }
        try? FileManager.default.removeItem(at: active)
        self.active = nil
    }
}
