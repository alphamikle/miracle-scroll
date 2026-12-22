package app.miraclescroll.editor

import kotlin.math.abs
import kotlin.math.min

/** Native row y denotes the boundary between source rows y-1 and y.
 * Only distinct transitions with a quiet side make useful drag targets. */
class SnapRows private constructor(private val rows: IntArray) {
  fun nearest(row: Int, radius: Double, first: Int, last: Int): Int? {
    var right = 0
    var end = rows.size
    while (right < end) {
      val mid = (right + end) ushr 1
      when {
        rows[mid] < row -> right = mid + 1
        rows[mid] > row -> end = mid
        else -> return row
      }
    }
    val above = rows.getOrNull(right - 1)?.takeIf { it >= first && row - it <= radius }
    val below = rows.getOrNull(right)?.takeIf { it <= last && it - row <= radius }
    return when {
      above == null -> below
      below == null -> above
      row - above <= below - row -> above
      else -> below
    }
  }

  /** Feed consecutive, tightly packed ARGB rows, preserving seams between strips. */
  class Scan(private val width: Int, private val height: Int) {
    init { require(width > 0 && height > 0) }
    private val columns = min(width, 128)
    private val xs = IntArray(columns) { ((it * 2 + 1L) * width / (columns * 2)).toInt() }
    private val previous = IntArray(columns)
    private val support = IntArray(height)
    private var y = 0

    fun consume(pixels: IntArray, count: Int) {
      require(count in 0..min(height - y, pixels.size / width))
      for (line in 0 until count) {
        var changed = 0
        for (i in xs.indices) {
          val c = pixels[line * width + xs[i]]
          val old = previous[i]
          previous[i] = c
          // RGB contrast also catches boundaries between equally bright colors.
          val delta = maxOf(abs((c shr 16 and 255) - (old shr 16 and 255)),
            abs((c shr 8 and 255) - (old shr 8 and 255)), abs((c and 255) - (old and 255)))
          if (delta >= 40) changed++
        }
        if (y > 0) support[y] = changed
        y++
      }
    }

    fun finish(): SnapRows {
      check(y == height)
      val candidates = ArrayList<Int>()
      val quiet = columns / 16
      for (i in 1 until height) {
        val strength = support[i]
        if (strength * 5 < columns) continue
        // Reject busy textures and the interiors of glyphs. Permit thin
        // separators and the first/last row of a card or block of text.
        val before = i >= 4 && (i - 3 until i).all { support[it] <= quiet }
        val after = i + 3 < height && (i + 1..i + 3).all { support[it] <= quiet }
        if (before || after) candidates.add(i)
      }
      return SnapRows(candidates.toIntArray())
    }
  }
}
