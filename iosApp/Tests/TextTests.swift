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

    func testMergedObservationSeparatesDistantCaptionsButKeepsWordsTogether() throws {
        let words = [
            TextTarget(text: "Voice", rect: CGRect(x: 20, y: 30, width: 72, height: 30)),
            TextTarget(text: "Memos", rect: CGRect(x: 100, y: 30, width: 99, height: 30)),
            TextTarget(text: "Camera", rect: CGRect(x: 285, y: 30, width: 94, height: 30))
        ]
        let merged = TextTarget(text: "Voice Memos Camera", rect: words[0].rect.union(words[2].rect))
        let parts = TextEditing.splitCaptions(words, in: merged)
        XCTAssertEqual(parts.map(\.text), ["Voice Memos", "Camera"])
        XCTAssertEqual(TextEditing.closestLine(in: parts, to: CGPoint(x: 340, y: 45)), words[2])
    }

    func testConfirmedCaptionRereadsOnlyApprovedPixelsAndProtectsNeighbors() async throws {
        let context = try bitmap(640, 200)
        context.setFillColor(gray: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 640, height: 200))
        let font = try XCTUnwrap(CTFontCreateUIFontForLanguage(.system, 34, nil))
        let attributes = [NSAttributedString.Key(kCTFontAttributeName as String): font]
        for (name, x) in [("Summit", 105), ("Camera", 240), ("Calendar", 380)] {
            let line = CTLineCreateWithAttributedString(NSAttributedString(string: name, attributes: attributes))
            context.textPosition = CGPoint(x: x, y: 100)
            CTLineDraw(line, context)
        }
        let image = try XCTUnwrap(context.makeImage())
        let bounds = CGRect(x: 232, y: 62, width: 138, height: 48)
        let region = try await TextEditing.confirm(image, bounds: bounds)
        XCTAssertEqual(region.text, "Camera")
        XCTAssertTrue(region.lines.allSatisfy { bounds.contains($0.rect) })
        for draft in ["Photos", ""] {
            let edited = try await TextEditing.replace(image, region: region, with: draft)
            try assertUnchangedOutside(bounds, original: image, edited: edited)
            if draft.isEmpty {
                XCTAssertTrue(try pixels(edited, in: bounds).allSatisfy { ($0 & 255) > 250 })
            } else {
                let result = try await TextEditing.confirm(edited, bounds: bounds)
                XCTAssertEqual(result.text, draft)
            }
        }
        let merged = TextTarget(text: "Camera Calendar", rect: CGRect(x: 240, y: 70, width: 280, height: 32))
        do {
            let stale = TextRegion(bounds: bounds, lines: [merged])
            _ = try await TextEditing.replace(image, region: stale, with: "")
            XCTFail("An OCR result extending past the approved edge must be rejected")
        } catch TextEditingError.outsideImage {}
    }

    func testTightBoundaryDoesNotEraseInkTouchingTheOutsideEdge() async throws {
        let (image, target) = try fixture()
        let bounds = target.rect.insetBy(dx: -1, dy: -1)
        let context = try bitmap(image.width, image.height)
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        context.setFillColor(red: 0.15, green: 0.3, blue: 0.75, alpha: 1)
        // Same color as the glyphs, inside the sampling margin of an unconstrained edit.
        let outside = CGRect(x: bounds.maxX, y: CGFloat(image.height) - bounds.maxY,
                             width: 2, height: bounds.height)
        context.fill(outside)
        let original = try XCTUnwrap(context.makeImage())
        let region = TextRegion(bounds: bounds, lines: [target])
        let edited = try await TextEditing.replace(original, region: region, with: "")
        try assertUnchangedOutside(bounds, original: original, edited: edited)
    }

    func testConfirmedLinesAreEditedInReadingOrderWithAnUpperLimit() async throws {
        let image = try fixture().image
        let bounds = CGRect(x: 36, y: 58, width: 360, height: 138)
        let region = try await TextEditing.confirm(image, bounds: bounds)
        XCTAssertEqual(region.text, "Morning Coffee\nOther line")
        let edited = try await TextEditing.replace(image, region: region, with: "Morning Coffee\nNext line")
        let result = try await TextEditing.confirm(edited, bounds: bounds)
        XCTAssertEqual(result.text, "Morning Coffee\nNext line")
        let first = CGRect(x: 0, y: 0, width: 640, height: 130)
        XCTAssertEqual(try pixels(image, in: first), try pixels(edited, in: first))
        try assertUnchangedOutside(bounds, original: image, edited: edited)
        let shorter = try await TextEditing.replace(image, region: region, with: "Evening Tea")
        let remaining = try await TextEditing.confirm(shorter, bounds: bounds)
        XCTAssertEqual(remaining.text, "Evening Tea")
        do {
            _ = try await TextEditing.replace(image, region: region, with: "One\nTwo\nThree")
            XCTFail("A third line must not be drawn")
        } catch TextEditingError.doesNotFit {}
    }

    private func assertUnchangedOutside(_ bounds: CGRect, original: CGImage, edited: CGImage) throws {
        let full = CGRect(x: 0, y: 0, width: original.width, height: original.height)
        let before = try pixels(original, in: full)
        let after = try pixels(edited, in: full)
        var changed = 0
        for index in before.indices where before[index] != after[index] {
            let point = CGPoint(x: index % original.width, y: index / original.width)
            guard bounds.contains(point) else {
                XCTFail("Unexpected change at \(point)")
                return
            }
            changed += 1
        }
        XCTAssertGreaterThan(changed, 100)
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
