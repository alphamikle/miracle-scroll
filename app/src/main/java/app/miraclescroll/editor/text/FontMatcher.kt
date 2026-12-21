package app.miraclescroll.editor.text

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.TypedValue
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

internal data class FontLine(val text: String, val box: Rect, val index: Int)
internal data class FontHit(val paint: TextPaint, val x: Int, val baseline: Int, val score: Float)

private val families by lazy {
  buildSet {
    for (family in listOf("sans-serif", "sans-serif-medium", "google-sans-text", "google-sans",
      "sans-serif-condensed", "serif", "monospace")) {
      add(Typeface.create(family, Typeface.NORMAL))
      if (family != "sans-serif-medium") add(Typeface.create(family, Typeface.BOLD))
    }
    add(Typeface.create(Typeface.DEFAULT, 600, false))
    for (family in listOf("google-sans-text", "google-sans")) {
      val normal = Typeface.create(family, Typeface.NORMAL)
      if (normal != Typeface.DEFAULT) add(Typeface.create(normal, 500, false))
    }
    for (family in listOf("sans-serif-light", "sans-serif-black", "sans-serif-condensed-medium",
      "sans-serif-thin", "google-sans-flex")) add(Typeface.create(family, Typeface.NORMAL))
    for (family in listOf("sans-serif", "serif", "sans-serif-medium")) {
      add(Typeface.create(family, Typeface.ITALIC))
      add(Typeface.create(family, Typeface.BOLD_ITALIC))
    }
  }
}

private const val CLOSE_MATCH = .99985f

