import CoreGraphics
import CoreText
import Foundation
import ImageIO
import ScrollCore
import UniformTypeIdentifiers

struct WatermarkProfile: Codable, Equatable {
    struct Content: Codable, Equatable {
        var text = "Made with Miracle Scroll"
        var logo: Data?

        var isBlank: Bool { text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    }

    var enabled = true
    var showTop = true
    var showBottom = true
    var linked = true
    var top = Content()
    var bottom = Content()

    var upper: Content? { enabled && showTop ? top : nil }
    var lower: Content? { enabled && showBottom ? (linked ? top : bottom) : nil }
    var canSave: Bool { upper?.isBlank != true && lower?.isBlank != true }

    static var location: URL {
        URL.applicationSupportDirectory.appending(path: "Watermarks.plist")
    }

    static func load(from url: URL = location) throws -> Self {
        do {
            return try PropertyListDecoder().decode(Self.self, from: Data(contentsOf: url))
        } catch CocoaError.fileReadNoSuchFile {
            return Self()
        }
    }

    func save(to url: URL = location) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try PropertyListEncoder().encode(self).write(to: url, options: .atomic)
    }
}

enum Watermarks {
    enum Failure: LocalizedError {
        case logo, drawing

        var errorDescription: String? {
            switch self {
            case .logo: return "Couldn’t read this logo. Choose another image."
            case .drawing: return "Couldn’t add watermarks to this image."
            }
        }
    }

    static func render(_ image: CGImage, access: AccessPolicy) throws -> CGImage {
        try render(image, access: access, settingsURL: WatermarkProfile.location)
    }

    static func render(_ image: CGImage, access: AccessPolicy, settingsURL: URL) throws -> CGImage {
        try compose(image, profile: profile(for: access, settingsURL: settingsURL))
    }

    static func profile(for access: AccessPolicy, settingsURL: URL = WatermarkProfile.location) throws -> WatermarkProfile {
        access.canCustomizeWatermark ? try WatermarkProfile.load(from: settingsURL) : WatermarkProfile()
    }

