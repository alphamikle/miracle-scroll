package app.miraclescroll.util

import android.graphics.Bitmap

/** Native joins for inset lists clipped by rounded corners and transient edge controls. */
internal object InsetListOverlap {
  fun cut(
    previous: Bitmap, current: Bitmap, old: StitchRows, next: StitchRows,
    previousBody: StitchBody, currentBody: StitchBody, shift: Int, firstPending: Int,
    checkActive: () -> Unit
  ): Int? {
    val width = previous.width
    val pane = old.right - old.left
    if (shift <= 0 || old.left == 0 || old.right == width || pane < width * 3 / 4 ||
        previous.height != current.height) return null

    // The top can move as the app bar collapses. Work in previous-frame coordinates.
    val start = currentBody.top + shift
    val end = previousBody.bottom
    if (start < previousBody.top || end - shift > currentBody.bottom || end - start < 64) return null
    val radius = minOf(pane / 12, (end - start) / 8)
    val cleanStart = start + radius
    var cleanEnd = end - radius
    val a = IntArray(width)
    val b = IntArray(width)
    val control = EdgeControl(pane)
    val corners = Array(4) { Corner(radius) }
    var changed = 0
    var exactRun = 0
    val cuts = mutableListOf<Int>()
    for (y in start until end) {
      if (y % 32 == 0) checkActive()
      previous.getPixels(a, 0, width, 0, y, width, 1)
      current.getPixels(b, 0, width, 0, y - shift, width, 1)
      // A full-width splice must not move or overwrite a neighboring pane.
      for (x in 0 until old.left) if (a[x] != b[x]) return null
      for (x in old.right until width) if (a[x] != b[x]) return null
      control.observeGap(a, b, old.left)
      if (old.whole[y] == next.whole[y - shift]) {
        if (++exactRun >= 8) cuts.add(y - 3)
        continue
      }
      exactRun = 0

      // Only discard the part of a corner painted in the adjacent gutter
      // color, plus the antialiased boundary. Some nodes also include a
      // few complete rows of the surrounding surface.
      val mask = when {
        y < cleanStart -> b
        y >= end - radius -> a
        else -> null
      }
      var from = old.left
      var limit = old.right
      if (mask != null) {
        // Test a complete translated glyph before clipping either edge. A
        // stroke moving over gutter-colored paper can otherwise look like a
        // rectangular notch, with only its trailing edge left for comparison.
        val first = (from until limit).firstOrNull { a[it] != b[it] } ?: continue
        val last = (limit - 1 downTo first).first { a[it] != b[it] }
        if (translatedDetail(a, b, first, last, pane)) continue
        if (minOf(y - start, end - y - 1) < radius / 4 &&
            (from until limit).all { mask[it] == mask[old.left - 1] }) continue
        val content = if (mask === a) b else a
        // A rounded item can intersect the outer clip. Follow the gutter
        // through matching pixels, but measure only the part that obscures
        // the other frame. Inter-item whitespace is not part of the mask.
        while (from < old.left + radius && clipped(mask[from], content[from], mask[old.left - 1])) from++
        while (limit > old.right - radius && clipped(mask[limit - 1], content[limit - 1], mask[old.right])) limit--
        while (from > old.left && StitchRasterOverlap.colorsAgree(a[from - 1], b[from - 1], 3)) from--
        while (limit < old.right && StitchRasterOverlap.colorsAgree(a[limit], b[limit], 3)) limit++
        val index = if (mask === b) 0 else 2
        val depth = if (mask === b) y - start else end - 1 - y
        corners[index].observe(depth, from - old.left)
        corners[index + 1].observe(depth, old.right - limit)
      }
      var left = limit
      var right = from - 1
      var differences = 0
      for (x in from until limit) {
        if (a[x] == b[x]) continue
        differences++
        if (StitchRasterOverlap.colorsAgree(a[x], b[x], 3)) continue
        left = minOf(left, x)
        right = x
      }
      if (right < left || translatedDetail(a, b, left, right, pane)) {
        // The denominator is the clean interval. Do not charge the discarded
        // shadows below a verified control against that interval's noise budget.
        if (y in cleanStart until cleanEnd) changed += differences
        continue
      }
      if (y < end - previousBody.height / 3) return null
      // A badge and a floating action can share a scanline. Verify the
      // central detail separately before assigning any pixels to the action.
      val middle = old.left + pane / 3 until old.left + 2 * pane / 3
      if (left in middle || right in middle) {
        val first = middle.first { !StitchRasterOverlap.colorsAgree(a[it], b[it], 3) }
        val last = middle.last { !StitchRasterOverlap.colorsAgree(a[it], b[it], 3) }
        if (!translatedDetail(a, b, first, last, pane)) return null
        if (left in middle) {
          left = (middle.last + 1..right).firstOrNull { !StitchRasterOverlap.colorsAgree(a[it], b[it], 3) } ?: return null
        } else {
          right = (left until middle.first).lastOrNull { !StitchRasterOverlap.colorsAgree(a[it], b[it], 3) } ?: return null
        }
      }
      if (!control.record(a, b, left, right, old.left, y)) return null
      cleanEnd = minOf(cleanEnd, y)
    }
    val length = cleanEnd - cleanStart
    if (corners.any { !it.tapers() } || !control.confirmed()) return null
    if (length < (end - start) / 4 || changed > pane * length / 100) return null

    // Independently confirm the displacement using only the unobstructed interval.
    val exposed = StitchBody(cleanStart - shift, cleanEnd)
    if (PanelOverlap.displacement(old.whole, next.whole, exposed, checkActive) != shift) return null
    val center = cleanStart + length / 2
    return cuts.asSequence()
      .filter { it > firstPending && it in cleanStart + 4..cleanEnd - 4 }
      .minByOrNull { kotlin.math.abs(center - it) }
  }

