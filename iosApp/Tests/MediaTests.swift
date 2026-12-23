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

    func testPreparedOrderSurvivesDuplicateRemovalAndPixelCacheDiscard() async throws {
        let first = try screenshot(0), last = try screenshot(360)
        let middle = try screenshot(180, rotated: true), duplicate = try screenshot(180)
        var prepared = try await MediaEngine.prepareScreenshots([last, middle, duplicate, first],
                                                                access: free, display: display)
        XCTAssertEqual(prepared.files, [first, middle, last])
        try FileManager.default.removeItem(at: duplicate)
        let reference = try await MediaEngine.stitch(prepared.files, manual: false, access: free,
                                                     display: display) { _ in }
        let expected = try pixels(reference)
        for attempt in 0...1 {
            if attempt == 1 { prepared.discardPixels() }
            var updates = [Double]()
            let image = try await MediaEngine.stitch(prepared.files, manual: false, access: free,
                                                     display: display, prepared: prepared) { updates.append($0) }
            XCTAssertEqual(updates.first, 0.6, "Creation should skip sampling and planning")
            XCTAssertEqual(updates, updates.sorted())
            XCTAssertEqual(updates.last, 1)
            XCTAssertEqual(image.height, 872)
            XCTAssertTrue(try pixels(image) == expected)
        }
    }

    func testPreparedOrderDoesNotOverrideManualOrChangedSelection() async throws {
        let a = try screenshot(0), b = try screenshot(180), c = try screenshot(360)
        let prepared = try await MediaEngine.prepareScreenshots([c, a, b], access: free, display: display)
        for (files, manual) in [([a, b, c], true), ([c, b, a], false), ([a, b], false)] {
            var updates = [Double]()
            let image = try await MediaEngine.stitch(files, manual: manual, access: free, display: display,
                                                     prepared: prepared) { updates.append($0) }
            XCTAssertLessThan(try XCTUnwrap(updates.first), 0.6)
            XCTAssertEqual(image.height, files.count == 2 ? 692 : 872)
        }
        do {
            _ = try await MediaEngine.stitch([c, b, a], manual: true, access: free, display: display,
                                             prepared: prepared) { _ in }
            XCTFail("A previous automatic plan must not rescue an invalid manual join")
        } catch ImportIssue.overlap(let index) {
            XCTAssertEqual(index, 1)
        }
    }

    func testPreparedOrderRejectsStalePixelsAtTheSameURL() async throws {
        let a = try screenshot(0), b = try screenshot(180)
        let files = [a, b]
        for atomic in [true, false] {
            let prepared = try await MediaEngine.prepareScreenshots(files, access: free, display: display)
            let offset = atomic ? 240 : 120
            let replacement = try Data(contentsOf: screenshot(offset))
            try replacement.write(to: b, options: atomic ? .atomic : [])
            let image = try await MediaEngine.stitch(files, manual: false, access: free, display: display,
                                                     prepared: prepared) { _ in }
            XCTAssertEqual(image.height, 512 + offset)
        }
        let prepared = try await MediaEngine.prepareScreenshots(files, access: free, display: display)
        try FileManager.default.removeItem(at: b)
        do {
            _ = try await MediaEngine.stitch(files, manual: false, access: free, display: display,
                                             prepared: prepared) { _ in }
            XCTFail("Deleted imports must not be restored from scratch storage")
        } catch ImportIssue.unreadableImage {}
    }

    func testPreparedOrderRechecksOriginalCountAndOrientedDisplayLimit() async throws {
        let a = try screenshot(0, rotated: true), b = try screenshot(180, rotated: true)
        let premium = AccessPolicy(premium: true)
        let many = try await MediaEngine.prepareScreenshots([b, a, b, a, b, a], access: premium, display: display)
        XCTAssertEqual(many.files, [a, b])
        do {
            _ = try await MediaEngine.stitch(many.files, manual: false, access: free, display: display,
                                             prepared: many) { _ in }
            XCTFail("Deduplication must not bypass the original count limit")
        } catch ImportIssue.count {}
        let pair = try await MediaEngine.prepareScreenshots([b, a], access: premium, display: display)
        do {
            _ = try await MediaEngine.stitch(pair.files, manual: false, access: free,
                                             display: CGSize(width: 256, height: 300), prepared: pair) { _ in }
            XCTFail("The oriented height exceeds the current display limit")
        } catch ImportIssue.height(let limit) {
            XCTAssertEqual(limit, 450)
        }
    }

    func testPreparedFadesMatchFreshPixelsAndRespectCancellation() async throws {
        let files = [try screenshot(330, paper: true), try screenshot(0, paper: true)]
        let prepared = try await MediaEngine.prepareScreenshots(files, access: free, display: display)
        let reference = try await MediaEngine.stitch(files, manual: false, access: free, display: display) { _ in }
        let image = try await MediaEngine.stitch(prepared.files, manual: false, access: free,
                                                 display: display, prepared: prepared) { _ in }
        XCTAssertTrue(try pixels(reference) == pixels(image))
        let task = Task {
            try await MediaEngine.stitch(prepared.files, manual: false, access: free,
                                         display: display, prepared: prepared) { progress in
                if progress > 0.6 { withUnsafeCurrentTask { $0?.cancel() } }
            }
        }
        do {
            _ = try await task.value
            XCTFail("A cancelled prepared render returned an image")
        } catch is CancellationError {}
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

    func testFastFlickNeedsEveryIntermediateVideoFrame() async throws {
        // At 60 Hz, dropping every second frame loses an entire viewport.
        // At 120 Hz, any three consecutive omissions do the same.
        for (rate, step) in [(60, 270), (120, 140)] {
            let positions = Array(stride(from: 0, through: 1120, by: step))
            let url = try await movie(positions, rotated: false, fps: Int32(rate))
            let result = try await MediaEngine.recording(url, access: free, display: display) { _ in }
            let distance = try XCTUnwrap(positions.last)
            XCTAssertEqual(result.width, 256)
            XCTAssertEqual(result.height, 512 + distance)
            guard result.height == 512 + distance else { return }
            // At 120 fps AVC quantizes the noise pattern heavily. Match against
            // the actual decoded samples and require the exact document row.
            let rows = try pixels(result)
            let asset = AVURLAsset(url: url)
            let tracks = try await asset.loadTracks(withMediaType: .video)
            let reader = try AVAssetReader(asset: asset)
            let video = AVAssetReaderTrackOutput(track: try XCTUnwrap(tracks.first), outputSettings: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
            ])
            reader.add(video)
            XCTAssertTrue(reader.startReading())
            var covered = Array(repeating: false, count: rows.count)
            for (frame, top) in positions.enumerated() {
                let buffer = try XCTUnwrap(video.copyNextSampleBuffer()?.imageBuffer)
                XCTAssertEqual(CVPixelBufferLockBaseAddress(buffer, .readOnly), kCVReturnSuccess)
                defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
                let base = try XCTUnwrap(CVPixelBufferGetBaseAddress(buffer)).assumingMemoryBound(to: UInt32.self)
                let stride = CVPixelBufferGetBytesPerRow(buffer) / MemoryLayout<UInt32>.stride
                let first = frame == 0 ? 0 : 68
                let end = frame == positions.count - 1 ? 512 : 480
                for y in first..<end {
                    for x in 0..<256 {
                        let target = (top + y) * 256 + x
                        if rows[target] == base[y * stride + x] { covered[target] = true }
                    }
                }
            }
            XCTAssertTrue(covered.allSatisfy { $0 }, "Unmatched pixels at \(rate) fps")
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

    @MainActor
    func testCapturedMovieTrimsTransitionsBeforeStitchingAndChecksSelectedDuration() async throws {
        let scroll = [0, 120, 240, 360]
        let file = try await movie([800, 800] + scroll + [900, 900, 900, 900, 900, 900], rotated: false)
        let referenceFile = try await movie(scroll, rotated: false)
        let reference = try await MediaEngine.recording(referenceFile, access: free, display: display) { _ in }
        let inbox = folder.appendingPathComponent("Inbox", isDirectory: true)
        let capture = ScreenCaptureLifecycle(root: { inbox })
        let id = try XCTUnwrap(capture.begin())
        let destination = try XCTUnwrap(capture.selectDisplay(for: id))
        try FileManager.default.copyItem(at: file, to: destination)
        capture.didStartRecording(id)
        capture.complete(id)
        let ready = try XCTUnwrap(Inbox.nextCapture(in: inbox)).appendingPathComponent(destination.lastPathComponent)

        let range = CMTimeRange(start: CMTime(value: 1, timescale: 1), duration: CMTime(value: 2, timescale: 1))
        let result = try await MediaEngine.recording(ready, access: free, display: display, timeRange: range) { _ in }
        XCTAssertEqual(result.height, 872)
        let observed = try pixels(result)
        let expected = try pixels(reference)
        XCTAssertEqual(observed.count, expected.count)
        // The same frames are encoded in two different H.264 sequences.
        let colorDifference = zip(observed, expected).reduce(0) { sum, pair in
            sum + [0, 8, 16].reduce(0) { partial, shift in
                partial + abs(Int((pair.0 >> shift) & 255) - Int((pair.1 >> shift) & 255))
            }
        }
        XCTAssertLessThan(Double(colorDifference) / Double(expected.count * 3), 4)
        let overLimit = CMTimeRange(start: .zero, duration: CMTime(value: 11, timescale: 2))
        do {
            _ = try await MediaEngine.recording(ready, access: free, display: display, timeRange: overLimit) { _ in }
            XCTFail("A selected range above five seconds must still require Premium")
        } catch ImportIssue.duration {}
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

    private func movie(_ tops: [Int], rotated: Bool, fps: Int32 = 2) async throws -> URL {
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
            guard adaptor.append(buffer, withPresentationTime: CMTime(value: Int64(i), timescale: fps)) else {
                throw writer.error ?? CocoaError(.fileWriteUnknown)
            }
        }
        writer.endSession(atSourceTime: CMTime(value: Int64(tops.count), timescale: fps))
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        return file
    }
}

// Only the small pixel fixtures need an unwatermarked CGImage. Production
// recording imports feed the same raw rows directly to the streaming writer.
private extension MediaEngine {
    static func recording(_ file: URL, access: AccessPolicy, display: CGSize,
                          timeRange: CMTimeRange? = nil,
                          progress: @escaping (Double) -> Void) async throws -> CGImage {
        try await renderRecording(file, access: access, timeRange: timeRange, progress: progress) { raw, width, height in
            guard width * height < 2_000_000 else { throw ImportIssue.tooLarge }
            let bitmap = try MediaCanvas.bitmap(width: width, height: height)
            let data = try Data(contentsOf: raw)
            guard let base = bitmap.data, data.count == width * height * 4 else { throw ImportIssue.motion }
            data.copyBytes(to: base.assumingMemoryBound(to: UInt8.self), count: data.count)
            return try XCTUnwrap(bitmap.makeImage())
        }
    }
}

extension MediaTests {
    func testStreamingVideoPreservesRowsAcrossTilesAndDeletesSidecars() async throws {
        let positions = Array(stride(from: 0, through: 36_000, by: 240))
        let file = try await movie(positions, rotated: true, fps: 8)
        var updates = [Double]()
        let pending = try await MediaEngine.stageRecording(file, access: AccessPolicy(premium: true), in: folder) {
            updates.append($0)
        }
        defer { pending.discard() }
        XCTAssertEqual(updates, updates.sorted())
        XCTAssertEqual(updates.last, 1)
        let rawHeight = 36_512
        XCTAssertEqual(pending.width, 256)
        XCTAssertGreaterThanOrEqual(pending.height, rawHeight)
        XCTAssertTrue(pending.tiled)
        let capture = try await pending.publish { true }
        let doc = try XCTUnwrap(TileDocument(capture.url))
        XCTAssertEqual(doc.height, pending.height)
        XCTAssertLessThan(doc.visible(CGRect(x: 0, y: 11500, width: 256, height: 1660)).count, 6)
        XCTAssertThrowsError(try LocalLibrary.load(capture.url))
        let thumbnail = await LocalLibrary.thumbnail(capture.url)
        XCTAssertNotNil(thumbnail)
        let top = (doc.height - rawHeight) / 2
        // Include both sides of tile boundaries and several journal boundaries.
        for y in [top + 15, 1023, 1024, top + 3359, top + 3360, 18391, 32768, top + rawHeight - 8] {
            let index = y / LocalLibrary.tileHeight
            let image = try LocalLibrary.load(doc.folder.appendingPathComponent("\(index).png"))
            let values = try pixels(image)
            let row = y % LocalLibrary.tileHeight
            let body = y - top
            let offset = max(0, min(36_000, body - 256))
            for x in [46, 109, 205] {
                let expected = color(x, body - offset, offset)
                let pixel = values[row * image.width + x]
                for shift in [0, 8, 16] {
                    XCTAssertEqual(Double((pixel >> shift) & 255), Double((expected >> shift) & 255),
                                   accuracy: 26, "Wrong pixel at (\(x), \(y))")
                }
            }
        }
        try LocalLibrary.delete(capture)
        XCTAssertFalse(FileManager.default.fileExists(atPath: doc.folder.path))
    }

    func testStreamedRowsPreserveWatermarkSourceAndRejectTruncation() async throws {
        let raw = folder.appendingPathComponent("pixels")
        let width = 256, height = 1520
        let bytes = [UInt32](repeating: 0xff8f3f0d, count: width * height).withUnsafeBytes { Data($0) }
        try bytes.write(to: raw)
        let pending = try LocalLibrary.stageRecording(raw, width: width, height: height, access: free, in: folder) { _ in }
        let capture = try await pending.publish { true }
        let image = try LocalLibrary.load(capture.url)
        let source = try LocalLibrary.load(LocalLibrary.original(capture))
        XCTAssertEqual(source.height, height)
        XCTAssertGreaterThan(image.height, height)
        let original = try pixels(source)
        XCTAssertEqual(original[0], 0xff8f3f0d)
        let saved = try pixels(image)
        let start = (image.height - height) / 2 * width
        XCTAssertEqual(saved[start], original.first)
        XCTAssertEqual(saved[start + width * height - 1], original.last)
        try LocalLibrary.delete(capture)
        try bytes.dropLast().write(to: raw)
        XCTAssertThrowsError(try LocalLibrary.stageRecording(raw, width: width, height: height, access: free, in: folder) { _ in })
    }

    func testCancellationWhileEncodingRemovesAllPartialFiles() async throws {
        let file = folder.appendingPathComponent("input")
        try Data().write(to: file)
        let handle = try FileHandle(forWritingTo: file)
        try handle.truncate(atOffset: 256 * 4 * 50_000)
        try handle.close()
        let task = Task {
            try LocalLibrary.stageRecording(file, width: 256, height: 50_000, access: free, in: folder) { value in
                if value > 0 { withUnsafeCurrentTask { $0?.cancel() } }
            }
        }
        do {
            _ = try await task.value
            XCTFail("Cancelled PNG encoding returned a draft")
        } catch is CancellationError {}
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: folder.path), ["input"])
    }
}

