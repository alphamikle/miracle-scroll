import Accelerate
import CoreGraphics
import Foundation
import ScrollCore
import zlib

// Private ancillary chunk immediately after IHDR. Older screenshots can also
// exceed the tiling threshold, so dimensions alone cannot identify a lost sidecar.
private let tileMarker = "msTL"

private final class PNGFile {
    private let file: FileHandle
    private var checksum: uLong = 1
    private var remaining: Int

    init(url: URL, width: Int, height: Int, tiled: Bool = false) throws {
        remaining = height * (width * 3 + 1)
        try Data([137, 80, 78, 71, 13, 10, 26, 10]).write(to: url, options: .withoutOverwriting)
        file = try FileHandle(forWritingTo: url)
        try file.seekToEnd()
        var header = Data()
        header.appendBigEndian(UInt32(width))
        header.appendBigEndian(UInt32(height))
        header.append(contentsOf: [8, 2, 0, 0, 0]) // RGB8, no interlace
        try chunk("IHDR", header)
        if tiled { try chunk(tileMarker, Data()) }
        try chunk("sRGB", Data([0]))
        try chunk("IDAT", Data([0x78, 0x01])) // zlib, 32 KiB window, fast compression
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

    func include(_ adler: uLong, count: Int) throws {
        guard count <= remaining else { throw CocoaError(.fileWriteUnknown) }
        remaining -= count
        checksum = adler32_combine(checksum, adler, numericCast(count))
    }

    func write(_ chunk: UnsafeRawBufferPointer) throws {
        try file.write(contentsOf: chunk)
    }

    func finish(afterFullFlush: Bool = false) throws {
        guard remaining == 0 else { throw CocoaError(.fileWriteUnknown) }
        // A full flush leaves a byte-aligned, nonfinal block. End a sidecar
        // there with an empty final stored block (BFINAL, LEN, NLEN).
        var trailer = afterFullFlush ? Data([1, 0, 0, 255, 255]) : Data()
        trailer.appendBigEndian(UInt32(checksum))
        try chunk("IDAT", trailer)
        try chunk("IEND", Data())
        try file.close()
    }
}

// Compress each scanline once. A full flush at each change of secondary file
// aligns the next block and clears the dictionary. The composite sees one
// continuous DEFLATE stream, and each tile or original can start independently.
private final class StreamPNG {
    private let output: PNGFile
    private var secondary: PNGFile?
    private let stream: UnsafeMutablePointer<z_stream>
    private var compressed = Data(count: 8 + 64 * 1024 + 4)

    init(_ output: PNGFile) throws {
        self.output = output
        // zlib retains the address of the stream. Negative window bits select
        // raw DEFLATE so each PNG can supply its own header and Adler-32.
        stream = .allocate(capacity: 1)
        stream.initialize(to: z_stream())
        guard deflateInit2_(stream, Z_BEST_SPEED, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY,
                            ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK
        else { throw CocoaError(.fileWriteUnknown) }
    }

    deinit {
        deflateEnd(stream)
        stream.deinitialize(count: 1)
        stream.deallocate()
    }

    func append(_ rows: Data, sharingWith next: PNGFile? = nil) throws {
        guard !rows.isEmpty else { return }
        try Task.checkCancellation()
        if secondary !== next {
            if stream.pointee.total_in != 0 {
                try pump(Z_FULL_FLUSH)
                try secondary?.finish(afterFullFlush: true)
            }
            secondary = next
        }
        try rows.withUnsafeBytes { buffer in
            let bytes = buffer.bindMemory(to: UInt8.self).baseAddress!
            let adler = adler32(1, bytes, UInt32(buffer.count))
            try output.include(adler, count: buffer.count)
            try secondary?.include(adler, count: buffer.count)
            stream.pointee.next_in = UnsafeMutablePointer(mutating: bytes)
            stream.pointee.avail_in = UInt32(buffer.count)
            defer { stream.pointee.next_in = nil }
            try pump(Z_NO_FLUSH)
        }
    }

    private func pump(_ flush: Int32) throws {
        repeat {
            try Task.checkCancellation()
            let status = try compressed.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) in
                let bytes = buffer.bindMemory(to: UInt8.self).baseAddress!
                let capacity = buffer.count - 12
                stream.pointee.next_out = bytes + 8
                stream.pointee.avail_out = UInt32(capacity)
                defer { stream.pointee.next_out = nil }
                let status = deflate(stream, flush)
                if status == Z_BUF_ERROR && flush != Z_FINISH && stream.pointee.avail_in == 0 &&
                    stream.pointee.avail_out == capacity { return status }
                guard status == Z_OK || status == Z_STREAM_END else { throw CocoaError(.fileWriteUnknown) }
                let count = capacity - Int(stream.pointee.avail_out)
                if count > 0 {
                    // Frame the IDAT in place. Both files use the same length, payload and CRC.
                    buffer.storeBytes(of: UInt32(count).bigEndian, as: UInt32.self)
                    buffer.storeBytes(of: UInt32(0x49444154).bigEndian, toByteOffset: 4, as: UInt32.self)
                    let crc = crc32(0, bytes + 4, UInt32(count + 4))
                    buffer.storeBytes(of: UInt32(crc).bigEndian, toByteOffset: count + 8, as: UInt32.self)
                    let chunk = UnsafeRawBufferPointer(start: bytes, count: count + 12)
                    try output.write(chunk)
                    try secondary?.write(chunk)
                }
                return status
            }
            if status == Z_STREAM_END || status == Z_BUF_ERROR { break }
        } while flush == Z_FINISH || stream.pointee.avail_in != 0 ||
                stream.pointee.avail_out == 0
    }

