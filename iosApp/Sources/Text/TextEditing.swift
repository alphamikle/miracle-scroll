import CoreGraphics
import Foundation
import Vision

/// A single line in the original, upright image. Coordinates start at its top left.
struct TextTarget: Equatable, Sendable {
    let text: String
    let rect: CGRect
}

enum TextEditingError: LocalizedError {
    case outsideImage, noText, adjacentText, recognitionFailed, unclearInk, doesNotFit, imageUnavailable

    var errorDescription: String? {
        switch self {
        case .outsideImage:
            return String(localized: "Tap a line of text inside the image.")
        case .noText:
            return String(localized: "No text found. Adjust the box to include the entire line and try again.")
        case .adjacentText:
            return String(localized: "Several labels are side by side. Adjust the box around just one.")
        case .recognitionFailed:
            return String(localized: "Couldn’t read this part of the image. Try another line.")
        case .unclearInk:
            return String(localized: "Couldn’t separate the letters from the background. Try a clearer line.")
        case .doesNotFit:
            return String(localized: "The replacement doesn’t fit. Shorten the text or adjust the box.")
        case .imageUnavailable:
            return String(localized: "Couldn’t edit this image. Try a smaller screenshot.")
        }
    }
}

struct TextRegion: Identifiable, Sendable {
    let id = UUID()
    let bounds: CGRect
    let lines: [TextTarget]

    var text: String { lines.map(\.text).joined(separator: "\n") }

    /// Split the approved area between successive lines. No patch may reach another row.
    func band(_ index: Int) -> CGRect {
        func divider(_ next: Int) -> CGFloat {
            floor((lines[next - 1].rect.maxY + lines[next].rect.minY) / 2)
        }
        let top = index == 0 ? bounds.minY : divider(index)
        let bottom = index + 1 == lines.count ? bounds.maxY : divider(index + 1)
        return CGRect(x: bounds.minX, y: top, width: bounds.width, height: bottom - top)
    }
}

enum TextEditing {
    static let maximumSize = CGSize(width: 2560, height: 1024)

    static func recognize(_ image: CGImage, at point: CGPoint, limit: CGRect? = nil) async throws -> TextTarget {
        let tile = try recognitionTile(in: image, at: point)
        let lines = try read(image, in: limit.map { tile.intersection($0) } ?? tile)
        guard let target = closestLine(in: lines, to: point) else { throw TextEditingError.noText }
        return target
    }

    static func confirm(_ image: CGImage, bounds: CGRect) async throws -> TextRegion {
        try validate(bounds, in: image)
        // The proposal may have included other captions. Recognition gets only approved pixels.
        let targets = try read(image, in: bounds)
        guard !targets.isEmpty else { throw TextEditingError.noText }
        var rows: [TextTarget] = []
        for target in targets.sorted(by: { $0.rect.minY < $1.rect.minY }) {
            if let previous = rows.last, previous.rect.maxY > target.rect.minY {
                let a = previous.rect
                let b = target.rect
                let gap = max(a.minX - b.maxX, b.minX - a.maxX)
                let height = min(a.height, b.height)
                guard abs(a.midY - b.midY) < height / 2, gap < height else {
                    throw TextEditingError.adjacentText
                }
                let pair = a.minX < b.minX ? [previous, target] : [target, previous]
                rows[rows.count - 1] = TextTarget(text: pair.map(\.text).joined(separator: " "), rect: a.union(b))
            } else {
                rows.append(target)
            }
        }
        return TextRegion(bounds: bounds, lines: rows)
    }

    private static func read(_ image: CGImage, in tile: CGRect) throws -> [TextTarget] {
        try Task.checkCancellation()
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
        return (request.results ?? []).flatMap { observation -> [TextTarget] in
            guard let best = observation.topCandidates(1).first else { return [] }
            let text = best.string.trimmingCharacters(in: .whitespacesAndNewlines)
            let rect = pixelRect(observation.boundingBox, in: tile)
            guard !text.isEmpty, !rect.isEmpty else { return [] }
            let line = TextTarget(text: text, rect: rect)
            // Vision sometimes treats an entire row of app names as a sentence.
            let words = best.string.split(whereSeparator: \.isWhitespace)
            guard words.count > 1 else { return [line] }
            var parts: [TextTarget] = []
            for word in words {
                guard let box = try? best.boundingBox(for: word.startIndex..<word.endIndex) else { return [line] }
                let bounds = pixelRect(box.boundingBox, in: tile)
                guard !bounds.isEmpty else { return [line] }
                parts.append(TextTarget(text: String(word), rect: bounds))
            }
            return splitCaptions(parts, in: line)
        }
    }

    static func splitCaptions(_ words: [TextTarget], in line: TextTarget) -> [TextTarget] {
        var groups: [TextTarget] = []
        for word in words {
            if let last = groups.last,
               max(word.rect.minX - last.rect.maxX, last.rect.minX - word.rect.maxX) < line.rect.height {
                groups[groups.count - 1] = TextTarget(text: last.text + " " + word.text,
                                                      rect: last.rect.union(word.rect))
            } else {
                groups.append(word)
            }
        }
        return groups.count > 1 ? groups : [line]
    }

    private static func validate(_ rect: CGRect, in image: CGImage) throws {
        let area = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        guard !rect.isEmpty, rect == rect.integral, area.contains(rect),
              image.width <= Int32.max, image.height <= Int32.max else {
            throw TextEditingError.outsideImage
        }
        guard rect.width <= maximumSize.width, rect.height <= maximumSize.height else {
            throw TextEditingError.unclearInk
        }
    }

    static func replace(_ image: CGImage, target: TextTarget, with text: String) async throws -> CGImage {
        try validate(target.rect, in: image)
        let area = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        return try TextPatch.render(image, region: TextRegion(bounds: area, lines: [target]),
                                    replacement: text, useFullWidth: false)
    }

    static func replace(_ image: CGImage, region: TextRegion, with text: String) async throws -> CGImage {
        try validate(region.bounds, in: image)
        return try TextPatch.render(image, region: region, replacement: text, useFullWidth: true)
    }

    static func recognitionTile(in image: CGImage, at point: CGPoint) throws -> CGRect {
        let width = CGFloat(image.width)
        let height = CGFloat(image.height)
        guard point.x >= 0, point.x < width, point.y >= 0, point.y < height else {
            throw TextEditingError.outsideImage
        }
        let w = min(width, maximumSize.width)
        let h = min(height, maximumSize.height)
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
