import CoreMedia
import Darwin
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

    // Only staged local imports are reused. The review can delete duplicates immediately.
    // Keep the planner's original source indices intact for patches and crossfades.
    struct PreparedScreenshots {
        let files: [URL]
        fileprivate let plan: ImportPlan
        fileprivate let originalCount: Int
        fileprivate let height: Int
        fileprivate let versions: [ScreenshotVersion?]
        fileprivate var pixels: ScreenshotPixels?

        mutating func discardPixels() {
            pixels = nil
        }

        fileprivate func matches(_ urls: [URL], access: AccessPolicy, display: CGSize) throws -> Bool {
            guard files == urls else { return false }
            // All originals had the same oriented size. Count them before deduplication.
            try MediaEngine.validateCount(originalCount, access: access)
            for (url, version) in zip(files, versions) {
                try Task.checkCancellation()
                guard let version, ScreenshotVersion(url) == version else { return false }
            }
            try Screenshot.validateHeight(height, access: access, display: display)
            return true
        }
    }

    static func prepareScreenshots(_ files: [URL], access: AccessPolicy, display: CGSize) async throws -> PreparedScreenshots {
        try screenshots(files, manual: false, access: access, display: display, cachePixels: true) { _ in }
    }

    static func ordered(_ files: [URL], access: AccessPolicy, display: CGSize) async throws -> [URL] {
        try screenshots(files, manual: false, access: access, display: display, cachePixels: false) { _ in }.files
    }

    static func stitch(_ files: [URL], manual: Bool, access: AccessPolicy, display: CGSize,
                       prepared: PreparedScreenshots? = nil,
                       progress: @escaping (Double) -> Void) async throws -> CGImage {
        try Task.checkCancellation()
        let batch: PreparedScreenshots
        if !manual, let prepared, try prepared.matches(files, access: access, display: display) {
            batch = prepared
        } else {
            batch = try screenshots(files, manual: manual, access: access, display: display,
                                    cachePixels: false, progress: progress)
        }
        progress(0.6)
        try Task.checkCancellation()
        let output = try MediaCanvas(batch.plan)
        let pages = batch.plan.pages
        for (index, page) in pages.enumerated() {
            try Task.checkCancellation()
            try autoreleasepool {
                let url = batch.files[index]
                let version = batch.versions[index]
                guard version == ScreenshotVersion(url) else { throw ImportIssue.unreadableImage }
                let source = try Screenshot(url, access: access, display: display)
                try source.read(cached: batch.pixels, index: Int(page.sourceIndex)) { plane, _ in
                    try output.draw(page, from: plane)
                }
                guard version == ScreenshotVersion(url) else { throw ImportIssue.unreadableImage }
            }
            progress(0.6 + 0.37 * Double(index + 1) / Double(pages.count))
        }
        let result = try output.finish()
        progress(1)
        return result
    }

    static func stageRecording(_ file: URL, access: AccessPolicy, in directory: URL = LocalLibrary.folder,
                               timeRange: CMTimeRange? = nil,
                               progress: @escaping (Double) -> Void) async throws -> LocalLibrary.Pending {
        try await renderRecording(file, access: access, timeRange: timeRange, progress: progress) { raw, width, height in
            try LocalLibrary.stageRecording(raw, width: width, height: height, access: access, in: directory) {
                progress(0.85 + 0.14 * $0)
            }
        }
    }

    static func renderRecording<T>(_ file: URL, access: AccessPolicy, timeRange: CMTimeRange? = nil,
                                   progress: @escaping (Double) -> Void,
                                   consume: (URL, Int, Int) throws -> T) async throws -> T {
        try Task.checkCancellation()
        do {
            let video = try await MediaRecording(file, access: access, timeRange: timeRange)
            return try video.render(progress: progress, consume: consume)
        } catch {
            try rethrowCancellation(error)
            if let issue = error as? ImportIssue { throw issue }
            if error is CocoaError || error is POSIXError || error is Watermarks.Failure { throw error }
            if (error as NSError).kotlinException is ImportFailure { throw ImportIssue.motion }
            throw ImportIssue.unreadableVideo
        }
    }

    private static func validateCount(_ count: Int, access: AccessPolicy) throws {
        guard access.screenshotCount(count: Int32(clamping: count)) == nil else { throw ImportIssue.count }
        guard count >= 2 else { throw ImportIssue.overlap(nil) }
    }

    private static func screenshots(_ files: [URL], manual: Bool, access: AccessPolicy,
                                    display: CGSize, cachePixels: Bool,
                                    progress: (Double) -> Void) throws -> PreparedScreenshots {
        try Task.checkCancellation()
        try validateCount(files.count, access: access)
        var versions = [ScreenshotVersion?]()
        var pixels = cachePixels ? ScreenshotPixels() : nil
        // Check every original before deduplication or validating adjacent joins.
        var samples = [RecordingSample]()
        var retained = 0
        let bytesPerRow = Int(ImportPlanner.shared.columns) + 32
        for (i, url) in files.enumerated() {
            try Task.checkCancellation()
            let sample = try autoreleasepool {
                let version = ScreenshotVersion(url)
                let source = try Screenshot(url, access: access, display: display)
                retained += Int(source.size.height) * bytesPerRow
                guard retained <= (48 << 20) else { throw ImportIssue.tooLarge }
                return try source.read { plane, bytes in
                    let sample = try plane.sample(time: Int64(i))
                    guard version == ScreenshotVersion(url) else { throw ImportIssue.unreadableImage }
                    versions.append(version)
                    if version != nil { pixels?.store(bytes, at: i) }
                    return sample
                }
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
            let indices = plan.pages.map { Int($0.sourceIndex) }
            return PreparedScreenshots(files: indices.map { files[$0] }, plan: plan, originalCount: files.count,
                                       height: Int(samples[0].height), versions: indices.map { versions[$0] },
                                       pixels: pixels)
        } catch {
            try rethrowCancellation(error)
            let failure = (error as NSError).kotlinException as? ImportFailure
            throw ImportIssue.overlap(manual ? failure?.pair?.intValue : nil)
        }
    }
}

