package app.miraclescroll.editor

import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

internal enum class EditorTool(val label: String) {
  SELECT("Select"), PAN("Pan"),
  RECTANGLE("Rectangle"), ROUNDED_RECTANGLE("Rounded rectangle"), CIRCLE("Circle"),
  ELLIPSE("Ellipse"), LINE("Line"), ARROW("Arrow"), POLYGON("Polygon"),
  PENCIL("Pencil"), MARKER("Marker"), HIGHLIGHTER("Highlighter"), ERASER("Eraser"),
  BADGE("Numbered badge"), CALLOUT("Callout"), FRAME("Labeled frame"), POINTER("Pointer"), TEXT("Custom text"),
  BLUR("Gaussian blur"), PIXELATE("Pixelate"), COVER("Opaque cover");

  val isInk get() = this in PENCIL..HIGHLIGHTER
  val isRegion get() = this in BLUR..COVER
  val hasText get() = this in BADGE..TEXT && this != POINTER
}

internal data class EditorPoint(val x: Float, val y: Float) {
  fun distance(other: EditorPoint) = hypot(x - other.x, y - other.y)
}

internal data class EditorFrame(val left: Float, val top: Float, val width: Float, val height: Float) {
  val right get() = left + width
  val bottom get() = top + height
  val center get() = EditorPoint(left + width / 2, top + height / 2)
  val rect get() = RectF(left, top, right, bottom)

  fun moved(dx: Float, dy: Float) = copy(left = left + dx, top = top + dy)

  companion object {
    fun between(a: EditorPoint, b: EditorPoint, square: Boolean = false): EditorFrame {
      val side = maxOf(abs(b.x - a.x), abs(b.y - a.y), 1f)
      val x = if (square) a.x + if (b.x < a.x) -side else side else b.x
      val y = if (square) a.y + if (b.y < a.y) -side else side else b.y
      return EditorFrame(minOf(a.x, x), minOf(a.y, y),
        abs(x - a.x).coerceAtLeast(1f), abs(y - a.y).coerceAtLeast(1f))
    }

    fun padded(bounds: EditorFrame, padding: Int, width: Int, height: Int): EditorFrame {
      val left = (bounds.left - padding).coerceAtLeast(0f)
      val top = (bounds.top - padding).coerceAtLeast(0f)
      return EditorFrame(left, top, (bounds.right + padding).coerceAtMost(width.toFloat()) - left,
        (bounds.bottom + padding).coerceAtMost(height.toFloat()) - top)
    }
  }
}

internal enum class EditorFont(val label: String, val family: String) {
  SANS("Sans serif", "sans-serif"), SERIF("Serif", "serif"), MONO("Monospace", "monospace"),
  CONDENSED("Condensed", "sans-serif-condensed")
}

internal enum class EditorAlignment(val label: String) { LEFT("Left"), CENTER("Center"), RIGHT("Right") }

internal data class EditorStyle(
  val color: Int = 0xff1688f0.toInt(),
  val opacity: Float = 1f,
  val stroke: Float = 6f,
  val fill: Int? = null,
  val intensity: Int = 18,
  val sides: Int = 5,
  val font: EditorFont = EditorFont.SANS,
  val fontSize: Float = 42f,
  val bold: Boolean = false,
  val italic: Boolean = false,
  val underline: Boolean = false,
  val strike: Boolean = false,
  val alignment: EditorAlignment = EditorAlignment.LEFT,
  val lineSpacing: Float = 1f,
  val background: Int? = null,
  val outline: Int? = null,
  val shadow: Int? = null
) {
  companion object {
    fun forTool(tool: EditorTool) = when (tool) {
      EditorTool.PENCIL -> EditorStyle(stroke = 4f)
      EditorTool.MARKER -> EditorStyle(stroke = 14f, opacity = .82f)
      EditorTool.HIGHLIGHTER -> EditorStyle(color = 0xffffdf21.toInt(), stroke = 28f, opacity = .44f)
      EditorTool.ERASER -> EditorStyle(stroke = 28f)
      EditorTool.COVER -> EditorStyle(color = Color.BLACK)
      EditorTool.BLUR -> EditorStyle(intensity = 7)
      EditorTool.BADGE, EditorTool.CALLOUT -> EditorStyle(color = Color.WHITE, background = 0xff176cd8.toInt(),
        bold = true, alignment = EditorAlignment.CENTER)
      EditorTool.FRAME -> EditorStyle(background = 0xffe7f3ff.toInt(), bold = true)
      else -> EditorStyle()
    }
  }
}

/** Each polyline is in the object's original local pixel grid. Transforming the object also transforms its ink. */
internal data class EditorErasure(val points: List<EditorPoint>, val width: Float)

