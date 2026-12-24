import CoreGraphics
import CoreText
import ImageIO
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

    @MainActor
    func testObjectHistoryRestoresAStyledAnnotationAndKeepsPrivacyBatchAtomic() throws {
        let image = try fixture(rows: Array(repeating: 120, count: 240), width: 320)
        let session = EditorSession(image: image)
        let shape = CanvasObject(tool: .rounded, frame: CGRect(x: 25, y: 35, width: 60, height: 45),
                                 style: CanvasStyle(color: 0xff0022aa, fill: 0xffdd0033))
        let note = CanvasObject(tool: .text, frame: CGRect(x: 120, y: 60, width: 140, height: 90),
                                style: CanvasStyle.initial(.text))
        session.setObjects([shape, note], selection: note.id)
        var revised = note
        revised.frame = CGRect(x: 130, y: 72, width: 150, height: 100)
        revised.angle = .pi / 7
        revised.text = "First line\nSecond line"
        revised.style = CanvasStyle(color: 0xff002244, opacity: 0.65, font: .serif, size: 26,
            bold: true, italic: true, underline: true, strikethrough: true, alignment: .right,
            lineSpacing: 1.4, background: 0xffffff00, outline: 0xff440000, shadow: 0xff000000)
        session.updateObject(revised)
        session.undo()
        XCTAssertEqual(session.frame.objects, [shape, note])
        session.redo()
        XCTAssertEqual(session.frame.objects, [shape, revised])

        session.duplicateObject()
        let copy = try XCTUnwrap(session.selectedObject)
        XCTAssertNotEqual(copy.id, revised.id)
        XCTAssertEqual(copy.frame, revised.frame.offsetBy(dx: 16, dy: 16))
        XCTAssertEqual(copy.style, revised.style)
        XCTAssertEqual(copy.angle, revised.angle)
        XCTAssertEqual(copy.text, revised.text)
        session.reorderObject(false)
        XCTAssertEqual(session.frame.objects.map(\.id), [shape.id, copy.id, revised.id])
        session.deleteObject()
        XCTAssertEqual(session.frame.objects, [shape, revised])
        session.undo()
        XCTAssertEqual(session.frame.objects, [shape, copy, revised])

        let masks = [
            CanvasObject(tool: .pixelate, frame: CGRect(x: 30, y: 175, width: 70, height: 25),
                         style: CanvasStyle(intensity: 14)),
            CanvasObject(tool: .cover, frame: CGRect(x: 175, y: 176, width: 85, height: 22),
                         style: CanvasStyle.initial(.cover))
        ]
        let edited = session.frame.objects
        session.setObjects(edited + masks, selection: masks[0].id)
        XCTAssertFalse(session.canRedo)
        session.undo()
        XCTAssertEqual(session.frame.objects, edited)
        session.redo()
        XCTAssertEqual(session.frame.objects, edited + masks)
        XCTAssertTrue(session.frame.image === image)
    }

    @MainActor
    func testPrivacyRescanUpdatesTheSameMasksWithOneUndoAndKeepsExistingCovers() throws {
        let image = try fixture(rows: Array(repeating: 103, count: 240), width: 320)
        let session = EditorSession(image: image)
        let manual = CanvasObject(tool: .blur, frame: CGRect(x: 90, y: 140, width: 44, height: 31),
                                  style: CanvasStyle(intensity: 6))
        session.setObjects([manual], selection: manual.id)
        let first = CGRect(x: 2, y: 4, width: 60, height: 20)
        let second = CGRect(x: 270, y: 214, width: 48, height: 23)
        let initial = session.applyScanResults([second, first, first], options: CanvasPrivacyOptions(level: 2))
        XCTAssertEqual(initial.added, 2)
        XCTAssertEqual(initial.updated, 0)
        let original = session.frame.objects
        XCTAssertEqual(original.map(\.detected), [nil, first, second])
        XCTAssertEqual(original.dropFirst().map(\.padding), [4, 4])
        XCTAssertEqual(original.dropFirst().map { $0.style.intensity }, [24, 24])

        let changed = session.applyScanResults([first, second], options: CanvasPrivacyOptions(
            level: 2, pixelSize: 9, padding: 10))
        let pixelated = session.frame.objects
        XCTAssertEqual(changed.added, 0)
        XCTAssertEqual(changed.updated, 2)
        XCTAssertEqual(pixelated.map(\.id), original.map(\.id))
        XCTAssertEqual(pixelated.first, manual)
        XCTAssertEqual(pixelated.dropFirst().map { $0.style.intensity }, [9, 9])
        XCTAssertEqual(pixelated.dropFirst().map(\.padding), [10, 10])
        XCTAssertEqual(pixelated.dropFirst().map(\.frame), [
            CGRect(x: 0, y: 0, width: 72, height: 34),
            CGRect(x: 260, y: 204, width: 60, height: 36)
        ])

        let conversion = session.applyScanResults([second, first], options: CanvasPrivacyOptions(
            level: 2, pixelSize: 9, padding: 2, opaque: true))
        let opaque = session.frame.objects
        XCTAssertEqual(conversion.updated, 2)
        XCTAssertEqual(opaque.map(\.id), original.map(\.id))
        XCTAssertEqual(opaque.first, manual)
        XCTAssertEqual(opaque.dropFirst().map(\.tool), [.cover, .cover])
        XCTAssertEqual(opaque.dropFirst().map(\.padding), [2, 2])
        XCTAssertEqual(opaque.dropFirst().map(\.frame), [
            CGRect(x: 0, y: 2, width: 64, height: 24),
            CGRect(x: 268, y: 212, width: 52, height: 27)
        ])

        let repeatScan = session.applyScanResults([first, second, second], options: CanvasPrivacyOptions(
            level: 2, pixelSize: 6, padding: 12))
        XCTAssertEqual(repeatScan.keptCovers, 2)
        XCTAssertEqual(repeatScan.added, 0)
        XCTAssertEqual(repeatScan.updated, 0)
        XCTAssertEqual(session.frame.objects, opaque)
        session.undo()
        XCTAssertEqual(session.frame.objects, pixelated)
        session.undo()
        XCTAssertEqual(session.frame.objects, original)
        session.redo()
        XCTAssertEqual(session.frame.objects, pixelated)
        session.redo()
        XCTAssertEqual(session.frame.objects, opaque)
    }

    @MainActor
    func testPrivacyRescanRetainsManualAdjustmentsAndAddsUnseenRegionsOnlyOnce() throws {
        let image = try fixture(rows: Array(repeating: 103, count: 240), width: 320)
        let session = EditorSession(image: image)
        let movedRaw = CGRect(x: 20, y: 35, width: 76, height: 20)
        let unmatchedRaw = CGRect(x: 90, y: 115, width: 82, height: 25)
        let newRaw = CGRect(x: 12, y: 190, width: 74, height: 28)
        XCTAssertEqual(session.applyScanResults([movedRaw, unmatchedRaw], options: CanvasPrivacyOptions()).added, 2)

        var moved = try XCTUnwrap(session.selectedObject)
        moved.frame = moved.frame.offsetBy(dx: 24, dy: 6)
        moved.detected = nil
        moved.style.intensity = 17
        session.updateObject(moved)
        let manual = try XCTUnwrap(session.selectedObject)
        XCTAssertEqual(manual.manuallyAdjustedDetection, movedRaw)
        let before = session.frame.objects

        let opaque = CanvasPrivacyOptions(level: 2, pixelSize: 11, padding: 10, opaque: true)
        let rescan = session.applyScanResults([movedRaw, newRaw, newRaw], options: opaque)
        XCTAssertEqual(rescan.added, 1)
        XCTAssertEqual(rescan.updated, 0)
        let after = session.frame.objects
        XCTAssertEqual(Array(after.dropLast()), before)
        XCTAssertEqual(after.last?.detected, newRaw)
        XCTAssertEqual(after.last?.tool, .cover)
        XCTAssertEqual(after.last?.padding, 10)

        let repeatScan = session.applyScanResults([movedRaw, newRaw], options: opaque)
        XCTAssertEqual(repeatScan.added, 0)
        XCTAssertEqual(repeatScan.updated, 0)
        XCTAssertNil(repeatScan.firstID)
        XCTAssertEqual(session.frame.objects, after)
        session.undo()
        XCTAssertEqual(session.frame.objects, before)
        session.redo()
        XCTAssertEqual(session.frame.objects, after)
    }

    @MainActor
    func testPrivacyReviewFeedbackTracksUndoRedoAndDeletingTheLastMask() throws {
        let image = try fixture(rows: Array(repeating: 103, count: 240), width: 320)
        let session = EditorSession(image: image)
        let shape = CanvasObject(tool: .rectangle, frame: CGRect(x: 15, y: 15, width: 45, height: 20),
                                 style: CanvasStyle.initial(.rectangle))
        session.setObjects([shape], selection: shape.id)
        let detections = [
            CGRect(x: 20, y: 80, width: 75, height: 22),
            CGRect(x: 150, y: 155, width: 80, height: 24)
        ]
        let result = session.applyScanResults(detections, options: CanvasPrivacyOptions(level: 2))
        let scanRevision = session.revision
        let added = session.frame.objects.filter { $0.tool.isRegion }
        XCTAssertEqual(result.added, 2)

        func assertReview(_ count: Int, showsScanResult: Bool = false) throws {
            let feedback = try XCTUnwrap(session.privacyReviewMessage(result.message, scanRevision: scanRevision))
            let summary: String
            switch count {
            case 0: summary = "No privacy regions in this edit."
            case 1: summary = "1 privacy region in this edit."
            default: summary = "\(count) privacy regions in this edit."
            }
            XCTAssertTrue(feedback.hasPrefix(summary), feedback)
            XCTAssertEqual(feedback.contains(result.message), showsScanResult, feedback)
        }

        try assertReview(2, showsScanResult: true)
        session.undo()
        XCTAssertEqual(session.frame.objects, [shape])
        try assertReview(0)

        session.redo()
        XCTAssertEqual(session.frame.objects.filter { $0.tool.isRegion }, added)
        try assertReview(2)

        session.reviewObject(1, regions: true)
        let selected = try XCTUnwrap(session.selectedObject)
        session.deleteObject()
        XCTAssertFalse(session.frame.objects.contains { $0.id == selected.id })
        try assertReview(1)

        session.reviewObject(1, regions: true)
        session.deleteObject()
        XCTAssertEqual(session.frame.objects, [shape])
        try assertReview(0)

        session.undo()
        XCTAssertEqual(session.frame.objects.filter { $0.tool.isRegion }.count, 1)
        try assertReview(1)
        session.redo()
        XCTAssertEqual(session.frame.objects, [shape])
        try assertReview(0)
    }

    func testRotatedResizedInkPreservesItsLocalErasure() {
        var ink = CanvasObject(tool: .pencil, frame: CGRect(x: 0, y: 0, width: 40, height: 20),
                               style: CanvasStyle(width: 4))
        ink.frame = CGRect(x: 100, y: 200, width: 80, height: 60)
        ink.angle = .pi / 2
        ink.points = [CGPoint(x: 0, y: 10), CGPoint(x: 40, y: 10)]
        let erased = CGPoint(x: 140, y: 210)
        let retained = CGPoint(x: 140, y: 250)
        XCTAssertTrue(ink.hit(erased, tolerance: 0))
        XCTAssertTrue(ink.hit(retained, tolerance: 0))
        ink.erasures = [CanvasErasure(points: [CGPoint(x: 10, y: 6), CGPoint(x: 10, y: 14)], width: 8)]
        XCTAssertFalse(ink.hit(erased, tolerance: 0))
        XCTAssertTrue(ink.hit(retained, tolerance: 0))
        XCTAssertFalse(ink.hit(CGPoint(x: 160, y: 250), tolerance: 0))
    }

    func testBlurAndPixelationStayLocalAcrossNativeStripEdges() throws {
        let width = 160
        let height = 238
        let source = try fixture(rows: (0..<height).map { (118..<124).contains($0) ? 255 : 0 }, width: width)
        let area = CGRect(x: 0, y: 0, width: width, height: height)
        let region = CGRect(x: 30, y: 32, width: 100, height: 166)
        var frame = EditorFrame(image: source, bottom: Int32(height))
        for tool in [CanvasTool.blur, CanvasTool.pixelate] {
            let first = CanvasObject(tool: tool, frame: region, style: CanvasStyle(intensity: 4))
            var second = first
            second.style.intensity = tool == .blur ? 10 : 18
            frame.objects = [second]
            let raster = EditorRaster(frame)
            let full = try raster.tile(area, read: frame.read)
            let nativeLeft = try XCTUnwrap(source.cropping(to: CGRect(x: 29, y: 0, width: 1, height: height)))
            let renderedLeft = try XCTUnwrap(full.cropping(to: CGRect(x: 29, y: 0, width: 1, height: height)))
            XCTAssertEqual(try redRows(nativeLeft), try redRows(renderedLeft), tool.rawValue)
            let center = try XCTUnwrap(full.cropping(to: CGRect(x: 64, y: 0, width: 1, height: height)))
            let reference = try redRows(center)
            for strip in [CGRect(x: 0, y: 0, width: width, height: 120),
                          CGRect(x: 0, y: 120, width: width, height: height - 120)] {
                let piece = try raster.tile(strip, read: frame.read)
                let column = try XCTUnwrap(piece.cropping(to: CGRect(x: 64, y: 0, width: 1, height: strip.height)))
                XCTAssertEqual(try redRows(column), Array(reference[Int(strip.minY)..<Int(strip.maxY)]), tool.rawValue)
            }
            frame.objects = [first]
            let lower = try EditorRaster(frame).tile(area, read: frame.read)
            let lighter = try XCTUnwrap(lower.cropping(to: CGRect(x: 64, y: 0, width: 1, height: height)))
            XCTAssertNotEqual(try redRows(lighter), reference, tool.rawValue)
        }
    }

    func testProtectedPixelsCannotInfluenceBlurOrReappearAtTheCropJoin() throws {
        let width = 120
        let height = 96
        let coverRect = CGRect(x: 40, y: 24, width: 20, height: 40)
        let cover = CanvasObject(tool: .cover, frame: coverRect, style: CanvasStyle(color: 0x22000000, opacity: 0.12))
        let blur = CanvasObject(tool: .blur, frame: CGRect(x: 25, y: 15, width: 60, height: 62),
                                style: CanvasStyle(intensity: 8))
        let ranges = [1..<43, 49..<95]
        var variants: [[UInt8]] = []
        for secret in [CGColor(srgbRed: 1, green: 0, blue: 0, alpha: 1),
                       CGColor(srgbRed: 0, green: 0.8, blue: 1, alpha: 1)] {
            let context = try bitmap(width: width, height: height)
            context.setFillColor(gray: 1, alpha: 1)
            context.fill(CGRect(x: 0, y: 0, width: width, height: height))
            context.setFillColor(secret)
            context.fill(CGRect(x: coverRect.minX, y: CGFloat(height) - coverRect.maxY,
                                width: coverRect.width, height: coverRect.height))
            let original = try XCTUnwrap(context.makeImage())
            var frame = EditorFrame(image: original, bottom: Int32(height))
            frame.objects = [cover, blur]
            let result = try EditorRaster(frame).editedImage(frame, rows: ranges)
            XCTAssertEqual(result.height, 88)
            let bitmap = try bitmap(width: result.width, height: result.height)
            bitmap.draw(result, in: CGRect(x: 0, y: 0, width: result.width, height: result.height))
            let bytes = try XCTUnwrap(bitmap.data).assumingMemoryBound(to: UInt8.self)
            for y in [23, 41, 42, 56] {
                let protected = (y * width + 45) * 4
                XCTAssertEqual(Array(UnsafeBufferPointer(start: bytes + protected, count: 4)), [0, 0, 0, 255])
                let neighbor = (y * width + 10) * 4
                XCTAssertEqual(Array(UnsafeBufferPointer(start: bytes + neighbor, count: 4)), [255, 255, 255, 255])
            }
            variants.append(Array(UnsafeBufferPointer(start: bytes, count: result.width * result.height * 4)))
        }
        XCTAssertEqual(variants.first, variants.last)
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

final class EditorPrivacyTests: XCTestCase {
    func testVisionLevelsAreCumulativeAndKeepOrdinaryTextVisible() async throws {
        let fixture = PrivacyFixture(height: 360, lines: [
            .init(text: "Password: !RiverPebble47!", baseline: 96, level: 1),
            .init(text: "Email: robin+notes@example.com", baseline: 176, level: 2),
            .init(text: "Welcome to the notes page", baseline: 256, level: 3)
        ])
        for level in 1...3 {
            let (masks, _) = try await scan(fixture, level: level)
            for line in fixture.lines {
                let hits = masks.filter { $0.intersects(fixture.ink(line)) }
                if level >= line.level {
                    assertLocalized(hits, line: line, fixture: fixture)
                    if level < 3 {
                        let label = fixture.labelAnchor(line)
                        XCTAssertFalse(hits.contains { $0.contains(label) },
                                       "Mask covers an ordinary label at row \(line.baseline)")
                        for glyph in fixture.valueEdges(line) {
                            XCTAssertTrue(hits.contains { $0.contains(CGPoint(x: glyph.midX, y: glyph.midY)) },
                                          "Visible value edge at row \(line.baseline): \(glyph), masks: \(hits)")
                        }
                    }
                } else {
                    XCTAssertTrue(hits.isEmpty, "Level \(level) unnecessarily masks row \(line.baseline)")
                }
            }
            XCTAssertTrue(masks.allSatisfy { mask in
                fixture.lines.contains { $0.level <= level && fixture.ink($0).intersects(mask) }
            })
        }
    }

    func testVisionSeparatesAdjacentNamesAndPhonesWithoutMaskingEitherLabel() async throws {
        let line = PrivacyFixture.Line(text: "Name: Jane Doe Phone number: 555-123-4567", baseline: 110, level: 2)
        let fixture = PrivacyFixture(width: 1100, height: 240, lines: [line])
        let (secrets, _) = try await scan(fixture, level: 1)
        XCTAssertTrue(secrets.isEmpty)
        let (masks, _) = try await scan(fixture, level: 2)
        XCTAssertEqual(masks.count, 2)
        for (label, value) in [("Name", "Jane Doe"), ("Phone number", "555-123-4567")] {
            let valueRange = try XCTUnwrap(line.text.range(of: value))
            let first = fixture.glyph(line, at: valueRange.lowerBound).editorCenter
            let last = fixture.glyph(line, at: line.text.index(before: valueRange.upperBound)).editorCenter
            XCTAssertEqual(masks.filter { $0.contains(first) && $0.contains(last) }.count, 1,
                           "A single mask covers both visible ends of the value for \(label)")
            let labelRange = try XCTUnwrap(line.text.range(of: label + ":"))
            let markers = line.text.indices.filter { labelRange.contains($0) && !line.text[$0].isWhitespace }
                .map { fixture.glyph(line, at: $0).editorCenter }
            XCTAssertFalse(masks.contains { mask in markers.contains { mask.contains($0) } },
                           "The \(label) label remains visible")
        }
    }

    @MainActor
    func testAllTextFindsRenderedCalloutAfterItIsCovered() async throws {
        let fixture = PrivacyFixture(width: 780, height: 640, lines: [])
        let image = try fixture.image(fixture.bounds)
        let session = EditorSession(image: image)
        var callout = CanvasObject(tool: .callout, frame: CGRect(x: 120, y: 378, width: 460, height: 145),
                                   style: CanvasStyle.initial(.callout))
        callout.text = "Evening notes"
        session.setObjects([callout], selection: callout.id)

        let secrets = try await scanDocument(session.frame, level: 1)
        XCTAssertTrue(secrets.isEmpty)
        let first = try await scanDocument(session.frame, level: 3)
        XCTAssertEqual(first.count, 1)
        let glyphs = try XCTUnwrap(first.first)
        XCTAssertTrue(callout.frame.contains(glyphs))
        let initial = session.applyScanResults(first, options: CanvasPrivacyOptions(level: 3))
        let originalMask = try XCTUnwrap(session.selectedObject)
        XCTAssertEqual(initial.added, 1)
        XCTAssertEqual(originalMask.tool, .pixelate)

        let cover = CanvasObject(tool: .cover, frame: callout.frame.insetBy(dx: -8, dy: -8),
                                 style: CanvasStyle.initial(.cover))
        session.setObjects(session.frame.objects + [cover], selection: cover.id)
        XCTAssertTrue(cover.frame.contains(glyphs))
        let rendered = try EditorRaster(session.frame).raster(fixture.bounds, image)
        let concealed = try await PrivacyScanner.scan(width: fixture.width, height: fixture.height, level: 3,
            read: { request in
                guard let strip = rendered.cropping(to: request) else { throw PrivacyFixture.Issue.invalidRead }
                return strip
            }, progress: { _ in })
        XCTAssertTrue(concealed.isEmpty, "The opaque cover genuinely obscures the callout in the visible raster")

        let repeated = try await scanDocument(session.frame, level: 3)
        XCTAssertEqual(repeated, first)
        let revision = session.applyScanResults(repeated, options: CanvasPrivacyOptions(level: 3, opaque: true))
        XCTAssertEqual(revision.added, 0)
        XCTAssertEqual(revision.updated, 1)
        XCTAssertEqual(session.frame.objects.count, 3)
        XCTAssertEqual(session.frame.objects.last, cover)
        XCTAssertEqual(session.selectedObject?.id, originalMask.id)
        XCTAssertEqual(session.selectedObject?.tool, .cover)
    }

    private func scanDocument(_ frame: EditorFrame, level: Int) async throws -> [CGRect] {
        try await ImageEditor.scanPrivacy(frame, level: level, progress: { _ in })
    }

    func testVisionReadsBoundedStripsAndReturnsNativeTailCoordinates() async throws {
        let fixture = PrivacyFixture(height: 5220, lines: [
            .init(text: "Opening notes", baseline: 104, level: 3),
            .init(text: "Meeting agenda", baseline: 2068, level: 3),
            .init(text: "End of report", baseline: 5192, level: 3)
        ])
        let (masks, trace) = try await scan(fixture, level: 3)
        XCTAssertGreaterThan(trace.reads.count, 1)
        XCTAssertTrue(trace.steps.contains { $0 > 0 && $0 < 1 })
        for line in fixture.lines {
            let hits = masks.filter { $0.intersects(fixture.ink(line)) }
            assertLocalized(hits, line: line, fixture: fixture)
            XCTAssertEqual(hits.filter { $0.contains(fixture.anchor(line)) }.count, 1)
        }
        XCTAssertFalse(masks.contains { $0.contains(CGPoint(x: 700, y: 5000)) })
    }

    func testReadErrorPropagatesWithoutRequestingAnUnboundedImage() async throws {
        let fixture = PrivacyFixture(width: 1440, height: 127660, lines: [])
        let trace = PrivacyTrace()
        do {
            _ = try await PrivacyScanner.scan(width: fixture.width, height: fixture.height, level: 3,
                read: { request in
                    try fixture.validate(request)
                    trace.add(read: request)
                    throw PrivacyFixture.Issue.readFailed
                }, progress: { trace.add(progress: $0) })
            XCTFail("The scanner returned a result after a source read error")
        } catch PrivacyFixture.Issue.readFailed {
            XCTAssertFalse(trace.reads.isEmpty)
            XCTAssertEqual(trace.reads.first?.minY, 0)
            XCTAssertFalse(trace.steps.contains(1))
        }
    }

    private func scan(_ fixture: PrivacyFixture, level: Int) async throws -> ([CGRect], PrivacyTrace) {
        let trace = PrivacyTrace()
        let result = try await PrivacyScanner.scan(width: fixture.width, height: fixture.height, level: level,
            read: { request in
                trace.add(read: request)
                return try fixture.image(request)
            }, progress: { trace.add(progress: $0) })
        let steps = trace.steps
        XCTAssertEqual(try XCTUnwrap(steps.last), 1, accuracy: 0.001)
        XCTAssertTrue(steps.allSatisfy { (0...1).contains($0) })
        XCTAssertTrue(zip(steps, steps.dropFirst()).allSatisfy { $0.0 <= $0.1 })
        for mask in result {
            XCTAssertFalse(mask.isEmpty)
            XCTAssertTrue(fixture.bounds.contains(mask))
        }
        return (result, trace)
    }

    private func assertLocalized(_ masks: [CGRect], line: PrivacyFixture.Line, fixture: PrivacyFixture) {
        XCTAssertTrue(masks.contains { $0.contains(fixture.anchor(line)) },
                      "Expected text coverage at native row \(line.baseline)")
        let allowed = fixture.ink(line).insetBy(dx: -12, dy: -12)
        XCTAssertTrue(masks.allSatisfy { allowed.contains($0) },
                      "Expected tight OCR bounds at row \(line.baseline), allowed: \(allowed), masks: \(masks)")
    }
}

private struct PrivacyFixture: Sendable {
    struct Line: Sendable {
        let text: String
        let baseline: Int
        let level: Int
    }

    enum Issue: Error { case invalidRead, readFailed, drawing }
    var width = 800
    let height: Int
    let lines: [Line]
    private let left: CGFloat = 58
    var bounds: CGRect { CGRect(x: 0, y: 0, width: width, height: height) }

    func validate(_ request: CGRect) throws {
        guard !request.isEmpty, request.integral == request, bounds.contains(request), request.height <= 4096 else {
            throw Issue.invalidRead
        }
    }

    func image(_ request: CGRect) throws -> CGImage {
        try validate(request)
        guard let context = CGContext(data: nil, width: Int(request.width), height: Int(request.height),
            bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { throw Issue.drawing }
        context.setFillColor(gray: 1, alpha: 1)
        context.fill(CGRect(origin: .zero, size: request.size))
        context.textMatrix = .identity
        for line in lines where ink(line).intersects(request) {
            context.textPosition = CGPoint(x: left - request.minX, y: request.maxY - CGFloat(line.baseline))
            CTLineDraw(typeset(line.text), context)
        }
        guard let image = context.makeImage() else { throw Issue.drawing }
        return image
    }

    func ink(_ line: Line) -> CGRect {
        let rect = CTLineGetBoundsWithOptions(typeset(line.text), .useGlyphPathBounds)
        return CGRect(x: left + rect.minX, y: CGFloat(line.baseline) - rect.maxY,
                      width: rect.width, height: rect.height)
    }

    func anchor(_ line: Line) -> CGPoint {
        let parts = line.text.components(separatedBy: ": ")
        let x: CGFloat
        if parts.count == 2 {
            let prefix = CTLineGetTypographicBounds(typeset(parts[0] + ": "), nil, nil, nil)
            let token = CTLineGetTypographicBounds(typeset(parts[1]), nil, nil, nil)
            x = left + prefix + token / 2
        } else {
            let word = line.text.split(separator: " ").first.map(String.init) ?? line.text
            x = left + CTLineGetTypographicBounds(typeset(word), nil, nil, nil) / 2
        }
        return CGPoint(x: x, y: ink(line).midY)
    }

    func labelAnchor(_ line: Line) -> CGPoint {
        let label = String(line.text.prefix { $0 != ":" })
        let width = CTLineGetTypographicBounds(typeset(label), nil, nil, nil)
        return CGPoint(x: left + width / 2, y: ink(line).midY)
    }

    func valueEdges(_ line: Line) -> [CGRect] {
        guard let value = line.text.range(of: ": "), value.upperBound < line.text.endIndex else { return [] }
        return [value.upperBound, line.text.index(before: line.text.endIndex)].map { glyph(line, at: $0) }
    }

    func glyph(_ line: Line, at index: String.Index) -> CGRect {
        let prefix = line.text[..<index].utf16.count
        let offset = CTLineGetOffsetForStringIndex(typeset(line.text), prefix, nil)
        let glyph = CTLineGetBoundsWithOptions(typeset(String(line.text[index])), .useGlyphPathBounds)
        return CGRect(x: left + offset + glyph.minX, y: CGFloat(line.baseline) - glyph.maxY,
                      width: glyph.width, height: glyph.height)
    }

    private func typeset(_ text: String) -> CTLine {
        let attributes = [NSAttributedString.Key(kCTFontAttributeName as String): CTFontCreateWithName("Helvetica" as CFString, 42, nil),
                          NSAttributedString.Key(kCTForegroundColorAttributeName as String): CGColor(gray: 0, alpha: 1)] as [NSAttributedString.Key: Any]
        return CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attributes))
    }
}

