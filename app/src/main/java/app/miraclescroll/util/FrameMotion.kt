package app.miraclescroll.util

import android.graphics.Bitmap
import android.graphics.Rect

/** Local changes observed between screenshots taken without a scroll gesture. */
internal class FrameMotion private constructor(
  private val area: Rect,
  private val left: IntArray,
  private val right: IntArray
) {
  private fun row(y: Int) = (y - area.top) * ROWS / area.height()

  fun include(previous: FrameMotion?): FrameMotion {
    if (previous == null || area != previous.area) return this
    return FrameMotion(area,
      IntArray(ROWS) { minOf(left[it], previous.left[it]) },
      IntArray(ROWS) { maxOf(right[it], previous.right[it]) })
  }

  fun covers(x: Int, y: Int): Boolean {
    if (y !in area.top until area.bottom) return false
    val index = row(y)
    return x in left[index] until right[index]
  }

  fun crosses(y: Int): Boolean {
    if (y !in area.top until area.bottom) return false
    val index = row(y)
    return left[index] < right[index]
  }

  class Sample(bitmap: Bitmap, bounds: Rect) {
    private val area = Rect(bounds).apply {
      if (!intersect(0, 0, bitmap.width, bitmap.height)) set(0, 0, bitmap.width, bitmap.height)
    }
    private val pixels = IntArray(ROWS * COLS)

    init {
      val line = IntArray(area.width())
      for (row in 0 until ROWS) {
        val y = area.top + (2 * row + 1) * area.height() / (2 * ROWS)
        bitmap.getPixels(line, 0, line.size, area.left, y, line.size, 1)
        for (column in 0 until COLS) {
          pixels[row * COLS + column] = line[(2 * column + 1) * line.size / (2 * COLS)]
        }
      }
    }

    /** Null rejects broad movement. A stable page can still have animated regions. */
    fun compare(other: Sample): Observation? {
      if (area != other.area) return null
      val left = IntArray(ROWS) { area.right }
      val right = IntArray(ROWS) { area.left }
      var changed = 0
      var stableRows = 0
      var activeRows = 0
      for (row in 0 until ROWS) {
        var first = COLS
        var last = -1
        var detail = 0
        for (column in 0 until COLS) {
          val i = row * COLS + column
          if (!StitchRasterOverlap.colorsAgree(pixels[i], other.pixels[i], 18)) {
            changed++
            first = minOf(first, column)
            last = column
          } else if (column > 0 && !StitchRasterOverlap.colorsAgree(pixels[i], pixels[i - 1], 24) &&
              StitchRasterOverlap.colorsAgree(pixels[i - 1], other.pixels[i - 1], 18)) {
            detail++
          }
        }
        if (detail >= 2 && row in ROWS / 8 until ROWS * 7 / 8) stableRows++
        if (last < first) continue
        activeRows++
        for (near in maxOf(0, row - 1)..minOf(ROWS - 1, row + 1)) {
          left[near] = minOf(left[near], area.left + (first - 1) * area.width() / COLS)
          right[near] = maxOf(right[near], area.left + (last + 2) * area.width() / COLS)
        }
      }
      if (changed <= pixels.size / 30) return Observation(null)
      if (changed > pixels.size * 2 / 3 || activeRows > ROWS * 4 / 5 || stableRows < ROWS / 12) return null
      return Observation(FrameMotion(area, left, right))
    }
  }

  data class Observation(val motion: FrameMotion?)

  companion object {
    private const val ROWS = 96
    private const val COLS = 48
  }
}
