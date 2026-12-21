package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Prove the proposed text against the borrowed pixels before returning it to the editor.
 * A different word can have exactly the same advances. Compare every glyph as well as
 * the entire line, including the spaces, so a changed digit cannot hide in a long line.
 */
internal class CaptureTextVerifier(private val deadline: Long = Long.MAX_VALUE) {
  private var sourcePixels = 5_000_000
  private var rasterPixels = if (deadline == Long.MAX_VALUE) 40_000_000 else 12_000_000
  private var hardwareProbes = if (deadline == Long.MAX_VALUE) 32 else 8
  private var probes = 2048
  private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  val exhausted: Boolean get() = sourcePixels <= 0 || rasterPixels <= 0 || probes <= 0 ||
    SystemClock.uptimeMillis() >= deadline

  fun matches(bitmap: Bitmap, region: TextRegion, characters: List<Rect>? = null): Boolean {
    if (exhausted || !region.validIn(bitmap.width, bitmap.height) || region.lines.isEmpty() ||
      region.textSizePx !in 6f..256f) return false
    // Unsupported shaping and zero-width controls get the same fallback as missing geometry.
    if (region.text.any { it != '\n' && (it.isISOControl() || it.isSurrogate() ||
        it.category == CharCategory.FORMAT || it == '\uFFFC' || it == '\uFFFD') }) return false
    val runs = runs(region, characters) ?: return false
    for ((index, text) in runs.withIndex()) {
      val line = region.lines[index]
      val area = line.width().toLong() * line.height()
      if (exhausted || area !in 1..minOf(512_000, sourcePixels).toLong() ||
        line.height() > 512 || line.width() > 4096 || text.length !in 1..512) return false
      sourcePixels -= area.toInt()
      if (!matchLine(bitmap, line, text, region.textSizePx, region.bounds)) return false
    }
    return true
  }

  private fun runs(region: TextRegion, characters: List<Rect>?): List<String>? {
    if (characters == null) {
      // V1 stored only visual line rectangles. Do not infer soft breaks from a guessed font.
      return region.text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        .takeIf { it.size == region.lines.size }
    }
    val result = ArrayList<String>()
    var index = 0
    var start = 0
    for (line in region.lines) {
      val first = index
      while (index < characters.size && line.contains(characters[index])) index++
      if (index == first) return null
      var count = index - first
      while (start < region.text.length && region.text[start].isWhitespace()) start++
      var end = start
      while (count > 0 && end < region.text.length) {
        if (!region.text[end++].isWhitespace()) count--
      }
      if (count != 0) return null
      val run = region.text.substring(start, end)
      if ('\n' in run) return null
      result.add(run)
      start = end
    }
    return result.takeIf { index == characters.size && region.text.substring(start).isBlank() }
  }

