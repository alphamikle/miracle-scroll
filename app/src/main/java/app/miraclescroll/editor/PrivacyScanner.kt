package app.miraclescroll.editor

import android.content.Context
import android.graphics.Rect
import app.miraclescroll.editor.text.OcrEngine
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.editor.privacy.PrivacyClassifier
import app.miraclescroll.editor.privacy.PrivacyStrips
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/** Local privacy scanning over native-resolution strips. No OCR text is logged. */
internal object PrivacyScanner {
  suspend fun scan(
    context: Context,
    image: LongScreenshotCropView.Image,
    level: Int,
    onProgress: (Float) -> Unit
  ): List<Rect> = scan(context, image, level, null, onProgress)

  suspend fun scan(
    context: Context,
    image: LongScreenshotCropView.Image,
    level: Int,
    plan: EditorRenderPlan? = null,
    onProgress: (Float) -> Unit
  ): List<Rect> = withContext(Dispatchers.Default) {
    currentCoroutineContext().ensureActive()
    onProgress(0f)
    if (level <= 0 || image.width <= 0 || image.height <= 0) {
      onProgress(1f)
      return@withContext emptyList()
    }
    val app = context.applicationContext
    val strips = PrivacyStrips.plan(image.width, image.height)
    if (strips.isEmpty()) {
      onProgress(1f)
      return@withContext emptyList()
    }
    val output = ArrayList<Rect>()
    val seen = HashSet<Rect>()
    val coroutine = currentCoroutineContext()
    val checkActive = { coroutine.ensureActive() }

    OcrEngine.withRecognizer(app) { recognizer ->
      EditorPixelSource(image).use { source ->
        for (strip in strips) {
          checkActive()
          val area = Rect(0, strip.top, image.width, strip.bottom)
          val bitmap = plan?.render(source, area, checkActive) ?: source.read(area, checkActive)
          try {
            checkActive()
            val regions = recognizer.recognize(bitmap)
            checkActive()
            collectStripMatches(
              regions = regions,
              stripTop = strip.top,
              stripBottom = strip.bottom,
              ownedTop = strip.ownedTop,
              ownedBottom = strip.ownedBottom,
              imageWidth = image.width,
              imageHeight = image.height,
              level = level,
              output = output,
              seen = seen
            )
          } finally {
            bitmap.recycle()
          }
          val progress = (strip.ownedBottom.toFloat() / image.height).coerceIn(0f, 1f)
          onProgress(progress)
        }
      }
    }
    currentCoroutineContext().ensureActive()
    onProgress(1f)
    output.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left }.thenBy { it.bottom }.thenBy { it.right })
  }

  private fun collectStripMatches(
    regions: List<TextRegion>,
    stripTop: Int,
    stripBottom: Int,
    ownedTop: Int,
    ownedBottom: Int,
    imageWidth: Int,
    imageHeight: Int,
    level: Int,
    output: MutableList<Rect>,
    seen: MutableSet<Rect>
  ) {
    if (regions.isEmpty()) return
    val stripHeight = stripBottom - stripTop
    val matches = PrivacyClassifier.classifyLines(regions.map { it.text }, level)
    if (matches.isEmpty()) return
    val imageBounds = Rect(0, 0, imageWidth, imageHeight)
    for (match in matches) {
      val line = regions.getOrNull(match.line) ?: continue
      val bounds = line.bounds
      if (bounds.isEmpty) continue
      if (stripTop > 0 && bounds.top <= 1) continue
      if (stripBottom < imageHeight && bounds.bottom >= stripHeight - 1) continue
      val centerY = stripTop + (bounds.top + bounds.bottom) / 2
      if (centerY < ownedTop || centerY >= ownedBottom) continue

      val local = if (level >= 3 || (match.start == 0 && match.end == line.text.length)) {
        Rect(bounds)
      } else {
        substringBounds(line, match.start, match.end)
      }
      local.offset(0, stripTop)
      if (local.isEmpty || !local.intersect(imageBounds)) continue
      if (seen.add(Rect(local))) output.add(local)
    }
  }

  /** Uses refined CTC glyph boxes when available and a bounded horizontal fallback otherwise. */
  private fun substringBounds(region: TextRegion, start: Int, end: Int): Rect {
    val from = start.coerceIn(0, region.text.length)
    val to = end.coerceIn(from, region.text.length)
    var union: Rect? = null
    for (glyph in region.glyphs) {
      if (glyph.end <= from || glyph.start >= to || glyph.bounds.isEmpty) continue
      if (union == null) union = Rect(glyph.bounds) else union.union(glyph.bounds)
    }
    if (union != null && !union.isEmpty) return union

    val bounds = Rect(region.bounds)
    val textLength = region.text.length.coerceAtLeast(1)
    val left = bounds.left + (bounds.width().toLong() * from / textLength).toInt()
    val right = bounds.left + ceil(bounds.width().toDouble() * to / textLength).toInt()
    return Rect(left.coerceIn(bounds.left, bounds.right), bounds.top,
      right.coerceIn(left, bounds.right).coerceAtLeast(minOf(bounds.right, left + 1)), bounds.bottom)
  }
}
