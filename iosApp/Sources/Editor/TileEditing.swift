import CoreGraphics
import Foundation
import ImageIO
import ScrollCore

enum TileEditingError: LocalizedError {
    case invalidRect, invalidRows, missingTile, invalidRender, resourceUnavailable

    var errorDescription: String? {
        switch self {
        case .invalidRect:
            return "This area is outside the image."
        case .invalidRows:
            return "The kept rows are not valid for this image."
        case .missingTile:
            return "Couldn’t read this part of the image."
        case .invalidRender:
            return "Couldn’t render this part of the image."
        case .resourceUnavailable:
            return "Couldn’t create a temporary file for the edited image."
        }
    }
}

extension TileDocument {
    private static let haloRows = 128
    private static let renderShare = 0.6

    func read(_ rect: CGRect) throws -> CGImage {
        try Task.checkCancellation()
        guard rect.width > 0, rect.height > 0,
              rect.minX >= 0, rect.minY >= 0,
              rect.maxX <= CGFloat(width), rect.maxY <= CGFloat(height),
              rect.minX.rounded() == rect.minX, rect.minY.rounded() == rect.minY,
              rect.maxX.rounded() == rect.maxX, rect.maxY.rounded() == rect.maxY else {
            throw TileEditingError.invalidRect
        }
        let left = Int(rect.minX), right = Int(rect.maxX)
        let top = Int(rect.minY), bottom = Int(rect.maxY)
        let outputWidth = right - left, outputHeight = bottom - top
        let tileHeight = LocalLibrary.tileHeight
        let firstTile = top / tileHeight
        let lastTile = (bottom - 1) / tileHeight
        let space = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
        guard let context = CGContext(data: nil, width: outputWidth, height: outputHeight,
                                      bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                      bitmapInfo: bitmapInfo) else {
            throw TileEditingError.resourceUnavailable
        }
        context.interpolationQuality = .none
        context.setBlendMode(.copy)

        for index in firstTile...lastTile {
            try Task.checkCancellation()
            let tileTop = index * tileHeight
            let tileRows = min(tileHeight, height - tileTop)
            guard tileRows > 0 else { throw TileEditingError.missingTile }
            let overlapTop = max(top, tileTop)
            let overlapBottom = min(bottom, tileTop + tileRows)
            let partHeight = overlapBottom - overlapTop
            guard partHeight > 0 else { continue }
            let file = folder.appendingPathComponent("\(index).png")
            try autoreleasepool {
                let options = [kCGImageSourceShouldCache: false] as CFDictionary
                guard let source = CGImageSourceCreateWithURL(file as CFURL, options) else {
                    throw TileEditingError.missingTile
                }
                let imageOptions = [kCGImageSourceShouldCacheImmediately: true] as CFDictionary
                guard let tile = CGImageSourceCreateImageAtIndex(source, 0, imageOptions),
                      tile.width == width, tile.height == tileRows else {
                    throw TileEditingError.missingTile
                }
                let crop = CGRect(x: left, y: overlapTop - tileTop,
                                  width: outputWidth, height: partHeight)
                guard let part = tile.cropping(to: crop) else {
                    throw TileEditingError.missingTile
                }
                let destinationTop = overlapTop - top
                let destination = CGRect(x: 0, y: outputHeight - destinationTop - partHeight,
                                         width: outputWidth, height: partHeight)
                context.draw(part, in: destination)
            }
        }
        try Task.checkCancellation()
        guard let output = context.makeImage(), output.width == outputWidth, output.height == outputHeight else {
            throw TileEditingError.resourceUnavailable
        }
        return output
    }

    func stageEdited(
        rows: [Range<Int>],
        access: AccessPolicy,
        in directory: URL = LocalLibrary.folder,
        render: (CGRect, CGImage) throws -> CGImage,
        progress: (Double) -> Void
    ) throws -> LocalLibrary.Pending {
        try Task.checkCancellation()
        guard height > 0, width > 0, !rows.isEmpty else { throw TileEditingError.invalidRows }
        var previousEnd = 0
        var outputHeight = 0
        for range in rows {
            guard !range.isEmpty, range.lowerBound >= 0, range.upperBound <= height,
                  range.lowerBound >= previousEnd else {
                throw TileEditingError.invalidRows
            }
            previousEnd = range.upperBound
            outputHeight += range.count
        }
        guard outputHeight > 0, outputHeight <= Int(Int32.max) else { throw TileEditingError.invalidRows }

        let stripHeight = max(64, min(1024, 2_000_000 / max(1, width) - Self.haloRows * 2))
        let raw = FileManager.default.temporaryDirectory
            .appendingPathComponent("MiracleScroll-Edit-\(UUID().uuidString).raw")
        defer { try? FileManager.default.removeItem(at: raw) }
        guard FileManager.default.createFile(atPath: raw.path, contents: nil) else {
            throw TileEditingError.resourceUnavailable
        }
        let handle = try FileHandle(forWritingTo: raw)
        var handleOpen = true
        defer { if handleOpen { try? handle.close() } }
        let space = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue

        progress(0)
        var writtenRows = 0
        for range in rows {
            var cursor = range.lowerBound
            while cursor < range.upperBound {
                try Task.checkCancellation()
                let count = min(stripHeight, range.upperBound - cursor)
                let centralStart = cursor
                let centralEnd = cursor + count
                let renderTop = max(0, centralStart - Self.haloRows)
                let renderBottom = min(height, centralEnd + Self.haloRows)
                let renderRect = CGRect(x: 0, y: renderTop, width: width, height: renderBottom - renderTop)
                let bytes = try autoreleasepool { () -> Data in
                    let base = try read(renderRect)
                    try Task.checkCancellation()
                    let rendered = try render(renderRect, base)
                    try Task.checkCancellation()
                    guard rendered.width == width, rendered.height == renderBottom - renderTop else {
                        throw TileEditingError.invalidRender
                    }
                    let localTop = centralStart - renderTop
                    let crop = CGRect(x: 0, y: localTop, width: width, height: count)
                    guard let baseRows = base.cropping(to: crop),
                          let renderedRows = rendered.cropping(to: crop) else {
                        throw TileEditingError.invalidRender
                    }
                    guard let context = CGContext(data: nil, width: width, height: count,
                                                  bitsPerComponent: 8, bytesPerRow: width * 4, space: space,
                                                  bitmapInfo: bitmapInfo) else {
                        throw TileEditingError.resourceUnavailable
                    }
                    context.interpolationQuality = .none
                    let destination = CGRect(x: 0, y: 0, width: width, height: count)
                    context.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1))
                    context.fill(destination)
                    context.draw(baseRows, in: destination)
                    context.draw(renderedRows, in: destination)
                    guard let pixels = context.data else { throw TileEditingError.resourceUnavailable }
                    return Data(bytes: pixels, count: width * count * 4)
                }
                try handle.write(contentsOf: bytes)
                writtenRows += count
                cursor += count
                progress(Self.renderShare * Double(writtenRows) / Double(outputHeight))
            }
        }
        try Task.checkCancellation()
        try handle.close()
        handleOpen = false
        progress(Self.renderShare)

        return try LocalLibrary.stageRecording(
            raw, width: width, height: outputHeight, access: access, in: directory,
            includeWatermark: false
        ) { value in
            progress(Self.renderShare + (1 - Self.renderShare) * value)
        }
    }
}
