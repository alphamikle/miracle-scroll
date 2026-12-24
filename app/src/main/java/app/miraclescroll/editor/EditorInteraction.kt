package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Interprets one pointer in the immutable source coordinate system. */
internal class EditorInteraction(
  val document: EditorObjects,
  private val density: Float,
  private val sourceWidth: Int,
  private val sourceHeight: Int,
  private val styleFor: (EditorTool) -> EditorStyle,
  private val changed: (Boolean) -> Unit,
  private val created: (EditorObject) -> Unit
) {
  private enum class Action { CREATE, MOVE, RESIZE, ROTATE, ERASE }
  private class Drag(
    val action: Action, val start: EditorPoint, val id: Long, val original: EditorObject?, val tool: EditorTool
  ) {
    val points = ArrayList<EditorPoint>().apply { add(start) }
    var last = start
  }

  var tool: EditorTool? = null
    set(value) {
      if (field != value) cancel()
      field = value
    }
  var pickColor: ((EditorPoint) -> Unit)? = null
    set(value) {
      if (value != null) cancel()
      field = value
    }
  private var drag: Drag? = null
  private var draft: EditorObject? = null
  private var erased: List<EditorObject>? = null
  var eraserPosition: EditorPoint? = null
    private set
  val isActive get() = tool != null || pickColor != null
  val isEditing get() = drag != null
  val items: List<EditorObject>
    get() {
      erased?.let { return it }
      val current = draft ?: return document.items
      if (drag?.action == Action.CREATE) return document.items + current
      return document.items.map { if (it.id == current.id) current else it }
    }

  fun down(raw: EditorPoint, scale: Float): Boolean {
    if (pickColor != null) return inside(raw)
    val current = tool ?: return false
    if (current == EditorTool.PAN) return false
    val selected = document.selected
    if (selected != null) {
      val resize = resizeHandle(selected)
      val rotate = rotateHandle(selected, scale)
      val hit = 24 * density / scale
      if (raw.distance(resize) <= hit && raw.distance(resize) <= raw.distance(rotate)) {
        drag = Drag(Action.RESIZE, raw, selected.id, selected, selected.tool)
        return true
      }
      if (raw.distance(rotate) <= hit) {
        drag = Drag(Action.ROTATE, raw, selected.id, selected, selected.tool)
        return true
      }
    }
    if (!inside(raw)) return false
    when (current) {
      EditorTool.SELECT -> {
        val hit = document.items.asReversed()
          .sortedByDescending { if (it.tool == EditorTool.COVER) 2 else if (it.tool.isRegion) 1 else 0 }
          .firstOrNull { it.hit(raw, 8 * density / scale) }
        document.selectedId = hit?.id
        if (hit == null) {
          changed(false)
          return false
        }
        drag = Drag(Action.MOVE, raw, hit.id, hit, hit.tool)
      }
      EditorTool.ERASER -> {
        val id = document.selectedId ?: 0
        drag = Drag(Action.ERASE, raw, id, null, current)
        eraserPosition = raw
        erased = erase(listOf(raw), styleFor(EditorTool.ERASER).stroke)
      }
      else -> {
        document.selectedId = null
        drag = Drag(Action.CREATE, raw, document.newId(), null, current)
      }
    }
    changed(false)
    return true
  }

  fun move(raw: EditorPoint, scale: Float) {
    val gesture = drag ?: return
    val position = if (gesture.action == Action.CREATE || gesture.action == Action.ERASE) clamp(raw) else raw
    gesture.last = position
    if (gesture.action == Action.ERASE || gesture.tool.isInk && gesture.action == Action.CREATE) {
      accumulate(gesture.points, position, scale)
    }
    when (gesture.action) {
      Action.CREATE -> draft = create(gesture, scale, tap = false)
      Action.MOVE -> draft = gesture.original?.let {
        val moved = it.frame.moved(position.x - gesture.start.x, position.y - gesture.start.y)
        if (moved == it.frame) it else it.copy(frame = onImage(moved), detection = null)
      }
      Action.RESIZE -> draft = gesture.original?.let { resized(it, gesture.start, position) }
      Action.ROTATE -> draft = gesture.original?.let {
        val center = it.frame.center
        val radians = atan2(position.y - center.y, position.x - center.x) -
          atan2(gesture.start.y - center.y, gesture.start.x - center.x)
        if (radians == 0f) it else it.copy(rotation = (it.rotation + radians * 180f / PI.toFloat()) % 360f,
          detection = null)
      }
      Action.ERASE -> {
        eraserPosition = position
        erased = erase(gesture.points, styleFor(EditorTool.ERASER).stroke)
      }
    }
    changed(false)
  }

  fun up(point: EditorPoint, scale: Float, allowColor: Boolean = true) {
    val color = pickColor
    if (color != null) {
      if (allowColor && inside(point)) color(point)
      return
    }
    val gesture = drag ?: return
    if (gesture.last != point) move(point, scale)
    val replacement = draft
    val erasures = erased
    clear()
    when (gesture.action) {
      Action.CREATE -> {
        val tap = gesture.start.distance(gesture.last) * scale < 7 * density && !gesture.tool.isInk
        val item = if (tap || replacement == null) create(gesture, scale, tap) else replacement
        if (item != null) {
          document.commit(document.items + item, item.id)
          changed(true)
          created(item)
          return
        }
      }
      Action.ERASE -> if (erasures != null) document.commit(erasures)
      else -> if (replacement != null) document.replace(replacement)
    }
    changed(true)
  }

  fun cancel() {
    if (drag == null) return
    clear()
    changed(false)
  }

  fun click(point: EditorPoint, scale: Float): Boolean {
    if (!down(point, scale)) return false
    up(point, scale)
    return true
  }

  fun drawSelection(canvas: Canvas, left: Double, top: Double, scale: Float, accent: Int) {
    fun x(value: Float) = (left + value * scale).toFloat()
    fun y(value: Float) = (top + value * scale).toFloat()
    val proof = Paint(Paint.ANTI_ALIAS_FLAG)
    eraserPosition?.let { cursor ->
      proof.color = accent
      proof.style = Paint.Style.STROKE
      proof.strokeWidth = 2 * density
      canvas.drawCircle(x(cursor.x), y(cursor.y), maxOf(5 * density, styleFor(EditorTool.ERASER).stroke * scale / 2), proof)
    }
    val item = draft ?: document.selected ?: return
    val corners = listOf(EditorPoint(0f, 0f), EditorPoint(item.localWidth, 0f),
      EditorPoint(item.localWidth, item.localHeight), EditorPoint(0f, item.localHeight)).map(item::source)
    val border = Path().apply {
      moveTo(x(corners[0].x), y(corners[0].y))
      for (corner in corners.drop(1)) lineTo(x(corner.x), y(corner.y))
      close()
    }
    proof.style = Paint.Style.STROKE
    proof.color = Color.WHITE
    proof.strokeWidth = 3.5f * density
    canvas.drawPath(border, proof)
    proof.color = accent
    proof.strokeWidth = 1.5f * density
    canvas.drawPath(border, proof)
    if (drag?.action == Action.CREATE) return
    val center = item.source(EditorPoint(item.localWidth / 2, 0f))
    val rotate = rotateHandle(item, scale)
    canvas.drawLine(x(center.x), y(center.y), x(rotate.x), y(rotate.y), proof)
    fun knob(point: EditorPoint, round: Boolean) {
      val cx = x(point.x)
      val cy = y(point.y)
      val r = 6.5f * density
      val box = RectF(cx - r, cy - r, cx + r, cy + r)
      proof.color = Color.WHITE
      proof.style = Paint.Style.FILL
      if (round) canvas.drawOval(box, proof) else canvas.drawRoundRect(box, density, density, proof)
      proof.color = accent
      proof.style = Paint.Style.STROKE
      if (round) canvas.drawOval(box, proof) else canvas.drawRoundRect(box, density, density, proof)
    }
    knob(rotate, round = true)
    knob(resizeHandle(item), round = false)
  }

  private fun clear() {
    drag = null
    draft = null
    erased = null
    eraserPosition = null
  }

  private fun inside(p: EditorPoint) = p.x >= 0 && p.x < sourceWidth && p.y >= 0 && p.y < sourceHeight
  private fun clamp(p: EditorPoint) = EditorPoint(p.x.coerceIn(0f, sourceWidth.toFloat()),
    p.y.coerceIn(0f, sourceHeight.toFloat()))

  fun onImage(frame: EditorFrame): EditorFrame {
    val width = frame.width.coerceIn(1f, sourceWidth.toFloat())
    val height = frame.height.coerceIn(1f, sourceHeight.toFloat())
    return EditorFrame(frame.left.coerceIn(0f, sourceWidth - width),
      frame.top.coerceIn(0f, sourceHeight - height), width, height)
  }

  private fun accumulate(points: MutableList<EditorPoint>, point: EditorPoint, scale: Float) {
    if (point.distance(points.last()) < maxOf(.6f, 1.2f * density / scale)) return
    if (points.size >= 8192) {
      for (i in 1 until points.size / 2) points[i] = points[2 * i]
      points.subList(points.size / 2, points.size).clear()
    }
    points.add(point)
  }

  private fun create(gesture: Drag, scale: Float, tap: Boolean): EditorObject? {
    val tool = gesture.tool
    val style = styleFor(tool)
    val start = gesture.start
    val end = gesture.last
    val frame = if (tool.isInk) {
      val points = gesture.points
      EditorFrame(points.minOf { it.x }, points.minOf { it.y },
        (points.maxOf { it.x } - points.minOf { it.x }).coerceAtLeast(1f),
        (points.maxOf { it.y } - points.minOf { it.y }).coerceAtLeast(1f))
    } else if (tap) {
      val unit = (density / scale).coerceAtLeast(.5f)
      val w = when (tool) {
        EditorTool.BADGE -> 52
        EditorTool.TEXT, EditorTool.FRAME -> 175
        else -> 98
      } * unit
      val h = when (tool) {
        EditorTool.BADGE -> 52
        EditorTool.TEXT, EditorTool.FRAME, EditorTool.CALLOUT -> 94
        EditorTool.LINE, EditorTool.ARROW, EditorTool.POINTER -> 3
        else -> 54
      } * unit
      val side = if (tool == EditorTool.CIRCLE) h else w
      onImage(EditorFrame(start.x - side / 2, start.y - h / 2, side, h))
    } else {
      if (start == end) return null
      val bounds = EditorFrame.between(start, end, tool == EditorTool.CIRCLE || tool == EditorTool.BADGE)
      if (tool.isRegion) {
        val x = floor(bounds.left)
        val y = floor(bounds.top)
        onImage(EditorFrame(x, y, kotlin.math.ceil(bounds.right) - x, kotlin.math.ceil(bounds.bottom) - y))
      } else if (tool == EditorTool.CIRCLE || tool == EditorTool.BADGE) {
        val side = minOf(bounds.width, sourceWidth.toFloat(), sourceHeight.toFloat())
        onImage(bounds.copy(width = side, height = side))
      } else bounds
    }
    val points = when {
      tool.isInk -> gesture.points.map { EditorPoint(it.x - frame.left, it.y - frame.top) }
      !tap && (tool == EditorTool.LINE || tool == EditorTool.ARROW || tool == EditorTool.POINTER) ->
        listOf(EditorPoint(start.x - frame.left, start.y - frame.top), EditorPoint(end.x - frame.left, end.y - frame.top))
      else -> emptyList()
    }
    val number = if (tool == EditorTool.BADGE) (document.items.filter { it.tool == EditorTool.BADGE }
      .maxOfOrNull { it.number } ?: 0) + 1 else 1
    return EditorObject(gesture.id, tool, frame, style, points = points,
      text = when (tool) {
        EditorTool.FRAME -> "Label"
        EditorTool.CALLOUT -> "Note"
        EditorTool.TEXT -> "Text"
        else -> ""
      }, number = number)
  }

  private fun erase(points: List<EditorPoint>, width: Float): List<EditorObject> {
    val span = RectF(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
    span.inset(-width / 2, -width / 2)
    return document.items.map { item ->
      if (!item.tool.isInk || !RectF.intersects(span, RectF(item.bounds()))) return@map item
      val localPoints = points.map(item::local)
      val localWidth = width * (item.localWidth / item.frame.width + item.localHeight / item.frame.height) / 2
      item.copy(erasures = item.erasures + EditorErasure(localPoints, localWidth))
    }
  }

  private fun resizeHandle(item: EditorObject) = item.source(EditorPoint(item.localWidth, item.localHeight))

  private fun rotateHandle(item: EditorObject, scale: Float): EditorPoint {
    val top = item.source(EditorPoint(item.localWidth / 2, 0f))
    val angle = item.rotation * PI.toFloat() / 180
    val distance = 32 * density / scale
    return EditorPoint(top.x + sin(angle) * distance, top.y - cos(angle) * distance)
  }

  private fun resized(item: EditorObject, start: EditorPoint, end: EditorPoint): EditorObject {
    if (start == end) return item
    val anchor = item.source(EditorPoint(0f, 0f))
    val dx = end.x - start.x
    val dy = end.y - start.y
    val angle = item.rotation * PI.toFloat() / 180
    val ux = cos(angle)
    val uy = sin(angle)
    var w = (item.frame.width + dx * ux + dy * uy).coerceIn(1f, sourceWidth.toFloat())
    var h = (item.frame.height - dx * uy + dy * ux).coerceIn(1f, sourceHeight.toFloat())
    if (item.tool == EditorTool.CIRCLE || item.tool == EditorTool.BADGE) {
      w = maxOf(w, h).coerceAtMost(minOf(sourceWidth, sourceHeight).toFloat())
      h = w
    }
    val cx = anchor.x + (w * ux - h * uy) / 2
    val cy = anchor.y + (w * uy + h * ux) / 2
    return item.copy(frame = EditorFrame(cx - w / 2, cy - h / 2, w, h), detection = null)
  }
}