    func finish() throws {
        try pump(Z_FINISH)
        try secondary?.finish()
        try output.finish()
    }
}

private extension Data {
    mutating func appendBigEndian(_ value: UInt32) {
        Swift.withUnsafeBytes(of: value.bigEndian) { append(contentsOf: $0) }
    }
}

// Input rows are tightly packed, opaque BGRA. The strip budget is independent
// of both the recording length and the tile boundaries.
private enum RasterSource {
    case recording(FileHandle)
    case screenshot(CGImage)
}

private enum RasterFallback: Error { case needsAlpha }

private struct ImportRaster {
    let source: RasterSource
    let width, height: Int
    let bands: Watermarks.Bands?
    private var scanlines = Data()
    var outputHeight: Int { (bands?.above ?? 0) + height + (bands?.below ?? 0) }
    var stripHeight: Int { (1 << 20) / width }
    var tiled: Bool {
        if case .screenshot = source { return false }
        return LocalLibrary.needsTiles(width: width, height: outputHeight)
    }

    // Show roughly six portrait screens instead of shrinking a long scroll to a sliver.
    var previewHeight: Int { tiled ? min(outputHeight, width * 12) : outputHeight }

    init(_ raw: URL, width: Int, height: Int, access: AccessPolicy, includeWatermark: Bool = true) throws {
        guard width > 0, width <= 1 << 20, height > 0, height <= Int32.max else { throw ImportIssue.tooLarge }
        self.width = width
        self.height = height
        let file = try FileHandle(forReadingFrom: raw)
        source = .recording(file)
        if includeWatermark {
            bands = try Watermarks.Bands(width: width, profile: Watermarks.profile(for: access))
        } else {
            bands = nil
        }
        guard outputHeight <= Int32.max else { throw ImportIssue.tooLarge }
        guard try file.seekToEnd() == UInt64(width * height * 4) else { throw CocoaError(.fileReadCorruptFile) }
    }

    init(_ image: CGImage, access: AccessPolicy) throws {
        width = image.width
        height = image.height
        source = .screenshot(image)
        bands = try Watermarks.Bands(width: width, profile: Watermarks.profile(for: access))
    }

