import UIKit

final class EditorOverlay: UIView {
    var document: EditorFrame?
    var imageRect = CGRect.zero
    var selection: CGRect?
    var sourceTiles: [EditorViewportTile: CGImage] = [:]
    var effectTiles: [EditorViewportTile: CGImage] = [:]
    var draft: [CanvasObject]?
    var selected: UUID?
    var showSelection = false
    var eraser: (point: CGPoint, width: CGFloat)?

    var loupe: (point: CGPoint, row: Int32, locked: Bool)?

    private var scale: CGFloat { imageRect.width / CGFloat(document?.width ?? 1) }

    private func y(_ row: Int32) -> CGFloat {
        imageRect.minY + CGFloat(row) * scale
    }

    private func band(_ start: Int32, _ end: Int32) -> CGRect {
        CGRect(x: imageRect.minX, y: y(start), width: imageRect.width, height: y(end) - y(start))
    }

    private func handle(_ grip: EditorGrip, _ frame: EditorFrame) -> CGPoint {
        switch grip {
        case .top: return CGPoint(x: bounds.width * 0.23, y: y(frame.start))
        case .bottom: return CGPoint(x: bounds.width * 0.77, y: y(frame.end))
        case .move: return CGPoint(x: bounds.midX, y: (y(frame.start) + y(frame.end)) / 2)
        }
    }

    private var textBox: CGRect? {
        selection?.applying(CGAffineTransform(scaleX: scale, y: scale))
            .offsetBy(dx: imageRect.minX, dy: imageRect.minY)
    }

    func textGrip(at point: CGPoint) -> TextArea.Grip? {
        guard let area = textBox, area.insetBy(dx: -22, dy: -22).contains(point) else { return nil }
        let right = point.x > area.midX
        let bottom = point.y > area.midY
        let dx = abs(point.x - (right ? area.maxX : area.minX))
        let dy = abs(point.y - (bottom ? area.maxY : area.minY))
        if dx <= 22, dy <= 22, !area.contains(point) || dx < area.width / 3 && dy < area.height / 3 {
            return .corner(right: right, bottom: bottom)
        }
        return .move
    }

    func grip(at point: CGPoint) -> EditorGrip? {
        guard let frame = document, frame.tool != .text, frame.tool != .objects else { return nil }
        for grip in [EditorGrip.top, .bottom, .move] {
            if grip == .move && frame.selected == nil { continue }
            let center = handle(grip, frame)
            if abs(point.y - center.y) <= 23 && abs(point.x - center.x) <= 32 { return grip }
        }
        let top = abs(point.y - y(frame.start))
        let bottom = abs(point.y - y(frame.end))
        if min(top, bottom) <= 13 { return top <= bottom ? .top : .bottom }
        return nil
    }

