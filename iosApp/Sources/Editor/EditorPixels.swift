import CoreGraphics
import CoreImage
import UIKit
import ScrollCore

enum EditorPixels {
    private static let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue |
        CGImageAlphaInfo.premultipliedFirst.rawValue

    static func render(_ image: CGImage, plan: CropPlan) -> CGImage? {
        let height = Int(plan.keptHeight)
        guard height > 0 else { return nil }
        if height == image.height { return image }

        let rows = plan.keptRows
        if let only = rows.first, rows.count == 1 {
            return image.cropping(to: CGRect(x: 0, y: Int(only.top), width: image.width, height: height))
        }

        let space = image.colorSpace.flatMap { $0.model == .rgb ? $0 : nil }
        guard let context = CGContext(data: nil, width: image.width, height: height,
                                      bitsPerComponent: 8, bytesPerRow: 0,
                                      space: space ?? CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: bitmapInfo) else { return nil }
        context.interpolationQuality = .none
        context.setBlendMode(.copy)
        // Source rows count down from the top. Quartz destinations count up from the bottom.
        var y = height
        for part in rows {
            let count = Int(part.height)
            let rect = CGRect(x: 0, y: Int(part.top), width: image.width, height: count)
            guard let strip = image.cropping(to: rect) else { return nil }
            y -= count
            context.draw(strip, in: CGRect(x: 0, y: y, width: image.width, height: count))
        }
        return context.makeImage()
    }

    static func scan(_ image: CGImage) -> SnapRows? {
        guard image.height <= 1_000_000 else { return nil }
        // SnapRows probes at most 128 column centers. Sample those centers before
        // crossing the framework boundary, keeping every native vertical row.
        let width = min(128, image.width)
        let batch = min(256, image.height)
        guard let context = CGContext(data: nil, width: width, height: batch,
                                      bitsPerComponent: 8, bytesPerRow: width * 4,
                                      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: bitmapInfo),
              let data = context.data else { return nil }
        context.interpolationQuality = .none
        context.setBlendMode(.copy)
        let pixels = data.assumingMemoryBound(to: Int32.self)
        let buffer = KotlinIntArray(size: Int32(width * batch))
        let scan = SnapRows.Scan(width: Int32(width), height: Int32(image.height))
        for y in stride(from: 0, to: image.height, by: batch) {
            guard !Task.isCancelled else { return nil }
            let count = min(batch, image.height - y)
            let rect = CGRect(x: 0, y: y, width: image.width, height: count)
            guard let strip = image.cropping(to: rect) else { return nil }
            context.draw(strip, in: CGRect(x: 0, y: 0, width: width, height: count))
            let offset = (batch - count) * width
            for index in 0..<(count * width) {
                buffer.set(index: Int32(index), value: pixels[offset + index])
            }
            scan.consume(pixels: buffer, count: Int32(count))
        }
        return scan.finish()
    }
}

/// Every strip and viewport tile is painted in the same native top-left coordinate space.
struct EditorRaster: Sendable {
    static let halo: CGFloat = 128
    private static let space = CGColorSpace(name: CGColorSpace.sRGB)!
    private static let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue |
        CGImageAlphaInfo.premultipliedFirst.rawValue
    private static let filters = CIContext(options: [.cacheIntermediates: false])

    let width: Int
    let height: Int
    let patches: [EditorTextPatch]
    let objects: [CanvasObject]

    init(_ frame: EditorFrame, objects: [CanvasObject]? = nil) {
        width = frame.width
        height = frame.height
        patches = frame.patches
        self.objects = objects ?? frame.objects
    }

    var bounds: CGRect { CGRect(x: 0, y: 0, width: width, height: height) }

