import CoreText
import Foundation
import ScrollCore

struct TextFont {
    struct Line {
        let run: CTLine
        let baseline: CGPoint
        let scale: CGFloat

        func draw(on context: CGContext, padding: CGFloat = 0) {
            context.saveGState()
            context.scaleBy(x: scale, y: scale)
            context.textPosition = CGPoint(x: (baseline.x + padding) / scale, y: (baseline.y + padding) / scale)
            CTLineDraw(run, context)
            context.restoreGState()
        }
    }

    let original: Line
    let score: Float
    private let font: CTFont
    var size: CGFloat { CTFontGetSize(font) * original.scale }

    private static func run(_ text: String, font: CTFont) -> CTLine {
        let string = NSAttributedString(string: text, attributes: [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorFromContextAttributeName as String): true
        ])
        return CTLineCreateWithAttributedString(string)
    }

    private static func faces() -> [CTFont] {
        var fonts: [CTFont] = []
        if let system = CTFontCreateUIFontForLanguage(.system, 48, nil) {
            for weight in [0.0, 0.3, 0.4, 0.23, -0.4, 0.56] {
                let descriptor = CTFontDescriptorCreateWithAttributes(
                    [kCTFontTraitsAttribute: [kCTFontWeightTrait: weight]] as CFDictionary)
                fonts.append(CTFontCreateCopyWithAttributes(system, 48, nil, descriptor))
            }
            if let italic = CTFontCreateCopyWithSymbolicTraits(system, 48, nil, .traitItalic, .traitItalic) {
                fonts.append(italic)
            }
        }
        for name in ["HelveticaNeue", "HelveticaNeue-Bold", "Georgia", "Georgia-Bold", "Menlo-Regular"] {
            fonts.append(CTFontCreateWithName(name as CFString, 48, nil))
        }
        return fonts
    }

    static func match(_ text: String, ink: CGRect, sample: InkMeasurement,
                      patch: InkRect, space: CGColorSpace) throws -> TextFont {
        let registration = InkRegistration.shared
        let pad = Int(registration.PADDING)
        let width = Int(patch.width)
        let height = Int(patch.height)
        let canvas = try TextBitmap(width: width + 2 * pad, height: height + 2 * pad, space: space)
        let raster = KotlinIntArray(size: Int32(canvas.pixels.count))
        let alpha = sample.alpha
        var source = [Int]()
        source.reserveCapacity(width * height)
        var energy = 0
        for y in patch.top..<patch.bottom {
            let start = y * sample.width + patch.left
            for x in 0..<patch.width {
                let value = Int(alpha.get(index: start + x))
                source.append(value)
                energy += value * value
            }
        }

        var best: TextFont?
        for face in faces() {
            try Task.checkCancellation()
            let reference = CTLineGetImageBounds(run(text, font: face), nil)
            guard !reference.isEmpty else { continue }
            let byHeight = 48 * ink.height / reference.height
            let byWidth = 48 * ink.width / reference.width
            // A 17-point system font drawn at 3x has different spacing and outlines
            // from the same family requested at 51 points.
            func scaledSize(_ scale: CGFloat) -> CGFloat {
                let estimate = max(3, byHeight / scale)
                let probe = CTFontCreateCopyWithAttributes(face, estimate, nil, nil)
                let width = CTLineGetImageBounds(run(text, font: probe), nil).width
                return (estimate * ink.width / max(1, width * scale)).rounded()
            }
            let probes: [(CGFloat, CGFloat)] = [
                (byWidth.rounded(), 1), (scaledSize(3), 3), (scaledSize(2), 2),
                (byHeight.rounded(), 1), (byWidth.rounded() - 1, 1), (byWidth.rounded() + 1, 1),
                ((byWidth * 2).rounded() / 2, 1)
            ]
            var tried = Set<CGFloat>()
            for (points, scale) in probes {
                guard points >= 3, points * scale <= CGFloat(sample.height) * 2,
                      scale != 1 || tried.insert(points).inserted else { continue }
                let font = CTFontCreateCopyWithAttributes(face, points, nil, nil)
                let line = run(text, font: font)
                let bounds = CTLineGetImageBounds(line, nil).applying(CGAffineTransform(scaleX: scale, y: scale))
                guard !bounds.isEmpty, abs(bounds.height - ink.height) <= max(4, ink.height * 0.25),
                      abs(bounds.width - ink.width) <= max(5, ink.width * 0.06) else { continue }

                let origin = CGPoint(x: (ink.midX - CGFloat(patch.left) - bounds.midX).rounded(),
                                     y: (CGFloat(patch.bottom) - ink.midY - bounds.midY).rounded())
                canvas.context.clear(canvas.bounds)
                Line(run: line, baseline: origin, scale: scale)
                    .draw(on: canvas.context, padding: CGFloat(pad))
                // Registration reads only alpha, so reuse a single padded raster across faces.
                for i in canvas.pixels.indices {
                    raster.set(index: Int32(i), value: Int32(bitPattern: canvas.pixels[i]))
                }
                let shift = registration.align(sample: sample, rect: patch, raster: raster)
                let dx = pad - Int(shift.dx)
                let dy = pad - Int(shift.dy)
                // Normalized overlap of ink coverage, excluding the surrounding whitespace.
                var dot = 0
                var total = energy
                for y in 0..<height {
                    let row = (y + dy) * canvas.context.width + dx
                    for x in 0..<width {
                        let a = Int(canvas.pixels[row + x] >> 24)
                        total += a * a
                        dot += source[y * width + x] * a
                    }
                }
                let score = Float(2 * dot) / Float(max(1, total))
                if score > (best?.score ?? 0) {
                    let baseline = CGPoint(x: origin.x + CGFloat(shift.dx), y: origin.y - CGFloat(shift.dy))
                    best = TextFont(original: Line(run: line, baseline: baseline, scale: scale),
                                    score: score, font: font)
                    if score > 0.999 { break }
                }
            }
            if let best, best.score > 0.999 { return best }
        }
        guard let best, best.score >= 0.45 else { throw TextEditingError.unclearInk }
        return best
    }

    func fit(_ text: String, in box: CGSize, centerX: CGFloat, imageWidth: CGFloat,
             centerInBox: Bool) throws -> Line? {
        if text.allSatisfy(\.isWhitespace) { return nil }
        let transform = CGAffineTransform(scaleX: original.scale, y: original.scale)
        let before = CTLineGetImageBounds(original.run, nil).applying(transform)
            .offsetBy(dx: original.baseline.x, dy: 0)
        let left = centerX - box.width / 2
        let right = imageWidth - centerX - box.width / 2
        let centered = centerInBox || abs(left - right) <= max(4, size / 6)
        let rightAligned = right < size * 1.5 && left - right > size / 2
        for scale in [1.0, 0.96, 0.92, 0.88] {
            let face = CTFontCreateCopyWithAttributes(font, CTFontGetSize(font) * scale, nil, nil)
            let line = Self.run(text, font: face)
            let bounds = CTLineGetImageBounds(line, nil).applying(transform)
            guard !bounds.isEmpty else { continue }
            let x: CGFloat
            if centered {
                x = before.midX - bounds.midX
            } else if rightAligned {
                x = before.maxX - bounds.maxX
            } else {
                x = max(original.baseline.x, ceil(-bounds.minX))
            }
            let position = CGPoint(x: x.rounded(), y: original.baseline.y)
            let visible = bounds.offsetBy(dx: position.x, dy: position.y)
            if CGRect(origin: .zero, size: box).contains(visible) {
                return Line(run: line, baseline: position, scale: original.scale)
            }
        }
        throw TextEditingError.doesNotFit
    }
}
