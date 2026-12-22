import Foundation
import CoreGraphics
import Observation
import ScrollCore

enum EditorTool: Equatable {
    case crop
    case cut(Int32)
    case text
}

enum EditorGrip: Equatable {
    case top, bottom, move
}

struct EditorFrame {
    var image: CGImage
    var top: Int32 = 0
    var bottom: Int32
    var cuts: [Cutout] = []
    var tool: EditorTool = .crop

    var plan: CropPlan {
        CropPlan(top: top, bottom: bottom, cutouts: cuts, signatureHeight: 0)
    }

    var selected: Cutout? {
        guard case let .cut(id) = tool else { return nil }
        return cuts.first { $0.id == id }
    }

    var start: Int32 { selected?.top ?? top }
    var end: Int32 { selected?.bottom ?? bottom }

    func row(_ grip: EditorGrip) -> Int32 {
        grip == .bottom ? end : start
    }

    func limits(_ grip: EditorGrip) -> ClosedRange<Int32> {
        let height = Int32(image.height)
        switch grip {
        case .top: return 0...(end - 1)
        case .bottom: return (start + 1)...height
        case .move: return 0...(height - (end - start))
        }
    }

    mutating func adjust(_ grip: EditorGrip, to requested: Int32) {
        let range = limits(grip)
        let row = min(range.upperBound, max(requested, range.lowerBound))
        if let cut = selected, let index = cuts.firstIndex(where: { $0.id == cut.id }) {
            switch grip {
            case .move:
                cuts[index] = cut.movedTo(row: row, sourceHeight: Int32(image.height))
            case .top:
                cuts[index] = Cutout(id: cut.id, top: row, bottom: cut.bottom)
            case .bottom:
                cuts[index] = Cutout(id: cut.id, top: cut.top, bottom: row)
            }
        } else if grip == .top {
            top = row
        } else if grip == .bottom {
            bottom = row
        }
    }
}

struct EditorDrag {
    let grip: EditorGrip
    let initial: Int32
    let scale: CGFloat
    private(set) var lock: Int32?

    mutating func resolve(translation: CGFloat, range: ClosedRange<Int32>, snaps: SnapRows?) -> Int32 {
        let raw = CGFloat(initial) + (translation / scale).rounded()
        let row = Int32(min(CGFloat(range.upperBound), max(CGFloat(range.lowerBound), raw)))
        let distance = CGFloat(abs(row - initial)) * scale
        if grip == .move || row == range.lowerBound || row == range.upperBound || distance <= 1 {
            lock = nil
        } else if let lock, CGFloat(abs(row - lock)) * scale <= 10 {
            return lock
        } else if distance >= 8 {
            lock = snaps?.nearest(row: row, radius: 6 / scale,
                                  first: range.lowerBound, last: range.upperBound)?.int32Value
        } else {
            lock = nil
        }
        return lock ?? row
    }
}

@MainActor
@Observable
final class EditorSession {
    enum Destination {
        case width, overview, row(Int32), textArea
    }

    struct Jump {
        let id = UUID()
        let destination: Destination
    }

    private(set) var frame: EditorFrame
    private(set) var jump: Jump?
    private(set) var dragging = false
    private(set) var edge: EditorGrip = .top
    private var history: [EditorFrame] = []
    private var forward: [EditorFrame] = []
    @ObservationIgnored private var beforeDrag: EditorFrame?
    @ObservationIgnored var visibleRows: Range<Int32> = 0..<0
    @ObservationIgnored var scale: CGFloat = 1
    @ObservationIgnored var snaps: SnapRows?
    var textArea: TextArea?
    var snapping = true
    var overview = false

    init(image: CGImage) {
        frame = EditorFrame(image: image, bottom: Int32(image.height))
    }

    var canRedo: Bool { !forward.isEmpty }
    var canUndo: Bool { !history.isEmpty }
    var canAdd: Bool { frame.cuts.count < Int(CutoutGeometry.shared.MAX_CUTOUTS) }

