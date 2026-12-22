import AVFoundation
import ImageIO
import ScrollCore
import UniformTypeIdentifiers
import XCTest
@testable import MiracleScroll

final class ExportTests: XCTestCase {
    private let phone = FrameSize(width: 3200, height: 1440)
    private let red = CGColor(srgbRed: 1, green: 0, blue: 0, alpha: 1)
    private let blue = CGColor(srgbRed: 0, green: 0, blue: 1, alpha: 1)
    private let white = CGColor(gray: 1, alpha: 1)

    private func directory() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try FileManager.default.removeItem(at: url) }
        return url
    }

    private func image(width: Int, height: Int, top: CGColor, bottom: CGColor) throws -> CGImage {
        let context = try XCTUnwrap(CGContext(
            data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ))
        context.setFillColor(top)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        context.setFillColor(bottom)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height / 2))
        return try XCTUnwrap(context.makeImage())
    }

    private func pixel(_ image: CGImage, _ x: Int, _ y: Int) throws -> [UInt8] {
        let point = try XCTUnwrap(image.cropping(to: CGRect(x: x, y: y, width: 1, height: 1)))
        let context = try XCTUnwrap(CGContext(
            data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
            space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ))
        context.draw(point, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        return [bytes[0], bytes[1], bytes[2]]
    }

    func testSizingAndSpeedUsePortraitPhoneAndEvenEncoderDimensions() throws {
        let source = try image(width: 300, height: 1600, top: red, bottom: blue)
        let defaults = MovieOptions().plan(for: source, phone: phone)
        XCTAssertEqual(defaults.frame.width, 1080)
        XCTAssertEqual(defaults.frame.height, 2400)
        var options = MovieOptions(ratio: .portrait, width: 540, secondsPerScreen: 4)
        let slow = options.plan(for: source, phone: phone)
        XCTAssertEqual(slow.frame.height, 960)
        XCTAssertEqual(slow.frameCount, 241)
        options.secondsPerScreen = 1
        XCTAssertEqual(options.plan(for: source, phone: phone).frameCount, 61)
        options.ratio = .feed
        XCTAssertEqual(options.plan(for: source, phone: phone).frame.height, 676)
    }

    func testPreviewKeepsFractionalMotionAndCentersShortImages() throws {
        let tall = try image(width: 300, height: 601, top: red, bottom: blue)
        let options = MovieOptions(ratio: .square, width: 540, secondsPerScreen: 1)
        let plan = options.plan(for: tall, phone: phone)
        let frame = try XCTUnwrap(ScrollMovie.Frame(image: tall, plan: plan, index: 1))
        XCTAssertEqual(frame.rect.minY, -1.86, accuracy: 0.001)
        XCTAssertLessThan(frame.strip.height, tall.height)

        let short = try image(width: 300, height: 150, top: red, bottom: blue)
        let still = options.plan(for: short, phone: phone)
        XCTAssertEqual(still.durationMs, 3000)
        for index in [Int32(0), still.frameCount - 1] {
            let frame = try XCTUnwrap(ScrollMovie.Frame(image: short, plan: still, index: index))
            XCTAssertEqual(frame.rect, CGRect(x: 0, y: 135, width: 540, height: 270))
        }
    }

    func testMoviePlaysFromTopToBottomAtPlannedDuration() async throws {
        let source = try image(width: 320, height: 640, top: red, bottom: blue)
        let plan = MovieOptions(ratio: .square, width: 320, secondsPerScreen: 1).plan(for: source, phone: phone)
        let url = try await ScrollMovie.export(image: source, plan: plan, directory: directory()) { _ in }
        XCTAssertEqual(url.pathExtension, "mp4")
        let asset = AVURLAsset(url: url)
        let tracks = try await asset.loadTracks(withMediaType: .video)
        let track = try XCTUnwrap(tracks.first)
        let size = try await track.load(.naturalSize)
        let fps = try await track.load(.nominalFrameRate)
        let duration = try await asset.load(.duration)
        XCTAssertEqual(size, CGSize(width: 320, height: 320))
        XCTAssertEqual(fps, 30, accuracy: 0.1)
        XCTAssertEqual(duration.seconds, 31.0 / 30.0, accuracy: 0.003)
        let generator = AVAssetImageGenerator(asset: asset)
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = .zero
        let first = try await generator.image(at: .zero).image
        let middle = try await generator.image(at: CMTime(value: 1, timescale: 2)).image
        let last = try await generator.image(at: CMTime(value: 1, timescale: 1)).image
        XCTAssertGreaterThan(try pixel(first, 160, 300)[0], 220)
        XCTAssertGreaterThan(try pixel(middle, 160, 20)[0], 220)
        XCTAssertGreaterThan(try pixel(middle, 160, 300)[2], 220)
        XCTAssertGreaterThan(try pixel(last, 160, 20)[2], 220)
    }

    func testFullSizeStillHasBlackMarginsAndUprightImage() async throws {
        let source = try image(width: 540, height: 540, top: red, bottom: blue)
        let plan = MovieOptions().plan(for: source, phone: phone)
        let url = try await ScrollMovie.export(image: source, plan: plan, directory: directory()) { _ in }
        let asset = AVURLAsset(url: url)
        let duration = try await asset.load(.duration)
        XCTAssertEqual(duration.seconds, 3, accuracy: 0.003)
        let generator = AVAssetImageGenerator(asset: asset)
        let frame = try await generator.image(at: CMTime(value: 2, timescale: 1)).image
        XCTAssertEqual(frame.width, 1080)
        XCTAssertEqual(frame.height, 2400)
        XCTAssertTrue(try pixel(frame, 540, 620).allSatisfy { $0 < 12 })
        XCTAssertGreaterThan(try pixel(frame, 540, 700)[0], 220)
        XCTAssertGreaterThan(try pixel(frame, 540, 1700)[2], 220)
        XCTAssertTrue(try pixel(frame, 540, 1780).allSatisfy { $0 < 12 })
    }

    func testCancellationDuringEncodingRemovesPartialMovie() async throws {
        let folder = try directory()
        let source = try image(width: 320, height: 640, top: red, bottom: blue)
        let plan = MovieOptions(ratio: .square, width: 320).plan(for: source, phone: phone)
        let task = Task {
            try await ScrollMovie.export(image: source, plan: plan, directory: folder) { _ in
                withUnsafeCurrentTask { $0?.cancel() }
            }
        }
        do {
            _ = try await task.value
            XCTFail("Cancelled export returned a movie")
        } catch is CancellationError {}
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: folder.path), [])
    }

    func testFreeAlwaysGetsBothStandardBandsAndPremiumCanDisable() throws {
        let url = try directory().appending(path: "settings.plist")
        let input = try image(width: 1080, height: 200, top: white, bottom: white)
        let original = try WatermarkProfile.load(from: url)
        XCTAssertEqual(original.top.text, "Made with Miracle Scroll")
        let expected = try Watermarks.compose(input, profile: original)
        var custom = WatermarkProfile(enabled: false)
        custom.top.text = "My own watermark"
        try custom.save(to: url)
        XCTAssertEqual(try WatermarkProfile.load(from: url), custom)
        let paid = try Watermarks.render(input, access: AccessPolicy(premium: true), settingsURL: url)
        XCTAssertTrue(paid === input)
        let free = try Watermarks.render(input, access: AccessPolicy(premium: false), settingsURL: url)
        XCTAssertEqual(free.width, 1080)
        XCTAssertEqual(free.height, 452)
        XCTAssertEqual(free.dataProvider?.data as Data?, expected.dataProvider?.data as Data?)
        for row in [63, 389] {
            let ink = try stride(from: 150, to: 700, by: 3).contains { x in
                try pixel(free, x, row)[0] < 128
            }
            XCTAssertTrue(ink, "Missing watermark text")
        }
    }

    func testSingleBandPreservesBodyPixelsAndFollowsSelectedEdge() throws {
        let source = try image(width: 540, height: 1200, top: red, bottom: blue)
        var profile = WatermarkProfile(showTop: false)
        profile.top.text = "First\nSecond\nThird"
        profile.bottom.text = " "
        XCTAssertTrue(profile.canSave)
        let bottom = try Watermarks.compose(source, profile: profile)
        XCTAssertEqual(bottom.width, 540)
        XCTAssertEqual(bottom.height, 1299)
        XCTAssertEqual(try pixel(bottom, 300, 599), [255, 0, 0])
        XCTAssertEqual(try pixel(bottom, 300, 600), [0, 0, 255])
        XCTAssertEqual(try pixel(bottom, 530, 1298), [0, 0, 255])
        profile.linked = false
        XCTAssertFalse(profile.canSave)
        profile.showTop = true
        profile.showBottom = false
        XCTAssertTrue(profile.canSave)
        let top = try Watermarks.compose(source, profile: profile)
        XCTAssertEqual(try pixel(top, 530, 0), [255, 0, 0])
        XCTAssertEqual(try pixel(top, 300, 698), [255, 0, 0])
        XCTAssertEqual(try pixel(top, 300, 699), [0, 0, 255])
    }

    func testResizedLogoPersistsAndLinkedBottomUsesTopContent() throws {
        let url = try directory().appending(path: "logos.plist")
        let input = try image(width: 1080, height: 200, top: white, bottom: white)
        let logo = try image(width: 1024, height: 512, top: red, bottom: blue)
        let data = NSMutableData()
        let png = try XCTUnwrap(CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(png, logo, nil)
        XCTAssertTrue(CGImageDestinationFinalize(png))
        let small = try Watermarks.resizedLogo(data as Data)
        let source = try XCTUnwrap(CGImageSourceCreateWithData(small as CFData, nil))
        let decoded = try XCTUnwrap(CGImageSourceCreateImageAtIndex(source, 0, nil))
        XCTAssertEqual(decoded.width, 256)
        XCTAssertEqual(decoded.height, 128)
        XCTAssertThrowsError(try Watermarks.resizedLogo(Data([0, 1])))
        var profile = WatermarkProfile(linked: false)
        profile.top.logo = small
        profile.bottom.text = "Different\nBottom\nWatermark"
        try profile.save(to: url)
        let split = try Watermarks.render(input, access: AccessPolicy(premium: true), settingsURL: url)
        XCTAssertEqual(split.height, 524)
        XCTAssertEqual(try pixel(split, 78, 53), [255, 0, 0])
        XCTAssertEqual(try pixel(split, 78, 73), [0, 0, 255])
        XCTAssertNotEqual(try pixel(split, 78, 415), [255, 0, 0])
        profile.linked = true
        let linked = try Watermarks.compose(input, profile: profile)
        XCTAssertEqual(linked.height, 452)
        XCTAssertEqual(try pixel(linked, 78, 379), [255, 0, 0])
        XCTAssertEqual(try pixel(linked, 78, 399), [0, 0, 255])
    }
}