    func raster(_ rect: CGRect, _ photo: CGImage, effects: Bool = true) throws -> CGImage {
        try Task.checkCancellation()
        let active = objects.filter { $0.visualBounds.intersects(rect) }
        let replacements = patches.filter { $0.rect.intersects(rect) }
        guard !active.isEmpty || !replacements.isEmpty else { return photo }
        guard let context = Self.context(rect.size) else { throw TextEditingError.imageUnavailable }
        context.translateBy(x: -rect.minX, y: rect.maxY)
        context.scaleBy(x: 1, y: -1)
        context.sourceImage(photo, into: rect, mode: .copy)
        for edit in replacements { context.sourceImage(edit.image, into: edit.rect, mode: .copy) }
        for shape in active where !shape.tool.isRegion { context.canvasObject(shape) }
        for cover in active where cover.tool == .cover { context.canvasCover(cover) }

        if effects {
            let regions = active.filter { $0.tool.isRegion && $0.tool != .cover }
            if !regions.isEmpty {
                guard let sanitized = context.makeImage() else { throw TextEditingError.imageUnavailable }
                let origin = CGPoint(x: rect.minX, y: bounds.maxY - rect.maxY)
                let source = CIImage(cgImage: sanitized).transformed(
                    by: CGAffineTransform(translationX: origin.x, y: origin.y))
                for item in regions {
                    try Task.checkCancellation()
                    let protectedBounds = item.visualBounds.intersection(bounds)
                    let available = protectedBounds.intersection(rect)
                    guard !available.isEmpty else { continue }
                    let roi = CGRect(x: available.minX, y: bounds.maxY - available.maxY,
                                     width: available.width, height: available.height)
                    let input = source.cropped(to: roi).clampedToExtent()
                    let output: CIImage
                    if item.tool == .blur {
                        output = input.applyingFilter("CIGaussianBlur", parameters: [
                            kCIInputRadiusKey: max(1, min(12, item.style.intensity))
                        ])
                    } else {
                        let step = min(64, max(2, item.style.intensity))
                        output = input.applyingFilter("CIPixellate", parameters: [
                            kCIInputScaleKey: step,
                            kCIInputCenterKey: CIVector(x: protectedBounds.minX + CGFloat(step) / 2,
                                                       y: bounds.maxY - protectedBounds.minY - CGFloat(step) / 2)
                        ])
                    }
                    guard let filtered = Self.filters.createCGImage(output, from: roi, format: .BGRA8,
                                                                   colorSpace: Self.space) else {
                        throw TextEditingError.imageUnavailable
                    }
                    context.saveGState()
                    context.setShouldAntialias(false)
                    context.addPath(item.sourcePath)
                    context.clip()
                    context.sourceImage(filtered, into: available, mode: .copy)
                    context.restoreGState()
                }
                // Protect both the Gaussian/pixel sampling input and the final paint order.
                for cover in active where cover.tool == .cover { context.canvasCover(cover) }
            }
        }
        guard let final = context.makeImage() else { throw TextEditingError.imageUnavailable }
        return final
    }

    func tile(_ area: CGRect, read: (CGRect) throws -> CGImage) throws -> CGImage {
        let reach = objects.contains { $0.tool.isRegion && $0.tool != .cover && $0.visualBounds.intersects(area) }
        let expanded = reach ? area.insetBy(dx: -Self.halo, dy: -Self.halo).intersection(bounds) : area
        let photo = try read(expanded)
        let rendered = try raster(expanded, photo)
        if expanded == area { return rendered }
        guard let tile = rendered.cropping(to: area.offsetBy(dx: -expanded.minX, dy: -expanded.minY)) else {
            throw TextEditingError.imageUnavailable
        }
        return tile
    }

    func editedImage(_ frame: EditorFrame, rows: [Range<Int>]) throws -> CGImage {
        let retained = rows.reduce(0) { $0 + $1.count }
        guard retained > 0, LocalLibrary.canLoadUntiled(width: width, height: retained),
              let output = Self.context(CGSize(width: width, height: retained)) else {
            throw TextEditingError.imageUnavailable
        }
        output.interpolationQuality = .none
        output.setBlendMode(.copy)
        var bottom = retained
        let strip = max(1, min(256, 524_288 / width))
        for range in rows {
            for top in stride(from: range.lowerBound, to: range.upperBound, by: strip) {
                try Task.checkCancellation()
                let count = min(strip, range.upperBound - top)
                let area = CGRect(x: 0, y: top, width: width, height: count)
                try autoreleasepool {
                    let result = try tile(area, read: frame.read)
                    bottom -= count
                    output.draw(result, in: CGRect(x: 0, y: bottom, width: width, height: count))
                }
            }
        }
        guard let final = output.makeImage() else { throw TextEditingError.imageUnavailable }
        return final
    }

    static func color(_ image: CGImage) -> UInt32? {
        guard let context = context(CGSize(width: 1, height: 1)), let bytes = context.data else { return nil }
        context.draw(image, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        let pixel = bytes.assumingMemoryBound(to: UInt8.self)
        let alpha = UInt32(pixel[3])
        guard alpha > 0 else { return 0 }
        func channel(_ i: Int) -> UInt32 { min(255, (UInt32(pixel[i]) * 255 + alpha / 2) / alpha) }
        return alpha << 24 | channel(2) << 16 | channel(1) << 8 | channel(0)
    }

    private static func context(_ size: CGSize) -> CGContext? {
        CGContext(data: nil, width: Int(size.width), height: Int(size.height), bitsPerComponent: 8,
                  bytesPerRow: 0, space: space, bitmapInfo: bitmapInfo)
    }
}

extension UIColor {
    convenience init(canvasColor color: UInt32, opacity: CGFloat = 1) {
        self.init(red: CGFloat((color >> 16) & 255) / 255, green: CGFloat((color >> 8) & 255) / 255,
                  blue: CGFloat(color & 255) / 255, alpha: CGFloat(color >> 24) / 255 * opacity)
    }
}

extension CGContext {
    /// Draw a top-left-oriented CGImage in a context which already uses source coordinates.
    func sourceImage(_ image: CGImage, into rect: CGRect, mode: CGBlendMode = .normal) {
        saveGState()
        setBlendMode(mode)
        translateBy(x: rect.minX, y: rect.maxY)
        scaleBy(x: 1, y: -1)
        draw(image, in: CGRect(origin: .zero, size: rect.size))
        restoreGState()
    }

