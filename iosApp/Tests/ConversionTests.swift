import XCTest
import UIKit
import ScrollCore
@testable import MiracleScroll

final class ConversionTests: XCTestCase {
    func testLateOrInvalidProgressCannotAdvanceANewJob() {
        let old = Conversion(video: false, count: 3)
        var current = Conversion(video: true, count: 1)
        current.advance(1, for: old.id)
        XCTAssertEqual(current.progress, 0)
        let id = current.id
        current.advance(0.4, for: id)
        current.advance(0.12, for: id)
        current.advance(.nan, for: id)
        current.advance(.infinity, for: id)
        XCTAssertEqual(current.progress, 0.4)
        current.saving = true
        current.advance(1, for: id)
        XCTAssertEqual(current.progress, 0.4)
    }

    func testNoSuccessOrFullProgressBeforePublication() {
        for isVideo in [true, false] {
            var job = Conversion(video: isVideo, count: isVideo ? 1 : 3)
            let id = job.id
            let initial = job.title
            job.advance(isVideo ? 0.58 : 0.45, for: id)
            XCTAssertNotEqual(initial, job.title)
            let overlap = job.title
            job.advance(0.75, for: id)
            XCTAssertNotEqual(overlap, job.title)
            job.advance(2, for: id)
            let rendered = job.fraction
            XCTAssertLessThan(rendered, 1)
            job.saving = true
            XCTAssertGreaterThan(job.fraction, rendered)
            XCTAssertLessThan(job.fraction, 1)
            XCTAssertNil(job.result)
            let capture = Capture(url: URL.temporaryDirectory.appendingPathComponent("test.png"), date: Date())
            job.result = .init(item: capture, preview: nil, width: 120, height: 1800)
            XCTAssertEqual(job.fraction, 1)
            XCTAssertEqual(job.title, "Saved to Library")
        }
    }

    @MainActor
    func testPreviewFitsItsBudgetAndReflectsThePublishedWatermark() async throws {
        let folder = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let canvas = try XCTUnwrap(CGContext(data: nil, width: 512, height: 4000, bitsPerComponent: 8,
            bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
        let source = try XCTUnwrap(canvas.makeImage())
        let pending = try await LocalLibrary.stage(source, access: AccessPolicy(premium: false),
                                                   in: folder, preview: true)
        let preview = try XCTUnwrap(pending.preview)
        let output = try LocalLibrary.load(pending.publish { true }.url)
        XCTAssertEqual(pending.width, output.width)
        XCTAssertEqual(pending.height, output.height)
        XCTAssertGreaterThan(output.height, source.height)
        XCTAssertEqual(preview.height, 1440)
        XCTAssertEqual(Double(preview.width), Double(output.width) * 1440 / Double(output.height), accuracy: 0.5)
    }

    func testSourceFanIsBoundedAndFollowsSelectedOrder() async throws {
        let folder = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var files = [URL]()
        for width in [64, 100, 128, 160, 256] {
            let canvas = try XCTUnwrap(CGContext(data: nil, width: width, height: 360, bitsPerComponent: 8,
                bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
            let file = folder.appendingPathComponent("\(width).png")
            let image = UIImage(cgImage: try XCTUnwrap(canvas.makeImage()))
            try XCTUnwrap(image.pngData()).write(to: file)
            files.append(file)
        }
        let images = await SourcePreviews.load(files.reversed(), video: false)
        XCTAssertEqual(images.map { $0.size.width }, [256, 128, 64])
    }
}
