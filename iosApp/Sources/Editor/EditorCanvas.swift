import SwiftUI
import ScrollCore

struct EditorCanvas: UIViewRepresentable {
    let session: EditorSession
    let selection: CGRect?
    let onText: (CGPoint) -> Void

    func makeUIView(context: Context) -> EditorViewport {
        EditorViewport(session: session)
    }

    func updateUIView(_ view: EditorViewport, context: Context) {
        view.update(frame: session.frame, jump: session.jump, selection: selection, onText: onText)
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
        let image = session.frame.image
        surface.frame = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        scroll.addSubview(surface)
        scroll.contentSize = surface.bounds.size
        paint.isUserInteractionEnabled = false
        paint.isOpaque = false
        paint.contentMode = .redraw
        addSubview(paint)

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
                onText: @escaping (CGPoint) -> Void) {
        self.onText = onText
        paint.document = frame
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
        paint.setNeedsDisplay()
    }

    @objc private func zoomAt(_ gesture: UITapGestureRecognizer) {
        let point = gesture.location(in: surface)
        let next = scroll.zoomScale > fit * 1.01 ? fit : max(1, fit * 2)
        session.overview = false
        center(at: point, zoom: next)
    }

    @objc private func selectAt(_ gesture: UITapGestureRecognizer) {
        let point = gesture.location(in: surface)
        guard paint.selection == nil else { return }
        if session.overview, point.y >= 0, point.y < surface.bounds.height {
            session.navigate(.row(Int32(point.y)))
            return
        }
        guard surface.bounds.contains(point) else { return }
        let frame = session.frame
        if frame.tool == .text {
            onText?(point)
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
        guard textDrag == nil, drag == nil else { return false }
        let point = touch.location(in: paint)
        textHit = paint.textGrip(at: point)
        hit = paint.grip(at: point)
        return hit != nil || textHit != nil
    }

    @objc private func adjust(_ pan: UIPanGestureRecognizer) {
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
        if window == nil, textDrag != nil { finishTextDrag(cancelled: true) }
        if window == nil, drag != nil { finishDrag(cancelled: true) }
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
