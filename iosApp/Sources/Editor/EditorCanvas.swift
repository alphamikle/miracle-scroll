import SwiftUI
import ScrollCore

struct EditorCanvas: UIViewRepresentable {
    let session: EditorSession
    let selection: CGRect?
    let onText: (CGPoint) -> Void
    var onColor: (CGPoint) -> Void = { _ in }

    func makeUIView(context: Context) -> EditorViewport {
        EditorViewport(session: session)
    }

    func updateUIView(_ view: EditorViewport, context: Context) {
        view.update(frame: session.frame, jump: session.jump, selection: selection, onText: onText, onColor: onColor)
    }
}

@MainActor
final class EditorViewport: UIView, UIScrollViewDelegate, UIGestureRecognizerDelegate {
    private let session: EditorSession
    private let scroll = UIScrollView()
    private let surface = UIView()
    private let paint = EditorOverlay()
    private var lastJump: UUID?
    private var oldSize = CGSize.zero
    private var fit: CGFloat = 1
    private var drag: EditorDrag?
    private var hit: EditorGrip?
    private var textHit: TextArea.Grip?
    private var textDrag: TextArea?
    private var previousView: (point: CGPoint, zoom: CGFloat)?
    private var dragOffset: CGFloat = 0
    private weak var activePan: UIPanGestureRecognizer?
    private var autoScroll: CADisplayLink?
    private var onText: ((CGPoint) -> Void)?
    private var onColor: ((CGPoint) -> Void)?
    private var objectDrag: ObjectDrag?
    private var objectHit: ObjectDrag.Mode?
    private var nativeKey = Set<EditorViewportTile>()
    private var effectsKey = Set<EditorViewportTile>()
    private var effectsRevision: UInt64?
    private var effectOverview = false
    private var nativeWork: Task<Void, Never>?
    private var effectWork: Task<Void, Never>?

    private let tick = UISelectionFeedbackGenerator()

