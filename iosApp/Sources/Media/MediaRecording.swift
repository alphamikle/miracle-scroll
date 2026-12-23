import AVFoundation
import ScrollCore

struct MediaRecording {
    private let asset: AVURLAsset
    private let track: AVAssetTrack
    private let axes: MediaAxes
    private let duration: Int64
    private let access: AccessPolicy
    private let timeRange: CMTimeRange?

    init(_ file: URL, access: AccessPolicy, timeRange: CMTimeRange? = nil) async throws {
        guard file.isFileURL else { throw ImportIssue.unreadableVideo }
        let asset = AVURLAsset(url: file, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        guard let track = try await asset.loadTracks(withMediaType: .video).first else {
            throw ImportIssue.unreadableVideo
        }
        let length = try await asset.load(.duration)
        let range = try await track.load(.timeRange)
        if let timeRange {
            let selected = timeRange.intersection(range)
            try Self.checkDuration(selected.duration, access)
            self.timeRange = selected
            duration = try Self.microseconds(selected.duration)
        } else {
            try Self.checkDuration(length, access)
            try Self.checkDuration(range.duration, access)
            self.timeRange = nil
            duration = try Self.microseconds(range.duration)
        }
        for format in try await track.load(.formatDescriptions) {
            let size = CMVideoFormatDescriptionGetDimensions(format)
            try Self.validate(width: Int(size.width), height: Int(size.height))
        }
        axes = try MediaAxes(transform: await track.load(.preferredTransform))
        self.asset = asset
        self.track = track
        self.access = access
    }

    private static func validate(width: Int, height: Int) throws {
        guard width >= 96, height >= 96 else { throw ImportIssue.unreadableVideo }
        guard width <= 8192, height <= 8192, width * height <= 10_000_000 else { throw ImportIssue.tooLarge }
    }

    private static func microseconds(_ time: CMTime) throws -> Int64 {
        let converted = time.convertScale(1_000_000, method: .roundAwayFromZero)
        guard converted.isNumeric, converted.value >= 0 else { throw ImportIssue.unreadableVideo }
        return converted.value
    }

    private static func checkDuration(_ time: CMTime, _ access: AccessPolicy) throws {
        let length = try microseconds(time)
        guard length > 0 else { throw ImportIssue.unreadableVideo }
        if access.videoDuration(microseconds: length) != nil { throw ImportIssue.duration }
    }

    /// Both passes decode in presentation order. The journal and raster live
    /// for exactly one import and never hold the complete movie in memory.
    func render<T>(progress: (Double) -> Void, consume: (URL, Int, Int) throws -> T) throws -> T {
        let folder = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: folder) }
        let journal = try WindowJournal(folder.appendingPathComponent("windows"))
        let stream = RecordingStream()
        var size: CGSize?
        var reported = -1.0
        func report(_ value: Double) {
            guard value >= reported + 0.002 else { return }
            reported = value
            progress(value)
        }
        do {
            var sampler = MediaPlane.Sampler()
            try read(luma: true, size: &size) { buffer, time in
                let sample = try withPlane(buffer, luma: true) { try sampler.sample($0, time: time) }
                try journal.append(stream.observe(sample: sample, isCancelled: MediaEngine.isCancelled))
                report(0.58 * min(1, Double(time) / Double(duration)))
                return .next
            }
        }
        try autoreleasepool { try journal.append(stream.finish(isCancelled: MediaEngine.isCancelled)) }
        let width = Int(stream.width), height = Int(stream.height)
        let bytes = width * height * 4
        guard height > 0 else { throw ImportIssue.motion }
        if let free = try folder.resourceValues(forKeys: [.volumeAvailableCapacityKey]).volumeAvailableCapacity,
           free < bytes + (8 << 20) { throw CocoaError(.fileWriteOutOfSpace) }
        progress(0.62)
        try Task.checkCancellation()
        let raw = folder.appendingPathComponent("rows")
        try Data().write(to: raw)
        let raster = try RecordingRows(raw, stream: stream)
        try journal.rewind()
        var current = try journal.next()
        try read(luma: false, size: &size) { buffer, time in
            // A shared endpoint can be the last requested frame of a window
            // and the first requested frame of its successor. Decode it once.
            while let page = current?.pages.removeValue(forKey: time) {
                try autoreleasepool {
                    guard let part = current else { throw ImportIssue.motion }
                    try withPlane(buffer, luma: false) { try raster.draw(page, from: $0, in: part.window) }
                    if part.pages.isEmpty {
                        try raster.blend(part.window)
                        current = nil
                    }
                }
                if current != nil { break }
                current = try journal.next()
            }
            if current == nil {
                report(0.85)
                return .replayed
            }
            report(0.62 + 0.23 * min(1, Double(time) / Double(duration)))
            return .next
        }
        guard current == nil else { throw ImportIssue.motion }
        try raster.close()
        try Task.checkCancellation()
        let result = try consume(raw, width, height)
        progress(1)
        return result
    }

    private enum ReadAction { case next, replayed }

    private func read(luma: Bool, size: inout CGSize?,
                      visit: (CVPixelBuffer, Int64) throws -> ReadAction) throws {
        try Task.checkCancellation()
        let reader = try AVAssetReader(asset: asset)
        if let timeRange { reader.timeRange = timeRange }
        let format = luma ? kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange : kCVPixelFormatType_32BGRA
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: format
        ])
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { throw ImportIssue.unreadableVideo }
        reader.add(output)
        guard reader.startReading() else { throw ImportIssue.unreadableVideo }
        defer { if reader.status == .reading { reader.cancelReading() } }

        var first: CMTime?
        var last: Int64 = -1
        var end: Int64 = 0
        while true {
            try Task.checkCancellation()
            let action = try autoreleasepool { () throws -> ReadAction? in
                guard let sample = output.copyNextSampleBuffer() else { return nil }
                let pts = sample.presentationTimeStamp
                guard pts.isNumeric else { throw ImportIssue.unreadableVideo }
                if let timeRange, !timeRange.containsTime(pts) { return .next }
                let start = first ?? pts
                first = start
                let elapsed = pts - start
                let time = try Self.microseconds(elapsed)
                let length = sample.duration
                let stop = length.isNumeric && length > .zero ? try Self.microseconds(elapsed + length) : time
                end = max(end, timeRange == nil ? stop : min(stop, duration))
                guard access.videoDuration(microseconds: end) == nil else { throw ImportIssue.duration }
                guard time >= last else { throw ImportIssue.unreadableVideo }
                if time == last { return .next }
                last = time
                guard let buffer = sample.imageBuffer, CVPixelBufferGetPixelFormatType(buffer) == format else {
                    throw ImportIssue.unreadableVideo
                }
                let width = CVPixelBufferGetWidth(buffer), height = CVPixelBufferGetHeight(buffer)
                try Self.validate(width: width, height: height)
                let decoded = CGSize(width: width, height: height)
                if let size, size != decoded { throw ImportIssue.unreadableVideo }
                size = decoded
                return try visit(buffer, time)
            }
            guard let action else { break }
            // Only the color replay can finish early. Analysis already checked
            // the full timeline, including any unused hold or return journey.
            if !luma, action == .replayed {
                try Task.checkCancellation()
                guard reader.status == .reading || reader.status == .completed else {
                    throw ImportIssue.unreadableVideo
                }
                return
            }
        }
        guard reader.status == .completed, last > 0, end >= duration - 500_000 else {
            throw ImportIssue.unreadableVideo
        }
    }

    private func withPlane<T>(_ buffer: CVPixelBuffer, luma: Bool, body: (MediaPlane) throws -> T) throws -> T {
        guard CVPixelBufferLockBaseAddress(buffer, .readOnly) == kCVReturnSuccess else {
            throw ImportIssue.unreadableVideo
        }
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let width = CVPixelBufferGetWidth(buffer), height = CVPixelBufferGetHeight(buffer)
        let base = luma ? CVPixelBufferGetBaseAddressOfPlane(buffer, 0) : CVPixelBufferGetBaseAddress(buffer)
        let stride = luma ? CVPixelBufferGetBytesPerRowOfPlane(buffer, 0) : CVPixelBufferGetBytesPerRow(buffer)
        guard let base, stride >= width * (luma ? 1 : 4) else { throw ImportIssue.unreadableVideo }
        return try body(MediaPlane(base, width: width, height: height, stride: stride, axes: axes, luma: luma))
    }
}