  private fun matchLine(bitmap: Bitmap, line: Rect, text: String, size: Float, field: Rect): Boolean {
    // Android reports advances and line metrics, not the ink bounds. An italic
    // terminal or an accent can project past them. Verify those pixels too,
    // staying inside the unobscured field, without moving the expected origin.
    val sample = Rect(line).apply { inset(-PAD, -PAD) }
    if (!sample.intersect(field)) return false
    val originX = line.left - sample.left
    val originY = line.top - sample.top
    val width = sample.width()
    val height = sample.height()
    val source = IntArray(width * height)
    bitmap.getPixels(source, 0, width, sample.left, sample.top, width, height)
    // Pick the most consistent corner. Normalize contrast independently of foreground hue
    // or the polarity of the background. Non-text edges remain in the comparison.
    val corners = listOf(source.first(), source[width - 1], source[source.size - width], source.last())
    val paper = corners.minBy { color -> corners.sumOf { inkDistance(color, it) } }
    var peak = 0
    var foreground = Color.BLACK
    for (i in source.indices) {
      val pixel = source[i]
      if (Color.alpha(pixel) != 255) return false
      source[i] = inkDistance(pixel, paper)
      if (source[i] > peak) {
        foreground = pixel
        peak = source[i]
      }
    }
    if (peak < 48) return false
    for (i in source.indices) {
      val alpha = source[i] * 255 / peak
      source[i] = if (alpha < 24) 0 else alpha
    }
    val observed = extent(source, width, false) ?: return false
    val advances = FloatArray(text.length)
    val bounds = Rect()
    val stride = width + 2 * PAD
    val rendered = IntArray(stride * (height + 2 * PAD))
    val scratch = Bitmap.createBitmap(stride, height + 2 * PAD, Bitmap.Config.ARGB_8888)
    try {
      val canvas = Canvas(scratch)
      paint.textSize = size
      paint.color = foreground
      paint.letterSpacing = 0f
      for (face in faces) {
        paint.typeface = face
        for (subpixel in 0..1) {
          if (exhausted) return false
          probes--
          paint.isSubpixelText = subpixel == 1
          if (!measureClusters(paint, text, advances) || abs(advances.sum() - line.width()) > 2f) continue
          paint.getTextBounds(text, 0, text.length, bounds)
          if (bounds.isEmpty || bounds.left <= -PAD || bounds.right >= width + PAD ||
            abs(bounds.width() - observed.width()) > 3 || abs(bounds.height() - observed.height()) > 3) continue
          rasterPixels -= rendered.size
          scratch.eraseColor(Color.TRANSPARENT)
          val baseline = PAD - bounds.top
          canvas.drawText(text, PAD.toFloat(), baseline.toFloat(), paint)
          scratch.getPixels(rendered, 0, stride, 0, 0, stride, scratch.height)
          val expected = extent(rendered, stride, true) ?: continue
          val metrics = paint.fontMetricsInt
          // An antialiased edge can cross the extent threshold one pixel earlier on
          // HWUI. Try the native origin and baseline before registering by the ink.
          for (native in 0..1) {
            val dx = if (native == 0) PAD - originX else expected.left - observed.left
            val dy = if (native == 0) baseline + metrics.ascent - originY else expected.top - observed.top
            if (abs(dx - PAD + originX) > 1 ||
              baseline - dy - originY !in (-metrics.ascent - 2)..(line.height() - metrics.descent + 2) ||
              expected.left < dx || expected.top < dy || expected.right - dx > width || expected.bottom - dy > height) continue
            if (agrees(source, width, height, rendered, stride, dx, dy, text, advances) &&
              text.all { it.isWhitespace() || paint.hasGlyph(it.toString()) }) return true
          }
        }
      }
      if (exhausted) return false
      val hit = register(bitmap, line, text, size, field) ?: return false
      val fitted = hit.paint
      if (!measureClusters(fitted, text, advances) ||
        text.any { !it.isWhitespace() && !fitted.hasGlyph(it.toString()) }) return false
      val dx = PAD - hit.x - originX
      val dy = PAD - originY
      fun draw(target: Canvas) {
        target.drawText(text, PAD.toFloat(), (PAD + hit.baseline).toFloat(), fitted)
      }
      fun check(image: Bitmap): Boolean {
        image.getPixels(rendered, 0, stride, 0, 0, stride, image.height)
        val expected = extent(rendered, stride, true) ?: return false
        return expected.left >= dx && expected.top >= dy && expected.right - dx <= width &&
          expected.bottom - dy <= height && agrees(source, width, height, rendered, stride, dx, dy, text, advances)
      }
      scratch.eraseColor(Color.TRANSPARENT)
      draw(canvas)
      if (check(scratch)) return true
      // A GPU may position individual glyphs differently. Draw a fresh, uncorrected mask
      // on a private offscreen surface and apply the exact same per-glyph comparison.
      if (exhausted || hardwareProbes <= 0) return false
      hardwareProbes--
      val hardware = deviceBitmap(stride, scratch.height, ::draw) ?: return false
      return try { check(hardware) } finally { hardware.recycle() }
    } finally {
      scratch.recycle()
    }
  }

  private fun measureClusters(font: TextPaint, text: String, advances: FloatArray): Boolean {
    if (font.getTextWidths(text, advances) != text.length) return false
    // The advance of an fi, fl or ff ligature belongs to the first character.
    // The complete cluster is rasterized and checked as a single glyph.
    return advances.indices.all { i ->
      advances[i] > 0f || (advances[i] == 0f && i > 0 && text[i - 1] == 'f' && text[i] in "fil")
    }
  }

