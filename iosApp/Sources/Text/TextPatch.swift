import CoreGraphics
import Foundation
import ScrollCore

private extension InkRect {
    convenience init(_ rect: CGRect) {
        self.init(left: Int32(rect.minX), top: Int32(rect.minY),
                  right: Int32(rect.maxX), bottom: Int32(rect.maxY))
    }

    var bounds: CGRect {
        CGRect(x: Int(left), y: Int(top), width: Int(width), height: Int(height))
    }
}

/// Core Graphics stores premultiplied channels. ScrollCore expects straight ARGB.
final class TextBitmap {
    let context: CGContext
    let pixels: UnsafeMutableBufferPointer<UInt32>

    init(width: Int, height: Int, space: CGColorSpace) throws {
        guard let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                      bytesPerRow: width * 4, space: space,
                                      bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue |
                                        CGImageAlphaInfo.premultipliedFirst.rawValue),
              let data = context.data else { throw TextEditingError.imageUnavailable }
        self.context = context
        pixels = UnsafeMutableBufferPointer(start: data.assumingMemoryBound(to: UInt32.self),
                                            count: width * height)
        context.interpolationQuality = .none
    }

    var bounds: CGRect { CGRect(x: 0, y: 0, width: context.width, height: context.height) }

    func argb() -> KotlinIntArray {
        let result = KotlinIntArray(size: Int32(pixels.count))
        for i in pixels.indices {
            let pixel = pixels[i]
            let alpha = pixel >> 24
            let straight = alpha == 255 || alpha == 0 ? pixel : scale(pixel, by: 255, over: alpha)
            result.set(index: Int32(i), value: Int32(bitPattern: straight))
        }
        return result
    }

    func load(_ source: KotlinIntArray) {
        for i in pixels.indices {
            let pixel = UInt32(bitPattern: source.get(index: Int32(i)))
            let alpha = pixel >> 24
            pixels[i] = alpha == 255 ? pixel : scale(pixel, by: alpha, over: 255)
        }
    }

    private func scale(_ pixel: UInt32, by numerator: UInt32, over denominator: UInt32) -> UInt32 {
        func channel(_ shift: Int) -> UInt32 {
            let component = (pixel >> shift) & 255
            return min(255, (component * numerator + denominator / 2) / denominator) << shift
        }
        return (pixel & 0xff000000) | channel(16) | channel(8) | channel(0)
    }
}

enum TextPatch {
    static func render(_ image: CGImage, region: TextRegion, replacement: String,
                       useFullWidth: Bool) throws -> CGImage {
        try Task.checkCancellation()
        let lines = region.lines
        guard !lines.isEmpty else { throw TextEditingError.noText }
        let replacements = replacement.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline)
        guard replacements.count <= lines.count else { throw TextEditingError.doesNotFit }
        for i in lines.indices {
            let line = lines[i]
            guard !line.rect.isEmpty, region.bounds.contains(line.rect.integral),
                  i == 0 || lines[i - 1].rect.maxY <= line.rect.minY else {
                throw TextEditingError.outsideImage
            }
            guard !line.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                throw TextEditingError.unclearInk
            }
        }
        if region.text == replacement { return image }
        let space = image.colorSpace.flatMap { $0.model == .rgb ? $0 : nil } ?? CGColorSpaceCreateDeviceRGB()
        let output = try TextBitmap(width: image.width, height: image.height, space: space)
        output.context.setBlendMode(.copy)
        output.context.draw(image, in: output.bounds)
        for i in lines.indices {
            try Task.checkCancellation()
            let text = i < replacements.count ? String(replacements[i]) : ""
            if text == lines[i].text { continue }
            let band = region.band(i)
            try draw(image, target: lines[i], replacement: text, clip: band, useFullWidth: useFullWidth,
                     space: space, output: output)
        }
        guard let edited = output.context.makeImage() else { throw TextEditingError.imageUnavailable }
        return edited
    }

    private static func draw(_ image: CGImage, target: TextTarget, replacement: String, clip: CGRect,
                             useFullWidth: Bool, space: CGColorSpace, output: TextBitmap) throws {
        let line = InkRect(target.rect.integral)
        let field = useFullWidth ? InkRect(left: Int32(clip.minX), top: line.top,
                                           right: Int32(clip.maxX), bottom: line.bottom) : line
        guard let plan = InkSampling.companion.plan(area: InkRect(output.bounds), clip: InkRect(clip),
                                                    bounds: field, lines: [line],
                                                    text: target.text, textSizePx: 0, captured: false),
              let crop = image.cropping(to: plan.frame.bounds) else { throw TextEditingError.unclearInk }
        let tile = try TextBitmap(width: crop.width, height: crop.height, space: space)
        tile.context.draw(crop, in: tile.bounds)
        guard let sample = plan.measure(pixels: tile.argb(), colorHint: nil),
              let ink = sample.lines.first?.bounds, sample.lines.count == 1,
              sample.contrast >= 30 else { throw TextEditingError.unclearInk }

        // Allow side bearings and descenders without extending into the next line.
        let margin = min(16, max(2, ceil(ink.height / 4)))
        let bearing = min(8, max(2, ceil(ink.height / 8)))
        var box = ink.insetBy(dx: -bearing, dy: -margin).intersection(tile.bounds)
        if useFullWidth {
            box.origin.x = 0
            box.size.width = tile.bounds.width
        }
        let patch = InkRect(box)
        let font = try TextFont.match(target.text, ink: ink, sample: sample, patch: patch, space: space)
        let global = box.offsetBy(dx: plan.frame.bounds.minX, dy: plan.frame.bounds.minY)
        let newLine = try font.fit(replacement, in: box.size, centerX: global.midX, imageWidth: output.bounds.width,
                                   centerInBox: useFullWidth && abs(ink.midX - box.midX) <= max(3, ink.height / 5))
        try Task.checkCancellation()

        let canvas = try TextBitmap(width: Int(patch.width), height: Int(patch.height), space: space)
        let color = UInt32(bitPattern: sample.color)
        let channels = [16, 8, 0].map { CGFloat((color >> $0) & 255) / 255 }
        guard let foreground = CGColor(colorSpace: space, components: channels + [1]) else {
            throw TextEditingError.imageUnavailable
        }
        canvas.context.setFillColor(foreground)
        font.original.draw(on: canvas.context)
        let background = InkRestoration.shared.restore(sample: sample, rect: patch, raster: canvas.argb(),
                                                       em: Int32(font.size.rounded()), score: font.score)
        canvas.load(background.pixels)
        if let newLine {
            // Preserve original pixels on unchanged runs when the reconstruction is reliable.
            var corrections: InkCorrections?
            if font.score > 0.85 {
                font.original.draw(on: canvas.context)
                corrections = background.compare(predicted: canvas.argb(), confidence: 1,
                                                 lineCountMatches: true).corrections
                canvas.load(background.pixels)
            }
            newLine.draw(on: canvas.context)
            if let corrections {
                let edited = canvas.argb()
                corrections.preserve(pixels: edited, textSize: Float(font.size))
                canvas.load(edited)
            }
        }
        try Task.checkCancellation()
        guard let result = canvas.context.makeImage() else { throw TextEditingError.imageUnavailable }

        // Convert the same exclusive pixel edges to Quartz's bottom-left coordinates.
        func destination(_ rect: CGRect) -> CGRect {
            CGRect(x: rect.minX, y: output.bounds.height - rect.maxY, width: rect.width, height: rect.height)
        }
        output.context.saveGState()
        output.context.clip(to: destination(clip))
        output.context.draw(result, in: destination(global))
        output.context.restoreGState()
    }
}
