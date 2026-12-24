import Foundation
import CoreGraphics
import Observation
import ScrollCore

enum EditorTool: Equatable {
    case crop
    case cut(Int32)
    case text
    case objects
}

enum EditorGrip: Equatable {
    case top, bottom, move
}

struct EditorFrame {
    var image: CGImage
    var tile: TileDocument? = nil
    var patches: [EditorTextPatch] = []
    var objects: [CanvasObject] = []

    var width: Int { tile?.width ?? image.width }
    var height: Int { tile?.height ?? image.height }
    var bounds: CGRect { CGRect(x: 0, y: 0, width: width, height: height) }

    func read(_ rect: CGRect) throws -> CGImage {
        if let tile { return try tile.read(rect) }
        guard !rect.isEmpty, bounds.contains(rect), let pixels = image.cropping(to: rect) else {
            throw TextEditingError.imageUnavailable
        }
        return pixels
    }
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
        let height = Int32(height)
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
                cuts[index] = cut.movedTo(row: row, sourceHeight: Int32(height))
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
        case width, overview, row(Int32), point(CGPoint), textArea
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
    var previewNote: String?
    var category: CanvasCategory = .crop
    var objectTool: CanvasTool = .select
    var selectedID: UUID?
    var draftObjects: [CanvasObject]?
    var objectText: UUID?
    var eyedropper = false
    var colorTarget: CanvasColorTarget = .ink
    var appearance: [CanvasTool: CanvasStyle] = [:]
    var recentColors: [UInt32] = []
    private(set) var revision: UInt64 = 0

    var selectedObject: CanvasObject? { frame.objects.first { $0.id == selectedID } }


    init(image: CGImage, tile: TileDocument? = nil) {
        frame = EditorFrame(image: image, tile: tile, bottom: Int32(tile?.height ?? image.height))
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
        if tool != .objects {
            category = .crop
            eyedropper = false
        }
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
        frame.top = 0
        frame.bottom = Int32(frame.height)
        frame.cuts = []
        frame.tool = .crop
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
        revision &+= 1
    }

    func addTextPatch(_ image: CGImage, at rect: CGRect) {
        remember(frame)
        frame.patches.append(EditorTextPatch(rect: rect, image: image))
        revision &+= 1
    }

    func choose(_ category: CanvasCategory, tool: CanvasTool? = nil) {
        self.category = category
        if category == .crop {
            select(.crop)
        } else {
            frame.tool = .objects
            objectTool = tool ?? category.tools.first ?? .select
            if objectTool != .select && objectTool != .pan { selectedID = nil }
        }
        eyedropper = false
        if overview { navigate(.width) }
    }

    func look(_ tool: CanvasTool) -> CanvasStyle { appearance[tool] ?? .initial(tool) }

    func updateStyle(_ apply: (inout CanvasStyle) -> Void) {
        let selected = selectedObject
        let tool = selected?.tool ?? objectTool
        var style = selected?.style ?? look(tool)
        apply(&style)
        appearance[tool] = style
        if var selected {
            selected.style = style
            updateObject(selected)
        }
    }

    func rememberColor(_ color: UInt32) {
        recentColors.removeAll { $0 == color }
        recentColors.insert(color, at: 0)
        if recentColors.count > 10 { recentColors.removeLast() }
    }

    func setObjects(_ objects: [CanvasObject], selection: UUID?) {
        if frame.objects != objects {
            remember(frame)
            frame.objects = objects
            revision &+= 1
        }
        selectedID = selection
        draftObjects = nil
    }

    func updateObject(_ edited: CanvasObject) {
        let items = frame.objects.map { original in
            guard original.id == edited.id, original != edited else { return original }
            var result = edited
            result.manuallyAdjustedDetection = original.manuallyAdjustedDetection ?? original.detected
            return result
        }
        setObjects(items, selection: edited.id)
    }

    func deleteObject() {
        setObjects(frame.objects.filter { $0.id != selectedID }, selection: nil)
    }

    func duplicateObject() {
        guard var item = selectedObject, let index = frame.objects.firstIndex(where: { $0.id == item.id }) else { return }
        item.id = UUID()
        item.frame = confined(item.frame.offsetBy(dx: 16, dy: 16))
        item.detected = nil
        item.manuallyAdjustedDetection = nil
        var next = frame.objects
        next.insert(item, at: index + 1)
        setObjects(next, selection: item.id)
    }

