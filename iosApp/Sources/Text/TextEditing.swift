import CoreGraphics
import Foundation
import Vision

/// A single line in the original, upright image. Coordinates start at its top left.
struct TextTarget: Equatable, Sendable {
    let text: String
    let rect: CGRect
}

enum TextEditingError: LocalizedError {
    case outsideImage, noText, recognitionFailed, unclearInk, doesNotFit, imageUnavailable

    var errorDescription: String? {
        switch self {
        case .outsideImage:
            return String(localized: "Tap a line of text inside the image.")
        case .noText:
            return String(localized: "No text found here. Try tapping closer to the letters.")
        case .recognitionFailed:
            return String(localized: "Couldn’t read this part of the image. Try another line.")
        case .unclearInk:
            return String(localized: "Couldn’t separate the letters from the background. Try a clearer line.")
        case .doesNotFit:
            return String(localized: "The replacement doesn’t fit. Use a shorter, single line of text.")
        case .imageUnavailable:
            return String(localized: "Couldn’t edit this image. Try a smaller screenshot.")
        }
    }
}

enum TextEditing {
    static func recognize(_ image: CGImage, at point: CGPoint) async throws -> TextTarget {
        try Task.checkCancellation()
        let tile = try recognitionTile(in: image, at: point)
        guard let crop = image.cropping(to: tile) else { throw TextEditingError.imageUnavailable }

        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.automaticallyDetectsLanguage = true
        request.usesLanguageCorrection = false
        do {
            try VNImageRequestHandler(cgImage: crop, orientation: .up).perform([request])
        } catch {
            try Task.checkCancellation()
            throw TextEditingError.recognitionFailed
        }
        try Task.checkCancellation()
        let lines = (request.results ?? []).compactMap { observation -> TextTarget? in
            guard let best = observation.topCandidates(1).first else { return nil }
            let text = best.string.trimmingCharacters(in: .whitespacesAndNewlines)
            let rect = pixelRect(observation.boundingBox, in: tile)
            guard !text.isEmpty, !rect.isEmpty else { return nil }
            // Never edit a line cut off by an internal tile edge.
            if (tile.minX > 0 && rect.minX <= tile.minX + 1) ||
                (tile.maxX < CGFloat(image.width) && rect.maxX >= tile.maxX - 1) {
                return nil
            }
            return TextTarget(text: text, rect: rect)
        }
        guard let target = closestLine(in: lines, to: point) else { throw TextEditingError.noText }
        return target
    }

    static func replace(_ image: CGImage, target: TextTarget, with text: String) async throws -> CGImage {
        try Task.checkCancellation()
        let rect = target.rect
        let area = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        guard rect.width > 0, rect.height > 0, area.contains(rect),
              image.width <= Int32.max, image.height <= Int32.max else {
            throw TextEditingError.outsideImage
        }
        guard text.rangeOfCharacter(from: .newlines) == nil else { throw TextEditingError.doesNotFit }
        if target.text == text { return image }
        guard rect.width <= 2560, rect.height <= 1024,
              !target.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw TextEditingError.unclearInk
        }
        return try TextPatch.render(image, area: area, target: target, replacement: text)
    }

    static func recognitionTile(in image: CGImage, at point: CGPoint) throws -> CGRect {
        let width = CGFloat(image.width)
        let height = CGFloat(image.height)
        guard point.x >= 0, point.x < width, point.y >= 0, point.y < height else {
            throw TextEditingError.outsideImage
        }
        let w = min(width, 2560)
        let h = min(height, 1024)
        return CGRect(x: min(width - w, max(0, floor(point.x - w / 2))),
                      y: min(height - h, max(0, floor(point.y - h / 2))),
                      width: w, height: h)
    }

    static func pixelRect(_ box: CGRect, in tile: CGRect) -> CGRect {
        CGRect(x: tile.minX + box.minX * tile.width,
               y: tile.minY + (1 - box.maxY) * tile.height,
               width: box.width * tile.width, height: box.height * tile.height)
            .integral.intersection(tile)
    }

    static func closestLine(in lines: [TextTarget], to point: CGPoint) -> TextTarget? {
        var best: TextTarget?
        var distance = CGFloat.infinity
        for line in lines {
            let box = line.rect
            let dx = max(0, box.minX - point.x, point.x - box.maxX)
            let dy = max(0, box.minY - point.y, point.y - box.maxY)
            let reach = min(36, max(8, box.height / 2))
            guard dx <= reach, dy <= reach else { continue }
            let cost = dx + 2 * dy + abs(point.y - box.midY) * 0.08
            if cost < distance {
                distance = cost
                best = line
            }
        }
        return best
    }
}
