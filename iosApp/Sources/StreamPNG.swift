import Accelerate
import CoreGraphics
import Foundation
import ScrollCore
import zlib

// Private ancillary chunk immediately after IHDR. Older screenshots can also
// exceed the tiling threshold, so dimensions alone cannot identify a lost sidecar.
private let tileMarker = "msTL"

// PNG uses one zlib stream across all IDAT chunks. Keep z_stream at a stable
// address because deflate retains a pointer to it between calls.
private final class StreamPNG {
    private let file: FileHandle
    private let stream: UnsafeMutablePointer<z_stream>
    private var compressed = Data(count: 64 * 1024)

    init(url: URL, width: Int, height: Int, tiled: Bool = false) throws {
        try Data([137, 80, 78, 71, 13, 10, 26, 10]).write(to: url, options: .withoutOverwriting)
        file = try FileHandle(forWritingTo: url)
        stream = .allocate(capacity: 1)
        stream.initialize(to: z_stream())
        guard deflateInit_(stream, Z_BEST_SPEED, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK
        else { throw CocoaError(.fileWriteUnknown) }

        try file.seekToEnd()
        var header = Data()
        header.appendBigEndian(UInt32(width))
        header.appendBigEndian(UInt32(height))
        header.append(contentsOf: [8, 2, 0, 0, 0]) // RGB8, no interlace
        try chunk("IHDR", header)
        if tiled { try chunk(tileMarker, Data()) }
        try chunk("sRGB", Data([0]))
    }

    deinit {
        deflateEnd(stream)
        stream.deinitialize(count: 1)
        stream.deallocate()
    }

    private func chunk(_ kind: String, _ payload: Data) throws {
        var bytes = Data()
        bytes.reserveCapacity(12 + payload.count)
        bytes.appendBigEndian(UInt32(payload.count))
        bytes.append(contentsOf: kind.utf8)
        bytes.append(payload)
        let checksum = bytes.withUnsafeBytes { buffer in
            crc32(0, buffer.bindMemory(to: UInt8.self).baseAddress! + 4, UInt32(buffer.count - 4))
        }
        bytes.appendBigEndian(UInt32(checksum))
        try file.write(contentsOf: bytes)
    }

    func append(_ rows: Data) throws {
        try rows.withUnsafeBytes { buffer in
            stream.pointee.next_in = UnsafeMutablePointer(mutating: buffer.bindMemory(to: UInt8.self).baseAddress)
            stream.pointee.avail_in = UInt32(buffer.count)
            defer { stream.pointee.next_in = nil }
            try pump(Z_NO_FLUSH)
        }
    }

    private func pump(_ flush: Int32) throws {
        repeat {
            try Task.checkCancellation()
            let status = compressed.withUnsafeMutableBytes { buffer in
                stream.pointee.next_out = buffer.bindMemory(to: UInt8.self).baseAddress
                stream.pointee.avail_out = UInt32(buffer.count)
                defer { stream.pointee.next_out = nil }
                return deflate(stream, flush)
            }
            guard status == Z_OK || status == Z_STREAM_END else { throw CocoaError(.fileWriteUnknown) }
            let count = compressed.count - Int(stream.pointee.avail_out)
            if count > 0 { try chunk("IDAT", compressed.prefix(count)) }
            if status == Z_STREAM_END { break }
        } while flush == Z_FINISH || stream.pointee.avail_in != 0
    }

    func finish() throws {
        try pump(Z_FINISH)
        try chunk("IEND", Data())
        try file.close()
    }
}

private extension Data {
    mutating func appendBigEndian(_ value: UInt32) {
        Swift.withUnsafeBytes(of: value.bigEndian) { append(contentsOf: $0) }
    }
}

// Input rows are tightly packed, opaque BGRA. The strip budget is independent
// of both the recording length and the tile boundaries.
private struct RecordingRaster {
    let file: FileHandle
    let width, height: Int
    let bands: Watermarks.Bands
    var outputHeight: Int { bands.above + height + bands.below }
    var stripHeight: Int { (1 << 20) / width }
    var tiled: Bool { LocalLibrary.needsTiles(width: width, height: outputHeight) }

    // Show roughly six portrait screens instead of shrinking a long scroll to a sliver.
    var previewHeight: Int { tiled ? min(outputHeight, width * 12) : outputHeight }

    init(_ raw: URL, width: Int, height: Int, access: AccessPolicy) throws {
        guard width > 0, width <= 1 << 20, height > 0, height <= Int32.max else { throw ImportIssue.tooLarge }
        self.width = width
        self.height = height
        file = try FileHandle(forReadingFrom: raw)
        bands = try Watermarks.Bands(width: width, profile: Watermarks.profile(for: access))
        guard outputHeight <= Int32.max else { throw ImportIssue.tooLarge }
        guard try file.seekToEnd() == UInt64(width * height * 4) else { throw CocoaError(.fileReadCorruptFile) }
    }

    private func read(_ rows: Range<Int>, into data: UnsafeMutableRawPointer) throws {
        let offset = rows.lowerBound * width * 4
        let count = rows.count * width * 4
        var done = 0
        while done < count {
            try Task.checkCancellation()
            let n = pread(file.fileDescriptor, data + done, count - done, off_t(offset + done))
            if n < 0 && errno == EINTR { continue }
            guard n > 0 else { throw CocoaError(.fileReadCorruptFile) }
            done += n
        }
    }