// Read fresh metadata, including inode changes on atomic replacement and changes
// to the file itself even if the original modification date was restored.
private struct ScreenshotVersion: Equatable {
    let device: dev_t
    let inode: ino_t
    let size: off_t
    let modified, changed: timespec

    init?(_ url: URL) {
        var info = stat()
        guard url.isFileURL, url.withUnsafeFileSystemRepresentation({ path in
            guard let path else { return false }
            return lstat(path, &info) == 0
        }), (info.st_mode & mode_t(S_IFMT)) == mode_t(S_IFREG) else { return nil }
        device = info.st_dev
        inode = info.st_ino
        size = info.st_size
        modified = info.st_mtimespec
        changed = info.st_ctimespec
    }

    static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.device == rhs.device && lhs.inode == rhs.inode && lhs.size == rhs.size &&
        lhs.modified.tv_sec == rhs.modified.tv_sec && lhs.modified.tv_nsec == rhs.modified.tv_nsec &&
        lhs.changed.tv_sec == rhs.changed.tv_sec && lhs.changed.tv_nsec == rhs.changed.tv_nsec
    }
}

// One anonymous scratch file, never a collection of resident bitmaps. All accepted
// sources have the same pixel count, including those with swapped EXIF axes.
private struct ScreenshotPixels {
    private let file: FileHandle
    private let limit: Int
    private var stored = 0
    private var pageBytes = 0

    init?() {
        let folder = URL.temporaryDirectory
        guard let free = try? folder.resourceValues(forKeys: [.volumeAvailableCapacityKey]).volumeAvailableCapacity,
              free > (256 << 20) else { return nil }
        limit = min(192 << 20, free - (256 << 20))
        let path = folder.appendingPathComponent(UUID().uuidString).path
        let fd = Darwin.open(path, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, mode_t(S_IRUSR | S_IWUSR))
        guard fd >= 0 else { return nil }
        file = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        guard unlink(path) == 0 else { return nil }
    }

    mutating func store(_ bytes: UnsafeRawBufferPointer, at index: Int) {
        if index == 0 { pageBytes = bytes.count }
        guard index == stored, bytes.count == pageBytes, (index + 1) * pageBytes <= limit,
              let base = bytes.baseAddress,
              pwrite(file.fileDescriptor, base, pageBytes, off_t(index * pageBytes)) == pageBytes
        else { return }
        stored += 1
    }

    func load(_ bytes: UnsafeMutableRawBufferPointer, at index: Int) -> Bool {
        guard index < stored, bytes.count == pageBytes, let base = bytes.baseAddress else { return false }
        if pread(file.fileDescriptor, base, pageBytes, off_t(index * pageBytes)) == pageBytes { return true }
        // A short read must not leave pixels behind transparent areas in the fallback draw.
        memset(base, 0, pageBytes)
        return false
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
        try Self.validateHeight(Int(size.height), access: access, display: display)
        guard w <= 32_768, h <= 32_768, w * h <= 16_000_000 else { throw ImportIssue.tooLarge }
        self.source = source
        self.axes = axes
        self.size = size
        width = w
        height = h
    }

    static func validateHeight(_ height: Int, access: AccessPolicy, display: CGSize) throws {
        guard let dw = Int32(exactly: display.width.rounded()), let dh = Int32(exactly: display.height.rounded()),
              dw > 0, dh > 0 else { throw ImportIssue.unreadableImage }
        if access.screenshotHeight(height: Int32(clamping: height), displayWidth: dw, displayHeight: dh) != nil {
            throw ImportIssue.height(access.maximumHeight(displayWidth: dw, displayHeight: dh))
        }
    }

    func read<T>(cached: ScreenshotPixels? = nil, index: Int = 0,
                 _ body: (MediaPlane, UnsafeRawBufferPointer) throws -> T) throws -> T {
        let buffer = try MediaCanvas.bitmap(width: width, height: height)
        guard let data = buffer.data else { throw ImportIssue.unreadableImage }
        let bytes = UnsafeMutableRawBufferPointer(start: data, count: buffer.bytesPerRow * height)
        if cached?.load(bytes, at: index) != true {
            let options = [kCGImageSourceShouldCache: false] as CFDictionary
            guard let image = CGImageSourceCreateImageAtIndex(source, 0, options),
                  image.width == width, image.height == height else { throw ImportIssue.unreadableImage }
            buffer.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
            guard CGImageSourceGetStatusAtIndex(source, 0) == .statusComplete else { throw ImportIssue.unreadableImage }
        }
        return try withExtendedLifetime(buffer) {
            try body(MediaPlane(data, width: width, height: height, stride: buffer.bytesPerRow,
                                axes: axes, luma: false), UnsafeRawBufferPointer(bytes))
        }
    }
}