extension MediaTests {
    func testTransparentLastStripFallsBackWithoutPublishingASecondFile() async throws {
        let canvas = try MediaCanvas.bitmap(width: 256, height: 2140)
        canvas.setFillColor(gray: 0.35, alpha: 1)
        canvas.fill(CGRect(x: 0, y: 0, width: 256, height: 2140))
        canvas.clear(CGRect(x: 10, y: 0, width: 4, height: 1))
        let source = try XCTUnwrap(canvas.makeImage())
        XCTAssertNil(try LocalLibrary.stageOpaqueScreenshot(source, access: free, in: folder))
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: folder.path).isEmpty)
        let pending = try await LocalLibrary.stage(source, access: free, in: folder, preview: true)
        let capture = try await pending.publish { true }
        let original = try LocalLibrary.load(LocalLibrary.original(capture))
        XCTAssertEqual(try pixels(original)[2139 * 256 + 10] >> 24, 0)
        XCTAssertEqual(try LocalLibrary.entries(in: folder).count, 1)
    }

    func testStreamedScreenshotAndEditableOriginalPreserveRasterRows() async throws {
        let canvas = try MediaCanvas.bitmap(width: 256, height: 2300)
        let base = try XCTUnwrap(canvas.data).assumingMemoryBound(to: UInt32.self)
        for y in 0..<2300 {
            for x in 0..<256 { base[y * 256 + x] = 0xff000000 | UInt32(y * 256 + x) }
        }
        let source = try XCTUnwrap(canvas.makeImage())
        let pending = try XCTUnwrap(LocalLibrary.stageOpaqueScreenshot(source, access: free, in: folder))
        let capture = try await pending.publish { true }
        let original = try pixels(LocalLibrary.load(LocalLibrary.original(capture)))
        let saved = try pixels(LocalLibrary.load(capture.url))
        let start = (pending.height - 2300) / 2 * 256
        XCTAssertTrue(original == (try pixels(source)))
        XCTAssertTrue(saved[start..<(start + original.count)].elementsEqual(original))
    }
}