    /// Cancel the innermost action. An in-flight OCR or save must leave the edit history intact.
    func cancel(operation: Task<Void, Never>?, close: () -> Void) {
        if let operation {
            operation.cancel()
        } else if textArea != nil {
            textArea = nil
        } else {
            close()
        }
    }

    func navigate(_ destination: Destination) {
        if case .overview = destination { overview = true } else { overview = false }
        jump = Jump(destination: destination)
    }

    func select(_ tool: EditorTool, reveal: Bool = true) {
        frame.tool = tool
        edge = .top
        if reveal, let cut = frame.selected {
            navigate(.row(cut.top + (cut.bottom - cut.top) / 2))
        }
    }

    func reveal(_ grip: EditorGrip) {
        edge = grip
        navigate(.row(frame.row(grip)))
    }

    func addCut() {
        let geometry = CutoutGeometry.shared
        guard let id = (0..<geometry.MAX_CUTOUTS).first(where: { id in
            !frame.cuts.contains { $0.id == id }
        }) else { return }

        var window = frame.top..<frame.bottom
        if !visibleRows.isEmpty {
            let span = min(Int32(visibleRows.count), frame.bottom - frame.top)
            if visibleRows.upperBound <= frame.top {
                window = frame.top..<(frame.top + span)
            } else if visibleRows.lowerBound >= frame.bottom {
                window = (frame.bottom - span)..<frame.bottom
            } else {
                window = window.clamped(to: visibleRows)
            }
        }
        let cut = geometry.place(id: id, start: window.lowerBound, end: window.upperBound,
                                 preferredHeight: Int32((48 / scale).rounded()), cutouts: frame.cuts)
        remember(frame)
        frame.cuts.append(cut)
        select(.cut(id))
    }

    func removeCut() {
        guard let selected = frame.selected else { return }
        remember(frame)
        frame.cuts.removeAll { $0.id == selected.id }
        select(.crop)
    }

    func resetCrop() {
        remember(frame)
        frame = EditorFrame(image: frame.image, bottom: Int32(frame.image.height))
        edge = .top
        navigate(.width)
    }

    func setTextDragging(_ active: Bool) {
        dragging = active
    }

    func beginDrag(_ grip: EditorGrip) {
        beforeDrag = frame
        dragging = true
        if grip != .move { edge = grip }
    }

    func drag(_ grip: EditorGrip, to row: Int32) {
        frame.adjust(grip, to: row)
    }

    func endDrag(cancelled: Bool) {
        guard let original = beforeDrag else { return }
        if cancelled {
            frame = original
        } else if frame.start != original.start || frame.end != original.end {
            remember(original)
        }
        beforeDrag = nil
        dragging = false
    }

    func nudge(_ delta: Int32) {
        let next = frame.row(edge) + delta
        guard frame.limits(edge).contains(next) else { return }
        remember(frame)
        frame.adjust(edge, to: next)
        navigate(.row(next))
    }

    func replaceImage(_ image: CGImage) {
        remember(frame)
        snaps = nil
        frame.image = image
    }

    func undo() {
        guard let previous = history.popLast() else { return }
        forward.append(frame)
        restore(previous)
    }

    func redo() {
        guard let next = forward.popLast() else { return }
        history.append(frame)
        restore(next)
    }

    private func restore(_ previous: EditorFrame) {
        if previous.image !== frame.image { snaps = nil }
        let grip: EditorGrip = previous.start == frame.start ? .bottom : .top
        frame = previous
        if previous.tool != .text { reveal(grip) }
    }

    private func remember(_ previous: EditorFrame) {
        forward.removeAll()
        history.append(previous)
        // Geometry snapshots share their image. Limit the number of distinct
        // full-resolution images retained after successive text replacements.
        let bytes = previous.image.bytesPerRow * previous.image.height
        let budget = max(1, 96 * 1024 * 1024 / bytes)
        var changes = 0
        var image = previous.image
        for index in history.indices.reversed() {
            if image !== history[index].image {
                changes += 1
                image = history[index].image
            }
            if changes >= budget || history.count - index > 64 {
                history.removeFirst(index + 1)
                break
            }
        }
    }
}