    private func edge(_ row: Int) throws -> CGColor {
        let line = try MediaCanvas.bitmap(width: width, height: 1)
        guard let data = line.data else { throw Watermarks.Failure.drawing }
        try read(row..<(row + 1), into: data)
        guard let image = line.makeImage() else { throw Watermarks.Failure.drawing }
        return Watermarks.edge(image, row: 0)
    }

    func render(_ rows: Range<Int>, overview: CGContext, output: StreamPNG,
                tile: StreamPNG?, original: StreamPNG?) throws {
        let bitmap = try MediaCanvas.bitmap(width: width, height: rows.count)
        guard let data = bitmap.data else { throw Watermarks.Failure.drawing }
        let content = rows.clamped(to: bands.above..<(bands.above + height))
        if !content.isEmpty {
            let source = (content.lowerBound - bands.above)..<(content.upperBound - bands.above)
            try read(source, into: data + (content.lowerBound - rows.lowerBound) * width * 4)
        }
        try bands.draw(in: bitmap, start: rows.lowerBound, imageHeight: height, edge: edge)

        if rows.lowerBound < previewHeight {
            let end = min(rows.upperBound, previewHeight)
            // Round shared boundaries identically so consecutive strips meet exactly.
            func scaled(_ y: Int) -> Int { (y * overview.height + previewHeight / 2) / previewHeight }
            let top = scaled(rows.lowerBound), bottom = scaled(end)
            if bottom > top {
                let crop = CGRect(x: 0, y: 0, width: width, height: end - rows.lowerBound)
                guard let image = bitmap.makeImage()?.cropping(to: crop) else { throw Watermarks.Failure.drawing }
                overview.draw(image, in: CGRect(x: 0, y: overview.height - bottom,
                                                width: overview.width, height: bottom - top))
            }
        }

        // Leave a zero filter byte before each RGB scanline. Reuse the same
        // bytes for the composite, its tile, or the editable unmarked source.
        let stride = width * 3 + 1
        var scanlines = Data(count: stride * rows.count)
        try scanlines.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) in
            var bgra = vImage_Buffer(data: data, height: UInt(rows.count), width: UInt(width), rowBytes: width * 4)
            var rgb = vImage_Buffer(data: buffer.baseAddress! + 1, height: bgra.height, width: bgra.width, rowBytes: stride)
            guard vImageConvert_BGRA8888toRGB888(&bgra, &rgb, vImage_Flags(kvImageNoFlags)) == kvImageNoError
            else { throw Watermarks.Failure.drawing }
        }
        try output.append(scanlines)
        try tile?.append(scanlines)
        if let original, !content.isEmpty {
            let start = (content.lowerBound - rows.lowerBound) * stride
            try original.append(scanlines[start..<(start + content.count * stride)])
        }
    }
}

extension LocalLibrary {
    static func hasTileMarker(_ url: URL) throws -> Bool {
        // PNG signature (8), IHDR (25), then the next chunk's length (4) and type (4).
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        guard let prefix = try file.read(upToCount: 41), prefix.count == 41 else { return false }
        return prefix.suffix(4).elementsEqual(tileMarker.utf8)
    }

    static func stageRecording(_ raw: URL, width: Int, height: Int, access: AccessPolicy,
                               in directory: URL = folder, progress: (Double) -> Void) throws -> Pending {
        try Task.checkCancellation()
        let raster = try RecordingRaster(raw, width: width, height: height, access: access)
        let total = raster.outputHeight
        let tiled = raster.tiled
        guard let preview = overviewContext(width: width, height: raster.previewHeight)
        else { throw Watermarks.Failure.drawing }
        var pending = try Pending(in: directory, width: width, height: total, tiled: tiled)
        do {
            let sidecar = tiles(pending.item.url)
            if tiled { try FileManager.default.createDirectory(at: sidecar, withIntermediateDirectories: false) }
            let output = try StreamPNG(url: pending.draft, width: width, height: total, tiled: tiled)
            let source = !tiled && total != height
                ? try StreamPNG(url: original(pending.item), width: width, height: height) : nil
            progress(0)
            for start in stride(from: 0, to: total, by: tileHeight) {
                try Task.checkCancellation()
                let end = min(total, start + tileHeight)
                try autoreleasepool {
                    let tileURL = sidecar.appendingPathComponent("\(start / tileHeight).png")
                    let tile = tiled ? try StreamPNG(url: tileURL, width: width, height: end - start) : nil
                    for y in stride(from: start, to: end, by: raster.stripHeight) {
                        try autoreleasepool {
                            try raster.render(y..<min(end, y + raster.stripHeight), overview: preview,
                                              output: output, tile: tile, original: source)
                        }
                    }
                    try tile?.finish()
                }
                if end < total { progress(Double(end) / Double(total)) }
            }
            try output.finish()
            try source?.finish()
            guard let image = preview.makeImage() else { throw Watermarks.Failure.drawing }
            pending.preview = image
            if tiled {
                try encode(image, to: sidecar.appendingPathComponent("overview.png"))
                try "\(width) \(total)".write(to: sidecar.appendingPathComponent("size.txt"), atomically: true, encoding: .utf8)
            }
            try Task.checkCancellation()
            progress(1)
            return pending
        } catch {
            pending.discard()
            throw error
        }
    }
}