internal data class EditorObject(
  val id: Long,
  val tool: EditorTool,
  val frame: EditorFrame,
  val style: EditorStyle = EditorStyle.forTool(tool),
  val rotation: Float = 0f,
  val localWidth: Float = frame.width,
  val localHeight: Float = frame.height,
  val points: List<EditorPoint> = emptyList(),
  val erasures: List<EditorErasure> = emptyList(),
  val text: String = "",
  val number: Int = 1,
  val detection: EditorFrame? = null,
  val padding: Int = 0,
  // Keep the original OCR match reserved even when a manual transform clears the padding anchor.
  val manuallyAdjustedDetection: EditorFrame? = null
) {
  fun matrix(): Matrix = Matrix().apply {
    setScale(frame.width / localWidth, frame.height / localHeight)
    postTranslate(frame.left, frame.top)
    postRotate(rotation, frame.center.x, frame.center.y)
  }

  fun local(point: EditorPoint): EditorPoint {
    val inverse = Matrix()
    matrix().invert(inverse)
    val coordinates = floatArrayOf(point.x, point.y)
    inverse.mapPoints(coordinates)
    return EditorPoint(coordinates[0], coordinates[1])
  }

  fun source(point: EditorPoint): EditorPoint {
    val coordinates = floatArrayOf(point.x, point.y)
    matrix().mapPoints(coordinates)
    return EditorPoint(coordinates[0], coordinates[1])
  }

  fun bounds(): Rect {
    val padding = if (tool.isRegion) 0f else maxOf(style.stroke * 2,
      if (tool.hasText) style.fontSize * 0.5f else 2f)
    val out = RectF(-padding, -padding, localWidth + padding, localHeight + padding)
    matrix().mapRect(out)
    return Rect(floor(out.left).toInt(), floor(out.top).toInt(), ceil(out.right).toInt(), ceil(out.bottom).toInt())
  }

  fun hit(source: EditorPoint, tolerance: Float): Boolean {
    val point = local(source)
    val localTolerance = tolerance * maxOf(localWidth / frame.width, localHeight / frame.height)
    if (tool.isInk || tool == EditorTool.LINE || tool == EditorTool.ARROW || tool == EditorTool.POINTER) {
      val path = points.ifEmpty { listOf(EditorPoint(0f, 0f), EditorPoint(localWidth, localHeight)) }
      val hit = path.zipWithNext().any { (a, b) -> point.distanceToSegment(a, b) <= localTolerance + style.stroke / 2 } ||
        (path.size == 1 && point.distance(path.first()) <= localTolerance + style.stroke / 2)
      return hit && erasures.none { erase ->
        erase.points.zipWithNext().any { (a, b) -> point.distanceToSegment(a, b) < erase.width / 2 } ||
          (erase.points.size == 1 && point.distance(erase.points.first()) < erase.width / 2)
      }
    }
    return point.x in -localTolerance..localWidth + localTolerance && point.y in -localTolerance..localHeight + localTolerance
  }
}

private fun EditorPoint.distanceToSegment(a: EditorPoint, b: EditorPoint): Float {
  val dx = b.x - a.x
  val dy = b.y - a.y
  val span = dx * dx + dy * dy
  if (span == 0f) return distance(a)
  val t = (((x - a.x) * dx + (y - a.y) * dy) / span).coerceIn(0f, 1f)
  return hypot(x - a.x - t * dx, y - a.y - t * dy)
}

/** Gesture and scan previews stay outside the undo history until committed. */
internal class EditorObjects {
  private data class Snapshot(val items: List<EditorObject>, val selection: Long?)
  private val past = ArrayDeque<Snapshot>()
  private val future = ArrayDeque<Snapshot>()
  private var nextId = 1L
  var onCommit: (() -> Unit)? = null
  var revision = 0L
    private set
  var items: List<EditorObject> = emptyList()
    private set
  var selectedId: Long? = null
  val selected get() = items.firstOrNull { it.id == selectedId }
  val canUndo get() = past.isNotEmpty()
  val canRedo get() = future.isNotEmpty()

  fun newId(): Long = nextId++

  fun commit(next: List<EditorObject>, selection: Long? = selectedId) {
    val changed = next != items
    if (changed) {
      past.addLast(Snapshot(items, selectedId))
      future.clear()
      items = next.toList()
      revision++
    }
    selectedId = selection?.takeIf { id -> items.any { it.id == id } }
    if (changed) onCommit?.invoke()
  }

  fun replace(item: EditorObject) {
    val next = items.map { original ->
      if (original.id != item.id || original == item) original
      else item.copy(manuallyAdjustedDetection = original.manuallyAdjustedDetection ?: original.detection)
    }
    commit(next, item.id)
  }

  fun delete() = commit(items.filterNot { it.id == selectedId }, null)

  fun duplicate(dx: Float, dy: Float, confine: (EditorFrame) -> EditorFrame = { it }) {
    val item = selected ?: return
    val copy = item.copy(id = newId(), frame = confine(item.frame.moved(dx, dy)), detection = null,
      manuallyAdjustedDetection = null)
    val next = items.toMutableList()
    next.add(next.indexOf(item) + 1, copy)
    commit(next, copy.id)
  }

  fun reorder(forward: Boolean) {
    val index = items.indexOfFirst { it.id == selectedId }
    if (index < 0) return
    val item = items[index]
    val range = if (forward) (index + 1) until items.size else (index - 1) downTo 0
    // Regions are composed over every annotation and an opaque cover always wins an overlap.
    val target = range.firstOrNull {
      items[it].tool.isRegion == item.tool.isRegion && (items[it].tool == EditorTool.COVER) == (item.tool == EditorTool.COVER)
    } ?: return
    val next = items.toMutableList()
    next.removeAt(index)
    next.add(target, item)
    commit(next, item.id)
  }

  fun undo() {
    val previous = past.removeLastOrNull() ?: return
    future.addLast(Snapshot(items, selectedId))
    items = previous.items
    revision++
    selectedId = previous.selection
  }

  fun redo() {
    val next = future.removeLastOrNull() ?: return
    past.addLast(Snapshot(items, selectedId))
    items = next.items
    revision++
    selectedId = next.selection
  }
}
