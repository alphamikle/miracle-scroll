package app.miraclescroll.editor.text

import android.graphics.Rect
import android.text.TextPaint
import app.miraclescroll.editor.CropRows
import app.miraclescroll.editor.CutoutGeometry
import kotlin.math.ceil
import kotlin.math.floor

/** Never carry a removed or partially visible string into the index of the new image. */
internal fun exportedRegions(
  regions: List<TextRegion>, edits: List<TextEdit>, rows: List<CropRows>, topInset: Int
): List<TextRegion> {
  val kept = CutoutGeometry.union(0, Int.MAX_VALUE, rows)
  if (kept.isEmpty()) return emptyList()
  // A resized selection paints over the previous edit. Apply the same ordering
  // to the index, including an erasure that adds no replacement of its own.
  val next = regions.toMutableList()
  for (edit in edits) {
    next.removeAll { edit.erases(it) }
    edit.replacementRegion()?.let { next.add(it) }
  }
  return next.mapNotNull { region ->
    var outputTop = topInset
    for (range in kept) {
      if (region.bounds.top >= range.top && region.bounds.bottom <= range.bottom) {
        return@mapNotNull region.translated(0, outputTop - range.top)
      }
      outputTop += range.height
    }
    null
  }
}

/** Check actual erased or overdrawn pixels independently of word grouping. */
internal fun TextEdit.erases(region: TextRegion): Boolean {
  val original = template.region
  if (original == region) return true
  val patch = template.bounds
  if (!Rect.intersects(patch, region.bounds)) return false
  val mask = template.clearedPixels
  return region.lines.ifEmpty { listOf(region.bounds) }.any { line ->
    val overlap = Rect(line)
    if (!overlap.intersect(patch)) return@any false
    if (mask == null) {
      return@any original.lines.ifEmpty { listOf(original.bounds) }.any { Rect.intersects(it, overlap) }
    }
    overlap.offset(-patch.left, -patch.top)
    val row = IntArray(overlap.width())
    for (y in overlap.top until overlap.bottom) {
      val start = y * patch.width() + overlap.left
      val cleared = mask.nextSetBit(start)
      if (cleared >= 0 && cleared < start + overlap.width()) return@any true
      // The sparse patch also includes newly drawn letters outside the old ink.
      bitmap.getPixels(row, 0, row.size, overlap.left, y, row.size, 1)
      if (row.any { it ushr 24 != 0 }) return@any true
    }
    false
  }
}

internal fun TextEdit.replacementRegion(): TextRegion? {
  if (text.isBlank()) return null
  val t = template
  val layout = patchLayout(text, TextPaint(t.paint), t.layoutWidth, t.alignment, t.lineSpacing)
  val x = t.bounds.left + t.insetLeft
  val y = t.bounds.top + t.insetTop
  val lines = (0 until layout.lineCount).mapNotNull { line ->
    Rect(x + floor(layout.getLineLeft(line)).toInt(), y + layout.getLineTop(line),
      x + ceil(layout.getLineRight(line)).toInt(), y + layout.getLineBottom(line))
      .takeIf { it.intersect(t.bounds) && !it.isEmpty }
  }
  if (lines.isEmpty()) return null
  return t.region.copy(text = text, bounds = Rect(t.bounds), textSizePx = t.paint.textSize,
    lines = lines, color = t.paint.color, confidence = 1f, captured = true, maxLines = t.maxLines)
}
