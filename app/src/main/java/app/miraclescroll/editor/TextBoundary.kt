package app.miraclescroll.editor

import app.miraclescroll.editor.text.InkRect
import kotlin.math.abs

/** A selection always belongs to one continuous strip of the original image. */
internal data class TextBoundary(
  val limits: InkRect,
  val initial: InkRect,
  val box: InkRect = initial
) {
  val unchanged get() = box == initial

  init {
    require(limits.encloses(initial) && limits.encloses(box))
  }

  fun propose(detected: InkRect): TextBoundary {
    val clipped = InkRect(maxOf(limits.left, detected.left), maxOf(limits.top, detected.top),
      minOf(limits.right, detected.right), minOf(limits.bottom, detected.bottom))
    return if (limits.encloses(clipped)) TextBoundary(limits, clipped) else this
  }

  /** -1 moves the leading edge, +1 the trailing edge, 0 neither. Two zeroes translate. */
  data class Grip(val horizontal: Int, val vertical: Int)

  fun drag(grip: Grip, dx: Int, dy: Int, snap: Int): TextBoundary {
    val moving = grip.horizontal == 0 && grip.vertical == 0
    fun edge(value: Int, delta: Int, guide: Int, low: Int, high: Int): Int {
      val next = (value + delta).coerceIn(low, high)
      // Only catch a returning edge. Small adjustments away from the guide stay possible.
      return if (guide in low..high && abs(next - guide) <= snap && abs(value - guide) > snap) guide else next
    }
    val w = minOf(8, box.width)
    val h = minOf(8, box.height)
    val x = if (moving) dx.coerceIn(limits.left - box.left, limits.right - box.right) else 0
    val y = if (moving) dy.coerceIn(limits.top - box.top, limits.bottom - box.bottom) else 0
    return copy(box = InkRect(
      if (grip.horizontal < 0) edge(box.left, dx, initial.left, limits.left, box.right - w) else box.left + x,
      if (grip.vertical < 0) edge(box.top, dy, initial.top, limits.top, box.bottom - h) else box.top + y,
      if (grip.horizontal > 0) edge(box.right, dx, initial.right, box.left + w, limits.right) else box.right + x,
      if (grip.vertical > 0) edge(box.bottom, dy, initial.bottom, box.top + h, limits.bottom) else box.bottom + y
    ))
  }

  companion object {
    fun at(width: Int, kept: List<CropRows>, x: Int, y: Int): TextBoundary? {
      if (x !in 0 until width) return null
      val rows = kept.firstOrNull { y in it.top until it.bottom } ?: return null
      val w = (width / 4).coerceIn(96, 512).coerceAtMost(width)
      val h = (width / 16).coerceIn(32, 144).coerceAtMost(rows.height)
      val left = (x - w / 2).coerceIn(0, width - w)
      val top = (y - h / 2).coerceIn(rows.top, rows.bottom - h)
      return TextBoundary(InkRect(0, rows.top, width, rows.bottom), InkRect(left, top, left + w, top + h))
    }
  }
}

internal fun InkRect.encloses(other: InkRect) =
  other.width > 0 && other.height > 0 && other.left >= left && other.right <= right &&
    other.top >= top && other.bottom <= bottom