#if targetEnvironment(simulator)
extension MediaTests {
    // Opt in by placing input.mp4 in Documents/ScrollFixture on a dedicated simulator.
    func testExternalRecordingExport() async throws {
        let fixture = URL.documentsDirectory.appendingPathComponent("ScrollFixture")
        let video = fixture.appendingPathComponent("input.mp4")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: video.path), "No external recording supplied")
        // Compare the same content rows on both platforms. Restore the exact
        // stored bytes, including the absence of a profile on a fresh simulator.
        let profile = WatermarkProfile.location
        let previous = FileManager.default.fileExists(atPath: profile.path) ? try Data(contentsOf: profile) : nil
        try WatermarkProfile(enabled: false).save(to: profile)
        addTeardownBlock {
            if let previous {
                try previous.write(to: profile, options: .atomic)
            } else {
                try FileManager.default.removeItem(at: profile)
            }
        }
        let output = fixture.appendingPathComponent("output-\(UUID().uuidString).png")
        let pending = try await MediaEngine.stageRecording(video, access: AccessPolicy(premium: true),
                                                          in: folder) { _ in }
        defer { pending.discard() }
        XCTAssertGreaterThan(pending.height, pending.width)
        try FileManager.default.copyItem(at: pending.draft, to: output)
        print("External recording exported at \(pending.width) x \(pending.height)")
    }
}
#endif
