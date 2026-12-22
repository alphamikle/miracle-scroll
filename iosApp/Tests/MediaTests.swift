import AVFoundation
import ImageIO
import ScrollCore
import UniformTypeIdentifiers
import XCTest
@testable import MiracleScroll

final class MediaTests: XCTestCase {
    private let display = CGSize(width: 256, height: 512)
    private let free = AccessPolicy(premium: false)
    private let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)

    override func setUpWithError() throws {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try FileManager.default.removeItem(at: folder)
    }

    func testLumaCrossesTheFrameworkBoundaryWithoutBorrowingTheSource() {
        var data = Data([0, 1, 127, 128, 254, 255])
        let values = SampleBytes.shared.doCopy(data: data)
        data.resetBytes(in: 0..<data.count)
        XCTAssertEqual((0..<values.size).map { UInt8(bitPattern: values.get(index: $0)) },
                       [0, 1, 127, 128, 254, 255])
    }

    func testShuffledScreenshotsKeepNativePixelsAndOnlyOuterToolbars() async throws {
        let first = try screenshot(0)
        let middle = try screenshot(180, rotated: true)
        let last = try screenshot(360)
        let files = [last, first, middle, try screenshot(180)]
        let ordered = try await MediaEngine.ordered(files, access: free, display: display)
        XCTAssertEqual(ordered, [first, middle, last])

        var updates = [Double]()
        let image = try await MediaEngine.stitch(files, manual: false, access: free, display: display) {
            updates.append($0)
        }
        XCTAssertEqual(updates, updates.sorted())
        XCTAssertEqual(updates.last, 1)
        XCTAssertEqual(image.width, 256)
        XCTAssertEqual(image.height, 872)
        let rows = try pixels(image)
        guard rows.count == 256 * 872 else { return }
        for y in 0..<872 {
            let top = y < 450 ? 0 : 360
            for x in [0, 39, 112, 255] {
                XCTAssertEqual(rows[y * 256 + x], color(x, y - top, top), "Pixel (\(x), \(y))")
            }
        }
    }

    func testManualOrderRejectsReverseAndDuplicates() async throws {
        let a = try screenshot(0), b = try screenshot(200)
        let forward = try await MediaEngine.stitch([a, b], manual: true, access: free, display: display) { _ in }
        XCTAssertEqual(forward.height, 712)
        for files in [[b, a], [a, a, b]] {
            do {
                _ = try await MediaEngine.stitch(files, manual: true, access: free, display: display) { _ in }
                XCTFail("A manual join must advance")
            } catch ImportIssue.overlap(let index) {
                XCTAssertEqual(index, 1)
            }
        }
    }

    func testShortOverlapBlendsRepaintedPaper() async throws {
        let files = [try screenshot(330, paper: true), try screenshot(0, paper: true)]
        let image = try await MediaEngine.stitch(files, manual: false, access: free, display: display) { _ in }
        XCTAssertEqual(image.height, 842)
        let rows = try pixels(image)
        guard rows.count == 256 * 842 else { return }
        let levels = (428...448).map { rows[$0 * 256 + 100] & 255 }
        XCTAssertEqual(levels.first, 94)
        XCTAssertEqual(levels.last, 97)
        XCTAssertTrue(levels.contains(95) && levels.contains(96))
        XCTAssertEqual(levels, levels.sorted())
    }

    func testChecksOriginalCountAndEveryOrientedHeightBeforePlanning() async throws {
        let a = try screenshot(0)
        let b = try screenshot(180)
        let files = [a, b, b, a, b, a]
        do {
            _ = try await MediaEngine.ordered(files, access: free, display: display)
            XCTFail("Count must be checked before deduplication")
        } catch let issue as ImportIssue {
            XCTAssertTrue(issue.requiresPremium)
            guard case .count = issue else { return XCTFail(issue.localizedDescription) }
        }
        let premium = AccessPolicy(premium: true)
        let ordered = try await MediaEngine.ordered(files, access: premium, display: display)
        XCTAssertEqual(ordered, [a, b])
        let tall = try screenshot(200, rotated: true, height: 769)
        do {
            _ = try await MediaEngine.stitch([a, b, tall], manual: true, access: free, display: display) { _ in }
            XCTFail("The last input exceeds the display limit")
        } catch ImportIssue.height(let limit) {
            XCTAssertEqual(limit, 768)
        }
    }

    func testCorruptFileAndCancellationDoNotReturnAnImage() async throws {
        let file = folder.appendingPathComponent("bad.png")
        try Data([0, 1, 2]).write(to: file)
        let files = [try screenshot(0), try screenshot(180)]
        do {
            _ = try await MediaEngine.ordered(files + [file], access: free, display: display)
            XCTFail("Corrupt input must fail")
        } catch let issue as ImportIssue {
            XCTAssertFalse(issue.requiresPremium)
        }
        let task = Task {
            try await MediaEngine.stitch(files, manual: true, access: free, display: display) { _ in
                withUnsafeCurrentTask { $0?.cancel() }
            }
        }
        do {
            _ = try await task.value
            XCTFail("Cancelled import returned an image")
        } catch is CancellationError {}
    }

    func testRotatedRecordingWithReverseMotionAndFiveSecondBoundary() async throws {
        let tops = [240, 360, 480, 360, 240, 120, 0, 120, 240, 360]
        let file = try await movie(tops, rotated: true)
        var updates = [Double]()
        let image = try await MediaEngine.recording(file, access: free, display: display) { updates.append($0) }
        XCTAssertEqual(updates, updates.sorted())
        XCTAssertEqual(updates.last, 1)
        XCTAssertEqual(image.width, 256)
        XCTAssertEqual(image.height, 992)
        let rows = try pixels(image)
        guard rows.count == 256 * 992 else { return }
        for (x, y) in [(40, 20), (212, 20), (73, 230), (157, 735), (174, 970)] {
            let top = y < 475 ? 0 : 480
            let expected = color(x, y - top, top)
            for shift in [0, 8, 16] {
                let component = (rows[y * 256 + x] >> shift) & 255
                XCTAssertEqual(Double(component), Double((expected >> shift) & 255), accuracy: 22)
            }
        }
    }

    func testStillRecordingCannotProduceAScroll() async throws {
        let file = try await movie([0, 0, 0, 0], rotated: false)
        do {
            _ = try await MediaEngine.recording(file, access: free, display: display) { _ in }
            XCTFail("A stationary recording must not create an image")
        } catch ImportIssue.motion {}
    }

    func testCancellationDuringRecordingRender() async throws {
        let file = try await movie([0, 120, 240, 360, 480], rotated: false)
        let task = Task {
            try await MediaEngine.recording(file, access: free, display: display) { progress in
                if progress > 0.62 && progress < 1 {
                    withUnsafeCurrentTask { $0?.cancel() }
                }
            }
        }
        do {
            _ = try await task.value
            XCTFail("A cancelled second pass must not publish partial pixels")
        } catch is CancellationError {}
    }

    func testRecordingOverFiveSecondsRequiresPremium() async throws {
        let file = try await movie(Array(stride(from: 0, through: 500, by: 50)), rotated: false)
        do {
            _ = try await MediaEngine.recording(file, access: free, display: display) { _ in }
            XCTFail("The final frame extends past the limit")
        } catch let issue as ImportIssue {
            XCTAssertTrue(issue.requiresPremium)
            guard case .duration = issue else { return XCTFail(issue.localizedDescription) }
        }
        let image = try await MediaEngine.recording(file, access: AccessPolicy(premium: true),
                                                    display: display) { _ in }
        XCTAssertEqual(image.height, 1012)
    }

    // Each row has a stable, nonrepeating pattern and fixed chrome at both ends.
    private func color(_ x: Int, _ y: Int, _ top: Int, paper: Bool = false) -> UInt32 {
        if y < 68 { return x < 128 ? 0xff286498 : 0xffa53640 }
        if y >= 480 { return 0xff43835a }
        var hash = UInt32((y + top) * 64 + x / 4)
        hash = (hash ^ (hash >> 16)) &* 0x7feb352d
        hash = (hash ^ (hash >> 15)) &* 0x846ca68b
        var level = (hash ^ (hash >> 16)) & 255
        if paper {
            level = ((428...448).contains(y + top) ? 94 : level * 3 / 4) + UInt32(top / 100)
        }
        return 0xff000000 | level * 0x010101
    }

    private func fill(_ data: UnsafeMutableRawPointer, stride: Int, top: Int,
                      rotated: Bool, height: Int = 512, paper: Bool = false) {
        for y in 0..<height {
            for x in 0..<256 {
                let offset = rotated ? (255 - x) * stride + 4 * y : y * stride + 4 * x
                data.storeBytes(of: color(x, y, top, paper: paper), toByteOffset: offset, as: UInt32.self)
            }
        }
    }

    private func bitmap(_ width: Int, _ height: Int) throws -> CGContext {
        let format = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
        return try XCTUnwrap(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                      bytesPerRow: width * 4, space: XCTUnwrap(CGColorSpace(name: CGColorSpace.sRGB)),
                                      bitmapInfo: format))
    }

    private func pixels(_ image: CGImage) throws -> [UInt32] {
        let context = try bitmap(image.width, image.height)
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let base = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt32.self)
        return withExtendedLifetime(context) {
            Array(UnsafeBufferPointer(start: base, count: image.width * image.height))
        }
    }

    private func screenshot(_ top: Int, rotated: Bool = false, height: Int = 512, paper: Bool = false) throws -> URL {
        let context = try bitmap(rotated ? height : 256, rotated ? 256 : height)
        fill(try XCTUnwrap(context.data), stride: context.bytesPerRow, top: top, rotated: rotated,
             height: height, paper: paper)
        let type: UTType = rotated ? .tiff : .png
        let file = folder.appendingPathComponent(UUID().uuidString).appendingPathExtension(rotated ? "tiff" : "png")
        let output = try XCTUnwrap(CGImageDestinationCreateWithURL(file as CFURL, type.identifier as CFString, 1, nil))
        let options = [kCGImagePropertyOrientation: rotated ? 6 : 1] as CFDictionary
        CGImageDestinationAddImage(output, try XCTUnwrap(context.makeImage()), options)
        XCTAssertTrue(CGImageDestinationFinalize(output))
        return file
    }

    private func movie(_ tops: [Int], rotated: Bool) async throws -> URL {
        let file = folder.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        let writer = try AVAssetWriter(outputURL: file, fileType: .mov)
        let width = rotated ? 512 : 256, height = rotated ? 256 : 512
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: width, AVVideoHeightKey: height,
            AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: 6_000_000, AVVideoMaxKeyFrameIntervalKey: 1]
        ])
        if rotated { input.transform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: 256, ty: 0) }
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferWidthKey as String: width, kCVPixelBufferHeightKey as String: height,
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
        ])
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        writer.startSession(atSourceTime: .zero)
        let pool = try XCTUnwrap(adaptor.pixelBufferPool)
        for (i, top) in tops.enumerated() {
            let deadline = Date().addingTimeInterval(10)
            while !input.isReadyForMoreMediaData {
                guard writer.status == .writing, Date() < deadline else {
                    throw writer.error ?? CocoaError(.fileWriteUnknown)
                }
                try await Task.sleep(nanoseconds: 2_000_000)
            }
            var frame: CVPixelBuffer?
            XCTAssertEqual(CVPixelBufferPoolCreatePixelBuffer(nil, pool, &frame), kCVReturnSuccess)
            let buffer = try XCTUnwrap(frame)
            CVPixelBufferLockBaseAddress(buffer, [])
            fill(try XCTUnwrap(CVPixelBufferGetBaseAddress(buffer)), stride: CVPixelBufferGetBytesPerRow(buffer),
                 top: top, rotated: rotated)
            CVPixelBufferUnlockBaseAddress(buffer, [])
            guard adaptor.append(buffer, withPresentationTime: CMTime(value: Int64(i), timescale: 2)) else {
                throw writer.error ?? CocoaError(.fileWriteUnknown)
            }
        }
        writer.endSession(atSourceTime: CMTime(value: Int64(tops.count), timescale: 2))
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        return file
    }
}
