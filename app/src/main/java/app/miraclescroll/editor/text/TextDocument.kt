package app.miraclescroll.editor.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.miraclescroll.gallery.GalleryPng
import app.miraclescroll.gallery.PngHeader
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.text.TextPaint
import app.miraclescroll.editor.CropRows
import app.miraclescroll.editor.LongScreenshotCropView
import app.miraclescroll.editor.withRegionDecoder
import app.miraclescroll.util.FinalImageExporter
import java.io.File
import java.util.BitSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A document belongs to a single EditorSession. Edits are snapshots, so export and undo
 * never mutate a bitmap used by a view, an earlier edit, or the source image.
 */
internal class TextDocument {
  private var sourceUri: Uri? = null
  private val selections = Mutex()
  private class RecognitionCache {
    val tiles = LinkedHashMap<Rect, List<TextRegion>>(8, .75f, true)
    val fonts = ArrayList<TextPaint>()
    @Volatile var metadata: List<TextRegion>? = null
  }

  @Volatile private var recognition = RecognitionCache()

  private val history = mutableListOf(emptyList<TextEdit>())
  private var position = 0
  var onCommit: ((Int) -> Unit)? = null
  val edits: List<TextEdit> get() = history[position]
  val canUndo get() = position > 0
  val canRedo get() = position < history.lastIndex

  fun attach(uri: Uri?) { sourceUri = uri }

  fun clear() {
    if (history.size > 1 || history[0].isNotEmpty()) {
      history.clear()
      history.add(emptyList())
      position = 0
    }
    // A cancelled lookup can still be unwinding on a worker. It owns its old cache.
    recognition = RecognitionCache()
  }

  fun undo() { if (canUndo) position-- }
  fun redo() { if (canRedo) position++ }

  fun currentText(template: TextTemplate): String =
    edits.firstOrNull { it.template === template }?.text ?: template.region.text

  fun commit(template: TextTemplate, text: String): Boolean {
    if (currentText(template) == text) return true
    // A resized template was sampled from the composite. Its sparse pixels need
    // the earlier layers beneath them, including any restoration outside its bounds.
    val next = edits.filterNot { it.template === template }.toMutableList()
    if (text != template.region.text) {
      if (!TextRenderer.fits(template, text)) return false
      val bitmap = try {
        renderedEdit(template, text)
      } catch (_: OutOfMemoryError) {
        return false
      }
      next.add(TextEdit(template, text, bitmap))
    }
    history.subList(position + 1, history.size).clear()
    history.add(next)
    position++
    // Retain a bounded undo stack. Shared templates and patches count only once.
    if (history.size > 32) history.removeAt(0)
    val seen = HashSet<Bitmap>()
    var bytes = 0L
    for (index in history.lastIndex downTo 0) {
      for (edit in history[index]) {
        if (seen.add(edit.bitmap)) bytes += edit.bitmap.allocationByteCount
        if (seen.add(edit.template.background)) bytes += edit.template.background.allocationByteCount
      }
      if (bytes > 32L * 1024 * 1024 && index < history.lastIndex - 1) {
        history.subList(0, index + 1).clear()
        break
      }
    }
    position = history.lastIndex
    onCommit?.invoke(position)
    return true
  }

  private fun RecognitionCache.captured(
    context: Context, image: LongScreenshotCropView.Image, hasAccess: () -> Boolean
  ): List<TextRegion> =
    metadata ?: CaptureTextStore.read(context, File(image.path), sourceUri, image.width, image.height, hasAccess)
      .also { if (hasAccess()) metadata = it }

  private suspend fun RecognitionCache.match(
    source: Bitmap, area: Rect, region: TextRegion, clip: Rect
  ): TextTemplate? {
    val corrected = if (region.captured) region.text else currencyGlyphs(region.text)
    // Compare the two renditions without capping both scores at the same OCR
    // confidence. Keep the original OCR confidence when displaying the warning.
    val optical = if (corrected == region.text) region else region.copy(confidence = 1f)
    var template = TextRenderer.fit(source, area, optical, fonts, clip) ?: return null
    if (corrected != region.text) {
      if (template.fidelity < .995f) {
        val alternate = TextRenderer.fit(source, area, optical.copy(text = corrected), fonts, clip)
        if (alternate != null && alternate.fidelity > template.fidelity + .005f) template = alternate
      }
      template = template.copy(region = region.copy(text = template.region.text),
        fidelity = minOf(template.fidelity, region.confidence))
    }
    if (template.fidelity >= .95f) {
      // Reuse only the type parameters, never the source pixel samples or the original string.
      val paint = TextPaint(template.paint)
      fonts.removeAll { it.equalsForTextMeasurement(paint) }
      fonts.add(0, paint)
      if (fonts.size > 12) fonts.removeAt(fonts.lastIndex)
    }
    return template.withInkMask(source, area)
  }