    override func draw(_ rect: CGRect) {
        guard let frame = document, scale > 0, let context = UIGraphicsGetCurrentContext() else { return }
        if frame.tile == nil {
            drawImage(frame.image, in: imageRect, clip: bounds)
        } else {
            UIImage(cgImage: frame.image).draw(in: imageRect)
            for (tile, pixels) in sourceTiles {
                UIImage(cgImage: pixels).draw(in: project(tile.rect))
            }
        }
        let visible = bounds.intersection(imageRect).offsetBy(dx: -imageRect.minX, dy: -imageRect.minY)
            .applying(CGAffineTransform(scaleX: 1 / scale, y: 1 / scale))
        context.saveGState()
        context.clip(to: imageRect)
        context.translateBy(x: imageRect.minX, y: imageRect.minY)
        context.scaleBy(x: scale, y: scale)
        for patch in frame.patches where visible.intersects(patch.rect) {
            context.sourceImage(patch.image, into: patch.rect, mode: .copy)
        }
        let items = (draft ?? frame.objects).filter { $0.visualBounds.intersects(visible) }
        for item in items where !item.tool.isRegion { context.canvasObject(item) }
        let filters = items.filter { $0.tool.isRegion && $0.tool != .cover }
        for item in filters { context.canvasCover(item, tint: 0xff242b38) }
        if draft == nil, !filters.isEmpty, !effectTiles.isEmpty {
            context.saveGState()
            context.setShouldAntialias(false)
            for item in filters { context.addPath(item.sourcePath) }
            context.clip()
            for (tile, pixels) in effectTiles { context.sourceImage(pixels, into: tile.rect, mode: .copy) }
            context.restoreGState()
        }
        for item in items where item.tool == .cover { context.canvasCover(item) }
        context.restoreGState()
        context.setFillColor(UIColor.black.withAlphaComponent(0.58).cgColor)
        for mask in [band(0, frame.top), band(frame.bottom, Int32(frame.height))] {
            let visible = mask.intersection(bounds)
            if !visible.isEmpty { context.fill(visible) }
        }
        for cut in frame.cuts {
            let area = band(cut.top, cut.bottom).intersection(bounds)
            guard !area.isEmpty else { continue }
            context.saveGState()
            context.clip(to: area)
            context.setFillColor(UIColor.systemOrange.withAlphaComponent(0.32).cgColor)
            context.fill(area)
            context.setStrokeColor(UIColor.systemOrange.withAlphaComponent(0.65).cgColor)
            context.setLineWidth(1)
            for x in stride(from: area.minX - area.height, through: area.maxX, by: 12) {
                context.move(to: CGPoint(x: x, y: area.maxY))
                context.addLine(to: CGPoint(x: x + area.height, y: area.minY))
            }
            context.strokePath()
            context.restoreGState()
        }

        if frame.tool == .text {
            if let area = textBox {
                context.saveGState()
                context.addRect(bounds)
                context.addRect(area)
                context.setFillColor(UIColor.black.withAlphaComponent(0.38).cgColor)
                context.fillPath(using: .evenOdd)
                context.setStrokeColor(UIColor.white.cgColor)
                context.stroke(area, width: 4)
                context.setStrokeColor(tintColor.cgColor)
                context.stroke(area, width: 2)
                for x in [area.minX, area.maxX] {
                    for y in [area.minY, area.maxY] {
                        let dot = CGRect(x: x - 7, y: y - 7, width: 14, height: 14)
                        context.setFillColor(tintColor.cgColor)
                        context.fillEllipse(in: dot)
                        context.setStrokeColor(UIColor.white.cgColor)
                        context.setLineWidth(2)
                        context.strokeEllipse(in: dot)
                    }
                }
                context.restoreGState()
            }
            return
        }

        if frame.tool == .objects {
            if showSelection, let item = (draft ?? frame.objects).first(where: { $0.id == selected }) {
                drawSelection(item, in: context)
            }
            if let eraser {
                let diameter = max(12, eraser.width * scale)
                let point = project(CGRect(origin: eraser.point, size: .zero)).origin
                context.setStrokeColor(tintColor.cgColor)
                context.setLineWidth(2)
                context.strokeEllipse(in: CGRect(x: point.x - diameter / 2, y: point.y - diameter / 2,
                                                width: diameter, height: diameter))
            }
            return
        }

        let color: UIColor = frame.selected == nil ? .systemTeal : .systemOrange
        for grip in [EditorGrip.top, .bottom, .move] {
            if grip == .move && frame.selected == nil { continue }
            let center = handle(grip, frame)
            guard center.y >= -22, center.y <= bounds.height + 22 else { continue }
            context.saveGState()
            context.setShadow(offset: CGSize(width: 0, height: 1), blur: 4,
                              color: UIColor.black.withAlphaComponent(0.45).cgColor)
            color.setFill()
            if grip != .move {
                context.fill(CGRect(x: 0, y: center.y - 1, width: bounds.width, height: 2))
            }
            let pill = CGRect(x: center.x - 25, y: center.y - 14, width: 50, height: 28)
            UIBezierPath(roundedRect: pill, cornerRadius: 14).fill()
            context.restoreGState()
            let symbol = grip == .move ? "arrow.up.and.down" : "equal"
            let config = UIImage.SymbolConfiguration(pointSize: 14, weight: .bold)
            if let icon = UIImage(systemName: symbol, withConfiguration: config)?.withTintColor(.black) {
                icon.draw(at: CGPoint(x: center.x - icon.size.width / 2, y: center.y - icon.size.height / 2))
            }
        }
        if let loupe, frame.tile == nil, frame.objects.allSatisfy({ !$0.tool.isRegion }) {
            drawLoupe(frame.image, at: loupe.point, row: loupe.row, locked: loupe.locked, in: context)
        }
    }

    func handles(_ item: CanvasObject) -> (resize: CGPoint, rotate: CGPoint) {
        let resize = CGPoint(x: item.originalSize.width, y: item.originalSize.height).applying(item.transform)
        let mid = CGPoint(x: item.originalSize.width / 2, y: 0).applying(item.transform)
        let radius = 30 / max(0.00001, scale)
        return (resize, CGPoint(x: mid.x + sin(item.angle) * radius, y: mid.y - cos(item.angle) * radius))
    }