/** Measure the longest useful run, then register the other lines with its winning paint. */
internal class FontMatcher(
  private val sample: InkSample, line: FontLine, private val context: CoroutineContext
) {
  private val raster = FontRaster(sample, line)
  private val text = line.text
  private val box = line.box
  private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = sample.color }
  private val bounds = Rect()
  private val advances = FloatArray(text.length)
  private val positions = booleanArrayOf(false, true)
  private val visited = HashSet<Probe>()
  private var best: FontHit? = null
  private val exact get() = (best?.score ?: 0f) >= CLOSE_MATCH

  private data class Probe(val face: Typeface?, val size: Float, val flags: Int, val tracking: Float)

  fun search(sizeHint: Float, previous: List<TextPaint>): FontHit? {
    try {
      val seeds = mutableListOf<FontHit>()
      for (prior in previous) {
        context.ensureActive()
        if (prior.textSize !in 3f..sample.height * 2f) continue
        paint.set(prior)
        paint.color = sample.color
        paint.getTextBounds(text, 0, text.length, bounds)
        if (abs(bounds.width() - box.width()) > maxOf(6f, box.width() * .08f) ||
          abs(bounds.height() - box.height()) > maxOf(4f, box.height() * .15f)) continue
        val hit = raster.register(paint) ?: continue
        if (hit.score > (best?.score ?: 0f)) best = hit
        if (exact) return best
      }
      if (previous.isNotEmpty()) {
        paint.set(TextPaint(Paint.ANTI_ALIAS_FLAG))
        paint.color = sample.color
      }
      val hint = sizeHint.takeIf { it in 3f..sample.height * 2f }
      val metrics = Resources.getSystem().displayMetrics
      val spSizes = if (hint == null) (8..64).map {
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, it.toFloat(), metrics)
      } else emptyList()
      for (face in families) {
        context.ensureActive()
        paint.typeface = face
        paint.letterSpacing = 0f
        paint.textSize = 96f
        paint.getTextBounds(text, 0, text.length, bounds)
        if (bounds.isEmpty) continue
        val byHeight = 96f * box.height() / bounds.height()
        val byWidth = 96f * box.width() / bounds.width()
        val sizes = linkedSetOf<Float>()
        if (hint != null) sizes.add(hint)
        spSizes.minByOrNull { abs(it - byWidth) }?.let { sizes.add(it) }
        sizes.add(byWidth.roundToInt().toFloat())
        spSizes.minByOrNull { abs(it - byHeight) }?.let { sizes.add(it) }
        sizes.add(byHeight.roundToInt().toFloat())
        // Pixel hinting can round the advances of every glyph in the same direction.
        for (d in listOf(-1f, 1f)) sizes.add(byWidth.roundToInt() + d)
        var seed: FontHit? = null
        for (size in sizes) {
          if (size !in 3f..sample.height * 2f ||
            (size != hint && abs(size - byHeight) > maxOf(4f, byHeight * .26f))) continue
          for (subpixel in positions) {
            paint.isSubpixelText = subpixel
            val hit = measure(size, false) ?: continue
            if (seed == null || hit.score > seed.score) seed = hit
            if (exact) return fitted()
          }
        }
        if (seed != null) {
          seeds.add(seed)
          // Register near misses at the measured size before moving to the
          // longer tail of typefaces. HWUI can change coverage at the edges.
          if (seed.score > .98f) {
            paint.set(seed.paint)
            measure(seed.paint.textSize, true)
            if (exact) return fitted()
          }
        }
      }

      // Only spend the extra rasterizations on plausible families. Keep the candidate
      // spacing in em so the final layout uses the same shaping as the measured run.
      val top = seeds.sortedByDescending { it.score }
      for (seed in top.take(4)) {
        if (seed.score < (best?.score ?: 0f) - .12f) break
        paint.set(seed.paint)
        val size = seed.paint.textSize
        for (offset in floatArrayOf(0f, -.5f, .5f, -1f, 1f, -2f, 2f)) {
          for (subpixel in positions) {
            paint.isSubpixelText = subpixel
            measure(size + offset, true)
            if (exact) return fitted()
          }
        }
      }
      val candidate = best ?: return null
      paint.set(candidate.paint)
      val size = paint.textSize
      for (offset in floatArrayOf(-.25f, .25f, -.125f, .125f, -.375f, .375f)) {
        measure(size + offset, true)
        if (exact) return fitted()
      }
      paint.isLinearText = true
      paint.isSubpixelText = true
      measure(size, true)
      if (!exact) refineTracking()
      return fitted()
    } finally {
      raster.close()
    }
  }

  private fun fitted(): FontHit? {
    val hit = best ?: return null
    val tracking = hit.paint.letterSpacing
    if (tracking == 0f || sample.lines.size != 1 || hit.score < .98f) return hit
    hit.paint.getTextWidths(text, advances)
    val gaps = advances.count { it > 0f } - 1
    if (gaps < 4) return hit
    return raster.resolveTracking(hit, gaps * hit.paint.textSize, trackingValues, context)
  }

  private fun refineTracking() {
    val candidate = best ?: return
    paint.set(candidate.paint)
    paint.getTextWidths(text, advances)
    val scale = paint.textSize * (advances.count { it > 0f } - 1)
    if (scale <= 0f) return
    // Search fractions of a pixel of cumulative drift across the run. Only
    // apply this extra precision to the winning combination of size and face.
    val tracking = paint.letterSpacing
    val choices = trackingValues.filter { abs(it - tracking) * scale <= 1.75f } +
      (-6..6).map { tracking + it * .125f / scale }
    for (value in choices) {
      if (exact) break
      probe(value)
    }
  }

  private fun probe(tracking: Float): FontHit? {
    if (tracking !in -0.1f..0.22f ||
      !visited.add(Probe(paint.typeface, paint.textSize, paint.flags, tracking))) return null
    if (visited.size % 12 == 0) context.ensureActive()
    paint.letterSpacing = tracking
    val hit = raster.register(paint) ?: return null
    if (hit.score > (best?.score ?: 0f)) best = hit
    return hit
  }

  private fun measure(size: Float, refine: Boolean): FontHit? {
    if (size !in 3f..sample.height * 2f) return null
    paint.textSize = size
    paint.letterSpacing = 0f
    paint.getTextBounds(text, 0, text.length, bounds)
    val gap = box.width() - bounds.width()
    if (bounds.isEmpty || abs(bounds.height() - box.height()) > maxOf(5f, box.height() * .28f) ||
      abs(gap) > maxOf(10f, box.width() * .36f)) return null

    var result: FontHit? = null
    fun tryTracking(tracking: Float) {
      val hit = probe(tracking) ?: return
      if (hit.score > (result?.score ?: 0f)) result = hit
    }

    if (abs(gap) <= maxOf(4f, box.width() * .015f)) tryTracking(0f)
    if (exact || text.length == 1) return result
    paint.getTextWidths(text, advances)
    val spaces = advances.count { it != 0f } - 1
    if (spaces < 1) return result
    val scale = size * spaces
    if (abs(gap) >= 1) tryTracking(gap / scale)
    if (refine && !exact) {
      // The outermost antialiased column and the measured bounds can differ by a
      // pixel. Search that uncertainty, including common Android tracking values.
      for (offset in floatArrayOf(-1f, 1f, -.5f, .5f)) {
        tryTracking((gap + offset) / scale)
        if (exact) return result
      }
      val nearest = trackingValues.minByOrNull { abs(it * scale - gap) }
      if (nearest != null && abs(nearest * scale - gap) < 1.5f) tryTracking(nearest)
    }
    return result
  }

  private companion object {
    val trackingValues = floatArrayOf(-.02f, -.01f, .00714f, .01f, .0125f, .015625f,
      .02f, .025f, .03f, .03125f, .035714f, .04f, .05f, .0625f, .1f)
  }
}

/** Register by row and column projections before doing the full two-dimensional
 * comparison. This avoids redrawing at every possible origin or baseline. */