  suspend fun select(
    context: Context, image: LongScreenshotCropView.Image, x: Int, y: Int,
    hasAccess: () -> Boolean = { true }
  ): TextTemplate? {
    if (!hasAccess() || x !in 0 until image.width || y !in 0 until image.height) return null
    val existing = edits
    val cache = recognition
    val app = context.applicationContext
    return withContext(Dispatchers.Default) {
      selections.withLock {
        if (!hasAccess()) return@withLock null
        val index = cache.captured(app, image, hasAccess)
        if (!hasAccess()) return@withLock null
        val known = closestRegion(index, x, y)
        val capturedHit = known != null && known.lines.ifEmpty { listOf(known.bounds) }.any { it.contains(x, y) }
        // A replacement can extend into another column's detection radius.
        // Only its visible lines, never its padding, outrank a nearby original.
        if (!capturedHit) {
          for (i in existing.indices.reversed()) {
            val edit = existing[i]
            if (!edit.template.bounds.contains(x, y)) continue
            val replacement = edit.replacementRegion() ?: continue
            if (replacement.lines.any { it.contains(x, y) } && existing.visibleTemplate(i) === edit.template) {
              return@withLock edit.template
            }
          }
        }
        // A captured line can extend past its fitted patch. Resolve that line
        // before sampling the original pixels, even on a near miss.
        if (known != null) existing.matchingEdit(known)?.let { return@withLock it }
        if (!capturedHit) {
          val direct = existing.indexOfLast { it.template.bounds.contains(x, y) }
          if (direct >= 0) return@withLock existing.visibleTemplate(direct)
        }
        val area = sourceArea(image, x, y, known)
        val source = image.readArea(area) ?: return@withLock null
        try {
          ensureActive()
          if (known != null && area.contains(known.bounds)) {
            val clip = labelArea(known, index, area)
            val bounds = Rect(known.bounds)
            if (clip != null && bounds.intersect(clip)) {
              cache.match(source, area, known.copy(bounds = bounds), clip)?.let { return@withLock it }
            }
          }
          if (!hasAccess()) return@withLock null
          val regions = cache.tiles[area] ?: OcrEngine.recognize(app, source)
            .filter { it.text.isNotBlank() && !it.bounds.isEmpty }
            .also {
              ensureActive()
              if (!hasAccess()) return@withLock null
              if (cache.tiles.size >= 8) cache.tiles.remove(cache.tiles.keys.first())
              cache.tiles[area] = it
            }
          val hit = closestRegion(regions, x - area.left, y - area.top) ?: return@withLock null
          val clip = labelArea(hit, regions, Rect(0, 0, source.width, source.height)) ?: return@withLock null
          clip.offset(area.left, area.top)
          val recognized = hit.translated(area.left, area.top).copy(bounds = clip)
          val block = reconcileBlock(known, recognized, index) ?: return@withLock null
          existing.matchingEdit(block)?.let { return@withLock it }
          cache.match(source, area, block, clip)
        } finally {
          source.recycle()
        }
      }
    }
  }

  /** Never use a tile result or captured string for a user-drawn rectangle.
   * Decode just those pixels, including the edits visible when Confirm was pressed.
   */
  suspend fun selectArea(
    context: Context, image: LongScreenshotCropView.Image, area: Rect, hasAccess: () -> Boolean
  ): TextTemplate? {
    if (!hasAccess() || area.isEmpty || !Rect(0, 0, image.width, image.height).contains(area)) return null
    val cache = recognition
    val app = context.applicationContext
    val existing = edits.filter { Rect.intersects(it.template.bounds, area) }
    return withContext(Dispatchers.Default) {
      selections.withLock {
        if (!hasAccess()) return@withLock null
        val source = image.readArea(area, mutable = existing.isNotEmpty()) ?: return@withLock null
        try {
          if (existing.isNotEmpty()) {
            val canvas = Canvas(source)
            canvas.translate(-area.left.toFloat(), -area.top.toFloat())
            for (edit in existing) canvas.drawBitmap(edit.bitmap, null, edit.template.bounds, null)
          }
          ensureActive()
          val regions = OcrEngine.recognize(app, source)
          ensureActive()
          if (!hasAccess()) return@withLock null
          val hit = regions.minByOrNull {
            val dx = it.bounds.exactCenterX() - source.width / 2f
            val dy = it.bounds.exactCenterY() - source.height / 2f
            dx * dx + dy * dy
          } ?: return@withLock null
          val local = ocrBlock(source, regions, hit.bounds.centerX(), hit.bounds.centerY()) ?: return@withLock null
          val bounds = labelArea(local, regions, Rect(0, 0, source.width, source.height), useFullArea = true)
            ?: return@withLock null
          bounds.offset(area.left, area.top)
          val recognized = local.translated(area.left, area.top)
          val index = cache.captured(app, image, hasAccess)
          if (!hasAccess()) return@withLock null
          val fields = index.filter { field ->
            field.lines.ifEmpty { listOf(field.bounds) }.any { line ->
              recognized.lines.any { Rect.intersects(it, line) }
            }
          }
          if (fields.size > 1) return@withLock null
          val field = fields.singleOrNull()
          if (field != null && !bounds.intersect(field.bounds)) return@withLock null
          if (recognized.lines.any { !bounds.contains(it) }) return@withLock null
          val block = recognized.copy(bounds = bounds, maxLength = field?.maxLength ?: -1,
            maxLines = field?.maxLines ?: -1)
          cache.match(source, area, block, bounds)
        } finally {
          source.recycle()
        }
      }
    }
  }