    func canvasCover(_ item: CanvasObject, tint: UInt32? = nil) {
        saveGState()
        setBlendMode(.copy)
        setShouldAntialias(false)
        setFillColor(UIColor(canvasColor: (tint ?? item.style.color) | 0xff000000).cgColor)
        addPath(item.sourcePath)
        fillPath()
        restoreGState()
    }

    func canvasObject(_ item: CanvasObject) {
        let style = item.style
        let box = CGRect(origin: .zero, size: item.originalSize)
        saveGState()
        concatenate(item.transform)
        defer { restoreGState() }
        let stroke = UIColor(canvasColor: style.color, opacity: style.opacity)
        setStrokeColor(stroke.cgColor)
        setFillColor(stroke.cgColor)
        setLineWidth(style.width)
        setLineCap(item.tool == .highlighter ? .square : .round)
        setLineJoin(.round)

        if item.tool.isInk {
            if !item.erasures.isEmpty { beginTransparencyLayer(auxiliaryInfo: nil) }
            inkStroke(item.points, width: style.width)
            if !item.erasures.isEmpty {
                setBlendMode(.destinationOut)
                setStrokeColor(UIColor.black.cgColor)
                setFillColor(UIColor.black.cgColor)
                for erasure in item.erasures { inkStroke(erasure.points, width: erasure.width) }
                setBlendMode(.normal)
                endTransparencyLayer()
            }
            return
        }

        if item.tool.hasEndpoints {
            let a = item.points.first ?? .zero
            let b = item.points.last ?? CGPoint(x: box.maxX, y: box.maxY)
            move(to: a)
            addLine(to: b)
            if item.tool != .line {
                let angle = atan2(b.y - a.y, b.x - a.x)
                let radius = min(a.editorDistance(b) * 0.45, max(13, style.width * 3.6))
                for offset in [-0.55, 0.55] {
                    move(to: b)
                    addLine(to: CGPoint(x: b.x - radius * cos(angle + offset), y: b.y - radius * sin(angle + offset)))
                }
            }
            strokePath()
            if item.tool == .pointer {
                let r = max(4, style.width * 1.5)
                fillEllipse(in: CGRect(x: a.x - r, y: a.y - r, width: r * 2, height: r * 2))
            }
            return
        }

        if item.tool.hasText {
            annotation(item, in: box)
            return
        }

        let path: CGPath
        switch item.tool {
        case .rounded:
            let r = min(box.width, box.height) * 0.19
            path = CGPath(roundedRect: box, cornerWidth: r, cornerHeight: r, transform: nil)
        case .circle, .ellipse:
            path = CGPath(ellipseIn: box, transform: nil)
        case .polygon:
            let polygon = CGMutablePath()
            let sides = min(12, max(3, style.sides))
            for index in 0..<sides {
                let angle = CGFloat(index) * .pi * 2 / CGFloat(sides) - .pi / 2
                let point = CGPoint(x: (1 + cos(angle)) * box.midX, y: (1 + sin(angle)) * box.midY)
                if index == 0 { polygon.move(to: point) } else { polygon.addLine(to: point) }
            }
            polygon.closeSubpath()
            path = polygon
        default:
            path = CGPath(rect: box, transform: nil)
        }
        if let fill = style.fill {
            setFillColor(UIColor(canvasColor: fill, opacity: style.opacity).cgColor)
            addPath(path)
            drawPath(using: .fillStroke)
        } else {
            addPath(path)
            strokePath()
        }
    }

    private func inkStroke(_ points: [CGPoint], width: CGFloat) {
        guard let first = points.first else { return }
        if points.count == 1 || points.allSatisfy({ $0 == first }) {
            fillEllipse(in: CGRect(x: first.x - width / 2, y: first.y - width / 2, width: width, height: width))
            return
        }
        setLineWidth(width)
        move(to: first)
        for i in 1..<(points.count - 1) {
            let p = points[i], q = points[i + 1]
            addQuadCurve(to: CGPoint(x: (p.x + q.x) / 2, y: (p.y + q.y) / 2), control: p)
        }
        if let last = points.last { addLine(to: last) }
        strokePath()
    }