    private func project(_ rect: CGRect) -> CGRect {
        rect.applying(CGAffineTransform(scaleX: scale, y: scale)).offsetBy(dx: imageRect.minX, dy: imageRect.minY)
    }

    private func drawSelection(_ item: CanvasObject, in context: CGContext) {
        var projection = CGAffineTransform(scaleX: scale, y: scale)
        projection.tx = imageRect.minX
        projection.ty = imageRect.minY
        guard let outline = item.sourcePath.copy(using: &projection) else { return }
        context.saveGState()
        context.setStrokeColor(UIColor.white.cgColor)
        context.setLineWidth(4)
        context.addPath(outline)
        context.strokePath()
        context.setStrokeColor(tintColor.cgColor)
        context.setLineWidth(2)
        context.addPath(outline)
        context.strokePath()
        let points = handles(item)
        let mid = CGPoint(x: item.originalSize.width / 2, y: 0).applying(item.transform).applying(projection)
        context.move(to: mid)
        context.addLine(to: points.rotate.applying(projection))
        context.strokePath()
        for (p, square) in [(points.resize, true), (points.rotate, false)] {
            let point = p.applying(projection)
            let handle = CGRect(x: point.x - 6, y: point.y - 6, width: 12, height: 12)
            context.setFillColor(UIColor.white.cgColor)
            if square {
                context.fill(handle)
                context.stroke(handle)
            } else {
                context.fillEllipse(in: handle)
                context.strokeEllipse(in: handle)
            }
        }
        context.restoreGState()
    }

    private func drawImage(_ image: CGImage, in target: CGRect, clip: CGRect) {
        let factor = target.width / CGFloat(image.width)
        let visible = clip.intersection(target)
        guard !visible.isEmpty else { return }
        let native = visible.offsetBy(dx: -target.minX, dy: -target.minY)
            .applying(CGAffineTransform(scaleX: 1 / factor, y: 1 / factor)).integral
            .intersection(CGRect(x: 0, y: 0, width: image.width, height: image.height))
        guard let part = image.cropping(to: native) else { return }
        let destination = native.applying(CGAffineTransform(scaleX: factor, y: factor))
            .offsetBy(dx: target.minX, dy: target.minY)
        UIImage(cgImage: part).draw(in: destination)
    }

    private func drawLoupe(_ image: CGImage, at point: CGPoint, row: Int32,
                           locked: Bool, in context: CGContext) {
        let width = min(bounds.width - 16, 196)
        let center = min(max(point.x, width / 2 + 8), bounds.width - width / 2 - 8)
        let top = point.y > 156 ? point.y - 144 : min(bounds.maxY - 98, point.y + 54)
        let box = CGRect(x: center - width / 2, y: top, width: width, height: 90)
        let outline = UIBezierPath(roundedRect: box, cornerRadius: 16)
        context.saveGState()
        outline.addClip()
        UIColor.black.setFill()
        context.fill(box)
        context.interpolationQuality = .none
        let magnification = max(2, scale * 3)
        let column = min(CGFloat(image.width), max(0, (point.x - imageRect.minX) / scale))
        let target = CGRect(x: center - column * magnification, y: box.midY - CGFloat(row) * magnification,
                            width: CGFloat(image.width) * magnification, height: CGFloat(image.height) * magnification)
        drawImage(image, in: target, clip: box)
        let accent: UIColor = locked ? .systemGreen : .systemTeal
        accent.setFill()
        context.fill(CGRect(x: box.minX, y: box.midY - 1, width: width, height: 2))
        let label = "\(row) px" as NSString
        let attributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.monospacedDigitSystemFont(ofSize: 13, weight: .semibold),
            .foregroundColor: UIColor.white
        ]
        let size = label.size(withAttributes: attributes)
        UIColor.black.withAlphaComponent(0.78).setFill()
        let badge = CGRect(x: center - size.width / 2 - 8, y: top + 5, width: size.width + 16, height: 24)
        UIBezierPath(roundedRect: badge, cornerRadius: 12).fill()
        label.draw(at: CGPoint(x: center - size.width / 2, y: badge.midY - size.height / 2), withAttributes: attributes)
        context.restoreGState()
        accent.setStroke()
        outline.lineWidth = 2
        outline.stroke()
    }
}
