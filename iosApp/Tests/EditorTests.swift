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
