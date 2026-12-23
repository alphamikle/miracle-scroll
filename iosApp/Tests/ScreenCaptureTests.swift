import XCTest
@testable import MiracleScroll

final class ScreenCaptureTests: XCTestCase {
    private let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)

    override func tearDownWithError() throws {
        if FileManager.default.fileExists(atPath: root.path) {
            try FileManager.default.removeItem(at: root)
        }
    }

    @MainActor
    func testSystemPickerCancellationDoesNotCreateAnInboxItem() throws {
        let capture = ScreenCaptureLifecycle(root: { self.root })
        let id = try XCTUnwrap(capture.begin())
        XCTAssertNil(capture.begin(), "A second tap must not open another picker")
        capture.cancelPicker(id)
        XCTAssertEqual(capture.phase, .idle)
        XCTAssertNil(capture.errorMessage)
        XCTAssertNil(Inbox.next(in: root))
        XCTAssertNotEqual(capture.begin(), id)
        XCTAssertNil(try capture.selectDisplay(for: id), "A callback from the old picker must be ignored")
    }

    @MainActor
    func testScreenCaptureKitMakesACompletedMovieAvailableExactlyOnce() throws {
        let capture = ScreenCaptureLifecycle(root: { self.root })
        let id = try XCTUnwrap(capture.begin())
        let movie = try XCTUnwrap(capture.selectDisplay(for: id))
        XCTAssertEqual(movie.pathExtension, "mp4")
        XCTAssertNil(try capture.selectDisplay(for: id))
        try Data([1, 2, 3]).write(to: movie)
        XCTAssertNil(Inbox.nextCapture(in: root), "An in-progress recording is never offered for import")
        capture.didStartRecording(id)
        XCTAssertTrue(capture.beginFinishing(id))
        XCTAssertFalse(capture.beginFinishing(id))
        XCTAssertNil(Inbox.nextCapture(in: root), "Only finalization can publish the movie")
        capture.complete(id)
        capture.complete(id)
        XCTAssertNil(capture.begin(), "Keep the capture sheet busy until the host opens review")

        var queue = InboxQueue()
        let folder = try XCTUnwrap(queue.claim(in: root))
        let items = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
        XCTAssertEqual(items.count, 1)
        XCTAssertTrue(Inbox.isCapture(try XCTUnwrap(items.first)))
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(items.first)), Data([1, 2, 3]))
        XCTAssertNil(queue.claim(in: root))
        queue.finish()
        XCTAssertNil(queue.claim(in: root))
        XCTAssertEqual(capture.phase, .ready)
    }

    @MainActor
    func testARecordingStoppedFromTheSystemCanFinishWithoutTheAppStopButton() throws {
        let capture = ScreenCaptureLifecycle(root: { self.root })
        let id = try XCTUnwrap(capture.begin())
        let movie = try XCTUnwrap(capture.selectDisplay(for: id))
        capture.didStartRecording(id)
        try Data([7]).write(to: movie)
        capture.complete(id)
        XCTAssertNotNil(Inbox.nextCapture(in: root))
        XCTAssertNil(capture.errorMessage)
    }

    @MainActor
    func testAnInterruptedRecordingDoesNotPublishPartialDataOrPoisonTheNextCapture() throws {
        let capture = ScreenCaptureLifecycle(root: { self.root })
        let old = try XCTUnwrap(capture.begin())
        let movie = try XCTUnwrap(capture.selectDisplay(for: old))
        try Data([5]).write(to: movie)
        capture.fail(old, message: "Capture interrupted")
        XCTAssertEqual(capture.errorMessage, "Capture interrupted")
        XCTAssertFalse(FileManager.default.fileExists(atPath: movie.path))
        XCTAssertNil(Inbox.nextCapture(in: root))

        let next = try XCTUnwrap(capture.begin())
        capture.didStartRecording(old)
        capture.complete(old)
        capture.fail(old, message: "Late error")
        XCTAssertEqual(capture.phase, .choosing(next))
        XCTAssertNil(capture.errorMessage)
    }

    @MainActor
    func testAnEmptyScreenCaptureKitOutputCannotBePublished() throws {
        let capture = ScreenCaptureLifecycle(root: { self.root })
        let id = try XCTUnwrap(capture.begin())
        let movie = try XCTUnwrap(capture.selectDisplay(for: id))
        try Data().write(to: movie)
        capture.complete(id)
        XCTAssertEqual(capture.phase, .idle)
        XCTAssertNotNil(capture.errorMessage)
        XCTAssertNil(Inbox.nextCapture(in: root))
        XCTAssertFalse(FileManager.default.fileExists(atPath: movie.path))
    }

    @MainActor
    func testMissingSharedContainerLeavesCaptureRetryable() throws {
        let capture = ScreenCaptureLifecycle(root: { nil })
        let id = try XCTUnwrap(capture.begin())
        XCTAssertThrowsError(try capture.selectDisplay(for: id))
        capture.fail(id, message: "Storage unavailable")
        XCTAssertNotNil(capture.begin())
    }

    func testReplayKitUsesTheSameInboxAndCanDiscardAnUnfinishedMovie() throws {
        let interrupted = try Inbox.CaptureDraft(in: root)
        try Data([1]).write(to: interrupted.movie)
        interrupted.discard()
        XCTAssertFalse(FileManager.default.fileExists(atPath: interrupted.movie.path))
        XCTAssertNil(Inbox.nextCapture(in: root))

        let successful = try Inbox.CaptureDraft(in: root)
        try Data([2]).write(to: successful.movie)
        try successful.publish()
        let folder = try XCTUnwrap(Inbox.nextCapture(in: root))
        let published = folder.appendingPathComponent(successful.movie.lastPathComponent)
        XCTAssertEqual(try Data(contentsOf: published), Data([2]))
        XCTAssertEqual(published.pathExtension, "mov")
    }
}