  // A clipped pixel must lie on the color segment from content to the gutter.
  // At the tip of a rounded corner the antialiasing can span many columns.
  private fun clipped(pixel: Int, content: Int, gutter: Int): Boolean {
    if (StitchRasterOverlap.colorsAgree(pixel, gutter, 3)) return true
    if (pixel == content) return false
    val dr = (content shr 16 and 255) - (gutter shr 16 and 255)
    val dg = (content shr 8 and 255) - (gutter shr 8 and 255)
    val db = (content and 255) - (gutter and 255)
    val r = (pixel shr 16 and 255) - (gutter shr 16 and 255)
    val g = (pixel shr 8 and 255) - (gutter shr 8 and 255)
    val b = (pixel and 255) - (gutter and 255)
    val length = dr * dr + dg * dg + db * db
    val dot = r * dr + g * dg + b * db
    if (length == 0 || dot !in 0..length) return false
    return kotlin.math.abs(r * length - dr * dot) <= 3 * length &&
      kotlin.math.abs(g * length - dg * dot) <= 3 * length &&
      kotlin.math.abs(b * length - db * dot) <= 3 * length
  }

  // A small badge can snap to a different horizontal pixel as a row is laid
  // out again. Require an exact translation of the entire isolated detail.
  private fun translatedDetail(a: IntArray, b: IntArray, left: Int, right: Int, width: Int): Boolean {
    if (right - left >= width / 12 || left < 5 || right + 5 >= a.size) return false
    for (dx in -2..2) {
      if (dx != 0 && (left - 3..right + 3).all { a[it] == b[it + dx] }) return true
    }
    return false
  }

  // A rectangular patch matching the gutter is not a rounded clip. Compare
  // the widths near the outer edge with the widths farther into the viewport.
  private class Corner(radius: Int) {
    private val widths = IntArray(radius)

    fun observe(depth: Int, width: Int) {
      widths[depth] = width
    }

    fun tapers(): Boolean {
      var narrowest = Int.MAX_VALUE
      var widest = 0
      for (width in widths) {
        if (width <= 2) continue
        if (width - narrowest > 3) return false
        narrowest = minOf(narrowest, width)
        widest = maxOf(widest, width)
      }
      return widest <= 4 || narrowest * 2 <= widest
    }
  }

  /** A disappearing button has a broad, solid fill in the old frame. A changed
   * caption or an unrelated column of text must not authorize a shorter overlap. */
  private class EdgeControl(private val width: Int) {
    private var side = 0
    private data class Span(val y: Int, val left: Int, val right: Int, val group: Int)
    private var group = 0
    private val changes = mutableListOf<Span>()
    private val fills = mutableListOf<Span>()

    // Low-contrast shadows belong to the same component, but a clean edge
    // scanline ends it. Never borrow evidence across a gap between controls.
    fun observeGap(a: IntArray, b: IntArray, origin: Int) {
      if (side == 0) return
      val start = if (side < 0) origin else origin + 2 * width / 3
      val end = if (side < 0) origin + width / 3 else origin + width
      for (x in start until end) if (a[x] != b[x]) return
      group++
    }

    fun record(a: IntArray, b: IntArray, left: Int, right: Int, origin: Int, y: Int): Boolean {
      val edge = when {
        right < origin + width / 3 -> -1
        left >= origin + 2 * width / 3 -> 1
        else -> return false
      }
      if (side != 0 && side != edge) return false
      side = edge
      changes.add(Span(y, left, right, group))
      val pad = width / 32
      val lo = maxOf(origin, left - pad)
      val hi = minOf(origin + width - 1, right + pad)
      var x = left
      while (x <= right) {
        val start = x
        val color = a[x]
        var changed = 0
        while (x <= right && a[x] == color) {
          if (!StitchRasterOverlap.colorsAgree(color, b[x], 8)) changed++
          x++
        }
        // Empty paper behind a newly loaded thumbnail is not a foreground object.
        if (changed >= width / 16 && !StitchRasterOverlap.colorsAgree(color, a[lo], 8) &&
            !StitchRasterOverlap.colorsAgree(color, a[hi], 8)) {
          fills.add(Span(y, start, x - 1, group))
        }
      }
      return true
    }

    fun confirmed(): Boolean {
      if (changes.isEmpty()) return true
      if (fills.size < width / 24) return false
      // A glyph can interrupt the fill. Each changed span must still fit
      // inside a nearby painted part of the same button, including its shadow.
      val pad = width / 32
      return changes.all { row ->
        fills.any { fill ->
          row.group == fill.group && kotlin.math.abs(row.y - fill.y) <= width / 16 &&
            row.left >= fill.left - pad && row.right <= fill.right + pad
        }
      }
    }
  }
}
