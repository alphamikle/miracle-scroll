import CoreGraphics
import ScrollCore
import XCTest
@testable import MiracleScroll

final class EditorTests: XCTestCase {
    @MainActor
    func testRedoAndNewEditAfterUndo() throws {
        let first = try fixture(rows: [1, 2, 3, 4])
        let second = try fixture(rows: [6, 7, 8, 9])
        let session = EditorSession(image: first)
        session.replaceImage(second)
        session.undo()
        XCTAssertTrue(session.frame.image === first)
        session.redo()
        XCTAssertTrue(session.frame.image === second)
        session.undo()
        session.reveal(.top)
        session.nudge(1)
        XCTAssertEqual(session.frame.top, 1)
        XCTAssertFalse(session.canRedo)
    }

    @MainActor
    func testCancelDuringDetectionKeepsChangesAndHistory() throws {
        let image = try fixture(rows: Array(0..<60))
        let session = EditorSession(image: image)
        session.nudge(2)
        let operation = Task<Void, Never> {}
        var closed = false
        session.cancel(operation: operation) { closed = true }
        XCTAssertTrue(operation.isCancelled)
        XCTAssertFalse(closed)
        XCTAssertEqual(session.frame.top, 2)
        XCTAssertTrue(session.canUndo)
        session.textArea = TextArea(limit: CGRect(x: 0, y: 2, width: 50, height: 58),
                                    at: CGPoint(x: 13, y: 20), suggested: nil)
        session.cancel(operation: nil) { closed = true }
        XCTAssertFalse(closed)
        XCTAssertNil(session.textArea)
        session.cancel(operation: nil) { closed = true }
        XCTAssertTrue(closed)
    }

    func testNativeRowsPreserveOrderAcrossOverlappingAndClippedCuts() throws {
        let image = try fixture(rows: Array(0..<16))
        let cuts = [
            Cutout(id: 0, top: 9, bottom: 11),
            Cutout(id: 1, top: 0, bottom: 3),
            Cutout(id: 2, top: 6, bottom: 10),
            Cutout(id: 3, top: 13, bottom: 16)
        ]
        let plan = CropPlan(top: 2, bottom: 14, cutouts: cuts, signatureHeight: 0)
        let result = try XCTUnwrap(EditorPixels.render(image, plan: plan))
        XCTAssertEqual(result.width, image.width)
        XCTAssertEqual(result.height, 5)
        XCTAssertEqual(try redRows(result), [3, 4, 5, 11, 12])
    }

    func testIdentitySingleRowAndEmptyCrop() throws {
        let image = try fixture(rows: [10, 20, 30, 40])
        var frame = EditorFrame(image: image, bottom: 4)
        XCTAssertTrue(EditorPixels.render(image, plan: frame.plan) === image)
        frame.adjust(.bottom, to: 3)
        frame.adjust(.top, to: 50)
        let result = try XCTUnwrap(EditorPixels.render(image, plan: frame.plan))
        XCTAssertEqual(try redRows(result), [30])
        frame.cuts = [Cutout(id: 0, top: 1, bottom: 4)]
        XCTAssertEqual(frame.plan.keptHeight, 0)
        XCTAssertNil(EditorPixels.render(image, plan: frame.plan))
    }

    func testSnapScanAcrossFullStripAndPartialTail() throws {
        var rows = [UInt8](repeating: 0, count: 285)
        for i in 256..<270 { rows[i] = 255 }
        let index = try XCTUnwrap(EditorPixels.scan(fixture(rows: rows, width: 259)))
        XCTAssertEqual(index.nearest(row: 255, radius: 2, first: 0, last: 285)?.int32Value, 256)
        XCTAssertEqual(index.nearest(row: 272, radius: 2, first: 0, last: 285)?.int32Value, 270)
        XCTAssertNil(index.nearest(row: 12, radius: 4, first: 0, last: 285))
    }

    func testSnappingResistsJitterButReleasesAtLimitsAndAllowsFineMotion() throws {
        let rows = [UInt8](repeating: 0, count: 20) + [UInt8](repeating: 255, count: 20)
        let index = try XCTUnwrap(EditorPixels.scan(fixture(rows: rows)))
        var drag = EditorDrag(grip: .top, initial: 0, scale: 1)
        XCTAssertEqual(drag.resolve(translation: 17, range: 0...39, snaps: index), 20)
        XCTAssertEqual(drag.resolve(translation: 29, range: 0...39, snaps: index), 20)
        XCTAssertEqual(drag.resolve(translation: 31, range: 0...39, snaps: index), 31)
        XCTAssertNil(drag.lock)
        XCTAssertEqual(drag.resolve(translation: 22, range: 0...22, snaps: index), 22)
        var fine = EditorDrag(grip: .bottom, initial: 20, scale: 2)
        XCTAssertEqual(fine.resolve(translation: 2, range: 1...40, snaps: index), 21)
        XCTAssertEqual(fine.resolve(translation: 18, range: 1...40, snaps: nil), 29)
    }

