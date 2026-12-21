package app.miraclescroll.util

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.sqrt

/** Moving bubbles, text and photos over a stationary textured background. */
internal object ForegroundOverlap {
  private const val COLUMNS = 144
  private const val BLOCKS = 6
  private const val MASKED = Int.MIN_VALUE

  fun find(
    old: Bitmap, next: Bitmap, body: StitchBody, firstPending: Int, checkActive: () -> Unit,
    oldMotion: FrameMotion? = null, newMotion: FrameMotion? = null
  ): LayeredOverlap.Join? {
    if (old.width < COLUMNS * 2 || body.height < 360) return null
    // Stay below pinned messages and above the composer and floating controls.
    val animated = oldMotion != null || newMotion != null
    val top = body.top + if (animated) body.height / 8 else body.height * 9 / 40
    val bottom = body.bottom - if (animated) body.height / 8 else body.height * 9 / 50
    val height = bottom - top
    val a = IntArray(height * COLUMNS)
    val b = IntArray(height * COLUMNS)
    if (!movingEdges(old, next, top, height, a, b, checkActive, oldMotion, newMotion)) return null
    val scores = DoubleArray(height * 4 / 5)
    val stride = maxOf(1, height / 380)
    var best = 0
    for (s in scores.indices) {
      if (s % 64 == 0) checkActive()
      scores[s] = similarity(a, b, s, 0, height - s, stride)
      if (scores[s] > scores[best]) best = s
    }
    if (best == 0 || scores[best] < 0.4) return null
    if (scores.indices.any { abs(it - best) > 3 && scores[it] >= scores[best] - 0.11 }) return null

    // A shared timestamp or a single repeated link is insufficient. Require
    // independent matching detail distributed over the remaining overlap.
    val overlap = height - best
    val lanes = mutableSetOf<Int>()
    val support = (0 until BLOCKS).filter { i ->
      val start = i * overlap / BLOCKS
      val end = (i + 1) * overlap / BLOCKS
      // A narrow photo may occupy just one side of the viewport. Look for
      // agreement in local areas without counting static wallpaper as motion.
      val matches = (0 until 4).filter { lane ->
        similarity(a, b, best, start, end, 1, lane * COLUMNS / 4, COLUMNS / 4) >= 0.72
      }
      lanes.addAll(matches)
      matches.isNotEmpty()
    }
    // Alternating left/right messages expose previously hidden wallpaper.
    // Accept weaker whole-frame agreement only with broader local evidence.
    if (scores[best] < 0.57 && (support.size < 4 || lanes.size < 2)) return null
    if (animated) {
      if (support.size < 2 || scores[best] < 0.6) return null
      val start = maxOf(firstPending + 1, top + best)
      val end = bottom
      return seam(old, next, best, start, end, checkActive, oldMotion, newMotion)
    }
    if (support.size < 3 || support.last() - support.first() < 3) return null
    val start = maxOf(firstPending + 1, top + best + (support.first() + 1) * overlap / BLOCKS)
    val end = top + best + support.last() * overlap / BLOCKS
    return seam(old, next, best, start, end, checkActive)
  }

  private fun movingEdges(
    old: Bitmap, next: Bitmap, top: Int, height: Int, a: IntArray, b: IntArray, checkActive: () -> Unit,
    oldMotion: FrameMotion?, newMotion: FrameMotion?
  ): Boolean {
    val width = old.width
    val before = IntArray(width)
    val after = IntArray(width)
    val radius = maxOf(1, width / 480)
    val inset = width / 48
    var texturedRows = 0
    for (y in 0 until height) {
      if (y % 64 == 0) checkActive()
      old.getPixels(before, 0, width, 0, top + y, width, 1)
      next.getPixels(after, 0, width, 0, top + y, width, 1)
      var fixed = 0
      for (col in 0 until COLUMNS) {
        val x = inset + col * (width - 2 * inset) / COLUMNS
        val left = x - radius
        val right = x + radius
        val v = contrast(before[right], before[left])
        val w = contrast(after[right], after[left])
        if (abs(v - w) <= 6 && StitchRasterOverlap.colorsAgree(before[x], after[x], 6)) {
          // A clipped contrast can coincide on unrelated white text or a
          // repeated picture. Confirm the colors on both sides of the edge.
          if (abs(v) >= 12 && StitchRasterOverlap.colorsAgree(before[left], after[left], 3) &&
              StitchRasterOverlap.colorsAgree(before[right], after[right], 3)) fixed++
        } else {
          a[y * COLUMNS + col] = v
          b[y * COLUMNS + col] = w
        }
        if (oldMotion?.covers(x, top + y) == true) a[y * COLUMNS + col] = MASKED
        if (newMotion?.covers(x, top + y) == true) b[y * COLUMNS + col] = MASKED
      }
      if (fixed >= 2) texturedRows++
    }
    return oldMotion != null || newMotion != null || texturedRows >= height / 5
  }

  private fun contrast(a: Int, b: Int): Int {
    fun sum(c: Int) = (c and 255) + (c shr 8 and 255) + (c shr 16 and 255)
    return ((sum(a) - sum(b)) / 3).coerceIn(-50, 50)
  }

  private fun similarity(
    a: IntArray, b: IntArray, shift: Int, start: Int, end: Int, stride: Int,
    left: Int = 0, count: Int = COLUMNS
  ): Double {
    var aa = 0L
    var bb = 0L
    var ab = 0L
    for (y in start until end step stride) {
      val first = y * COLUMNS + left
      for (index in first until first + count) {
        val v = a[index + shift * COLUMNS]
        val w = b[index]
        // A moving pixel in either capture also invalidates its aligned partner.
        if (v == MASKED || w == MASKED) continue
        aa += v * v
        bb += w * w
        ab += v * w
      }
    }
    if (minOf(aa, bb) < (end - start) / stride * count * 6L) return 0.0
    return ab / sqrt(aa.toDouble() * bb)
  }

  private fun seam(
    old: Bitmap, next: Bitmap, shift: Int, start: Int, end: Int, checkActive: () -> Unit,
    oldMotion: FrameMotion? = null, newMotion: FrameMotion? = null
  ): LayeredOverlap.Join? {
    val width = old.width
    val length = minOf(width / 20, (end - start) / 3)
    if (length < 4) return null
    val a = IntArray(width)
    val b = IntArray(width)
    val costs = LongArray(length)
    var total = 0L
    var lowest = Long.MAX_VALUE
    var cut = start
    var clearStart = start
    for (y in start until end) {
      if (y % 32 == 0) checkActive()
      if (oldMotion?.crosses(y) == true || newMotion?.crosses(y - shift) == true) {
        clearStart = y + 1
        continue
      }
      old.getPixels(a, 0, width, 0, y, width, 1)
      next.getPixels(b, 0, width, 0, y - shift, width, 1)
      var cost = 0L
      for (x in 2 until width step 3) {
        // Prefer gaps and flat bubble interiors. Coincident photo detail can
        // also be cut safely when it is identical across the two sources.
        val edge = abs(contrast(a[x], a[x - 2]) - contrast(b[x], b[x - 2]))
        cost += edge + if (StitchRasterOverlap.colorsAgree(a[x], b[x], 8)) 0 else 4
      }
      val slot = (y - start) % length
      total += cost - costs[slot]
      costs[slot] = cost
      if (y + 1 >= clearStart + length && total < lowest) {
        lowest = total
        cut = y + 1
      }
    }
    return if (lowest == Long.MAX_VALUE) null else LayeredOverlap.Join(shift, cut - length, cut)
  }
}
