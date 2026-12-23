import Foundation
import CoreGraphics
import ScrollCore

final class MediaCanvas {
    private let bitmap: CGContext
    private let data: UnsafeMutableRawPointer
    private let width, height, stride: Int
    private var remaining: Set<Int32>

    // Patches already contain the nearer half of each fade. Save only the
    // opposite half from each source, so decode order can differ from page order.
    private struct Band {
        let start, end, offset: Int
        var middle: Int { (start + end) / 2 }
    }
    private var bands = [Band]()
    private var alternates = [Int32: [(range: Range<Int>, offset: Int)]]()
    private var extra: Data

    static func bitmap(width: Int, height: Int) throws -> CGContext {
        let format = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                      bytesPerRow: width * 4, space: space, bitmapInfo: format) else {
            throw ImportIssue.tooLarge
        }
        return context
    }

    init(_ plan: ImportPlan) throws {
        width = Int(plan.width)
        height = Int(plan.height)
        stride = width * 4
        guard width > 0, height > 0, width * height <= (48 << 20) else { throw ImportIssue.tooLarge }
        remaining = Set(plan.pages.map(\.sourceIndex))
        var bytes = 0
        for fade in plan.fades {
            let band = Band(start: Int(fade.startY), end: Int(fade.endY), offset: bytes)
            guard band.start >= 0, band.end <= height, band.start < band.end,
                  remaining.contains(fade.beforeSourceIndex), remaining.contains(fade.afterSourceIndex)
            else { throw ImportIssue.motion }
            bands.append(band)
            alternates[fade.afterSourceIndex, default: []].append((band.start..<band.middle, bytes))
            bytes += (band.middle - band.start) * stride
            alternates[fade.beforeSourceIndex, default: []].append((band.middle..<band.end, bytes))
            bytes += (band.end - band.middle) * stride
            guard bytes <= (32 << 20) else { throw ImportIssue.tooLarge }
        }
        extra = Data(count: bytes)
        bitmap = try Self.bitmap(width: width, height: height)
        guard let data = bitmap.data else { throw ImportIssue.tooLarge }
        self.data = data
    }

    func draw(_ page: ImportPage, from source: MediaPlane) throws {
        guard source.width == width, remaining.remove(page.sourceIndex) != nil else { throw ImportIssue.motion }
        for patch in page.patches {
            let x = Int(patch.x), y = Int(patch.destinationY)
            let w = Int(patch.width), h = Int(patch.height)
            guard x >= 0, y >= 0, w > 0, h > 0, x + w <= width, y + h <= height else {
                throw ImportIssue.motion
            }
            try source.copy(x: x, y: Int(patch.sourceY), count: w, rows: h,
                            into: data + y * stride + x * 4, stride: stride)
        }
        for (range, offset) in alternates[page.sourceIndex] ?? [] where !range.isEmpty {
            try extra.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) in
                guard let base = buffer.baseAddress else { throw ImportIssue.tooLarge }
                try source.copy(x: 0, y: range.lowerBound - Int(page.position), count: width, rows: range.count,
                                into: base + offset, stride: stride)
            }
        }
    }

    func finish() throws -> CGImage {
        try Task.checkCancellation()
        guard remaining.isEmpty else { throw ImportIssue.motion }
        if !bands.isEmpty {
            try extra.withUnsafeBytes { (buffer: UnsafeRawBufferPointer) in
                guard let base = buffer.baseAddress else { throw ImportIssue.motion }
                for band in bands {
                    try blend(band, alternate: base + band.offset)
                }
            }
        }
        try Task.checkCancellation()
        guard let image = bitmap.makeImage() else { throw ImportIssue.tooLarge }
        return image
    }

    private func blend(_ band: Band, alternate: UnsafeRawPointer) throws {
        let original = UnsafeMutablePointer<UInt8>.allocate(capacity: stride)
        defer { original.deallocate() }
        for y in band.start..<band.end {
            try Task.checkCancellation()
            Self.blendRow(data + y * stride, other: alternate + (y - band.start) * stride,
                          original: original, width: width, index: y - band.start, length: band.end - band.start)
        }
    }

    static func blendRow(_ target: UnsafeMutableRawPointer, other source: UnsafeRawPointer,
                         original scratch: UnsafeMutableRawPointer, width: Int, index: Int, length: Int) {
        let row = target.assumingMemoryBound(to: UInt8.self)
        let other = source.assumingMemoryBound(to: UInt8.self)
        let original = scratch.assumingMemoryBound(to: UInt8.self)
        original.update(from: row, count: width * 4)
        let t = Double(index) / Double(max(1, length - 1))
        let smooth = t * t * (3 - 2 * t)
        let weight = Int(((index < length / 2 ? smooth : 1 - smooth) * 256).rounded())
        for x in 0..<width {
            // Keep thin strokes which fall between the sampled columns.
            guard flat(original, x, width), flat(other, x, width) else { continue }
            for i in (x * 4)..<(x * 4 + 4) {
                row[i] = UInt8((Int(original[i]) * (256 - weight) + Int(other[i]) * weight + 128) >> 8)
            }
        }
    }

    private static func flat(_ row: UnsafePointer<UInt8>, _ x: Int, _ width: Int) -> Bool {
        let left = max(0, x - 3) * 4, right = min(width - 1, x + 3) * 4
        for c in 0..<3 {
            let center = Int(row[x * 4 + c])
            if abs(center - Int(row[left + c])) > 18 || abs(center - Int(row[right + c])) > 18 { return false }
        }
        return true
    }
}
