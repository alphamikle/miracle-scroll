package app.miraclescroll.editor

/** A separately editable slot. Its native row interval is [top, bottom). */
internal data class Cutout(val id: Int, val top: Int, val bottom: Int)

internal data class CropRows(val top: Int, val bottom: Int) {
  val height: Int get() = bottom - top
}

internal object CutoutGeometry {
  const val MAX_CUTOUTS = 5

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