private final class WindowJournal {
    final class Part {
        let window: RecordingWindow
        var pages = [Int64: ImportPage]()

        init(_ window: RecordingWindow) {
            self.window = window
            for page in window.plan.pages { pages[page.timeUs] = page }
        }
    }

    private let file: FileHandle
    private var remaining = 0

    init(_ url: URL) throws {
        try Data().write(to: url)
        file = try FileHandle(forUpdating: url)
    }

    func append(_ window: RecordingWindow?) throws {
        guard let window else { return }
        let data = SampleBytes.shared.data(bytes: window.encode())
        var length = UInt32(data.count).littleEndian
        try withUnsafeBytes(of: &length) { try file.write(contentsOf: $0) }
        try file.write(contentsOf: data)
        remaining += 1
    }

    func rewind() throws { try file.seek(toOffset: 0) }

    func next() throws -> Part? {
        guard remaining > 0 else { return nil }
        guard let header = try file.read(upToCount: 4), header.count == 4 else { throw ImportIssue.motion }
        let length = header.withUnsafeBytes { Int(UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self))) }
        guard (1...16 << 20).contains(length),
              let data = try file.read(upToCount: length), data.count == length else { throw ImportIssue.motion }
        remaining -= 1
        return try Part(WindowCodec.shared.decode(bytes: SampleBytes.shared.doCopy(data: data)))
    }
}