    private func annotation(_ item: CanvasObject, in box: CGRect) {
        let look = item.style
        let radius = min(look.size / 3, box.height / 6)
        let inset = min(look.size * 0.32, box.width / 8, box.height / 8)
        var content = box.insetBy(dx: inset, dy: inset)
        let bodyHeight = box.height * 0.82
        if item.tool == .frame {
            if let fill = look.fill {
                setFillColor(UIColor(canvasColor: fill, opacity: look.opacity).cgColor)
                self.fill(box)
            }
            addPath(CGPath(roundedRect: box, cornerWidth: radius, cornerHeight: radius, transform: nil))
            strokePath()
            content = CGRect(x: inset, y: 0, width: box.width - inset * 2,
                             height: min(box.height, look.size * 1.55 + inset))
        }
        if item.tool == .callout {
            content.size.height = max(1, bodyHeight - inset * 2)
        }
        if let background = look.background {
            setFillColor(UIColor(canvasColor: background, opacity: look.opacity).cgColor)
            switch item.tool {
            case .badge: fillEllipse(in: box)
            case .callout:
                let body = CGRect(x: 0, y: 0, width: box.width, height: bodyHeight)
                addPath(CGPath(roundedRect: body, cornerWidth: radius, cornerHeight: radius, transform: nil))
                fillPath()
                move(to: CGPoint(x: box.width * 0.10, y: bodyHeight - 1))
                addLine(to: CGPoint(x: box.width * 0.25, y: box.height))
                addLine(to: CGPoint(x: box.width * 0.40, y: bodyHeight - 1))
                closePath()
                fillPath()
            case .frame: fill(CGRect(x: 0, y: 0, width: box.width, height: content.height))
            default:
                addPath(CGPath(roundedRect: box, cornerWidth: radius, cornerHeight: radius, transform: nil))
                fillPath()
            }
        }
        let value = item.tool == .badge ? String(item.number) : item.text
        guard !value.isEmpty else { return }
        canvasText(value, style: look, in: content, centered: item.tool != .text)
    }

    private func canvasText(_ text: String, style: CanvasStyle, in box: CGRect, centered: Bool) {
        let weight: UIFont.Weight = style.bold ? .bold : .regular
        let system = UIFont.systemFont(ofSize: style.size, weight: weight)
        let descriptor: UIFontDescriptor
        switch style.font {
        case .sans: descriptor = system.fontDescriptor
        case .serif: descriptor = system.fontDescriptor.withDesign(.serif) ?? system.fontDescriptor
        case .mono: descriptor = UIFont.monospacedSystemFont(ofSize: style.size, weight: weight).fontDescriptor
        case .rounded: descriptor = system.fontDescriptor.withDesign(.rounded) ?? system.fontDescriptor
        }
        let italic = style.italic ? descriptor.withSymbolicTraits(descriptor.symbolicTraits.union(.traitItalic)) : nil
        let font = UIFont(descriptor: italic ?? descriptor, size: style.size)
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = style.alignment == .center ? .center : style.alignment == .right ? .right : .left
        paragraph.lineHeightMultiple = style.lineSpacing
        var attributes: [NSAttributedString.Key: Any] = [
            .font: font, .paragraphStyle: paragraph,
            .foregroundColor: UIColor(canvasColor: style.color, opacity: style.opacity)
        ]
        if style.underline { attributes[.underlineStyle] = NSUnderlineStyle.single.rawValue }
        if style.strikethrough { attributes[.strikethroughStyle] = NSUnderlineStyle.single.rawValue }
        let options: NSStringDrawingOptions = [.usesLineFragmentOrigin, .usesFontLeading]
        let measured = (text as NSString).boundingRect(with: CGSize(width: box.width, height: .greatestFiniteMagnitude),
                                                       options: options, attributes: attributes, context: nil)
        let offset = centered ? max(0, (box.height - measured.height) / 2) : 0
        let destination = CGRect(x: box.minX, y: box.minY + offset, width: box.width,
                                 height: max(box.height, ceil(measured.height) + 2))
        saveGState()
        clip(to: box)
        UIGraphicsPushContext(self)
        if let shadow = style.shadow {
            var dark = attributes
            dark[.foregroundColor] = UIColor(canvasColor: shadow, opacity: style.opacity)
            let shifted = destination.offsetBy(dx: max(1, style.size / 18), dy: max(1, style.size / 14))
            (text as NSString).draw(with: shifted, options: options, attributes: dark, context: nil)
        }
        if let outline = style.outline {
            attributes[.strokeColor] = UIColor(canvasColor: outline, opacity: style.opacity)
            attributes[.strokeWidth] = -5.0
        }
        (text as NSString).draw(with: destination, options: options, attributes: attributes, context: nil)
        UIGraphicsPopContext()
        restoreGState()
    }
}