    func reorderObject(_ ahead: Bool) {
        guard let item = selectedObject, let index = frame.objects.firstIndex(where: { $0.id == item.id }) else { return }
        let order = ahead ? Array((index + 1)..<frame.objects.count) : Array(0..<index).reversed().map { $0 }
        guard let target = order.first(where: {
            frame.objects[$0].tool.layer == item.tool.layer
        }) else { return }
        var next = frame.objects
        next.remove(at: index)
        next.insert(item, at: target)
        setObjects(next, selection: item.id)
    }

    /// Match unpadded source boxes and commit the completed scan as one history action.
    func applyScanResults(_ matches: [CGRect], options: CanvasPrivacyOptions,
                          scanStyle: CanvasStyle? = nil) -> CanvasScanResult {
        let tool: CanvasTool = options.opaque ? .cover : .pixelate
        var items = frame.objects
        var byDetection: [CanvasDetectionKey: Int] = [:]
        for (index, item) in items.enumerated() {
            if let raw = item.manuallyAdjustedDetection ?? item.detected {
                let key = CanvasDetectionKey(raw)
                if byDetection[key] == nil { byDetection[key] = index }
            }
        }

        var seen = Set<CanvasDetectionKey>()
        var result = CanvasScanResult()
        let padding = CGFloat(options.padding)
        for match in matches.sorted(by: { ($0.minY, $0.minX) < ($1.minY, $1.minX) }) {
            let raw = match.integral.intersection(frame.bounds)
            guard !raw.isEmpty else { continue }
            let key = CanvasDetectionKey(raw)
            guard seen.insert(key).inserted else { continue }
            let box = raw.insetBy(dx: -padding, dy: -padding).intersection(frame.bounds)
            if let index = byDetection[key] {
                let previous = items[index]
                if previous.tool == .cover, !options.opaque {
                    result.keptCovers += 1
                    continue
                }
                guard previous.manuallyAdjustedDetection == nil else { continue }
                var item = previous
                item.frame = box
                item.padding = options.padding
                item.tool = tool
                if tool == .pixelate { item.style.intensity = options.pixelSize }
                else if previous.tool != tool { item.style = scanStyle ?? look(tool) }
                if item != previous {
                    items[index] = item
                    result.updated += 1
                    if result.firstID == nil { result.firstID = item.id }
                }
            } else {
                var style = scanStyle ?? look(tool)
                if tool == .pixelate { style.intensity = options.pixelSize }
                var item = CanvasObject(tool: tool, frame: box, style: style)
                item.detected = raw
                item.padding = options.padding
                items.append(item)
                result.added += 1
                if result.firstID == nil { result.firstID = item.id }
            }
        }
        if let first = result.firstID { setObjects(items, selection: first) }
        return result
    }

    func privacyReviewMessage(_ message: String?, scanRevision: UInt64?) -> String? {
        guard let scanRevision else { return message }
        let count = frame.objects.lazy.filter { $0.tool.isRegion }.count
        if count == 0 { return "No privacy regions in this edit. Scan again or add a region manually." }
        let summary = count == 1 ? "1 privacy region in this edit." : "\(count) privacy regions in this edit."
        if scanRevision == revision, let message { return summary + " " + message }
        return summary + " Review the current regions before saving."
    }

    func reviewObject(_ delta: Int, regions: Bool) {
        let items = frame.objects.filter { !regions || $0.tool.isRegion }.sorted {
            ($0.frame.minY, $0.frame.minX) < ($1.frame.minY, $1.frame.minX)
        }
        guard !items.isEmpty else { return }
        let own = items.firstIndex { $0.id == selectedID } ?? (delta < 0 ? 0 : -1)
        let item = items[(own + delta + items.count) % items.count]
        choose(.select)
        selectedID = item.id
        navigate(.point(item.frame.editorCenter))
    }