/// The document can grow in either direction. Write the selected pixels
/// straight to their final file offsets. The second halves of crossfades use
/// a separate, reusable scratch file so decode order never affects a blend.
private final class RecordingRows {
    private let file, alternate: FileHandle
    private let top: Int64
    private let width, height, stride: Int
    private let buffer: UnsafeMutableRawPointer
    private let stripRows = 64

    init(_ url: URL, stream: RecordingStream) throws {
        let scratch = url.appendingPathExtension("blend")
        try Data().write(to: scratch)
        alternate = try FileHandle(forUpdating: scratch)
        try FileManager.default.removeItem(at: scratch)
        file = try FileHandle(forUpdating: url)
        width = Int(stream.width)
        height = Int(stream.height)
        top = stream.top
        stride = width * 4
        buffer = .allocate(byteCount: stride * stripRows, alignment: 64)
    }

    deinit { buffer.deallocate() }

    func close() throws {
        guard try file.seekToEnd() == UInt64(height * stride) else { throw ImportIssue.motion }
        try file.close()
        try alternate.close()
    }

    private func transfer(_ handle: FileHandle, _ offset: Int, _ data: UnsafeMutableRawPointer,
                          _ count: Int, read: Bool = false) throws {
        var at = 0
        while at < count {
            let result = read
                ? pread(handle.fileDescriptor, data + at, count - at, off_t(offset + at))
                : pwrite(handle.fileDescriptor, data + at, count - at, off_t(offset + at))
            if result < 0 && errno == EINTR { continue }
            if result < 0 { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
            guard result > 0 else { throw ImportIssue.motion }
            at += result
        }
    }

    func draw(_ page: ImportPage, from plane: MediaPlane, in window: RecordingWindow) throws {
        let base = Int(window.origin - top)
        let live = Int(window.start)..<Int(window.end)
        guard plane.width == width, Int(window.plan.width) == width,
              base + live.lowerBound >= 0, base + live.upperBound <= height else { throw ImportIssue.motion }
        func copy(_ range: Range<Int>, x: Int, count: Int, alternateHalf: Bool) throws {
            let rows = range.clamped(to: live)
            let destination = alternateHalf ? alternate : file
            let origin = alternateHalf ? 0 : base
            for y in Swift.stride(from: rows.lowerBound, to: rows.upperBound, by: stripRows) {
                let n = min(stripRows, rows.upperBound - y)
                try plane.copy(x: x, y: y - Int(page.position), count: count, rows: n,
                               into: buffer, stride: count * 4)
                let offset = (origin + y) * stride + x * 4
                if count == width {
                    try transfer(destination, offset, buffer, n * stride)
                } else {
                    for row in 0..<n {
                        try transfer(destination, offset + row * stride, buffer + row * count * 4, count * 4)
                    }
                }
            }
        }
        // The planner emits grid-sized patches. Merge adjacent full rows from
        // the same frame before copying them in bounded strips.
        var pending: Range<Int>?
        for patch in page.patches {
            try Task.checkCancellation()
            let y = Int(patch.destinationY)
            let end = y + Int(patch.height)
            let full = patch.x == 0 && Int(patch.width) == width
            if full, let prior = pending, prior.upperBound == y {
                pending = prior.lowerBound..<end
                continue
            }
            if let pending { try copy(pending, x: 0, count: width, alternateHalf: false) }
            if full {
                pending = y..<end
            } else {
                pending = nil
                try copy(y..<end, x: Int(patch.x), count: Int(patch.width), alternateHalf: false)
            }
        }
        if let pending { try copy(pending, x: 0, count: width, alternateHalf: false) }
        for fade in window.plan.fades {
            let start = Int(fade.startY), end = Int(fade.endY), middle = (start + end) / 2
            if page.sourceIndex == fade.afterSourceIndex {
                try copy(start..<middle, x: 0, count: width, alternateHalf: true)
            } else if page.sourceIndex == fade.beforeSourceIndex {
                try copy(middle..<end, x: 0, count: width, alternateHalf: true)
            }
        }
    }

    func blend(_ window: RecordingWindow) throws {
        let live = Int(window.start)..<Int(window.end)
        let base = Int(window.origin - top)
        // Partition the existing strip into two inputs and one scratch row.
        let batch = (stripRows - 1) / 2
        let other = buffer + batch * stride
        let scratch = other + batch * stride
        for fade in window.plan.fades {
            let range = Int(fade.startY)..<Int(fade.endY)
            let rows = range.clamped(to: live)
            for y in Swift.stride(from: rows.lowerBound, to: rows.upperBound, by: batch) {
                try Task.checkCancellation()
                let n = min(batch, rows.upperBound - y)
                let offset = (base + y) * stride
                try transfer(file, offset, buffer, n * stride, read: true)
                try transfer(alternate, y * stride, other, n * stride, read: true)
                for row in 0..<n {
                    try Task.checkCancellation()
                    MediaCanvas.blendRow(buffer + row * stride, other: other + row * stride, original: scratch,
                                         width: width, index: y + row - range.lowerBound, length: range.count)
                }
                try transfer(file, offset, buffer, n * stride)
            }
        }
    }
}