internal class FontRaster(private val sample: InkSample, line: FontLine) {
  private val text = line.text
  private val rtl = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length)
  private val box = line.box
  private val sourceX = IntArray(box.width())
  private val sourceY = IntArray(box.height())
  private var energy = 0L
  private val pad = (box.height() / 4).coerceIn(5, 48)
  private val width = box.width() + maxOf(12, box.width() / 3) + 2 * pad
  private val height = box.height() + maxOf(10, box.height() / 3) + 2 * pad
  private val scratch = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
  private val canvas = Canvas(scratch)
  private val pixels = IntArray(width * height)
  private val columns = IntArray(width)
  private val rows = IntArray(height)
  private val bounds = Rect()

  init {
    for (row in sourceY.indices) {
      val offset = (row + box.top) * sample.width + box.left
      for (col in sourceX.indices) {
        val a = sample.alpha[offset + col]
        sourceX[col] += a
        sourceY[row] += a
        energy += a * a
      }
    }
  }

  fun close() = scratch.recycle()

  private fun draw(paint: TextPaint, x: Int, baseline: Int) {
    scratch.eraseColor(Color.TRANSPARENT)
    if (rtl) {
      canvas.drawTextRun(text, 0, text.length, 0, text.length, x.toFloat(), baseline.toFloat(), true, paint)
    } else canvas.drawText(text, x.toFloat(), baseline.toFloat(), paint)
  }

  /** Glyph origins can round to exactly the same pixels across a range of
   * tracking values. Prefer a common value in that range, or its midpoint,
   * over the first value encountered at a rounding boundary. */
  fun resolveTracking(
    hit: FontHit, scale: Float, common: FloatArray, context: CoroutineContext
  ): FontHit {
    val original = hit.paint.letterSpacing
    fun rounded(value: Float, units: Int) = (value * units).roundToInt().toFloat() / units
    if (rounded(original, 100) == original || common.any { it == original }) return hit
    val paint = TextPaint(hit.paint)
    paint.getTextBounds(text, 0, text.length, bounds)
    val x = pad - bounds.left
    val baseline = pad - bounds.top
    draw(paint, x, baseline)
    val reference = scratch.copy(Bitmap.Config.ARGB_8888, false) ?: return hit
    try {
      fun identical(value: Float): Boolean {
        if (value !in -0.1f..0.22f) return false
        context.ensureActive()
        paint.letterSpacing = value
        draw(paint, x, baseline)
        return reference.sameAs(scratch)
      }
      fun edge(direction: Int): Float {
        var inside = original
        var outside = original + direction / scale
        repeat(6) {
          val mid = (inside + outside) / 2
          if (identical(mid)) inside = mid else outside = mid
        }
        return inside
      }
      val low = edge(-1)
      val high = edge(1)
      if (low == high) return hit
      val middle = (low + high) / 2
      val nominal = common.filter { it in low..high }.minByOrNull { abs(it - middle) }
      val choices = listOfNotNull(rounded(middle, 100), nominal, rounded(middle, 200),
        rounded(middle, 1000), middle)
      for (value in choices) {
        if (value in low..high && identical(value)) return hit.copy(paint = paint)
      }
      return hit
    } finally {
      reference.recycle()
    }
  }

  fun register(paint: TextPaint): FontHit? {
    paint.getTextBounds(text, 0, text.length, bounds)
    if (bounds.isEmpty || bounds.width() + pad > width || bounds.height() + pad > height) return null
    val x = pad - bounds.left
    val baseline = pad - bounds.top
    draw(paint, x, baseline)
    val w = minOf(width, bounds.width() + pad * 2)
    val h = minOf(height, bounds.height() + pad * 2)
    scratch.getPixels(pixels, 0, w, 0, 0, w, h)
    columns.fill(0, 0, w)
    var total = energy
    for (y in 0 until h) {
      var row = 0
      for (col in 0 until w) {
        val a = pixels[y * w + col] ushr 24
        row += a
        columns[col] += a
        total += a * a
      }
      rows[y] = row
    }
    if (total == energy) return null
    val dx = offset(sourceX, columns, bounds.width())
    val dy = offset(sourceY, rows, bounds.height())
    var dot = 0L
    val start = maxOf(0, -dx)
    val end = minOf(box.width(), w - dx)
    for (row in maxOf(0, -dy) until minOf(box.height(), h - dy)) {
      val target = (box.top + row) * sample.width + box.left
      val source = (row + dy) * w + dx
      for (col in start until end) {
        dot += sample.alpha[target + col] * (pixels[source + col] ushr 24)
      }
    }
    val score = 2f * dot / total
    return FontHit(TextPaint(paint), box.left + x - dx, box.top + baseline - dy, score)
  }

  private fun offset(target: IntArray, projected: IntArray, painted: Int): Int {
    val center = pad + (painted - target.size) / 2
    val radius = minOf(8, 3 + abs(painted - target.size) / 2)
    var best = center
    var score = -1L
    for (shift in center - radius..center + radius) {
      var dot = 0L
      for (i in maxOf(0, -shift) until minOf(target.size, painted + 2 * pad - shift, projected.size - shift)) {
        dot += target[i].toLong() * projected[i + shift]
      }
      if (dot > score) {
        best = shift
        score = dot
      }
    }
    return best
  }
}
