import AVFoundation
import ImageIO
import ReplayKit

@available(iOS, introduced: 17, deprecated: 27)
final class SampleHandler: RPBroadcastSampleHandler {
    private var draft: Inbox.CaptureDraft?
    private var writer: AVAssetWriter?
    private var input: AVAssetWriterInput?
    private var orientation: CGImagePropertyOrientation?
    private var frameSize: CGSize?
    private var lastTime = CMTime.invalid
    private var frames = 0

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        do {
            draft = try Inbox.CaptureDraft()
        } catch {
            fail("Miracle Scroll couldn’t prepare local storage for this capture.")
        }
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, let draft, let pixels = sampleBuffer.imageBuffer,
              sampleBuffer.isValid, CMSampleBufferDataIsReady(sampleBuffer) else { return }
        let time = sampleBuffer.presentationTimeStamp
        guard time.isNumeric, !lastTime.isNumeric || time > lastTime else { return }
        let attachment = CMGetAttachment(sampleBuffer, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil)
        let rotation = (attachment as? NSNumber).flatMap { CGImagePropertyOrientation(rawValue: $0.uint32Value) }
        let width = CVPixelBufferGetWidth(pixels)
        let height = CVPixelBufferGetHeight(pixels)
        let size = CGSize(width: width, height: height)
        do {
            if writer == nil {
                try start(draft.movie, width: width, height: height, orientation: rotation ?? .up, at: time)
            }
            guard let writer, let input else { return }
            if writer.status == .failed { throw writer.error ?? CocoaError(.fileWriteUnknown) }
            guard size == frameSize, rotation == nil || rotation == orientation, input.isReadyForMoreMediaData else { return }
            guard input.append(sampleBuffer) else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
            lastTime = time
            frames += 1
        } catch {
            fail("Miracle Scroll couldn’t save this recording.")
        }
    }

    override func broadcastFinished() {
        guard let draft else { return }
        self.draft = nil
        defer { draft.discard() }
        guard let writer, let input, frames > 1, writer.status == .writing else {
            writer?.cancelWriting()
            return
        }
        input.markAsFinished()
        // Keep the extension alive until its movie has closed.
        let finished = DispatchSemaphore(value: 0)
        writer.finishWriting { finished.signal() }
        guard finished.wait(timeout: .now() + 8) == .success, writer.status == .completed else { return }
        do {
            try draft.publish()
        } catch {
            NSLog("Miracle Scroll could not publish the completed broadcast.")
        }
    }

    private func start(_ movie: URL, width: Int, height: Int,
                       orientation: CGImagePropertyOrientation, at time: CMTime) throws {
        let writer = try AVAssetWriter(outputURL: movie, fileType: .mov)
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: width,
            AVVideoHeightKey: height,
        ])
        input.expectsMediaDataInRealTime = true
        switch orientation {
        case .down, .downMirrored: input.transform = CGAffineTransform(rotationAngle: .pi)
        case .left, .leftMirrored: input.transform = CGAffineTransform(rotationAngle: -.pi / 2)
        case .right, .rightMirrored: input.transform = CGAffineTransform(rotationAngle: .pi / 2)
        default: break
        }
        guard writer.canAdd(input) else { throw CocoaError(.fileWriteUnknown) }
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        writer.startSession(atSourceTime: time)
        self.writer = writer
        self.input = input
        self.orientation = orientation
        frameSize = CGSize(width: width, height: height)
    }

    private func fail(_ message: String) {
        writer?.cancelWriting()
        draft?.discard()
        draft = nil
        finishBroadcastWithError(NSError(domain: "MiracleScroll.Capture", code: 1, userInfo: [
            NSLocalizedDescriptionKey: message,
        ]))
    }
}