    init(session: EditorSession) {
        self.session = session
        super.init(frame: .zero)
        backgroundColor = .secondarySystemBackground
        clipsToBounds = true
        scroll.delegate = self
        scroll.contentInsetAdjustmentBehavior = .never
        scroll.showsHorizontalScrollIndicator = false
        scroll.showsVerticalScrollIndicator = false
        scroll.scrollsToTop = false
        addSubview(scroll)
        // Keep the zoom surface empty. A single full-length backing texture can
        // exceed the display's texture limit even at fit width.
        surface.frame = session.frame.bounds
        scroll.addSubview(surface)
        scroll.contentSize = surface.bounds.size
        paint.isUserInteractionEnabled = false
        paint.isOpaque = false
        paint.contentMode = .redraw
        addSubview(paint)
        isAccessibilityElement = true
        accessibilityLabel = "Image editor canvas"
        accessibilityHint = "Pinch to zoom. Use Select and Pan to navigate."
        accessibilityCustomActions = [
            UIAccessibilityCustomAction(name: "Use tool at center") { [weak self] _ in
                guard let self else { return false }
                self.useTool(at: self.focus)
                return true
            }
        ]

        let pan = UIPanGestureRecognizer(target: self, action: #selector(adjust))
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        addGestureRecognizer(pan)
        scroll.panGestureRecognizer.require(toFail: pan)

        let tap = UITapGestureRecognizer(target: self, action: #selector(selectAt))
        let doubleTap = UITapGestureRecognizer(target: self, action: #selector(zoomAt))
        doubleTap.numberOfTapsRequired = 2
        tap.require(toFail: doubleTap)
        addGestureRecognizer(tap)
        addGestureRecognizer(doubleTap)
    }

    required init?(coder: NSCoder) { nil }

    func update(frame: EditorFrame, jump: EditorSession.Jump?, selection: CGRect?,
                onText: @escaping (CGPoint) -> Void, onColor: @escaping (CGPoint) -> Void) {
        self.onText = onText
        self.onColor = onColor
        paint.document = frame
        paint.draft = session.draftObjects
        paint.selected = session.selectedID
        paint.showSelection = frame.tool == .objects && session.objectTool != .pan && !session.eyedropper
        accessibilityValue = frame.tool == .objects ? session.objectTool.rawValue : nil
        scroll.panGestureRecognizer.minimumNumberOfTouches = session.objectTool != .pan &&
            frame.tool == .objects && !session.eyedropper ? 2 : 1
        refreshTiles()

        paint.selection = selection
        paint.setNeedsDisplay()
        if selection == nil, let previousView {
            self.previousView = nil
            center(at: previousView.point, zoom: previousView.zoom)
        }
        if let jump, lastJump != jump.id, !bounds.isEmpty {
            lastJump = jump.id
            switch jump.destination {
            case .textArea:
                guard let selection else { return }
                if previousView == nil { previousView = (focus, scroll.zoomScale) }
                let zoom = min(bounds.width * 0.68 / selection.width, bounds.height * 0.6 / selection.height)
                center(at: selection.centerPoint, zoom: min(scroll.maximumZoomScale, zoom))
            case .overview:
                center(at: surface.bounds.centerPoint, zoom: scroll.minimumZoomScale)
            case .width:
                center(at: CGPoint(x: surface.bounds.midX, y: focus.y), zoom: fit)
            case .point(let point):
                center(at: point, zoom: max(fit, scroll.zoomScale))
            case .row(let row):
                center(at: CGPoint(x: focus.x, y: CGFloat(row)), zoom: max(fit, scroll.zoomScale))
            }
        }
    }

    private var focus: CGPoint {
        surface.convert(bounds.centerPoint, from: self)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard !bounds.isEmpty, bounds.size != oldSize else { return }
        let initial = oldSize == .zero
        let oldCenter = surface.convert(scroll.bounds.centerPoint, from: scroll)
        let relative = scroll.zoomScale / fit
        oldSize = bounds.size
        scroll.frame = bounds
        paint.frame = bounds
        fit = max(1, bounds.width - 24) / surface.bounds.width
        let whole = min(fit, max(1, bounds.height - 56) / surface.bounds.height)
        scroll.maximumZoomScale = max(4, fit * 6)
        scroll.minimumZoomScale = whole
        let start = CGPoint(x: surface.bounds.midX, y: 0)
        let zoom = session.overview ? whole : (initial ? fit : fit * relative)
        center(at: initial ? start : oldCenter, zoom: zoom)
    }

    private func center(at point: CGPoint, zoom: CGFloat) {
        scroll.setZoomScale(zoom, animated: false)
        updateInsets()
        let inset = scroll.contentInset
        let scale = scroll.zoomScale
        let x = min(point.x * scale - bounds.midX, scroll.contentSize.width + inset.right - bounds.width)
        let y = min(point.y * scale - bounds.midY, scroll.contentSize.height + inset.bottom - bounds.height)
        scroll.setContentOffset(CGPoint(x: max(-inset.left, x), y: max(-inset.top, y)), animated: false)
        refresh()
    }

    private func updateInsets() {
        let x = max(paint.selection == nil ? 12 : 36, (bounds.width - scroll.contentSize.width) / 2)
        let y = max(paint.selection == nil ? 28 : 36, (bounds.height - scroll.contentSize.height) / 2)
        let inset = UIEdgeInsets(top: y, left: x, bottom: y, right: x)
        if scroll.contentInset != inset { scroll.contentInset = inset }
    }

    func viewForZooming(in scrollView: UIScrollView) -> UIView? { surface }

    func scrollViewDidScroll(_ scrollView: UIScrollView) { refresh() }

    func scrollViewDidZoom(_ scrollView: UIScrollView) {
        updateInsets()
        refresh()
    }

    func scrollViewDidEndZooming(_ scrollView: UIScrollView, with view: UIView?, atScale scale: CGFloat) {
        session.overview = paint.selection == nil && scale < fit && abs(scale - scrollView.minimumZoomScale) < 0.00001
    }

    private func refresh() {
        paint.imageRect = surface.convert(surface.bounds, to: self)
        let visible = surface.convert(bounds, from: self).intersection(surface.bounds)
        session.scale = scroll.zoomScale
        if !visible.isEmpty {
            session.visibleRows = Int32(floor(visible.minY))..<Int32(ceil(visible.maxY))
        }
        refreshTiles()
        paint.setNeedsDisplay()
    }

    @objc private func zoomAt(_ gesture: UITapGestureRecognizer) {
        let point = gesture.location(in: surface)
        let next = scroll.zoomScale > fit * 1.01 ? fit : max(1, fit * 2)
        session.overview = false
        center(at: point, zoom: next)
    }

    @objc private func selectAt(_ gesture: UITapGestureRecognizer) {
        useTool(at: gesture.location(in: surface))
    }

    private func useTool(at point: CGPoint) {
        guard paint.selection == nil else { return }
        if session.overview, point.y >= 0, point.y < surface.bounds.height {
            session.navigate(.row(Int32(point.y)))
            return
        }
        guard surface.bounds.contains(point) else { return }
        let frame = session.frame
        if frame.tool == .objects {
            if session.eyedropper {
                onColor?(point)
            } else if session.objectTool == .select {
                session.selectedID = hitObject(at: point)?.id
            } else if session.objectTool == .eraser {
                let gesture = ObjectDrag(mode: .erase, start: point, tool: .eraser, original: nil)
                let next = objectItems(gesture, at: point, tap: true)
                session.setObjects(next, selection: nil)
            } else if session.objectTool != .pan {
                let gesture = ObjectDrag(mode: .create, start: point, tool: session.objectTool, original: nil)
                commitObject(gesture, at: point, tap: true)
            }
        } else if frame.tool == .text {
            if !frame.objects.contains(where: { $0.tool.isRegion && $0.hit(point, tolerance: 0) }) {
                onText?(point)
            }
        } else if let cut = frame.cuts.last(where: {
            CGFloat($0.top) <= point.y && point.y < CGFloat($0.bottom)
        }) {
            session.select(.cut(cut.id), reveal: false)
        } else if frame.selected != nil {
            session.select(.crop)
        }
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        // A second touch during a drag must not replace the active handle.
        guard textDrag == nil, drag == nil, objectDrag == nil else { return false }
        if session.frame.tool == .objects {
            objectHit = objectMode(at: touch.location(in: surface))
            return objectHit != nil
        }
        let point = touch.location(in: paint)
        textHit = paint.textGrip(at: point)
        hit = paint.grip(at: point)
        return hit != nil || textHit != nil
    }

    @objc private func adjust(_ pan: UIPanGestureRecognizer) {
        if session.frame.tool == .objects {
            adjustObject(pan)
            return
        }
        if let textHit, let area = session.textArea {
            if pan.state == .began {
                scroll.setContentOffset(scroll.contentOffset, animated: false)
                scroll.pinchGestureRecognizer?.isEnabled = false
                session.setTextDragging(true)
                textDrag = area
            }
            guard let start = textDrag else { return }
            let rect = start.adjusted(textHit, translation: pan.translation(in: self), scale: scroll.zoomScale)
            session.textArea?.rect = rect
            paint.selection = rect
            paint.setNeedsDisplay()
            if pan.state == .ended || pan.state == .cancelled || pan.state == .failed {
                finishTextDrag(cancelled: pan.state != .ended)
            }
            return
        }
        if pan.state == .began, let hit {
            scroll.setContentOffset(scroll.contentOffset, animated: false)
            scroll.pinchGestureRecognizer?.isEnabled = false
            session.beginDrag(hit)
            drag = EditorDrag(grip: hit, initial: session.frame.row(hit), scale: scroll.zoomScale)
            tick.prepare()
            dragOffset = scroll.contentOffset.y
            activePan = pan
            autoScroll = CADisplayLink(target: self, selector: #selector(scrollAtEdge))
            autoScroll?.add(to: .main, forMode: .common)
        }
        guard var current = drag else { return }
        let grip = current.grip
        let previous = current.lock
        let translation = pan.translation(in: self).y + scroll.contentOffset.y - dragOffset
        let row = current.resolve(translation: translation,
                                  range: session.frame.limits(grip),
                                  snaps: session.snapping ? session.snaps : nil)
        if let lock = current.lock, lock != previous { tick.selectionChanged() }
        session.drag(grip, to: row)
        drag = current
        paint.document = session.frame
        paint.loupe = (pan.location(in: self), row, current.lock != nil)
        if pan.state == .ended || pan.state == .cancelled || pan.state == .failed {
            finishDrag(cancelled: pan.state != .ended)
        }
        paint.setNeedsDisplay()
    }

    private func finishTextDrag(cancelled: Bool) {
        if cancelled { session.textArea = textDrag }
        textDrag = nil
        textHit = nil
        scroll.pinchGestureRecognizer?.isEnabled = true
        session.setTextDragging(false)
    }

    private func finishDrag(cancelled: Bool) {
        autoScroll?.invalidate()
        autoScroll = nil
        activePan = nil
        scroll.pinchGestureRecognizer?.isEnabled = true
        drag = nil
        paint.loupe = nil
        session.endDrag(cancelled: cancelled)
        paint.document = session.frame
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil { refreshTiles() }
        if window == nil, textDrag != nil { finishTextDrag(cancelled: true) }
        if window == nil, drag != nil { finishDrag(cancelled: true) }
        if window == nil {
            nativeWork?.cancel()
            effectWork?.cancel()
            nativeKey.removeAll()
            effectsKey.removeAll()
            paint.sourceTiles.removeAll()
            paint.effectTiles.removeAll()
            if objectDrag != nil { finishObject() }
        }
    }

    @objc private func scrollAtEdge(_ link: CADisplayLink) {
        guard let pan = activePan, pan.state == .changed else { return }
        let y = pan.location(in: self).y
        let margin = min(42, bounds.height / 4)
        let distance = min(0, y - margin) + max(0, y - bounds.height + margin)
        guard distance != 0 else { return }
        let speed = min(620, max(-620, 16 * distance))
        let offset = scroll.contentOffset.y + speed * (link.targetTimestamp - link.timestamp)
        let end = scroll.contentSize.height + scroll.contentInset.bottom - bounds.height
        let next = min(end, max(-scroll.contentInset.top, offset))
        guard abs(next - scroll.contentOffset.y) > 0.01 else { return }
        scroll.contentOffset.y = next
        adjust(pan)
    }
}

private extension CGRect {
    var centerPoint: CGPoint { CGPoint(x: midX, y: midY) }
}

struct EditorViewportTile: Hashable, Sendable {
    let x: Int
    let y: Int
    let width: Int
    let height: Int
    var rect: CGRect { CGRect(x: x, y: y, width: width, height: height) }
}

private extension EditorViewport {
    struct ObjectDrag {
        enum Mode { case create, move, resize, rotate, erase }
        let mode: Mode
        let start: CGPoint
        let tool: CanvasTool
        let original: CanvasObject?
        var id = UUID()
        var points: [CGPoint] = []
    }

    func hitObject(at point: CGPoint) -> CanvasObject? {
        for layer in [2, 1, 0] {
            if let item = session.frame.objects.reversed().first(where: {
                $0.tool.layer == layer && $0.hit(point, tolerance: 8 / scroll.zoomScale)
            }) { return item }
        }
        return nil
    }

    func objectMode(at point: CGPoint) -> ObjectDrag.Mode? {
        guard !session.overview, !session.eyedropper, session.objectTool != .pan else { return nil }
        if let item = session.selectedObject {
            let handles = paint.handles(item)
            let slop = 22 / scroll.zoomScale
            let resize = handles.resize.editorDistance(point)
            let rotate = handles.rotate.editorDistance(point)
            if resize <= slop && resize <= rotate { return .resize }
            if rotate <= slop { return .rotate }
        }
        guard surface.bounds.contains(point) else { return nil }
        switch session.objectTool {
        case .select: return hitObject(at: point) == nil ? nil : .move
        case .eraser: return .erase
        case .pan: return nil
        default: return .create
        }
    }

    func adjustObject(_ pan: UIPanGestureRecognizer) {
        let point = pan.location(in: surface)
        if pan.state == .began, let objectHit {
            let movement = pan.translation(in: surface)
            let start = CGPoint(x: point.x - movement.x, y: point.y - movement.y)
            let original = objectHit == .move ? hitObject(at: start) : session.selectedObject
            let tool = original?.tool ?? session.objectTool
            objectDrag = ObjectDrag(mode: objectHit, start: start, tool: tool, original: original, points: [start])
            session.selectedID = objectHit == .create || objectHit == .erase ? nil : original?.id
            session.setTextDragging(true)
        }
        guard var current = objectDrag else { return }
        if pan.state == .cancelled || pan.state == .failed {
            finishObject()
            return
        }
        if current.tool.isInk || current.mode == .erase {
            let clipped = CGPoint(x: min(max(0, point.x), surface.bounds.maxX),
                                  y: min(max(0, point.y), surface.bounds.maxY))
            if current.points.last?.editorDistance(clipped) ?? .infinity >= max(0.7, 1 / scroll.zoomScale) {
                if current.points.count >= 8192 {
                    current.points = current.points.enumerated().compactMap { $0.offset.isMultiple(of: 2) ? $0.element : nil }
                }
                current.points.append(clipped)
            }
        }
        objectDrag = current
        if pan.state == .ended {
            finishObject()
            commitObject(current, at: point, tap: false)
        } else {
            let next = objectItems(current, at: point, tap: false)
            session.draftObjects = next
            paint.draft = next
            paint.selected = current.mode == .create ? current.id : session.selectedID
            paint.eraser = current.mode == .erase ? (point, session.look(.eraser).width) : nil
            paint.setNeedsDisplay()
        }
    }

    func finishObject() {
        objectDrag = nil
        objectHit = nil
        session.draftObjects = nil
        paint.draft = nil
        paint.eraser = nil
        session.setTextDragging(false)
        paint.setNeedsDisplay()
    }

    func commitObject(_ gesture: ObjectDrag, at point: CGPoint, tap: Bool) {
        let next = objectItems(gesture, at: point, tap: tap)
        if gesture.mode == .create, next.contains(where: { $0.id == gesture.id }) {
            session.setObjects(next, selection: gesture.id)
            if gesture.tool == .text || gesture.tool == .callout || gesture.tool == .frame {
                session.objectText = gesture.id
            }
        } else if gesture.mode == .erase {
            session.setObjects(next, selection: gesture.original?.id)
        } else if let id = gesture.original?.id, let edited = next.first(where: { $0.id == id }) {
            session.updateObject(edited)
        }
    }

    func objectItems(_ gesture: ObjectDrag, at point: CGPoint, tap: Bool) -> [CanvasObject] {
        let items = session.frame.objects
        switch gesture.mode {
        case .create:
            guard let created = createObject(gesture, end: point, tap: tap) else { return items }
            return items + [created]
        case .erase:
            let path = gesture.points.isEmpty ? [gesture.start] : gesture.points
            let width = session.look(.eraser).width
            let envelope = path.reduce(CGRect.null) { $0.union(CGRect(origin: $1, size: CGSize(width: 1, height: 1))) }
                .insetBy(dx: -width / 2, dy: -width / 2)
            return items.map { item in
                guard item.tool.isInk, envelope.intersects(item.visualBounds) else { return item }
                var erased = item
                let inv = item.transform.inverted()
                let stretch = (item.originalSize.width / item.frame.width + item.originalSize.height / item.frame.height) / 2
                erased.erasures.append(CanvasErasure(points: path.map { $0.applying(inv) }, width: width * stretch))
                return erased
            }
        case .move, .resize, .rotate:
            guard let initial = gesture.original, gesture.start != point else { return items }
            var edited = initial
            edited.detected = nil
            switch gesture.mode {
            case .move:
                edited.frame = session.confined(initial.frame.offsetBy(dx: point.x - gesture.start.x, dy: point.y - gesture.start.y))
            case .resize:
                let inv = initial.transform.inverted()
                let start = gesture.start.applying(inv), end = point.applying(inv)
                let width = max(1, initial.frame.width +
                    (end.x - start.x) * initial.frame.width / initial.originalSize.width)
                let height = max(1, initial.frame.height +
                    (end.y - start.y) * initial.frame.height / initial.originalSize.height)
                let c = cos(initial.angle), s = sin(initial.angle)
                let top = CGPoint.zero.applying(initial.transform)
                let side = min(max(width, height), CGFloat(min(session.frame.width, session.frame.height)))
                let w = initial.tool.solidSquare ? side : min(width, CGFloat(session.frame.width))
                let h = initial.tool.solidSquare ? side : min(height, CGFloat(session.frame.height))
                edited.frame = CGRect(x: top.x + (w * c - h * s - w) / 2, y: top.y + (w * s + h * c - h) / 2,
                                      width: w, height: h)
            case .rotate:
                let mid = initial.frame.editorCenter
                edited.angle = (initial.angle + atan2(point.y - mid.y, point.x - mid.x) -
                                atan2(gesture.start.y - mid.y, gesture.start.x - mid.x))
                    .truncatingRemainder(dividingBy: .pi * 2)
            default: break
            }
            return items.map { $0.id == edited.id ? edited : $0 }
        }
    }

    func createObject(_ gesture: ObjectDrag, end: CGPoint, tap: Bool) -> CanvasObject? {
        let start = gesture.start
        let tool = gesture.tool
        let fit = 1 / max(scroll.zoomScale, 0.01)
        let point = CGPoint(x: min(max(0, end.x), surface.bounds.maxX), y: min(max(0, end.y), surface.bounds.maxY))
        let path = gesture.points.isEmpty ? [start] : gesture.points
        var rect: CGRect
        if tool.isInk {
            rect = path.reduce(CGRect.null) { $0.union(CGRect(origin: $1, size: CGSize(width: 1, height: 1))) }
        } else if tap {
            let wide: CGFloat = tool == .text || tool == .frame ? 170 : 102
            let tall: CGFloat = tool.hasEndpoints ? 4 : tool.hasText && tool != .badge ? 90 : 54
            let width = (tool.solidSquare ? tall : wide) * fit, height = tall * fit
            rect = CGRect(x: start.x - width / 2, y: start.y - height / 2, width: width, height: height)
        } else {
            let w = max(1, abs(point.x - start.x)), h = max(1, abs(point.y - start.y))
            let side = min(max(w, h), surface.bounds.width, surface.bounds.height)
            let width = tool.solidSquare ? side : w, height = tool.solidSquare ? side : h
            rect = CGRect(x: point.x < start.x ? start.x - width : start.x,
                          y: point.y < start.y ? start.y - height : start.y, width: width, height: height)
        }
        if tool.isRegion { rect = rect.integral }
        rect = session.confined(rect)
        var item = CanvasObject(tool: tool, frame: rect, style: session.look(tool))
        item.id = gesture.id
        if tool.isInk { item.points = path.map { CGPoint(x: $0.x - rect.minX, y: $0.y - rect.minY) } }
        if tool.hasEndpoints && !tap {
            item.points = [start, point].map { CGPoint(x: $0.x - rect.minX, y: $0.y - rect.minY) }
        }
        if tool == .badge {
            item.number = (session.frame.objects.filter { $0.tool == .badge }.map(\.number).max() ?? 0) + 1
        }
        if tool == .frame { item.text = "Label" }
        if tool == .callout { item.text = "Note" }
        if tool == .text { item.text = "Text" }
        return item
    }

    func refreshTiles() {
        guard window != nil, !bounds.isEmpty else { return }
        let frame = session.frame
        let visible = surface.convert(bounds, from: self).intersection(surface.bounds).integral
        guard !visible.isEmpty else { return }
        let step = 512
        let firstX = Int(visible.minX) / step, firstY = Int(visible.minY) / step
        let lastX = (Int(visible.maxX) - 1) / step, lastY = (Int(visible.maxY) - 1) / step
        var wanted = Set<EditorViewportTile>()
        if firstX <= lastX && firstY <= lastY && (lastX - firstX + 1) * (lastY - firstY + 1) <= 36 {
            for row in firstY...lastY {
                for column in firstX...lastX {
                    let x = step * column, y = step * row
                    wanted.insert(EditorViewportTile(x: x, y: y, width: min(step, frame.width - x),
                                                      height: min(step, frame.height - y)))
                }
            }
        }
        let native = frame.tile == nil ? [] : wanted
        if nativeKey != native {
            nativeKey = native
            nativeWork?.cancel()
            paint.sourceTiles = paint.sourceTiles.filter { native.contains($0.key) }
            nativeWork = load(native.filter { paint.sourceTiles[$0] == nil }, frame: frame, raster: nil)
        }
        let regions = frame.objects.filter { $0.tool.isRegion && $0.tool != .cover }
        var filters = Set<EditorViewportTile>()
        var limited = false
        for region in regions {
            let clipped = region.visualBounds.intersection(visible).intersection(frame.bounds).integral
            guard clipped.width >= 1, clipped.height >= 1 else { continue }
            for row in Int(clipped.minY) / step...(Int(clipped.maxY) - 1) / step {
                for column in Int(clipped.minX) / step...(Int(clipped.maxX) - 1) / step {
                    let x = step * column, y = step * row
                    filters.insert(EditorViewportTile(x: x, y: y, width: min(step, frame.width - x),
                                                       height: min(step, frame.height - y)))
                    if filters.count > 36 {
                        limited = true
                        break
                    }
                }
                if limited { break }
            }
            if limited { break }
        }
        if limited { filters.removeAll() }
        if effectOverview != limited {
            effectOverview = limited
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.session.previewNote = self.effectOverview ? "Zoom in to preview blur and pixelation." : nil
            }
        }
        let revision = session.revision
        if filters != effectsKey || revision != effectsRevision {
            effectWork?.cancel()
            if effectsRevision == revision {
                paint.effectTiles = paint.effectTiles.filter { filters.contains($0.key) }
            } else { paint.effectTiles.removeAll() }
            effectsRevision = revision
            effectsKey = filters
            effectWork = load(filters.filter { paint.effectTiles[$0] == nil }, frame: frame, raster: EditorRaster(frame))
        }
    }

    func load(_ tiles: Set<EditorViewportTile>, frame: EditorFrame, raster: EditorRaster?) -> Task<Void, Never>? {
        guard !tiles.isEmpty else { return nil }
        return Task { [weak self] in
            for tile in tiles.sorted(by: { ($0.y, $0.x) < ($1.y, $1.x) }) {
                guard !Task.isCancelled else { return }
                let job = Task.detached(priority: .userInitiated) { () throws -> CGImage in
                    try Task.checkCancellation()
                    if let raster { return try raster.tile(tile.rect, read: frame.read) }
                    return try frame.read(tile.rect)
                }
                let result = await withTaskCancellationHandler {
                    await job.result
                } onCancel: {
                    job.cancel()
                }
                guard !Task.isCancelled, let self else { return }
                if case let .success(image) = result {
                    if raster == nil { paint.sourceTiles[tile] = image }
                    else { paint.effectTiles[tile] = image }
                    paint.setNeedsDisplay()
                }
            }
        }
    }
}