  /** Metadata is optional. A publication that succeeded must remain a success even on
   * devices where a private index cannot be read or saved.
   */
  fun saveMetadata(
    context: Context, image: LongScreenshotCropView.Image, rows: List<CropRows>,
    edits: List<TextEdit>, result: FinalImageExporter.Result.Saved, hasAccess: () -> Boolean
  ) {
    try {
      if (!hasAccess()) return
      val index = recognition.captured(context, image, hasAccess)
      if (!hasAccess()) return
      val regions = exportedRegions(index, edits, rows, result.topInset)
      val saved = result.capture
      if (regions.isNotEmpty()) CaptureTextStore.save(context, saved.uri, saved.width, saved.height, regions, hasAccess)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      // The saved PNG is self-contained. Future edits will use on-device OCR.
    } catch (_: OutOfMemoryError) {
      // Best effort only, especially for images near the device memory limit.
    }
  }
}

/** Match the original ink, never two patches merely sharing padding. */
private fun List<TextEdit>.matchingEdit(region: TextRegion): TextTemplate? {
  val guides = region.lines.ifEmpty { listOf(region.bounds) }
  val index = indexOfLast { edit ->
    val original = edit.template.region
    original.lines.ifEmpty { listOf(original.bounds) }.any { line ->
      guides.any { line.contains(it.centerX(), it.centerY()) && it.contains(line.centerX(), line.centerY()) }
    } || edit.erases(region)
  }
  return if (index < 0) null else visibleTemplate(index)
}

/** Follow later edits even when the tap landed in an older patch's wider margin. */
private fun List<TextEdit>.visibleTemplate(index: Int): TextTemplate {
  var current = this[index]
  for (i in index + 1 until size) {
    val later = this[i]
    if (!Rect.intersects(current.template.bounds, later.template.bounds)) continue
    val visible = current.replacementRegion() ?: continue
    if (later.erases(visible)) current = later
  }
  return current.template
}

/** A cropped OCR result cannot safely represent just part of a longer field. */
internal fun constrainFallback(known: TextRegion, recognized: TextRegion): TextRegion? {
  if (known.text != recognized.text || recognized.lines.isEmpty()) return null
  val guides = known.lines.ifEmpty { listOf(known.bounds) }
  if (!recognized.lines.all { line -> guides.any { it.contains(line.centerX(), line.centerY()) } }) return null
  val available = Rect(recognized.bounds)
  if (!available.intersect(known.bounds)) return null
  return recognized.copy(bounds = available, maxLength = known.maxLength, maxLines = known.maxLines,
    textSizePx = known.textSizePx, color = known.color)
}

private val amountSuffix = Regex("(?<=\\d)(\\s*)[РPрp](?=\\s|$)")
private fun currencyGlyphs(text: String): String = amountSuffix.replace(text) { it.groupValues[1] + "₽" }

/** OCR may combine an unindexed label with a neighboring indexed field. A tap on
 * the free end of that line must not bypass the field's bounds or input limits.
 */