    func confined(_ rect: CGRect) -> CGRect {
        let w = max(1, min(rect.width, CGFloat(frame.width)))
        let h = max(1, min(rect.height, CGFloat(frame.height)))
        return CGRect(x: min(max(0, rect.minX), CGFloat(frame.width) - w),
                      y: min(max(0, rect.minY), CGFloat(frame.height) - h), width: w, height: h)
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
        let previousTool = frame.tool
        let rowChanged = previous.top != frame.top || previous.bottom != frame.bottom || previous.cuts != frame.cuts
        let grip: EditorGrip = previous.start == frame.start ? .bottom : .top
        frame = previous
        if rowChanged && previousTool != .objects && previousTool != .text {
            if previous.tool == .objects || previous.tool == .text { frame.tool = .crop }
        } else if case let .cut(id) = previousTool, !previous.cuts.contains(where: { $0.id == id }) {
            frame.tool = .crop
        } else { frame.tool = previousTool }
        if let selectedID, !frame.objects.contains(where: { $0.id == selectedID }) { self.selectedID = nil }
        revision &+= 1
        if rowChanged && frame.tool != .text && frame.tool != .objects { reveal(grip) }
    }

    private func remember(_ previous: EditorFrame) {
        forward.removeAll()
        history.append(previous)
    }
}

struct CanvasScanResult {
    var added = 0
    var updated = 0
    var keptCovers = 0
    var firstID: UUID?

    var message: String {
        var parts: [String] = []
        if added == 0, updated == 0 { parts.append("No regions changed.") }
        if added > 0 { parts.append(added == 1 ? "1 region added." : "\(added) regions added.") }
        if updated > 0 { parts.append(updated == 1 ? "1 region updated." : "\(updated) regions updated.") }
        if keptCovers > 0 {
            parts.append("Existing opaque covers were kept. Change their effect individually to pixelate them.")
        }
        parts.append("Review the image for missed details.")
        return parts.joined(separator: " ")
    }
}

private struct CanvasDetectionKey: Hashable {
    let x: Int
    let y: Int
    let width: Int
    let height: Int

    init(_ rect: CGRect) {
        x = Int(rect.minX)
        y = Int(rect.minY)
        width = Int(rect.width)
        height = Int(rect.height)
    }
}

struct EditorTextPatch: Sendable {
    let rect: CGRect
    let image: CGImage
}

enum CanvasCategory: String, CaseIterable, Identifiable {
    case crop = "Crop", select = "Select", shapes = "Shapes", draw = "Draw", annotate = "Annotate", redact = "Redact"
    var id: Self { self }

    var icon: String {
        switch self {
        case .crop: "crop"
        case .select: "cursorarrow"
        case .shapes: "square.on.circle"
        case .draw: "pencil.tip"
        case .annotate: "text.bubble"
        case .redact: "eye.slash"
        }
    }

    var tools: [CanvasTool] {
        switch self {
        case .crop: []
        case .select: [.select, .pan]
        case .shapes: [.rectangle, .rounded, .circle, .ellipse, .line, .arrow, .polygon]
        case .draw: [.pencil, .marker, .highlighter, .eraser]
        case .annotate: [.badge, .callout, .frame, .pointer, .text]
        case .redact: [.blur, .pixelate, .cover]
        }
    }
}

enum CanvasTool: String, CaseIterable, Identifiable, Sendable {
    case select = "Select", pan = "Pan"
    case rectangle = "Rectangle", rounded = "Rounded rectangle", circle = "Circle", ellipse = "Ellipse"
    case line = "Line", arrow = "Arrow", polygon = "Polygon"
    case pencil = "Pencil", marker = "Marker", highlighter = "Highlighter", eraser = "Eraser"
    case badge = "Numbered badge", callout = "Callout", frame = "Labeled frame", pointer = "Pointer", text = "Custom text"
    case blur = "Gaussian blur", pixelate = "Pixelate", cover = "Opaque cover"
    var id: Self { self }
    var isInk: Bool { [.pencil, .marker, .highlighter].contains(self) }
    var hasText: Bool { [.badge, .callout, .frame, .text].contains(self) }
    var isRegion: Bool { [.blur, .pixelate, .cover].contains(self) }
    var layer: Int { self == .cover ? 2 : isRegion ? 1 : 0 }
    var solidSquare: Bool { self == .circle || self == .badge }
    var hasEndpoints: Bool { [.line, .arrow, .pointer].contains(self) }
}

enum CanvasFont: String, CaseIterable, Sendable { case sans = "Sans serif", serif = "Serif", mono = "Monospace", rounded = "Rounded" }
enum CanvasAlignment: String, CaseIterable, Sendable { case left = "Left", center = "Center", right = "Right" }

