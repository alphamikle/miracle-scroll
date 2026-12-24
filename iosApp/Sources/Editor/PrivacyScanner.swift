import CoreGraphics
import Foundation
import ScrollCore
import Vision

enum PrivacyScannerError: LocalizedError {
    case invalidSize, invalidRegion, invalidImage

    var errorDescription: String? {
        switch self {
        case .invalidSize:
            return "The image dimensions are not valid for privacy scanning."
        case .invalidRegion:
            return "Couldn’t read this part of the image."
        case .invalidImage:
            return "Couldn’t recognize text in this image."
        }
    }
}

/// Local English OCR scanner. Returns unpadded half-open rectangles in native source pixels.
enum PrivacyScanner {
    private struct Line {
        let text: String
        let candidate: VNRecognizedText
        let original: String
        let stringOffset: Int
        let bounds: CGRect
        let clippedAtEdge: Bool
    }

    private struct RectKey: Hashable {
        let left, top, right, bottom: Int

        init(_ rect: CGRect) {
            left = Int(rect.minX)
            top = Int(rect.minY)
            right = Int(rect.maxX)
            bottom = Int(rect.maxY)
        }
    }

    static func scan(
        width: Int,
        height: Int,
        level: Int,
        read: @Sendable (CGRect) throws -> CGImage,
        progress: @Sendable (Double) -> Void
    ) async throws -> [CGRect] {
        try Task.checkCancellation()
        progress(0)
        guard width > 0, height > 0, width <= Int(Int32.max), height <= Int(Int32.max) else {
            throw PrivacyScannerError.invalidSize
        }
        if level <= 0 {
            progress(1)
            return []
        }

        let sourceBounds = CGRect(x: 0, y: 0, width: width, height: height)
        let strips = PrivacyStrips.shared.plan(width: Int32(width), height: Int32(height))
        var output = [CGRect]()
        var seen = Set<RectKey>()

        for strip in strips {
            try Task.checkCancellation()
            let top = Int(strip.top)
            let bottom = Int(strip.bottom)
            guard top >= 0, bottom > top, bottom <= height else { continue }
            let stripRect = CGRect(x: 0, y: top, width: width, height: bottom - top)
            let image = try read(stripRect)
            try Task.checkCancellation()
            guard image.width == width, image.height == bottom - top else {
                throw PrivacyScannerError.invalidRegion
            }

            let found = try autoreleasepool {
                try scanStrip(
                    image: image,
                    stripRect: stripRect,
                    ownedTop: Int(strip.ownedTop),
                    ownedBottom: Int(strip.ownedBottom),
                    sourceBounds: sourceBounds,
                    level: level
                )
            }
            for rect in found where seen.insert(RectKey(rect)).inserted {
                output.append(rect)
            }
            let fraction = min(1, max(0, Double(strip.ownedBottom) / Double(height)))
            progress(fraction)
        }

        try Task.checkCancellation()
        progress(1)
        return output.sorted {
            if $0.minY != $1.minY { return $0.minY < $1.minY }
            if $0.minX != $1.minX { return $0.minX < $1.minX }
            if $0.maxY != $1.maxY { return $0.maxY < $1.maxY }
            return $0.maxX < $1.maxX
        }
    }

