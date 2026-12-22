import XCTest
import ScrollCore
@testable import MiracleScroll

@MainActor
final class LibraryTests: XCTestCase {
    private func stage(_ folder: URL) async throws -> LocalLibrary.Pending {
        let canvas = try XCTUnwrap(CGContext(data: nil, width: 640, height: 1050, bitsPerComponent: 8,
            bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
        let input = try XCTUnwrap(canvas.makeImage())
        return try await LocalLibrary.stage(input, access: AccessPolicy(premium: false), in: folder)
    }

    func testCopiesKeepTheirOwnFilesAndDeleteOnlyTheirSource() async throws {
        let folder = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let first = try await stage(folder).publish { true }
        let copy = try await stage(folder).publish { true }
        XCTAssertEqual(try LocalLibrary.entries(in: folder).count, 2)
        XCTAssertEqual(try LocalLibrary.load(LocalLibrary.original(copy)).height, 1050)
        XCTAssertGreaterThan(try LocalLibrary.load(copy.url).height, 1050)
        try LocalLibrary.delete(copy)
        XCTAssertFalse(FileManager.default.fileExists(atPath: LocalLibrary.original(copy).path))
        XCTAssertEqual(try LocalLibrary.entries(in: folder).map(\.url), [first.url])
    }

    func testRevocationAndInterruptionCannotPublishPrivateSource() async throws {
        let folder = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let pending = try await stage(folder)
        XCTAssertTrue(try LocalLibrary.entries(in: folder).isEmpty)
        XCTAssertThrowsError(try pending.publish { false })
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: folder.path).isEmpty)
        _ = try await stage(folder)
        LocalLibrary.cleanup(in: folder)
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: folder.path).isEmpty)
    }

    func testEmptyShareDoesNotBlockNextBatch() throws {
        let folder = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let empty = folder.appendingPathComponent("first")
        let valid = folder.appendingPathComponent("second")
        let manager = FileManager.default
        try manager.createDirectory(at: empty, withIntermediateDirectories: true)
        try manager.createDirectory(at: valid, withIntermediateDirectories: true)
        try Data([0]).write(to: valid.appendingPathComponent("image.png"))
        XCTAssertEqual(Inbox.next(in: folder)?.path, valid.path)
    }
}
