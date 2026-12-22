import CoreGraphics
import CoreText
import XCTest
@testable import MiracleScroll

final class TextTests: XCTestCase {
    func testTileAndVisionCoordinatesUseOriginalTopLeftPixels() throws {
        let image = try fixture(height: 12000).image
        let tile = try TextEditing.recognitionTile(in: image, at: CGPoint(x: 112.5, y: 11990))
        XCTAssertEqual(tile, CGRect(x: 0, y: 10976, width: image.width, height: 1024))
        let box = CGRect(x: 0.25, y: 0.125, width: 0.5, height: 0.25)
        XCTAssertEqual(TextEditing.pixelRect(box, in: tile),
                       CGRect(x: 160, y: 11616, width: 320, height: 256))
        let middle = try TextEditing.recognitionTile(in: image, at: CGPoint(x: 0, y: 5000.75))
        XCTAssertEqual(middle.minY, 4488)
        XCTAssertThrowsError(try TextEditing.recognitionTile(in: image, at: CGPoint(x: 0, y: 12000)))
        XCTAssertThrowsError(try TextEditing.recognitionTile(in: image, at: CGPoint(x: -1, y: 0)))
    }

    func testTapChoosesNearbyLineAndIgnoresDistantText() {
        let top = TextTarget(text: "Top", rect: CGRect(x: 80, y: 100, width: 60, height: 24))
        let bottom = TextTarget(text: "Bottom", rect: CGRect(x: 80, y: 136, width: 120, height: 24))
        let lines = [top, bottom]
        XCTAssertEqual(TextEditing.closestLine(in: lines, to: CGPoint(x: 110, y: 132)), bottom)
        XCTAssertEqual(TextEditing.closestLine(in: lines, to: CGPoint(x: 77, y: 119)), top)
        XCTAssertNil(TextEditing.closestLine(in: lines, to: CGPoint(x: 300, y: 119)))
    }

    func testVisionRecognizesAndEditsNearBottomOfLongImage() async throws {
        let (image, target) = try fixture(height: 10000)
        let point = CGPoint(x: target.rect.minX + 65, y: target.rect.midY)
        let found = try await TextEditing.recognize(image, at: point)
        XCTAssertEqual(found.text, target.text)
        XCTAssertTrue(found.rect.contains(point))
        let output = try await TextEditing.replace(image, target: found, with: "Evening Tea")
        XCTAssertEqual(output.width, image.width)
        XCTAssertEqual(output.height, image.height)
        let edited = try await TextEditing.recognize(output, at: point)
        XCTAssertEqual(edited.text, "Evening Tea")
        XCTAssertEqual(edited.rect.midY, found.rect.midY, accuracy: 5)
        let top = CGRect(x: 0, y: 0, width: 640, height: 200)
        XCTAssertEqual(try pixels(output, in: top), try pixels(image, in: top))
    }

    func testErasingLightInkRestoresGradientAndKeepsNeighbor() async throws {
        let (image, target) = try fixture(gradient: true)
        let output = try await TextEditing.replace(image, target: target, with: "")
        let region = target.rect.insetBy(dx: -4, dy: -4)
        let actual = try pixels(output, in: region)
        let paper = try pixels(image, in: region.offsetBy(dx: 0, dy: -70))
        let errors = zip(actual, paper).map { abs(Int($0 & 255) - Int($1 & 255)) }
        XCTAssertLessThanOrEqual(errors.max() ?? 255, 3)
        let neighbor = CGRect(x: 0, y: 130, width: 640, height: 70)
        XCTAssertEqual(try pixels(output, in: neighbor), try pixels(image, in: neighbor))
    }

    func testMatchingPreservesBoldWeightSizeColorAndBaseline() async throws {
        let (image, target) = try fixture(gradient: true, bold: true)
        let output = try await TextEditing.replace(image, target: target, with: "Morning Tea")
        let expected = try fixture(text: "Morning Tea", gradient: true, bold: true).image
        let box = target.rect.insetBy(dx: -5, dy: -8)
        let actual = try pixels(output, in: box)
        let reference = try pixels(expected, in: box)
        var difference = 0
        for (a, b) in zip(actual, reference) {
            for shift in [0, 8, 16] {
                difference += abs(Int((a >> shift) & 255) - Int((b >> shift) & 255))
            }
        }
        XCTAssertLessThan(Double(difference) / Double(actual.count * 3), 5)
    }