    static func resizedLogo(_ data: Data) throws -> Data {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 256
        ]
        let output = NSMutableData()
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
              let destination = CGImageDestinationCreateWithData(output, UTType.png.identifier as CFString, 1, nil)
        else { throw Failure.logo }
        CGImageDestinationAddImage(destination, image, nil)
        guard CGImageDestinationFinalize(destination) else { throw Failure.logo }
        return output as Data
    }

    struct Bands {
        private let upper, lower: Band?
        var above: Int { upper?.height ?? 0 }
        var below: Int { lower?.height ?? 0 }

        init(width: Int, profile: WatermarkProfile) {
            let scale = CGFloat(width) / 1080
            upper = profile.upper.map { Band($0, scale: scale) }
            lower = profile.lower.map { Band($0, scale: scale) }
        }

        // start is a top-down output row. Core Graphics draws from the strip's bottom.
        func draw(in context: CGContext, start: Int, imageHeight: Int, edge: (Int) throws -> CGColor) rethrows {
            let end = start + context.height
            if let upper, start < above {
                upper.draw(in: context, y: end - above, background: try edge(0))
            }
            if let lower, end > above + imageHeight {
                lower.draw(in: context, y: end - above - imageHeight - below, background: try edge(imageHeight - 1))
            }
        }
    }

    static func compose(_ image: CGImage, profile: WatermarkProfile) throws -> CGImage {
        guard profile.upper != nil || profile.lower != nil else { return image }
        let bands = Bands(width: image.width, profile: profile)
        let height = image.height + bands.below + bands.above
        let rgb = image.colorSpace.flatMap { $0.model == .rgb ? $0 : nil }
        guard let context = CGContext(
            data: nil, width: image.width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
            space: rgb ?? CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { throw Failure.drawing }

        context.interpolationQuality = .none
        context.draw(image, in: CGRect(x: 0, y: bands.below, width: image.width, height: image.height))
        bands.draw(in: context, start: 0, imageHeight: image.height) { edge(image, row: $0) }
        guard let result = context.makeImage() else { throw Failure.drawing }
        return result
    }

    static func edge(_ image: CGImage, row: Int) -> CGColor {
        guard let strip = image.cropping(to: CGRect(x: 0, y: row, width: image.width, height: 1)),
              let sample = CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                     space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                     bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue),
              let data = sample.data?.assumingMemoryBound(to: UInt8.self)
        else { return CGColor(gray: 1, alpha: 1) }
        let pixel = CGRect(x: 0, y: 0, width: 1, height: 1)
        sample.setFillColor(gray: 1, alpha: 1)
        sample.fill(pixel)
        sample.interpolationQuality = .high
        sample.draw(strip, in: pixel)
        return CGColor(srgbRed: CGFloat(data[0]) / 255, green: CGFloat(data[1]) / 255,
                       blue: CGFloat(data[2]) / 255, alpha: 1)
    }

    // Lay out at a fixed reference width so preview and export wrap identically.
    private struct Band {
        let height: Int
        let scale: CGFloat
        let lines: [CTLine]
        let logo: CGImage?
        private static let lineHeight: CGFloat = 52
        private static let textWidth: CGFloat = 894

        init(_ content: WatermarkProfile.Content, scale: CGFloat) {
            self.scale = scale
            logo = content.logo.flatMap { data in
                guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
                return CGImageSourceCreateImageAtIndex(source, 0, nil)
            }
            let value = content.isBlank ? WatermarkProfile.Content().text : content.text
            lines = Self.layout(String(value.prefix(4096)).trimmingCharacters(in: .whitespacesAndNewlines))
            height = max(1, Int(((max(84, CGFloat(lines.count) * Self.lineHeight) + 42) * scale).rounded()))
        }

        private static func layout(_ text: String) -> [CTLine] {
            let font = CTFontCreateUIFontForLanguage(.emphasizedSystem, 40, nil)
                ?? CTFontCreateWithName("Helvetica" as CFString, 40, nil)
            let attributes: [NSAttributedString.Key: Any] = [
                .init(kCTFontAttributeName as String): font,
                .init(kCTForegroundColorFromContextAttributeName as String): true
            ]
            let string = NSAttributedString(string: text, attributes: attributes)
            let typesetter = CTTypesetterCreateWithAttributedString(string)
            var start = 0
            var result: [CTLine] = []
            while start < string.length && result.count < 3 {
                let count = CTTypesetterSuggestLineBreak(typesetter, start, textWidth)
                guard count > 0 else { break }
                if result.count == 2 && start + count < string.length {
                    let rest = (text as NSString).substring(from: start)
                        .components(separatedBy: .newlines).joined(separator: " ")
                    let line = CTLineCreateWithAttributedString(NSAttributedString(string: rest, attributes: attributes))
                    let dots = CTLineCreateWithAttributedString(NSAttributedString(string: "…", attributes: attributes))
                    result.append(CTLineCreateTruncatedLine(line, textWidth, .end, dots) ?? dots)
                    break
                }
                result.append(CTTypesetterCreateLine(typesetter, CFRange(location: start, length: count)))
                start += count
            }
            return result
        }

        func draw(in context: CGContext, y: Int, background: CGColor) {
            context.saveGState()
            defer { context.restoreGState() }
            let area = CGRect(x: 0, y: y, width: context.width, height: height)
            context.clip(to: area)
            context.setFillColor(background)
            context.fill(area)
            context.translateBy(x: 0, y: area.midY)
            context.scaleBy(x: scale, y: scale)
            if let logo {
                let factor = 84 / CGFloat(max(logo.width, logo.height))
                let width = CGFloat(logo.width) * factor
                let height = CGFloat(logo.height) * factor
                context.interpolationQuality = .high
                context.draw(logo, in: CGRect(x: 78 - width / 2, y: -height / 2, width: width, height: height))
            } else {
                context.setFillColor(CGColor(srgbRed: 0, green: 0.48, blue: 0.49, alpha: 1))
                context.addPath(CGPath(roundedRect: CGRect(x: 36, y: -42, width: 84, height: 84),
                                       cornerWidth: 20, cornerHeight: 20, transform: nil))
                context.fillPath()
                context.setFillColor(gray: 1, alpha: 1)
                for row in 0..<3 {
                    context.fill(CGRect(x: 56, y: 14 - row * 18, width: row == 2 ? 28 : 44, height: 8))
                }
            }

            let rgb = background.components ?? []
            let light = rgb.count < 3 || (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]) > 0.45
            context.setFillColor(gray: light ? 0 : 1, alpha: 1)
            context.textMatrix = .identity
            for (index, line) in lines.enumerated() {
                var ascent: CGFloat = 0
                var descent: CGFloat = 0
                CTLineGetTypographicBounds(line, &ascent, &descent, nil)
                let center = (CGFloat(lines.count - 1) / 2 - CGFloat(index)) * Self.lineHeight
                context.textPosition = CGPoint(x: 150, y: center - (ascent - descent) / 2)
                CTLineDraw(line, context)
            }
        }
    }
}
