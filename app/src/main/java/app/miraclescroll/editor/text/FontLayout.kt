package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

internal fun patchLayout(
  text: String, paint: TextPaint, width: Int, alignment: Layout.Alignment, spacing: Float
): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
  .setAlignment(alignment).setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
  .setIncludePad(false).setLineSpacing(spacing, 1f).build()

internal data class FontLayout(
  val rect: Rect, val layout: StaticLayout, val x: Int, val y: Int,
  val detectedLines: Int, val maxLines: Int, val spacing: Float, val score: Float
)

/** Locate actual line breaks in a string from accessibility, or an OCR block
 * whose original lines were joined with spaces. Preserve explicit blank lines. */
private fun visualLines(text: String, boxes: List<Rect>): List<FontLine> {
  val explicit = text.split('\n').withIndex().filter { it.value.isNotBlank() }
  if (explicit.size >= boxes.size) {
    return boxes.mapIndexed { i, box -> FontLine(explicit[i].value, box, explicit[i].index) }
  }
  val advances = FloatArray(text.length)
  TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = 64f
    getTextWidths(text, advances)
  }
  val scale = advances.sum() / boxes.sumOf { it.width() }
  val result = mutableListOf<FontLine>()
  var start = 0
  for ((index, box) in boxes.withIndex()) {
    if (start == text.length) break
    val target = box.width() * scale
    var end = text.length
    if (index != boxes.lastIndex) {
      var best = Float.MAX_VALUE
      var width = 0f
      for (i in start until text.lastIndex) {
        width += advances[i]
        if (text[i + 1] == '\n') {
          if (width <= target + 48f) end = i + 1
          break
        }
        if (text[i].isHighSurrogate() || text[i].isWhitespace()) continue
        val penalty = if (text[i + 1].isWhitespace()) 0f else 55f
        val cost = abs(width - target) + penalty
        if (cost < best) {
          end = i + 1
          best = cost
        }
        if (width > target + 64f) break
      }
    }
    if (end <= start) break
    val value = text.substring(start, end).trimEnd()
    if (value.isNotBlank()) result.add(FontLine(value, box, index))
    start = end
    while (start < text.length && text[start].isWhitespace()) start++
  }
  return result
}

private data class Anchor(val line: FontLine, val hit: FontHit, val advance: Float) {
  val start get() = hit.x
  val center get() = start + advance.toInt() / 2
  val end get() = start + advance.toInt()
}

private fun List<Int>.middle() = sorted()[size / 2]

