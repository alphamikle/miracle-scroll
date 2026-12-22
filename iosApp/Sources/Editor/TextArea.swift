import CoreGraphics
import Foundation

/// The selection lives in source pixels, within a single uninterrupted run of kept rows.
struct TextArea {
    enum Grip: Equatable {
        case move, corner(right: Bool, bottom: Bool)
    }

    let limit: CGRect
    let original: CGRect
    var rect: CGRect

    init(limit: CGRect, at point: CGPoint, suggested: CGRect?) {
        self.limit = limit
        let fallback = CGRect(x: point.x - 90, y: point.y - 24, width: 180, height: 48)
        let padded = suggested.map {
            $0.insetBy(dx: -ceil($0.height / 3), dy: -ceil($0.height / 4))
        }
        let box = (padded ?? fallback).integral
        let width = min(limit.width, max(12, box.width), TextEditing.maximumSize.width)
        let height = min(limit.height, max(12, box.height), TextEditing.maximumSize.height)
        let x = box.width > width ? point.x - width / 2 : box.midX - width / 2
        let y = box.height > height ? point.y - height / 2 : box.midY - height / 2
        original = CGRect(x: min(limit.maxX - width, max(limit.minX, x.rounded())),
                          y: min(limit.maxY - height, max(limit.minY, y.rounded())),
                          width: width, height: height)
        rect = original
    }

    func adjusted(_ grip: Grip, translation: CGPoint, scale: CGFloat) -> CGRect {
        let dx = (translation.x / scale).rounded()
        let dy = (translation.y / scale).rounded()
        switch grip {
        case .move:
            return CGRect(x: min(limit.maxX - rect.width, max(limit.minX, rect.minX + dx)),
                          y: min(limit.maxY - rect.height, max(limit.minY, rect.minY + dy)),
                          width: rect.width, height: rect.height)
        case let .corner(right, bottom):
            let maxSize = TextEditing.maximumSize
            let width = min(maxSize.width, right ? limit.maxX - rect.minX : rect.maxX - limit.minX,
                            max(min(12, limit.width), rect.width + (right ? dx : -dx)))
            let height = min(maxSize.height, bottom ? limit.maxY - rect.minY : rect.maxY - limit.minY,
                             max(min(12, limit.height), rect.height + (bottom ? dy : -dy)))
            return CGRect(x: right ? rect.minX : rect.maxX - width, y: bottom ? rect.minY : rect.maxY - height,
                          width: width, height: height)
        }
    }
}

extension EditorFrame {
    func textLimit(at point: CGPoint) -> CGRect? {
        guard point.x >= 0, point.x < CGFloat(image.width),
              let rows = plan.keptRows.first(where: {
                  CGFloat($0.top) <= point.y && point.y < CGFloat($0.bottom)
              }) else { return nil }
        return CGRect(x: 0, y: Int(rows.top), width: image.width, height: Int(rows.height))
    }
}