private final class PrivacyTrace: @unchecked Sendable {
    private let lock = NSLock()
    private var requests: [CGRect] = []
    private var progress: [Double] = []

    var reads: [CGRect] { lock.withLock { requests } }
    var steps: [Double] { lock.withLock { progress } }

    func add(read: CGRect) { lock.withLock { requests.append(read) } }
    func add(progress value: Double) { lock.withLock { progress.append(value) } }
}

@MainActor
final class TileEditorTests: XCTestCase {
    func testReadTakesOnlyIntersectingTilesAndKeepsTopLeftOffsets() throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let source = try tileSource(in: folder, width: 120, height: 4120, indices: 1...2)
        let image = try source.read(CGRect(x: 13, y: 2046, width: 21, height: 5))
        XCTAssertEqual(image.width, 21)
        XCTAssertEqual(image.height, 5)
        XCTAssertEqual(try pixel(image, x: 3, y: 0), [0, 180, 40, 255])
        XCTAssertEqual(try pixel(image, x: 3, y: 1), [230, 200, 0, 255])
        XCTAssertEqual(try pixel(image, x: 3, y: 2), [40, 20, 170, 255])
        XCTAssertEqual(try pixel(image, x: 3, y: 4), [40, 20, 170, 255])
        XCTAssertEqual(try pixel(image, x: 0, y: 2), [200, 0, 130, 255])

