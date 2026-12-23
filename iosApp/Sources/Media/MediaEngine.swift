import Foundation
import ImageIO
import ScrollCore

enum ImportIssue: LocalizedError {
    case count, height(Int64), duration
    case unreadableImage, differentSizes, overlap(Int?), unreadableVideo, motion, tooLarge

    var requiresPremium: Bool {
        switch self {
        case .count, .height, .duration: return true
        default: return false
        }
    }

    var errorDescription: String? {
        switch self {
        case .count: return "Importing more than five screenshots requires Premium."
        case .height(let limit): return "Importing screenshots taller than \(limit) pixels requires Premium."
        case .duration: return "Importing recordings longer than five seconds requires Premium."
        case .unreadableImage: return "Choose a readable, still screenshot."
        case .differentSizes: return "Choose screenshots with the same pixel dimensions."
        case .overlap(let index):
            if let index { return "Check the order and overlap of screenshots \(index) and \(index + 1)." }
            return "Choose at least two different screenshots with clear, continuous overlap."
        case .unreadableVideo: return "The recording could not be read. Choose a complete video."
        case .motion: return "The frames don’t share enough detail to join. Try trimming cuts or screen changes."
        case .tooLarge: return "This import is too large. Try fewer screenshots or a shorter recording."
        }
    }
}

enum MediaEngine {
    static func isCancelled() -> KotlinBoolean {
        KotlinBoolean(bool: Task.isCancelled)
    }

    private static func rethrowCancellation(_ error: Error) throws {
        try Task.checkCancellation()
        if error is CancellationError || (error as NSError).kotlinException is KotlinCancellationException {
            throw CancellationError()
        }
    }

    static func ordered(_ files: [URL], access: AccessPolicy, display: CGSize) async throws -> [URL] {
        let plan = try screenshots(files, manual: false, access: access, display: display) { _ in }
        return plan.pages.map { files[Int($0.sourceIndex)] }
    }

    static func stitch(_ files: [URL], manual: Bool, access: AccessPolicy, display: CGSize,
                       progress: @escaping (Double) -> Void) async throws -> CGImage {
        let plan = try screenshots(files, manual: manual, access: access, display: display, progress: progress)
        progress(0.6)
        try Task.checkCancellation()
        let output = try MediaCanvas(plan)
        let pages = plan.pages
        for (index, page) in pages.enumerated() {
            try Task.checkCancellation()
            try autoreleasepool {
                let source = try Screenshot(files[Int(page.sourceIndex)], access: access, display: display)
                try source.read { try output.draw(page, from: $0) }
            }
            progress(0.6 + 0.37 * Double(index + 1) / Double(pages.count))
        }
        let result = try output.finish()
        progress(1)
        return result
    }

    static func stageRecording(_ file: URL, access: AccessPolicy, in directory: URL = LocalLibrary.folder,
                               progress: @escaping (Double) -> Void) async throws -> LocalLibrary.Pending {
        try await renderRecording(file, access: access, progress: progress) { raw, width, height in
            try LocalLibrary.stageRecording(raw, width: width, height: height, access: access, in: directory) {
                progress(0.85 + 0.14 * $0)
            }
        }
    }

    static func renderRecording<T>(_ file: URL, access: AccessPolicy, progress: @escaping (Double) -> Void,
                                   consume: (URL, Int, Int) throws -> T) async throws -> T {
        try Task.checkCancellation()
        do {
            let video = try await MediaRecording(file, access: access)
            return try video.render(progress: progress, consume: consume)
        } catch {
            try rethrowCancellation(error)
            if let issue = error as? ImportIssue { throw issue }
            if error is CocoaError || error is POSIXError || error is Watermarks.Failure { throw error }
            if (error as NSError).kotlinException is ImportFailure { throw ImportIssue.motion }
            throw ImportIssue.unreadableVideo
        }
    }

    private static func screenshots(_ files: [URL], manual: Bool, access: AccessPolicy,
                                    display: CGSize, progress: (Double) -> Void) throws -> ImportPlan {
        try Task.checkCancellation()
        guard access.screenshotCount(count: Int32(clamping: files.count)) == nil else { throw ImportIssue.count }
        guard files.count >= 2 else { throw ImportIssue.overlap(nil) }
        // Check every original before deduplication or validating adjacent joins.
        var samples = [RecordingSample]()
        var retained = 0
        let bytesPerRow = Int(ImportPlanner.shared.columns) + 32
        for (i, url) in files.enumerated() {
            try Task.checkCancellation()
            let sample = try autoreleasepool {
                let source = try Screenshot(url, access: access, display: display)
                retained += Int(source.size.height) * bytesPerRow
                guard retained <= (48 << 20) else { throw ImportIssue.tooLarge }
                return try source.read { try $0.sample(time: Int64(i)) }
            }
            samples.append(sample)
            progress(0.45 * Double(i + 1) / Double(files.count))
        }
        guard samples.allSatisfy({ $0.width == samples[0].width && $0.height == samples[0].height }) else {
            throw ImportIssue.differentSizes
        }
        try Task.checkCancellation()
        do {
            let plan = try ImportPlanner.shared.orderedScreenshots(
                samples: samples, manualOrder: manual, isCancelled: isCancelled
            )
            try Task.checkCancellation()
            return plan
        } catch {
            try rethrowCancellation(error)
            let failure = (error as NSError).kotlinException as? ImportFailure
            throw ImportIssue.overlap(manual ? failure?.pair?.intValue : nil)
        }
    }
}

private struct Screenshot {
    let size: CGSize
    private let source: CGImageSource
    private let axes: MediaAxes
    private let width: Int
    private let height: Int

    init(_ url: URL, access: AccessPolicy, display: CGSize) throws {
        let options = [kCGImageSourceShouldCache: false] as CFDictionary
        guard url.isFileURL, let source = CGImageSourceCreateWithURL(url as CFURL, options),
              CGImageSourceGetCount(source) == 1,
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, options) as? [CFString: Any],
              let w = info[kCGImagePropertyPixelWidth] as? Int,
              let h = info[kCGImagePropertyPixelHeight] as? Int, w > 0, h > 0 else {
            throw ImportIssue.unreadableImage
        }
        let axes = try MediaAxes(exif: info[kCGImagePropertyOrientation] as? Int ?? 1)
        let size = axes.size(width: w, height: h)
        guard let dw = Int32(exactly: display.width.rounded()), let dh = Int32(exactly: display.height.rounded()),
              dw > 0, dh > 0 else { throw ImportIssue.unreadableImage }
        if access.screenshotHeight(height: Int32(clamping: Int(size.height)), displayWidth: dw, displayHeight: dh) != nil {
            throw ImportIssue.height(access.maximumHeight(displayWidth: dw, displayHeight: dh))
        }
        guard w <= 32_768, h <= 32_768, w * h <= 16_000_000 else { throw ImportIssue.tooLarge }
        self.source = source
        self.axes = axes
        self.size = size
        width = w
        height = h
    }

    func read<T>(_ body: (MediaPlane) throws -> T) throws -> T {
        let options = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let image = CGImageSourceCreateImageAtIndex(source, 0, options),
              image.width == width, image.height == height else { throw ImportIssue.unreadableImage }
        let buffer = try MediaCanvas.bitmap(width: width, height: height)
        buffer.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        guard CGImageSourceGetStatusAtIndex(source, 0) == .statusComplete,
              let data = buffer.data else { throw ImportIssue.unreadableImage }
        return try withExtendedLifetime(buffer) {
            try body(MediaPlane(data, width: width, height: height, stride: buffer.bytesPerRow,
                                axes: axes, luma: false))
        }
    }
}