struct CanvasStyle: Equatable, Sendable {
    var color: UInt32 = 0xff007f86
    var opacity: CGFloat = 1
    var width: CGFloat = 6
    var fill: UInt32?
    var intensity: Int = 24
    var sides: Int = 5
    var font: CanvasFont = .sans
    var size: CGFloat = 42
    var bold = false
    var italic = false
    var underline = false
    var strikethrough = false
    var alignment: CanvasAlignment = .left
    var lineSpacing: CGFloat = 1
    var background: UInt32?
    var outline: UInt32?
    var shadow: UInt32?

    static func initial(_ tool: CanvasTool) -> Self {
        var style = Self()
        switch tool {
        case .pencil: style.width = 4
        case .marker:
            style.width = 14
            style.opacity = 0.82
        case .highlighter:
            style.color = 0xffffdb36
            style.width = 28
            style.opacity = 0.45
        case .eraser: style.width = 28
        case .cover: style.color = 0xff000000
        case .blur: style.intensity = 7
        case .badge, .callout:
            style.color = 0xffffffff
            style.background = 0xff006572
            style.bold = true
            style.alignment = .center
        case .frame:
            style.background = 0xffd8f4f2
            style.bold = true
        default: break
        }
        return style
    }
}

struct CanvasErasure: Equatable, Sendable {
    let points: [CGPoint]
    let width: CGFloat
}

struct CanvasObject: Equatable, Identifiable, Sendable {
    var id = UUID()
    var tool: CanvasTool
    var frame: CGRect
    var style: CanvasStyle
    var angle: CGFloat = 0
    let originalSize: CGSize
    var points: [CGPoint] = []
    var erasures: [CanvasErasure] = []
    var text = ""
    var number = 1
    var detected: CGRect?
    // A manually edited object still reserves its original unpadded OCR match.
    var manuallyAdjustedDetection: CGRect?
    var padding = 0

    init(tool: CanvasTool, frame: CGRect, style: CanvasStyle) {
        self.tool = tool
        self.frame = frame
        self.style = style
        self.originalSize = frame.size
    }

    var transform: CGAffineTransform {
        CGAffineTransform(translationX: frame.midX, y: frame.midY)
            .rotated(by: angle).translatedBy(x: -frame.width / 2, y: -frame.height / 2)
            .scaledBy(x: frame.width / originalSize.width, y: frame.height / originalSize.height)
    }

    var shape: CGPath {
        CGPath(rect: CGRect(origin: .zero, size: originalSize), transform: nil)
    }

    var sourcePath: CGPath {
        var placement = transform
        return shape.copy(using: &placement) ?? shape
    }

    var visualBounds: CGRect {
        let margin = tool.isRegion ? 0 : max(2 * style.width, tool.hasText ? style.size / 2 : 2)
        return CGRect(origin: .zero, size: originalSize).insetBy(dx: -margin, dy: -margin)
            .applying(transform).integral
    }

    func hit(_ point: CGPoint, tolerance: CGFloat) -> Bool {
        let p = point.applying(transform.inverted())
        let slop = tolerance * max(originalSize.width / frame.width, originalSize.height / frame.height)
        if tool.isInk || tool.hasEndpoints {
            let path = points.isEmpty ? [.zero, CGPoint(x: originalSize.width, y: originalSize.height)] : points
            return p.editorDistance(to: path) <= slop + style.width / 2 &&
                !erasures.contains { p.editorDistance(to: $0.points) < $0.width / 2 }
        }
        return CGRect(origin: .zero, size: originalSize).insetBy(dx: -slop, dy: -slop).contains(p)
    }
}

extension CGRect {
    var editorCenter: CGPoint { CGPoint(x: midX, y: midY) }
}

extension CGPoint {
    func editorDistance(_ other: CGPoint) -> CGFloat { hypot(x - other.x, y - other.y) }

    func editorDistance(to points: [CGPoint]) -> CGFloat {
        guard let first = points.first else { return .infinity }
        var distance = editorDistance(first)
        for (a, b) in zip(points, points.dropFirst()) {
            let dx = b.x - a.x, dy = b.y - a.y
            let length = dx * dx + dy * dy
            guard length > 0 else { continue }
            let t = min(1, max(0, ((x - a.x) * dx + (y - a.y) * dy) / length))
            distance = min(distance, hypot(x - a.x - t * dx, y - a.y - t * dy))
        }
        return distance
    }
}
