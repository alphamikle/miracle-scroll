import AVFoundation
import ScrollCore

struct MediaRecording {
    private let asset: AVURLAsset
    private let track: AVAssetTrack
    private let axes: MediaAxes
    private let duration: Int64
    private let access: AccessPolicy

    init(_ file: URL, access: AccessPolicy) async throws {
        guard file.isFileURL else { throw ImportIssue.unreadableVideo }
        let asset = AVURLAsset(url: file, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        guard let track = try await asset.loadTracks(withMediaType: .video).first else {
            throw ImportIssue.unreadableVideo
        }
        let length = try await asset.load(.duration)
        let range = try await track.load(.timeRange)
        try Self.checkDuration(length, access)
        try Self.checkDuration(range.duration, access)
        for format in try await track.load(.formatDescriptions) {
            let size = CMVideoFormatDescriptionGetDimensions(format)
            try Self.validate(width: Int(size.width), height: Int(size.height))
        }
        axes = try MediaAxes(transform: await track.load(.preferredTransform))
        duration = try Self.microseconds(range.duration)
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

    func stitch(progress: (Double) -> Void) throws -> CGImage {
        let session = RecordingImport()
        var last: Int64?
        var size: CGSize?
        try read(luma: true, size: &size) { buffer, time in
            // Preserve the tail even when the scroll ends between regular samples.
            if let last, time - last < 30_000, duration - time > 30_000 { return }
            try withPlane(buffer, luma: true) { plane in
                try session.observe(sample: plane.sample(time: time), isCancelled: MediaEngine.isCancelled)
            }
            last = time
            progress(0.58 * min(1, Double(time) / Double(duration)))
        }
        try Task.checkCancellation()
        let plan = try session.finish(isCancelled: MediaEngine.isCancelled)
        progress(0.62)
        try Task.checkCancellation()
        let output = try MediaCanvas(plan)
        var pages = [Int64: ImportPage]()
        for page in plan.pages { pages[page.timeUs] = page }

        // Decode sequentially again. Seeking to keyframes could move a patch
        // by a few rows, especially in variable frame rate screen recordings.
        try read(luma: false, size: &size) { buffer, time in
            guard let page = pages.removeValue(forKey: time) else { return }
            try withPlane(buffer, luma: false) { try output.draw(page, from: $0) }
            progress(0.62 + 0.35 * min(1, Double(time) / Double(duration)))
        }
        let image = try output.finish()
        progress(1)
        return image
    }

    private func read(luma: Bool, size: inout CGSize?,
                      visit: (CVPixelBuffer, Int64) throws -> Void) throws {
        try Task.checkCancellation()
        let reader = try AVAssetReader(asset: asset)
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
            let more = try autoreleasepool { () throws -> Bool in
                guard let sample = output.copyNextSampleBuffer() else { return false }
                let pts = sample.presentationTimeStamp
                guard pts.isNumeric else { throw ImportIssue.unreadableVideo }
                let start = first ?? pts
                first = start
                let elapsed = pts - start
                let time = try Self.microseconds(elapsed)
                let length = sample.duration
                let stop = length.isNumeric && length > .zero ? elapsed + length : elapsed
                end = max(end, try Self.microseconds(stop))
                guard access.videoDuration(microseconds: end) == nil else { throw ImportIssue.duration }
                guard time >= last else { throw ImportIssue.unreadableVideo }
                if time == last { return true }
                last = time
                guard let buffer = sample.imageBuffer, CVPixelBufferGetPixelFormatType(buffer) == format else {
                    throw ImportIssue.unreadableVideo
                }
                let width = CVPixelBufferGetWidth(buffer), height = CVPixelBufferGetHeight(buffer)
                try Self.validate(width: width, height: height)
                let decoded = CGSize(width: width, height: height)
                if let size, size != decoded { throw ImportIssue.unreadableVideo }
                size = decoded
                try visit(buffer, time)
                return true
            }
            if !more { break }
        }
        guard reader.status == .completed, last > 0, end >= duration - max(500_000, duration / 10) else {
            throw ImportIssue.unreadableVideo
        }
    }

    private func withPlane(_ buffer: CVPixelBuffer, luma: Bool, body: (MediaPlane) throws -> Void) throws {
        guard CVPixelBufferLockBaseAddress(buffer, .readOnly) == kCVReturnSuccess else {
            throw ImportIssue.unreadableVideo
        }
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let width = CVPixelBufferGetWidth(buffer), height = CVPixelBufferGetHeight(buffer)
        let base = luma ? CVPixelBufferGetBaseAddressOfPlane(buffer, 0) : CVPixelBufferGetBaseAddress(buffer)
        let stride = luma ? CVPixelBufferGetBytesPerRowOfPlane(buffer, 0) : CVPixelBufferGetBytesPerRow(buffer)
        guard let base, stride >= width * (luma ? 1 : 4) else { throw ImportIssue.unreadableVideo }
        try body(MediaPlane(base, width: width, height: height, stride: stride, axes: axes, luma: luma))
    }
}