    private static func scanStrip(
        image: CGImage,
        stripRect: CGRect,
        ownedTop: Int,
        ownedBottom: Int,
        sourceBounds: CGRect,
        level: Int
    ) throws -> [CGRect] {
        try Task.checkCancellation()
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.recognitionLanguages = ["en-US"]
        request.automaticallyDetectsLanguage = false
        request.usesLanguageCorrection = false
        try VNImageRequestHandler(cgImage: image, orientation: .up).perform([request])
        try Task.checkCancellation()

        var lines = [Line]()
        for observation in request.results ?? [] {
            guard let candidate = observation.topCandidates(1).first else { continue }
            let original = candidate.string
            guard let trimmed = trimRange(original) else { continue }
            let text = String(original[trimmed])
            let prefix = original[..<trimmed.lowerBound].utf16.count
            let bounds = pixelRect(observation.boundingBox, stripRect: stripRect, sourceBounds: sourceBounds)
            guard !bounds.isEmpty else { continue }
            let local = bounds.offsetBy(dx: -stripRect.minX, dy: -stripRect.minY)
            let clippedAtEdge =
                (stripRect.minY > 0 && local.minY <= 1) ||
                (stripRect.maxY < sourceBounds.maxY && local.maxY >= stripRect.height - 1)
            lines.append(Line(text: text, candidate: candidate, original: original,
                              stringOffset: prefix, bounds: bounds, clippedAtEdge: clippedAtEdge))
        }
        guard !lines.isEmpty else { return [] }
        lines.sort {
            if $0.bounds.minY != $1.bounds.minY { return $0.bounds.minY < $1.bounds.minY }
            return $0.bounds.minX < $1.bounds.minX
        }

        let matches = PrivacyClassifier.shared.classifyLines(lines: lines.map(\.text), level: Int32(level))
        var results = [CGRect]()
        for match in matches {
            let index = Int(match.line)
            guard lines.indices.contains(index) else { continue }
            let line = lines[index]
            guard !line.clippedAtEdge else { continue }
            let centerY = (line.bounds.minY + line.bounds.maxY) / 2
            guard centerY >= CGFloat(ownedTop), centerY < CGFloat(ownedBottom) else { continue }

            let start = max(0, min(line.text.utf16.count, Int(match.start)))
            let end = max(start, min(line.text.utf16.count, Int(match.end)))
            guard start < end else { continue }
            let rect: CGRect
            if level >= 3 || (start == 0 && end == line.text.utf16.count) {
                rect = line.bounds
            } else {
                rect = rangeRect(line, start: start, end: end, stripRect: stripRect, sourceBounds: sourceBounds)
            }
            let clipped = rect.intersection(sourceBounds)
            if !clipped.isEmpty { results.append(clipped) }
        }
        return results
    }

    private static func rangeRect(
        _ line: Line,
        start: Int,
        end: Int,
        stripRect: CGRect,
        sourceBounds: CGRect
    ) -> CGRect {
        let range = NSRange(location: line.stringOffset + start, length: end - start)
        if let indices = Range(range, in: line.original),
           let box = try? line.candidate.boundingBox(for: indices) {
            let rect = pixelRect(box.boundingBox, stripRect: stripRect, sourceBounds: sourceBounds)
            let clipped = rect.intersection(line.bounds)
            if !clipped.isEmpty { return clipped }
        }
        let total = max(1, line.text.utf16.count)
        let left = line.bounds.minX + line.bounds.width * CGFloat(start) / CGFloat(total)
        let right = line.bounds.minX + line.bounds.width * CGFloat(end) / CGFloat(total)
        return CGRect(x: floor(left), y: floor(line.bounds.minY),
                      width: max(1, ceil(right) - floor(left)),
                      height: max(1, ceil(line.bounds.maxY) - floor(line.bounds.minY)))
            .intersection(sourceBounds)
    }

    private static func trimRange(_ text: String) -> Range<String.Index>? {
        var start = text.startIndex
        var end = text.endIndex
        while start < end, text[start].isWhitespace {
            start = text.index(after: start)
        }
        while end > start {
            let previous = text.index(before: end)
            guard text[previous].isWhitespace else { break }
            end = previous
        }
        return start < end ? start..<end : nil
    }

    private static func pixelRect(_ box: CGRect, stripRect: CGRect, sourceBounds: CGRect) -> CGRect {
        let left = floor(stripRect.minX + box.minX * stripRect.width)
        let right = ceil(stripRect.minX + box.maxX * stripRect.width)
        let top = floor(stripRect.minY + (1 - box.maxY) * stripRect.height)
        let bottom = ceil(stripRect.minY + (1 - box.minY) * stripRect.height)
        let clippedLeft = min(max(left, sourceBounds.minX), sourceBounds.maxX)
        let clippedRight = min(max(right, clippedLeft), sourceBounds.maxX)
        let clippedTop = min(max(top, sourceBounds.minY), sourceBounds.maxY)
        let clippedBottom = min(max(bottom, clippedTop), sourceBounds.maxY)
        guard clippedRight > clippedLeft, clippedBottom > clippedTop else { return .zero }
        return CGRect(x: clippedLeft, y: clippedTop,
                      width: clippedRight - clippedLeft, height: clippedBottom - clippedTop)
    }
}
