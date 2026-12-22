package app.miraclescroll.editor

import kotlin.math.abs

/** A separately editable slot. Its native row interval is [top, bottom). */
data class Cutout(val id: Int, val top: Int, val bottom: Int) {
  fun movedTo(row: Int, sourceHeight: Int): Cutout {
    val height = bottom - top
    val start = row.coerceIn(0, sourceHeight - height)
    return copy(top = start, bottom = start + height)
  }
}

data class CropRows(val top: Int, val bottom: Int) {
  val height: Int get() = bottom - top
}

/** All row intervals are half-open, in native pixels. */
class CropPlan(top: Int, bottom: Int, cutouts: List<Cutout>, signatureHeight: Int) {
  val keptRows = CutoutGeometry.kept(top, bottom, cutouts)
  val keptHeight = keptRows.sumOf { it.height }
  val outputHeight = if (keptHeight == 0) 0L else keptHeight.toLong() + signatureHeight
}

object CutoutGeometry {
  const val MAX_CUTOUTS = 5

  /** Choose the nearest available gap in the visible portion of the crop. */
  fun place(id: Int, start: Int, end: Int, preferredHeight: Int, cutouts: List<Cutout>): Cutout {
    require(start >= 0 && end > start)
    val span = end - start
    val size = maxOf(span / 8, preferredHeight).coerceIn(1, maxOf(1, span / 5))
    val gaps = kept(start, end, cutouts)
    val center = start + span / 2.0
    val gap = gaps.filter { it.height >= size }.minByOrNull { abs(it.top + it.height / 2.0 - center) }
      ?: gaps.maxByOrNull { it.height }
    if (gap != null) {
      val length = minOf(size, gap.height)
      val row = gap.top + (gap.height - length) / 2
      return Cutout(id, row, row + length)
    }
    val offset = ((span - size).toLong() * (2 * id + 1) / (2 * MAX_CUTOUTS)).toInt()
    return Cutout(id, start + offset, start + offset + size)
  }

  /** Retain at least one row, even when an adjustment exceeds the image height. */
  fun clampBoundary(row: Long, topEdge: Boolean, start: Int, end: Int, sourceHeight: Int): Int =
    if (topEdge) row.coerceIn(0L, (end - 1).toLong()).toInt()
    else row.coerceIn((start + 1).toLong(), sourceHeight.toLong()).toInt()

  fun kept(top: Int, bottom: Int, cutouts: List<Cutout>): List<CropRows> {
    val first = maxOf(0, top)
    if (first >= bottom) return emptyList()
    if (cutouts.isEmpty()) return listOf(CropRows(first, bottom))

    val removed = union(first, bottom, cutouts.map { CropRows(it.top, it.bottom) })
    return buildList {
      var next = first
      for (range in removed) {
        if (next < range.top) add(CropRows(next, range.top))
        next = range.bottom
      }
      if (next < bottom) add(CropRows(next, bottom))
    }
  }

  /** Clip to the crop and coalesce touching intervals in native row order. */
  fun union(top: Int, bottom: Int, rows: List<CropRows>): List<CropRows> = buildList {
    for (range in rows.sortedBy { it.top }) {
      val start = maxOf(top, range.top)
      val end = minOf(bottom, range.bottom)
      if (start >= end) continue

      val previous = lastOrNull()
      if (previous == null || start > previous.bottom) {
        add(CropRows(start, end))
      } else if (end > previous.bottom) {
        this[lastIndex] = CropRows(previous.top, end)
      }
    }
  }
}
