package app.miraclescroll.util

import android.graphics.Bitmap

/** A fixed sibling panel leaves only the unobstructed interior available for matching. */
internal object PanelOverlap {
  fun displacement(old: LongArray, next: LongArray, body: StitchBody, checkActive: () -> Unit): Int? {
    if (body.height < 96) return null
    val locations = HashMap<Long, Int>()
    for (row in body.top until body.bottom) {
      if (locations.put(old[row], row) != null) locations[old[row]] = -1
    }
    val votes = IntArray(body.height)
    var stationary = true
    for (row in body.top until body.bottom) {
      if (row % 128 == 0) checkActive()
      if (old[row] != next[row]) stationary = false
      val previous = locations.remove(next[row]) ?: continue
      if (previous > row) votes[previous - row]++
    }
    if (stationary) return 0
    val best = votes.indices.maxByOrNull { votes[it] } ?: return null
    if (votes[best] < 12 || body.height - best < maxOf(64, body.height / 6)) return null
    if (votes.indices.any { it != best && votes[it] * 3 >= votes[best] }) return null
    return best
  }

  fun cut(
    previous: Bitmap, current: Bitmap, old: LongArray, next: LongArray, body: StitchBody,
    shift: Int, checkActive: () -> Unit
  ): Int? {
    val width = previous.width
    val a = IntArray(width)
    val b = IntArray(width)
    val start = body.top + shift
    val center = (start + body.bottom) / 2
    var run = 0
    var best = -1
    var changed = 0
    for (y in start until body.bottom) {
      if (y % 64 == 0) checkActive()
      if (old[y] == next[y - shift]) {
        run++
        val candidate = y - 3
        if (run >= 8 && (best < 0 || kotlin.math.abs(candidate - center) < kotlin.math.abs(best - center))) {
          best = candidate
        }
      } else {
        // Small rounding differences around rasterized glyphs can change a whole row hash.
        run = 0
        previous.getPixels(a, 0, width, 0, y, width, 1)
        current.getPixels(b, 0, width, 0, y - shift, width, 1)
        for (x in a.indices) {
          if (a[x] == b[x]) continue
          if (!StitchRasterOverlap.colorsAgree(a[x], b[x], 3)) return null
          if (++changed > width * (body.bottom - start) / 100) return null
        }
      }
    }
    return best.takeIf { it >= 0 }
  }
}