    func testReplacementKeepsScreenScaleAndGlyphSpacing() async throws {
        let (image, target) = try fixture(text: "Monday, September 18", scale: 3)
        let edited = try await TextEditing.replace(image, target: target, with: "Tuesday, March 7")
        let reference = try fixture(text: "Tuesday, March 7", scale: 3).image
        let region = target.rect.insetBy(dx: -4, dy: -6)
        let actual = try pixels(edited, in: region)
        let expected = try pixels(reference, in: region)
        let mismatch = zip(actual, expected).filter { abs(Int($0 & 255) - Int($1 & 255)) > 12 }
        XCTAssertLessThan(mismatch.count, actual.count / 50)
    }

    func testRejectsOverflowMultilineAndFlatBackgroundWithoutClipping() async throws {
        let (image, target) = try fixture()
        for text in ["First\nSecond", "First\u{2028}Second", String(repeating: "W", count: 50)] {
            do {
                _ = try await TextEditing.replace(image, target: target, with: text)
                XCTFail("Expected a fit error")
            } catch TextEditingError.doesNotFit {}
        }
        let blank = TextTarget(text: "Missing", rect: CGRect(x: 10, y: 5, width: 80, height: 30))
        do {
            _ = try await TextEditing.replace(image, target: blank, with: "New")
            XCTFail("Expected a sampling error")
        } catch TextEditingError.unclearInk {}
        let same = try await TextEditing.replace(image, target: target, with: target.text)
        XCTAssertTrue(image === same)
    }

    private func bitmap(_ width: Int, _ height: Int) throws -> CGContext {
        try XCTUnwrap(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
                                bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue |
                                    CGImageAlphaInfo.premultipliedFirst.rawValue))
    }

    private func pixels(_ image: CGImage, in rect: CGRect) throws -> [UInt32] {
        let crop = try XCTUnwrap(image.cropping(to: rect))
        let context = try bitmap(crop.width, crop.height)
        context.draw(crop, in: CGRect(origin: .zero, size: rect.size))
        let data = try XCTUnwrap(context.data)
        return Array(UnsafeBufferPointer(start: data.assumingMemoryBound(to: UInt32.self),
                                         count: crop.width * crop.height))
    }

    private func fixture(text: String = "Morning Coffee", height: Int = 240,
                         gradient: Bool = false, bold: Bool = false,
                         scale: CGFloat = 1) throws -> (image: CGImage, target: TextTarget) {
        let context = try bitmap(640, height)
        if gradient {
            for x in 0..<640 {
                let value = CGFloat(20 + x / 4) / 255
                context.setFillColor(red: value, green: value, blue: value, alpha: 1)
                context.fill(CGRect(x: x, y: 0, width: 1, height: height))
            }
            context.setFillColor(red: 0.8, green: 0.9, blue: 1, alpha: 1)
        } else {
            context.setFillColor(gray: 1, alpha: 1)
            context.fill(CGRect(x: 0, y: 0, width: 640, height: height))
            context.setFillColor(red: 0.15, green: 0.3, blue: 0.75, alpha: 1)
        }

        context.scaleBy(x: scale, y: scale)
        let pointSize: CGFloat = scale == 1 ? 42 : 17
        let font = try XCTUnwrap(CTFontCreateUIFontForLanguage(bold ? .emphasizedSystem : .system, pointSize, nil))
        let attributes: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorFromContextAttributeName as String): true
        ]
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attributes))
        context.textPosition = CGPoint(x: 50 / scale, y: 130 / scale)
        CTLineDraw(line, context)
        let neighbor = CTLineCreateWithAttributedString(NSAttributedString(string: "Other line", attributes: attributes))
        context.textPosition = CGPoint(x: 50 / scale, y: 65 / scale)
        CTLineDraw(neighbor, context)
        let box = CTLineGetImageBounds(line, nil).applying(CGAffineTransform(scaleX: scale, y: scale))
        let rect = CGRect(x: 50 + box.minX, y: CGFloat(height - 130) - box.maxY,
                          width: box.width, height: box.height).integral
        return (try XCTUnwrap(context.makeImage()), TextTarget(text: text, rect: rect))
    }
}