    @MainActor
    func testCutoutLimitPlacementRemovalAndReuse() throws {
        let editor = EditorSession(image: try fixture(rows: [UInt8](repeating: 0, count: 2000)))
        editor.visibleRows = 700..<1200
        for _ in 0..<6 { editor.addCut() }
        XCTAssertFalse(editor.canAdd)
        XCTAssertEqual(editor.frame.cuts.map(\.id), [0, 1, 2, 3, 4])
        XCTAssertTrue(editor.frame.cuts.allSatisfy { $0.top >= 700 && $0.bottom <= 1200 })
        editor.select(.cut(2))
        let removed = try XCTUnwrap(editor.frame.selected)
        editor.removeCut()
        XCTAssertEqual(editor.frame.cuts.map(\.id), [0, 1, 3, 4])
        editor.undo()
        XCTAssertEqual(editor.frame.selected, removed)
        editor.removeCut()
        editor.addCut()
        XCTAssertEqual(editor.frame.selected?.id, 2)
    }

    @MainActor
    func testMoveKeepsSizeAndUndoGroupsAnEntireDrag() throws {
        let editor = EditorSession(image: try fixture(rows: [UInt8](repeating: 0, count: 500)))
        editor.addCut()
        let original = try XCTUnwrap(editor.frame.selected)
        editor.beginDrag(.move)
        editor.drag(.move, to: 130)
        editor.drag(.move, to: 900)
        editor.endDrag(cancelled: false)
        XCTAssertEqual(editor.frame.end, 500)
        XCTAssertEqual(editor.frame.start, 500 - (original.bottom - original.top))
        editor.undo()
        XCTAssertEqual(editor.frame.selected, original)
        editor.beginDrag(.bottom)
        editor.drag(.bottom, to: 0)
        XCTAssertEqual(editor.frame.end, original.top + 1)
        editor.endDrag(cancelled: true)
        XCTAssertEqual(editor.frame.selected, original)
        editor.undo()
        XCTAssertTrue(editor.frame.cuts.isEmpty)
        XCTAssertFalse(editor.canUndo)
    }

    @MainActor
    func testTextEditsAndCropUndoInActionOrder() throws {
        let original = try fixture(rows: [1, 2, 3, 4])
        let edited = try fixture(rows: [1, 8, 9, 4])
        let editor = EditorSession(image: original)
        editor.nudge(1)
        editor.select(.text)
        editor.replaceImage(edited)
        editor.select(.crop)
        editor.reveal(.bottom)
        editor.nudge(-1)
        let output = try XCTUnwrap(EditorPixels.render(editor.frame.image, plan: editor.frame.plan))
        XCTAssertEqual(try redRows(output), [8, 9])
        editor.undo()
        XCTAssertTrue(editor.frame.image === edited)
        XCTAssertEqual(editor.frame.bottom, 4)
        editor.undo()
        XCTAssertTrue(editor.frame.image === original)
        XCTAssertEqual(editor.frame.top, 1)
        editor.undo()
        XCTAssertEqual(editor.frame.top, 0)
        XCTAssertFalse(editor.canUndo)
    }

    @MainActor
    func testOnePixelCutoutStillHasThreeDistinctHandlesAtReducedScale() throws {
        let image = try fixture(rows: [UInt8](repeating: 0, count: 800), width: 720)
        let overlay = EditorOverlay(frame: CGRect(x: 0, y: 0, width: 360, height: 400))
        overlay.imageRect = CGRect(x: 0, y: -100, width: 360, height: 400)
        overlay.document = EditorFrame(image: image, bottom: 800,
                                       cuts: [Cutout(id: 0, top: 400, bottom: 401)], tool: .cut(0))
        XCTAssertEqual(overlay.grip(at: CGPoint(x: 83, y: 100)), .top)
        XCTAssertEqual(overlay.grip(at: CGPoint(x: 180, y: 100)), .move)
        XCTAssertEqual(overlay.grip(at: CGPoint(x: 277, y: 100)), .bottom)
        XCTAssertNil(overlay.grip(at: CGPoint(x: 180, y: 200)))
        overlay.document?.tool = .text
        XCTAssertNil(overlay.grip(at: CGPoint(x: 83, y: 100)))
    }

    @MainActor
    func testOffscreenPlacementAndResetUndoUseNativeRows() throws {
        let editor = EditorSession(image: try fixture(rows: [UInt8](repeating: 0, count: 1000)))
        editor.beginDrag(.top)
        editor.drag(.top, to: 600)
        editor.endDrag(cancelled: false)
        editor.visibleRows = 0..<150
        editor.addCut()
        let cut = try XCTUnwrap(editor.frame.selected)
        XCTAssertGreaterThanOrEqual(cut.top, 600)
        XCTAssertLessThanOrEqual(cut.bottom, 750)
        editor.resetCrop()
        XCTAssertEqual(editor.frame.plan.keptHeight, 1000)
        editor.undo()
        XCTAssertEqual(editor.frame.top, 600)
        XCTAssertEqual(editor.frame.selected, cut)
        XCTAssertEqual(editor.frame.plan.keptHeight, 400 - (cut.bottom - cut.top))
    }