  /** Use local background samples and the editor's projection search only to find a
   * candidate paint and origin. Its score is never sufficient evidence on its own. */
  private fun register(bitmap: Bitmap, line: Rect, text: String, size: Float, field: Rect): FontHit? {
    val region = TextRegion(text, line, size, lines = listOf(line), captured = true)
    val sample = InkSample.read(bitmap, Rect(0, 0, bitmap.width, bitmap.height), region, EmptyCoroutineContext, field)
      ?: return null
    val ink = sample.lines.singleOrNull() ?: return null
    val raster = FontRaster(sample, FontLine(text, ink, 0))
    try {
      val probe = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        color = sample.color
      }
      val widths = FloatArray(text.length)
      val bounds = Rect()
      var best: FontHit? = null
      val area = line.width() * line.height()
      // Spaced labels can match several widths before their true typeface.
      // The shared pixel budget and capture deadline still bound this search.
      var remaining = 64
      faces@ for (face in faces) {
        probe.typeface = face
        for (subpixel in 0..1) {
          probe.isSubpixelText = subpixel == 1
          probe.letterSpacing = 0f
          probe.getTextWidths(text, widths)
          val gap = line.width() - widths.sum()
          val spacings = linkedSetOf(0f)
          // Android versions differ in whether the two outside half-spaces
          // contribute to the run. Keep the exact accessibility text size.
          if (text.length > 1 && abs(gap) >= 1f) {
            for (spaces in (text.length - 1)..text.length) {
              val value = gap / (size * spaces)
              if (value !in -0.06f..0.24f) continue
              spacings.add((value * 100).roundToInt() / 100f)
              spacings.add(value)
            }
          }
          for (spacing in spacings) {
            if (exhausted || remaining == 0) break@faces
            probes--
            probe.letterSpacing = spacing
            probe.getTextBounds(text, 0, text.length, bounds)
            if (abs(bounds.width() - ink.width()) > 4 || abs(bounds.height() - ink.height()) > 3) continue
            remaining--
            rasterPixels -= area
            val hit = raster.register(probe) ?: continue
            if (hit.score <= (best?.score ?: .90f)) continue
            val x = hit.x + sample.frame.left - line.left
            val baseline = hit.baseline + sample.frame.top - line.top
            val metrics = probe.fontMetricsInt
            val bearing = (abs(spacing) * size / 2).roundToInt().coerceIn(2, PAD - 1)
            if (abs(x) > bearing || baseline !in (-metrics.ascent - 2)..(line.height() - metrics.descent + 2)) continue
            best = hit.copy(x = x, baseline = baseline)
            if (hit.score >= .9995f) break@faces
          }
        }
      }
      return best
    } finally {
      raster.close()
    }
  }

  private fun extent(pixels: IntArray, width: Int, rendered: Boolean): Rect? {
    val box = Rect()
    for (i in pixels.indices) {
      val alpha = if (rendered) pixels[i] ushr 24 else pixels[i]
      if (alpha < 96) continue
      val x = i % width
      val y = i / width
      box.union(x, y, x + 1, y + 1)
    }
    return box.takeUnless { it.isEmpty }
  }

  private fun agrees(
    source: IntArray, width: Int, height: Int, rendered: IntArray, stride: Int, dx: Int, dy: Int,
    text: String, advances: FloatArray
  ): Boolean {
    var totalError = 0L
    var totalEnergy = 0L
    var left = 0
    var x = (PAD - dx).toFloat()
    val last = advances.indexOfLast { it > 0f }
    for (index in text.indices) {
      if (advances[index] == 0f) continue
      x += advances[index]
      val right = if (index == last) width else x.roundToInt().coerceAtMost(width)
      if (right <= left) return false
      var error = 0L
      var energy = 0L
      for (row in 0 until height) {
        val mask = (row + dy) * stride + dx
        for (col in left until right) {
          val a = source[row * width + col]
          val b = if (mask + col in rendered.indices) rendered[mask + col] ushr 24 else 0
          val delta = a - b
          // A solid stroke appearing or disappearing is stronger evidence than a high mean score.
          if (abs(delta) > 170) return false
          error += delta * delta
          energy += a * a + b * b
        }
      }
      if (!text[index].isWhitespace() && (energy < 32_768 || error * 20 > energy)) return false
      totalError += error
      totalEnergy += energy
      left = right
    }
    return totalEnergy > 0 && totalError * 40 <= totalEnergy
  }

  private companion object {
    const val PAD = 6
    val faces by lazy {
      listOf(Typeface.DEFAULT, Typeface.DEFAULT_BOLD, Typeface.create("sans-serif-medium", Typeface.NORMAL),
        Typeface.SANS_SERIF, Typeface.SERIF, Typeface.MONOSPACE, Typeface.create("sans-serif-condensed", Typeface.NORMAL),
        Typeface.create("sans-serif", Typeface.ITALIC), Typeface.create("google-sans-text", Typeface.NORMAL),
        Typeface.create("google-sans", Typeface.NORMAL)).distinct()
    }
  }
}
