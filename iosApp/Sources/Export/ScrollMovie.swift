import AVFoundation
import CoreGraphics
import ScrollCore

struct MovieOptions: Hashable {
    enum Ratio: String, CaseIterable {
        case phone = "This iPhone"
        case portrait = "9:16"
        case tall = "9:20"
        case feed = "4:5"
        case square = "1:1"

        func dimensions(phone: FrameSize) -> FrameSize {
            switch self {
            case .phone: return phone.portrait()
            case .portrait: return FrameSize(width: 9, height: 16)
            case .tall: return FrameSize(width: 9, height: 20)
            case .feed: return FrameSize(width: 4, height: 5)
            case .square: return FrameSize(width: 1, height: 1)
            }
        }
    }

    var ratio: Ratio = .phone
    var width: Int32 = 1080
    var secondsPerScreen: Int32 = 4

    func plan(for image: CGImage, phone: FrameSize) -> ScrollPlan {
        ScrollPlan(
            image: FrameSize(width: Int32(image.width), height: Int32(image.height)),
            frame: ratio.dimensions(phone: phone).atWidth(pixels: width),
            secondsPerScreen: secondsPerScreen
        )
    }
}

enum ScrollMovie {
    enum Failure: LocalizedError {
        case encoder, frame

        var errorDescription: String? {
            switch self {
            case .encoder: return "Couldn’t encode this video. Try a smaller frame size."
            case .frame: return "Couldn’t draw a frame. Try a smaller frame size."
            }
        }
    }

    // Both preview and encoder use a top-left origin for the source crop.
    // Keep the fractional part of the scroll offset after cropping to whole rows.
    struct Frame {
        let strip: CGImage
        let rect: CGRect

        init?(image: CGImage, plan: ScrollPlan, index: Int32) {
            let top = plan.sourceTop(index: index)
            let start = max(0, floor(top) - 1)
            let end = min(Double(image.height), ceil(top + plan.visibleSourceHeight) + 1)
            guard let crop = image.cropping(to: CGRect(x: 0, y: start, width: Double(image.width), height: end - start))
            else { return nil }
            strip = crop
            let scale = Double(plan.frame.width) / Double(image.width)
            rect = CGRect(
                x: 0, y: plan.imageTop(index: index) + start * scale,
                width: Double(plan.frame.width), height: Double(crop.height) * scale
            )
        }

        func draw(in context: CGContext) {
            context.setFillColor(gray: 0, alpha: 1)
            context.fill(CGRect(x: 0, y: 0, width: context.width, height: context.height))
            context.interpolationQuality = .medium
            context.draw(strip, in: CGRect(
                x: 0, y: CGFloat(context.height) - rect.maxY, width: rect.width, height: rect.height
            ))
        }
    }

    static func export(
        image: CGImage, plan: ScrollPlan,
        directory: URL = FileManager.default.temporaryDirectory,
        progress: @Sendable (Double) async -> Void
    ) async throws -> URL {
        try Task.checkCancellation()
        let url = directory.appendingPathComponent("Miracle Scroll \(UUID().uuidString).mp4")
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let width = Int(plan.frame.width)
        let height = Int(plan.frame.height)
        let fps = ScrollPlan.companion.FPS
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: width,
            AVVideoHeightKey: height,
            AVVideoCompressionPropertiesKey: [
                AVVideoAverageBitRateKey: max(2_000_000, width * height * 5),
                AVVideoExpectedSourceFrameRateKey: Int(fps)
            ]
        ])
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height,
            kCVPixelBufferCGImageCompatibilityKey as String: true,
            kCVPixelBufferCGBitmapContextCompatibilityKey as String: true
        ])

        do {
            guard writer.canAdd(input) else { throw Failure.encoder }
            writer.add(input)
            guard writer.startWriting() else { throw writer.error ?? Failure.encoder }
            writer.startSession(atSourceTime: .zero)
            guard let pool = adaptor.pixelBufferPool else { throw Failure.encoder }

            for index in 0..<plan.frameCount {
                try Task.checkCancellation()
                while !input.isReadyForMoreMediaData {
                    guard writer.status == .writing else { throw writer.error ?? Failure.encoder }
                    try await Task.sleep(for: .milliseconds(5))
                }
                try autoreleasepool {
                    let buffer = try render(image: image, plan: plan, index: index, pool: pool)
                    let time = CMTime(value: Int64(index), timescale: fps)
                    guard adaptor.append(buffer, withPresentationTime: time) else {
                        throw writer.error ?? Failure.encoder
                    }
                }
                if index % 6 == 0 {
                    await progress(Double(index + 1) / Double(plan.frameCount))
                }
            }

            try Task.checkCancellation()
            input.markAsFinished()
            writer.endSession(atSourceTime: CMTime(value: Int64(plan.frameCount), timescale: fps))
            await writer.finishWriting()
            guard writer.status == .completed else { throw writer.error ?? Failure.encoder }
            await progress(1)
            try Task.checkCancellation()
            return url
        } catch {
            if writer.status == .writing { writer.cancelWriting() }
            try? FileManager.default.removeItem(at: url)
            throw error
        }
    }

    private static func render(
        image: CGImage, plan: ScrollPlan, index: Int32, pool: CVPixelBufferPool
    ) throws -> CVPixelBuffer {
        var result: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &result) == kCVReturnSuccess,
              let buffer = result, CVPixelBufferLockBaseAddress(buffer, []) == kCVReturnSuccess
        else { throw Failure.frame }
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let address = CVPixelBufferGetBaseAddress(buffer),
              let context = CGContext(
                data: address, width: CVPixelBufferGetWidth(buffer), height: CVPixelBufferGetHeight(buffer),
                bitsPerComponent: 8, bytesPerRow: CVPixelBufferGetBytesPerRow(buffer),
                space: CGColorSpace(name: CGColorSpace.sRGB)!,
                bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
              ),
              let frame = Frame(image: image, plan: plan, index: index)
        else { throw Failure.frame }
        frame.draw(in: context)
        return buffer
    }
}