internal fun reconcileBlock(known: TextRegion?, recognized: TextRegion, index: List<TextRegion>): TextRegion? {
  val ink = recognized.lines.ifEmpty { listOf(recognized.bounds) }
  val available = Rect(recognized.bounds)
  val span = Rect(ink.first()).also { box -> ink.forEach { box.union(it) } }
  var field = known
  for (other in index) {
    if (!Rect.intersects(recognized.bounds, other.bounds)) continue
    val guides = other.lines.ifEmpty { listOf(other.bounds) }
    if (guides.none { line -> ink.any { Rect.intersects(line, it) } }) {
      // Respect indexed neighbors even when the detector missed the other column.
      for (line in guides) {
        if (line.bottom <= span.top || line.top >= span.bottom) continue
        // A single rectangular editor cannot wrap around a neighbor at the
        // end of a shorter line. Do not offer a patch that could overwrite it.
        if (Rect.intersects(span, line)) return null
        if (line.right <= span.left) available.left = maxOf(available.left, line.right)
        if (line.left >= span.right) available.right = minOf(available.right, line.left)
      }
      continue
    }
    if (field != null && field != other) return null
    field = other
  }
  val limited = if (available == recognized.bounds) recognized else recognized.copy(bounds = available)
  return if (field == null) limited else constrainFallback(field, limited)
}

/** A font's ascent and descent can overlap a neighbor's line box. Retain a bit
 * per pixel instead of a second original patch so those gutters stay untouched.
 */
private fun TextTemplate.withInkMask(source: Bitmap, area: Rect): TextTemplate {
  val mask = BitSet(bounds.width() * bounds.height())
  val before = IntArray(bounds.width())
  val after = IntArray(before.size)
  for (y in 0 until bounds.height()) {
    source.getPixels(before, 0, before.size, bounds.left - area.left, bounds.top - area.top + y, before.size, 1)
    background.getPixels(after, 0, after.size, 0, y, after.size, 1)
    for (x in before.indices) if (before[x] != after[x]) mask.set(y * before.size + x)
  }
  return copy(clearedPixels = mask)
}

internal fun renderedEdit(template: TextTemplate, text: String): Bitmap {
  val rendered = TextRenderer.render(template, text)
  val mask = template.clearedPixels ?: return rendered
  val result = if (rendered.isMutable && rendered !== template.background) rendered else {
    checkNotNull(rendered.copy(Bitmap.Config.ARGB_8888, true)).also {
      if (rendered !== template.background) rendered.recycle()
    }
  }
  result.setHasAlpha(true)
  val row = IntArray(result.width)
  val paper = IntArray(row.size)
  for (y in 0 until result.height) {
    result.getPixels(row, 0, row.size, 0, y, row.size, 1)
    template.background.getPixels(paper, 0, row.size, 0, y, row.size, 1)
    for (x in row.indices) {
      if (row[x] == paper[x] && !mask[y * row.size + x]) row[x] = 0
    }
    result.setPixels(row, 0, row.size, 0, y, row.size, 1)
  }
  return result
}

/** Quantize the center so neighboring taps share a recognition pass. Keep a margin
 * around the central band to avoid splitting a line at a tile seam.
 */
private fun sourceArea(image: LongScreenshotCropView.Image, x: Int, y: Int, known: TextRegion?): Rect {
  val hit = known?.bounds
  if (hit != null && hit.width() <= 2048 && hit.height() <= 1536) {
    val pad = (known.textSizePx * 1.6f).toInt().coerceIn(104, 160)
    return Rect(maxOf(0, hit.left - pad), maxOf(0, hit.top - pad),
      minOf(image.width, hit.right + pad), minOf(image.height, hit.bottom + pad))
  }
  val width = minOf(image.width, 2048)
  val height = minOf(image.height, 1024)
  val left = ((x / 768) * 768 + 384 - width / 2).coerceIn(0, image.width - width)
  val top = ((y / 448) * 448 + 224 - height / 2).coerceIn(0, image.height - height)
  return Rect(left, top, left + width, top + height)
}

private fun LongScreenshotCropView.Image.readArea(area: Rect, mutable: Boolean = false): Bitmap? {
  if (previewSample == 1) {
    val result = Bitmap.createBitmap(preview, area.left, area.top, area.width(), area.height())
    // createBitmap can return the original for a full-size immutable subset.
    if (result !== preview && (!mutable || result.isMutable)) return result
    return try {
      result.copy(Bitmap.Config.ARGB_8888, mutable)
    } finally {
      if (result !== preview) result.recycle()
    }
  }
  if (streamed) {
    if (area.width().toLong() * area.height() > 4_194_304L) return null
    return File(path).inputStream().use { file ->
      GalleryPng(file, PngHeader.read(file), thumbnail = true).use { it.decode(area, 1) {} }
    }
  }
  return withRegionDecoder(this) { decoder ->
    val region = decoder.decodeRegion(area, BitmapFactory.Options().apply {
      inScaled = false
      inMutable = mutable
    }) ?: return@withRegionDecoder null
    if (!mutable || region.isMutable) region else try {
      region.copy(Bitmap.Config.ARGB_8888, true)
    } finally {
      region.recycle()
    }
  }
}