internal fun fitLayout(
  sample: InkSample, region: TextRegion, context: CoroutineContext, previous: List<TextPaint>
): FontLayout? {
  val lines = visualLines(region.text, sample.lines)
  val reference = lines.maxByOrNull { it.box.width() * it.box.height() } ?: return null
  val hit = FontMatcher(sample, reference, context).search(region.textSizePx, previous) ?: return null
  val paint = hit.paint
  val anchors = lines.mapNotNull { line ->
    context.ensureActive()
    val match = if (line === reference) hit else {
      val raster = FontRaster(sample, line)
      try {
        raster.register(paint)
      } finally {
        raster.close()
      }
    }
    match?.let { Anchor(line, it, paint.measureText(line.text)) }
  }

  val legal = sample.legal
  val left = anchors.map { it.start }.middle()
  val center = anchors.map { it.center }.middle()
  val right = anchors.map { it.end }.middle()
  val rtl = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(reference.text, 0, reference.text.length)
  val leftGap = left - legal.left
  val rightGap = legal.right - right
  // For a paragraph, the invariant edge is stronger evidence than the field padding.
  val startError = anchors.sumOf { abs(it.start - left) }
  val centerError = anchors.sumOf { abs(it.center - center) }
  val endError = anchors.sumOf { abs(it.end - right) }
  // Centered lines of nearly equal length can vary by less than a third
  // of an em at both edges while still sharing a precise center.
  val sharedCenter = minOf(startError, endError) > 2 &&
    anchors.maxOf { it.center } - anchors.minOf { it.center } <= 2
  val aligned = sharedCenter || maxOf(startError, centerError, endError) > paint.textSize * .35f
  val centered = if (aligned) centerError < minOf(startError, endError) else {
    minOf(leftGap, rightGap) > paint.textSize * .2f &&
      abs(leftGap - rightGap) < paint.textSize * .45f
  }
  val atEnd = if (aligned) endError < startError else leftGap - rightGap > paint.textSize * .45f ||
    (rtl && rightGap - leftGap < paint.textSize * .45f)
  val alignment = when {
    centered -> Layout.Alignment.ALIGN_CENTER
    atEnd == rtl -> Layout.Alignment.ALIGN_NORMAL
    else -> Layout.Alignment.ALIGN_OPPOSITE
  }
  val available = when {
    centered -> 2 * minOf(center - legal.left, legal.right - center)
    atEnd -> right - legal.left
    else -> legal.right - left
  }

  val metrics = paint.fontMetricsInt
  val steps = anchors.zipWithNext { a, b ->
    ((b.hit.baseline - a.hit.baseline).toFloat() / (b.line.index - a.line.index)).roundToInt()
  }
  val spacing = if (steps.isEmpty()) 0f else {
    val natural = metrics.descent - metrics.ascent
    (steps.middle() - natural).coerceAtLeast(-natural / 2).toFloat()
  }
  val detectedLines = maxOf(sample.lines.size, 1 + region.text.count { it == '\n' })
  val maxLines = if (region.maxLines in 1..128) maxOf(detectedLines, region.maxLines) else detectedLines
  // Ink bounds can be narrower than the typographic advance by both side bearings.
  val minimum = ceil(anchors.maxOf { it.advance }).toInt().coerceAtLeast(1)
  val width = maxOf(available, minimum)
  val text = region.text
  fun layoutAt(w: Int) = patchLayout(text, TextPaint(paint), w, alignment, spacing)
  var layout = layoutAt(width)
  if (lines.size > 1 && minimum < width && lines.size == detectedLines) {
    fun matches(candidate: StaticLayout): Boolean {
      if (candidate.lineCount != lines.size) return false
      return lines.all { line ->
        val start = candidate.getLineStart(line.index)
        val end = candidate.getLineEnd(line.index)
        text.substring(start, end).trimEnd() == line.text.trimEnd()
      }
    }
    // Recover as much of the allowed width as possible without moving a word
    // to a different line in the original text.
    if (!matches(layout)) {
      var low = minimum
      var high = width - 1
      while (low <= high) {
        val mid = (low + high) / 2
        val candidate = layoutAt(mid)
        if (matches(candidate)) {
          layout = candidate
          low = mid + 1
        } else high = mid - 1
      }
    }
  }

  val x = when {
    centered -> center - layout.width / 2
    atEnd -> right - layout.width
    else -> left
  }
  val offsets = anchors.filter { it.line.index < layout.lineCount }
    .map { it.hit.baseline - layout.getLineBaseline(it.line.index) }
  if (offsets.isEmpty()) return null
  val y = offsets.middle()
  val firstBaseline = y + layout.getLineBaseline(0)
  val lastBaseline = y + layout.getLineBaseline(minOf(layout.lineCount, detectedLines) - 1)
  val rect = Rect(legal.left, firstBaseline + metrics.top - 1,
    legal.right, lastBaseline + metrics.bottom + 1)
  for (box in sample.lines) rect.union(box)
  if (!rect.intersect(0, 0, sample.width, sample.height)) return null
  val (dx, dy) = registerLayout(sample, layout, rect, x, y, context)
  rect.top = maxOf(0, rect.top + minOf(0, dy))
  rect.bottom = minOf(sample.height, rect.bottom + maxOf(0, dy))
  // A previously edited paragraph may now occupy only its first line.
  // Reserve the saved space after registering the ink that is actually there.
  if (maxLines > detectedLines) rect.bottom = maxOf(rect.bottom, legal.bottom)
  return FontLayout(rect, layout, x + dx - rect.left, y + dy - rect.top,
    detectedLines, maxLines, spacing, hit.score)
}

/** StaticLayout rounds center and end positions using the shaped line extent.
 * Register its actual drawing, then move the anchor, keeping the layout width
 * and alignment intact so a replacement of a different length still aligns. */
private fun registerLayout(
  sample: InkSample, layout: StaticLayout, rect: Rect, x: Int, y: Int, context: CoroutineContext
): Pair<Int, Int> {
  val radius = 2
  val side = 2 * radius + 1
  val width = rect.width() + 2 * radius
  val height = rect.height() + 2 * radius
  val raster = IntArray(width * height)
  val scratch = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
  try {
    val canvas = Canvas(scratch)
    canvas.translate((x - rect.left + radius).toFloat(), (y - rect.top + radius).toFloat())
    layout.draw(canvas)
    scratch.getPixels(raster, 0, width, 0, 0, width, height)
  } finally {
    scratch.recycle()
  }

  // With fixed source and raster energy, maximizing the dot product minimizes
  // squared coverage error. The guard band lets every offset use the same pixels.
  val scores = LongArray(side * side)
  for (row in 0 until rect.height()) {
    if (row % 32 == 0) context.ensureActive()
    val start = (rect.top + row) * sample.width + rect.left
    for (col in 0 until rect.width()) {
      val alpha = sample.alpha[start + col]
      if (alpha == 0) continue
      for (v in 0 until side) {
        val offset = (row + v) * width + col
        for (u in 0 until side) scores[v * side + u] += alpha.toLong() * (raster[offset + u] ushr 24)
      }
    }
  }
  var best = scores.size / 2
  fun distance(i: Int) = abs(i % side - radius) + abs(i / side - radius)
  for (i in scores.indices) {
    if (scores[i] > scores[best] || scores[i] == scores[best] && distance(i) < distance(best)) best = i
  }
  return (radius - best % side) to (radius - best / side)
}