    private func read(_ rows: Range<Int>, into data: UnsafeMutableRawPointer) throws {
        if case let .screenshot(image) = source {
            let region = CGRect(x: 0, y: rows.lowerBound, width: width, height: rows.count)
            let format = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
            guard let cropped = image.cropping(to: region), let space = image.colorSpace,
                  let context = CGContext(data: data, width: width, height: rows.count, bitsPerComponent: 8,
                                          bytesPerRow: width * 4, space: space, bitmapInfo: format)
            else { throw Watermarks.Failure.drawing }
            context.setBlendMode(.copy)
            context.interpolationQuality = .none
            context.draw(cropped, in: CGRect(x: 0, y: 0, width: width, height: rows.count))
            context.flush()
            let pixels = data.assumingMemoryBound(to: UInt32.self)
            // Do not flatten alpha or lose the private editable source.
            for i in 0..<(width * rows.count) where pixels[i] >> 24 != 255 {
                throw RasterFallback.needsAlpha
            }
            return
        }
        guard case let .recording(file) = source else { throw Watermarks.Failure.drawing }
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

    mutating func render(_ rows: Range<Int>, overview: CGContext, output: StreamPNG,
                         tile: PNGFile?, original: PNGFile?) throws {
        let width = self.width
        let bitmap = try MediaCanvas.bitmap(width: width, height: rows.count)
        defer { withExtendedLifetime(bitmap) {} }
        guard let data = bitmap.data else { throw Watermarks.Failure.drawing }
        let above = bands?.above ?? 0
        let content = rows.clamped(to: above..<(above + height))
        if !content.isEmpty {
            let source = (content.lowerBound - above)..<(content.upperBound - above)
            try read(source, into: data + (content.lowerBound - rows.lowerBound) * width * 4)
        }
        if let bands {
            try bands.draw(in: bitmap, start: rows.lowerBound, imageHeight: height, edge: edge)
        }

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

        // Reuse a single RGB strip. Short final strips expose only their live rows.
        let stride = width * 3 + 1
        let byteCount = stride * rows.count
        if scanlines.count < byteCount { scanlines = Data(count: byteCount) }
        try scanlines.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) in
            var bgra = vImage_Buffer(data: data, height: UInt(rows.count), width: UInt(width), rowBytes: width * 4)
            var rgb = vImage_Buffer(data: buffer.baseAddress! + 1, height: bgra.height, width: bgra.width, rowBytes: stride)
            guard vImageConvert_BGRA8888toRGB888(&bgra, &rgb, vImage_Flags(kvImageNoFlags)) == kvImageNoError
            else { throw Watermarks.Failure.drawing }
            for row in 0..<rows.count { buffer[row * stride] = 0 } // PNG filter None
        }
        if let original, !content.isEmpty {
            let start = (content.lowerBound - rows.lowerBound) * stride
            let end = start + content.count * stride
            try output.append(scanlines[..<start])
            try output.append(scanlines[start..<end], sharingWith: original)
            try output.append(scanlines[end..<byteCount])
        } else {
            try output.append(scanlines[..<byteCount], sharingWith: tile)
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
                               in directory: URL = folder, includeWatermark: Bool = true,
                               progress: (Double) -> Void) throws -> Pending {
        try Task.checkCancellation()
        var raster = try ImportRaster(raw, width: width, height: height, access: access,
                                      includeWatermark: includeWatermark)
        return try stageRaster(&raster, in: directory, progress: progress)
    }

    static func stageOpaqueScreenshot(_ image: CGImage, access: AccessPolicy, in directory: URL) throws -> Pending? {
        guard image.colorSpace?.name == CGColorSpace.sRGB, image.bitsPerComponent == 8,
              image.bitsPerPixel == 32, image.width <= 32768 else { return nil }
        var raster = try ImportRaster(image, access: access)
        guard canLoadUntiled(width: image.width, height: raster.outputHeight) else { throw ImportIssue.tooLarge }
        do {
            return try stageRaster(&raster, in: directory) { _ in }
        } catch RasterFallback.needsAlpha {
            return nil
        }
    }

    private static func stageRaster(_ raster: inout ImportRaster, in directory: URL,
                                    progress: (Double) -> Void) throws -> Pending {
        let width = raster.width, height = raster.height
        let total = raster.outputHeight
        let tiled = raster.tiled
        guard let preview = overviewContext(width: width, height: raster.previewHeight)
        else { throw Watermarks.Failure.drawing }
        var pending = try Pending(in: directory, width: width, height: total, tiled: tiled)
        do {
            let sidecar = tiles(pending.item.url)
            if tiled { try FileManager.default.createDirectory(at: sidecar, withIntermediateDirectories: false) }
            let output = try StreamPNG(PNGFile(url: pending.draft, width: width, height: total, tiled: tiled))
            let source = !tiled && total != height
                ? try PNGFile(url: original(pending.item), width: width, height: height) : nil
            progress(0)
            for start in stride(from: 0, to: total, by: tileHeight) {
                try Task.checkCancellation()
                let end = min(total, start + tileHeight)
                try autoreleasepool {
                    let tileURL = sidecar.appendingPathComponent("\(start / tileHeight).png")
                    let tile = tiled ? try PNGFile(url: tileURL, width: width, height: end - start) : nil
                    for y in stride(from: start, to: end, by: raster.stripHeight) {
                        try autoreleasepool {
                            try raster.render(y..<min(end, y + raster.stripHeight), overview: preview,
                                              output: output, tile: tile, original: source)
                        }
                    }
                }
                if end < total { progress(Double(end) / Double(total)) }
            }
            try output.finish()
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