        XCTAssertThrowsError(try source.read(CGRect(x: 0, y: 2047, width: 1, height: 2.5)))
        XCTAssertThrowsError(try source.read(CGRect(x: 119, y: 2047, width: 2, height: 1)))
        XCTAssertThrowsError(try source.read(CGRect(x: 0, y: 1023, width: 1, height: 2)))
    }

    func testStageStreams1440By127660AndPreservesSourceRowsAcrossCutout() throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let destination = folder.appendingPathComponent("destination")
        let width = 1440
        let height = 127660
        let source = try tileSource(in: folder, width: width, height: height, indices: 0...((height - 1) / 1024))
        let overview = try XCTUnwrap(bitmap(width: 18, height: 240).makeImage())
        let session = EditorSession(image: overview, tile: source)
        XCTAssertEqual(session.frame.width, width)
        XCTAssertEqual(session.frame.height, height)
        XCTAssertEqual(session.frame.bottom, Int32(height))
        let privateRegion = CGRect(x: 60, y: 127630, width: 18, height: 8)
        let cover = CanvasObject(tool: .cover, frame: privateRegion, style: CanvasStyle(color: 0x22000000, opacity: 0.15))
        session.setObjects([cover], selection: cover.id)
        let raster = EditorRaster(session.frame)
        let rows = [2..<1024, 1038..<(height - 3)]
        let cut = rows[0].count
        let removedAboveTail = rows[1].lowerBound - cut
        var requests: [CGRect] = []
        var progress: [Double] = []
        let pending = try source.stageEdited(rows: rows, access: AccessPolicy(premium: false), in: destination,
            render: { bounds, raw in
                requests.append(bounds)
                XCTAssertEqual(bounds.width, CGFloat(width))
                XCTAssertEqual(bounds.minX, 0)
                XCTAssertEqual(bounds.integral, bounds)
                XCTAssertGreaterThanOrEqual(bounds.minY, 0)
                XCTAssertLessThanOrEqual(bounds.maxY, CGFloat(height))
                XCTAssertLessThanOrEqual(bounds.height, 1024 + 256)
                XCTAssertEqual(raw.width, Int(bounds.width))
                XCTAssertEqual(raw.height, Int(bounds.height))
                return try raster.raster(bounds, raw)
            }, progress: { progress.append($0) })
        defer { pending.discard() }
        XCTAssertGreaterThan(requests.count, 100)
        XCTAssertTrue(zip(requests, requests.dropFirst()).contains { $0.0.intersects($0.1) },
                      "Adjacent native render strips include overlapping filter input")
        XCTAssertEqual(try XCTUnwrap(progress.last), 1, accuracy: 0.001)
        XCTAssertTrue(progress.allSatisfy { (0...1).contains($0) })
        XCTAssertTrue(zip(progress, progress.dropFirst()).allSatisfy { $0.0 <= $0.1 })
        XCTAssertTrue(LocalLibrary.needsTiles(width: pending.width, height: pending.height))
        XCTAssertEqual(pending.width, width)
        XCTAssertEqual(pending.height, rows.reduce(0) { $0 + $1.count }, "Existing watermark rows must not be appended again")
        XCTAssertLessThan(try XCTUnwrap(pending.preview).height, pending.height)
        XCTAssertTrue(try LocalLibrary.entries(in: destination).isEmpty)

        let saved = try pending.publish { true }
        XCTAssertTrue(try LocalLibrary.hasTileMarker(saved.url))
        XCTAssertEqual(try LocalLibrary.entries(in: destination).map(\.url), [saved.url])
        XCTAssertEqual(try outputPixel(saved.url, x: 53, y: cut - 1), [230, 200, 0, 255])
        XCTAssertEqual(try outputPixel(saved.url, x: 53, y: cut), [0, 180, 40, 255])

        let exportedY = Int(privateRegion.minY) - removedAboveTail
        XCTAssertEqual(try outputPixel(saved.url, x: 61, y: exportedY), [0, 0, 0, 255])
        XCTAssertEqual(try outputPixel(saved.url, x: 61, y: exportedY + 7), [0, 0, 0, 255])
        XCTAssertEqual(try outputPixel(saved.url, x: 59, y: exportedY), [40, 20, 170, 255])
        XCTAssertEqual(try outputPixel(saved.url, x: 61, y: exportedY + 8), [40, 20, 170, 255])
        let original = try source.read(CGRect(x: 60, y: privateRegion.minY, width: 2, height: 2))
        XCTAssertEqual(try pixel(original, x: 1, y: 0), [40, 20, 170, 255])
    }

    func testFreeTierTiledEditKeepsOneSetOfExistingWatermarkBands() throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let library = folder.appendingPathComponent("library")
        let raw = folder.appendingPathComponent("recording.bgra")
        let width = 320
        let height = 32800
        let blue: [UInt8] = [180, 80, 36, 255]
        try writeOpaqueRecording(to: raw, width: width, height: height, pixel: blue)
        let access = AccessPolicy(premium: false)
        let bands = Watermarks.Bands(width: width, profile: try Watermarks.profile(for: access))
        XCTAssertGreaterThan(bands.above, 0)
        XCTAssertGreaterThan(bands.below, 0)
        let pending = try LocalLibrary.stageRecording(raw, width: width, height: height, access: access,
                                                       in: library) { _ in }
        let original = try pending.publish { true }
        let source = try XCTUnwrap(TileDocument(original.url))
        XCTAssertEqual(source.height, height + bands.above + bands.below)
        XCTAssertTrue(try LocalLibrary.hasTileMarker(original.url))

        let top = CGRect(x: 0, y: 0, width: width, height: bands.above)
        let bottom = CGRect(x: 0, y: source.height - bands.below, width: width, height: bands.below)
        let topBytes = try rgba(source.read(top))
        let bottomBytes = try rgba(source.read(bottom))
        XCTAssertGreaterThan(Set(topBytes).count, 4)
        XCTAssertGreaterThan(Set(bottomBytes).count, 4)
        let overview = try XCTUnwrap(pending.preview)
        var frame = EditorFrame(image: overview, tile: source, bottom: Int32(source.height))
        frame.objects = [CanvasObject(tool: .rectangle, frame: CGRect(x: 64, y: 15000, width: 70, height: 32),
                                      style: CanvasStyle(color: 0xffe72e17, fill: 0xffe72e17))]
        let raster = EditorRaster(frame)
        let edited = try source.stageEdited(rows: [0..<source.height], access: access,
                                             in: library, render: { try raster.raster($0, $1) }, progress: { _ in })
        let output = try edited.publish { true }
        let outputDoc = try XCTUnwrap(TileDocument(output.url))
        XCTAssertEqual(outputDoc.height, source.height)
        XCTAssertEqual(try rgba(outputDoc.read(top)), topBytes)
        XCTAssertEqual(try rgba(outputDoc.read(bottom)), bottomBytes)
        XCTAssertEqual(try outputPixel(output.url, x: 83, y: 15015), [231, 46, 23, 255])
        XCTAssertEqual(try outputPixel(output.url, x: 41, y: 15015), [36, 80, 180, 255])
        XCTAssertEqual(try outputPixel(original.url, x: 83, y: 15015), [36, 80, 180, 255])
    }

    private func writeOpaqueRecording(to raw: URL, width: Int, height: Int, pixel: [UInt8]) throws {
        XCTAssertTrue(FileManager.default.createFile(atPath: raw.path, contents: nil))
        let data = try FileHandle(forWritingTo: raw)
        defer { try? data.close() }
        let blockRows = 64
        var block = Data(capacity: width * blockRows * pixel.count)
        for _ in 0..<(width * blockRows) { block.append(contentsOf: pixel) }
        for y in stride(from: 0, to: height, by: blockRows) {
            let needed = width * min(blockRows, height - y) * pixel.count
            try data.write(contentsOf: block.prefix(needed))
        }
    }

    private func rgba(_ image: CGImage) throws -> Data {
        let context = try bitmap(width: image.width, height: image.height)
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        return Data(bytes: try XCTUnwrap(context.data), count: image.width * image.height * 4)
    }

    func testTiledSaveUsesTheEntitlementAtStagingAfterAnUnlockInTheSameEditor() async throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let destination = folder.appendingPathComponent("published")
        let height = 32800
        let source = try tileSource(in: folder, width: 160, height: height, indices: 0...((height - 1) / 1024))
        let billing = EditorTestBilling()
        let store = PremiumStore(billing: billing)
        await store.refresh()
        XCTAssertFalse(store.isPremium)
        let editorID = UUID()
        let currentEditorID = editorID

        billing.hasEntitlement = true
        await store.refresh()
        let saveAccess = store.access
        XCTAssertTrue(saveAccess.canCustomizeWatermark)
        let pending = try source.stageEdited(rows: [0..<height], access: saveAccess, in: destination,
                                             render: { _, image in image }, progress: { _ in })
        let saved = try pending.publish {
            currentEditorID == editorID && store.isPremium == saveAccess.canCustomizeWatermark
        }
        XCTAssertEqual(try LocalLibrary.entries(in: destination).map(\.url), [saved.url])
        XCTAssertEqual(try XCTUnwrap(TileDocument(saved.url)).height, height)

        let laterSaveAccess = store.access
        let stale = try source.stageEdited(rows: [0..<height], access: laterSaveAccess, in: destination,
                                           render: { _, image in image }, progress: { _ in })
        billing.hasEntitlement = false
        await store.refresh()
        XCTAssertFalse(store.isPremium)
        XCTAssertTrue(laterSaveAccess.canCustomizeWatermark)
        XCTAssertThrowsError(try stale.publish {
            currentEditorID == editorID && store.isPremium == laterSaveAccess.canCustomizeWatermark
        }) { error in
            guard let issue = error as? LibraryIssue, case .changed = issue else {
                return XCTFail("Expected the post-staging entitlement change to reject publication: \(error)")
            }
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: stale.draft.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: LocalLibrary.tiles(stale.item.url).path))
        XCTAssertEqual(try LocalLibrary.entries(in: destination).map(\.url), [saved.url])
    }

    func testTiledPublicationRejectsChangedAccessOrAnInvalidatedPresentationAndDiscardsThePendingCopy() throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let destination = folder.appendingPathComponent("published")
        let height = 32800
        let source = try tileSource(in: folder, width: 160, height: height, indices: 0...((height - 1) / 1024))
        let editorID = UUID()
        let denied: [(currentEditor: UUID?, opened: Bool, current: Bool)] = [
            (editorID, true, false),
            (editorID, false, true),
            (nil, false, false),
            (UUID(), false, false)
        ]
        for state in denied {
            let pending = try source.stageEdited(rows: [0..<height], access: AccessPolicy(premium: state.opened),
                in: destination, render: { _, image in image }, progress: { _ in })
            let manager = FileManager.default
            let tiles = LocalLibrary.tiles(pending.item.url)
            XCTAssertTrue(pending.tiled)
            XCTAssertTrue(manager.fileExists(atPath: pending.draft.path))
            XCTAssertTrue(manager.fileExists(atPath: tiles.path))
            XCTAssertThrowsError(try pending.publish {
                state.currentEditor == editorID && state.opened == state.current
            }) { error in
                guard let issue = error as? LibraryIssue, case .changed = issue else {
                    return XCTFail("Expected the tiled publication guard to reject stale editing access: \(error)")
                }
            }
            XCTAssertFalse(manager.fileExists(atPath: pending.item.url.path))
            XCTAssertFalse(manager.fileExists(atPath: pending.draft.path))
            XCTAssertFalse(manager.fileExists(atPath: tiles.path))
            XCTAssertTrue(try LocalLibrary.entries(in: destination).isEmpty)
        }
        let current = try source.stageEdited(rows: [0..<height], access: AccessPolicy(premium: false),
            in: destination, render: { _, image in image }, progress: { _ in })
        let saved = try current.publish { true }
        XCTAssertEqual(try LocalLibrary.entries(in: destination).map(\.url), [saved.url])
        XCTAssertEqual(try XCTUnwrap(TileDocument(saved.url)).height, height)
    }

    func testRejectedRangesAndCancelledRenderDoNotLeaveStagedRecords() async throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let destination = folder.appendingPathComponent("destination")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: false)
        let source = try tileSource(in: folder, width: 128, height: 4096, indices: 0...3)
        var entered = false
        XCTAssertThrowsError(try source.stageEdited(rows: [0..<100, 99..<130],
            access: AccessPolicy(premium: false), in: destination,
            render: { _, image in
                entered = true
                return image
            }, progress: { _ in }))
        XCTAssertFalse(entered)
        let job = Task {
            try source.stageEdited(rows: [0..<4096], access: AccessPolicy(premium: false), in: destination,
                render: { _, _ in
                    withUnsafeCurrentTask { $0?.cancel() }
                    throw CancellationError()
                }, progress: { _ in })
        }
        do {
            _ = try await job.value
            XCTFail("Cancelled editing produced a publication candidate")
        } catch is CancellationError {}
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: destination.path).isEmpty)
    }

    private func tileSource(in folder: URL, width: Int, height: Int, indices: ClosedRange<Int>) throws -> TileDocument {
        let manager = FileManager.default
        let file = folder.appendingPathComponent("synthetic.png")
        let tiles = LocalLibrary.tiles(file)
        try manager.createDirectory(at: tiles, withIntermediateDirectories: false)
        try "\(width) \(height)".write(to: tiles.appendingPathComponent("size.txt"), atomically: true, encoding: .utf8)
        var masters: [String: URL] = [:]
        for index in indices {
            let count = min(1024, height - index * 1024)
            let parity = index % 2
            let key = "\(count)-\(parity)"
            let target = tiles.appendingPathComponent("\(index).png")
            if let saved = masters[key] {
                try manager.linkItem(at: saved, to: target)
                continue
            }
            let context = try bitmap(width: width, height: count)
            let color = parity == 0 ? rgb(40, 20, 170) : rgb(0, 180, 40)
            context.setFillColor(color)
            context.fill(CGRect(x: 0, y: 0, width: width, height: count))
            context.setFillColor(rgb(200, 0, 130))
            context.fill(CGRect(x: 13, y: 0, width: 2, height: count))
            context.setFillColor(rgb(230, 200, 0))
            context.fill(CGRect(x: 0, y: 0, width: width, height: 1))
            try LocalLibrary.encode(XCTUnwrap(context.makeImage()), to: target)
            masters[key] = target
        }
        return try XCTUnwrap(TileDocument(file))
    }

    private func temporaryFolder() throws -> URL {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: false)
        return url
    }

    private func rgb(_ r: UInt8, _ g: UInt8, _ b: UInt8) -> CGColor {
        CGColor(srgbRed: CGFloat(r) / 255, green: CGFloat(g) / 255, blue: CGFloat(b) / 255, alpha: 1)
    }

    private func bitmap(width: Int, height: Int) throws -> CGContext {
        try XCTUnwrap(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
            bytesPerRow: width * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    }

    private func pixel(_ image: CGImage, x: Int, y: Int) throws -> [UInt8] {
        let context = try bitmap(width: 1, height: 1)
        let point = try XCTUnwrap(image.cropping(to: CGRect(x: x, y: y, width: 1, height: 1)))
        context.draw(point, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        let data = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        return Array(UnsafeBufferPointer(start: data, count: 4))
    }

    private func outputPixel(_ file: URL, x: Int, y: Int) throws -> [UInt8] {
        let tile = LocalLibrary.tiles(file).appendingPathComponent("\(y / 1024).png")
        let source = try XCTUnwrap(CGImageSourceCreateWithURL(tile as CFURL, nil))
        let image = try XCTUnwrap(CGImageSourceCreateImageAtIndex(source, 0, nil))
        return try pixel(image, x: x, y: y % 1024)
    }
}

@MainActor
private final class EditorTestBilling: PremiumBilling {
    var hasEntitlement = false

    func offer() async throws -> PremiumOffer? { nil }

    func entitlements() async -> [PremiumTransaction] {
        guard hasEntitlement else { return [] }
        return [PremiumTransaction(productID: PremiumTransaction.productID, productType: .nonConsumable,
                                   verified: true, revoked: false, finish: {})]
    }

    func sync() async throws {}
    func listen(_ receive: @MainActor (PremiumTransaction) async -> Void) async {}
}