    func testManualTextAreaStaysInsideOneKeptStripDuringMoveAndResize() throws {
        let image = try fixture(rows: Array(repeating: 0, count: 800), width: 640)
        let frame = EditorFrame(image: image, top: 120, bottom: 700,
                                cuts: [Cutout(id: 0, top: 360, bottom: 420),
                                       Cutout(id: 1, top: 410, bottom: 470)], tool: .text)
        for y in [119, 360, 440, 700] {
            XCTAssertNil(frame.textLimit(at: CGPoint(x: 120, y: y)))
        }
        let point = CGPoint(x: 2.5, y: 470.5)
        let limit = try XCTUnwrap(frame.textLimit(at: point))
        XCTAssertEqual(limit, CGRect(x: 0, y: 470, width: 640, height: 230))
        var area = TextArea(limit: limit, at: point, suggested: nil)
        XCTAssertTrue(area.rect.contains(point))
        XCTAssertTrue(limit.contains(area.rect))
        area.rect = area.adjusted(.move, translation: CGPoint(x: 29, y: 15), scale: 2)
        XCTAssertEqual(area.rect.origin, CGPoint(x: 15, y: 478))
        area.rect = area.adjusted(.move, translation: CGPoint(x: 4000, y: 4000), scale: 2)
        XCTAssertEqual(area.rect.size, area.original.size)
        XCTAssertEqual(area.rect.maxX, 640)
        XCTAssertEqual(area.rect.maxY, 700)
        area.rect = area.adjusted(.corner(right: false, bottom: false),
                                  translation: CGPoint(x: -4000, y: -4000), scale: 2)
        XCTAssertEqual(area.rect, limit)
        let collapsed = area.adjusted(.corner(right: true, bottom: true),
                                      translation: CGPoint(x: -4000, y: -4000), scale: 2)
        XCTAssertEqual(collapsed.origin, limit.origin)
        XCTAssertGreaterThan(collapsed.width, 0)
        XCTAssertGreaterThan(collapsed.height, 0)
    }

    @MainActor
    func testTextAreaCornersAndMoveUseZoomedImageCoordinates() throws {
        let image = try fixture(rows: Array(repeating: 0, count: 400), width: 400)
        let overlay = EditorOverlay(frame: CGRect(x: 0, y: 0, width: 360, height: 480))
        overlay.document = EditorFrame(image: image, bottom: 400, tool: .text)
        overlay.imageRect = CGRect(x: -100, y: -300, width: 800, height: 800)
        overlay.selection = CGRect(x: 80, y: 210, width: 120, height: 36)
        XCTAssertEqual(overlay.textGrip(at: CGPoint(x: 60, y: 120)), .corner(right: false, bottom: false))
        XCTAssertEqual(overlay.textGrip(at: CGPoint(x: 302, y: 193)), .corner(right: true, bottom: true))
        XCTAssertEqual(overlay.textGrip(at: CGPoint(x: 180, y: 156)), .move)
        XCTAssertNil(overlay.textGrip(at: CGPoint(x: 180, y: 230)))
        overlay.selection = nil
        XCTAssertNil(overlay.textGrip(at: CGPoint(x: 180, y: 156)))
    }

    @MainActor
    func testTextProposalAndCancellationPreserveRedo() throws {
        let original = try fixture(rows: Array(repeating: 0, count: 300), width: 640)
        let edited = try fixture(rows: Array(repeating: 1, count: 300), width: 640)
        let session = EditorSession(image: original)
        session.select(.text)
        session.replaceImage(edited)
        session.undo()
        let point = CGPoint(x: 60, y: 50)
        let limit = try XCTUnwrap(session.frame.textLimit(at: point))
        let line = CGRect(x: 10, y: 40, width: 110, height: 30)
        let area = TextArea(limit: limit, at: point, suggested: line)
        XCTAssertTrue(area.rect.contains(line))
        session.textArea = area
        session.navigate(.textArea)
        session.textArea?.rect = area.adjusted(.move, translation: CGPoint(x: 40, y: 20), scale: 1)
        session.textArea = nil
        XCTAssertFalse(session.canUndo)
        XCTAssertTrue(session.canRedo)
        session.redo()
        XCTAssertTrue(session.frame.image === edited)
    }

    private func fixture(rows: [UInt8], width: Int = 4) throws -> CGImage {
        let context = try bitmap(width: width, height: rows.count)
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        for (row, value) in rows.enumerated() {
            for x in 0..<width {
                let index = (row * width + x) * 4
                bytes[index] = value
                bytes[index + 1] = 0
                bytes[index + 2] = 0
                bytes[index + 3] = 255
            }
        }
        return try XCTUnwrap(context.makeImage())
    }

    private func redRows(_ image: CGImage) throws -> [UInt8] {
        let context = try bitmap(width: image.width, height: image.height)
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        return (0..<image.height).map { bytes[$0 * image.width * 4] }
    }

    private func bitmap(width: Int, height: Int) throws -> CGContext {
        try XCTUnwrap(CGContext(data: nil, width: width, height: height,
                                bitsPerComponent: 8, bytesPerRow: width * 4,
                                space: CGColorSpaceCreateDeviceRGB(),
                                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    }
}
