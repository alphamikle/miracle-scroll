package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.withSave
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.PngRows
import java.io.Closeable
import java.io.FileInputStream
import kotlin.math.exp
import kotlin.math.roundToInt

internal const val EDITOR_FILTER_HALO = 64
private const val KERNEL_SCALE = 4096

/** Serial source reads for both viewport tiles and export strips. Every returned bitmap is owned. */
internal class EditorPixelSource(private val image: LongScreenshotCropView.Image) : Closeable {
  private var input: FileInputStream? = null
  private var rows: PngRows? = null
  private var decoder: BitmapRegionDecoder? = null

  @Suppress("DEPRECATION") // File-descriptor overload available at the minimum SDK.
  fun read(bounds: Rect, checkActive: () -> Unit): Bitmap {
    checkActive()
    require(Rect(0, 0, image.width, image.height).contains(bounds) && !bounds.isEmpty)
    if (image.previewSample == 1) {
      val src = Bitmap.createBitmap(image.preview, bounds.left, bounds.top, bounds.width(), bounds.height())
      if (src !== image.preview && src.isMutable && src.config == Bitmap.Config.ARGB_8888 &&
        src.colorSpace?.isSrgb != false) return src
      return try {
        copyRegion(src, Rect(0, 0, src.width, src.height))
      } finally {
        if (src !== image.preview) src.recycle()
      }
    }
    if (input == null) {
      val file = FileInputStream(image.path)
      try {
        val header = PngHeader.read(file)
        if (header.channels > 0 && !header.fitsBitmap) rows = PngRows(file, header, 8 shl 20)
        else decoder = checkNotNull(BitmapRegionDecoder.newInstance(file.fd, false))
        input = file
      } catch (failure: Throwable) {
        file.close()
        throw failure
      }
    }
    decoder?.let { reader ->
      val bitmap = checkNotNull(reader.decodeRegion(bounds, BitmapFactory.Options().apply {
        inScaled = false
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }))
      if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.colorSpace?.isSrgb != false) return bitmap
      return try {
        copyRegion(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
      } finally {
        bitmap.recycle()
      }
    }
    val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
    try {
      val row = IntArray(bounds.width())
      val reader = checkNotNull(rows)
      for (y in bounds.top until bounds.bottom) {
        checkActive()
        reader.read(y, bounds.left, 1, row, checkActive)
        bitmap.setPixels(row, 0, row.size, 0, y - bounds.top, row.size, 1)
      }
      return bitmap
    } catch (failure: Throwable) {
      bitmap.recycle()
      throw failure
    }
  }

  override fun close() {
    decoder?.recycle()
    try {
      rows?.close()
    } finally {
      input?.close()
    }
  }
}

/** Sparse row index. A very tall object is stored once. Candidates retain paint order. */
internal class EditorRenderPlan(
  private val width: Int,
  private val height: Int,
  val edits: List<TextEdit>,
  val objects: List<EditorObject>
) {
  private data class Entry(val index: Int, val item: EditorObject, val bounds: Rect)
  private val bands = HashMap<Int, MutableList<Entry>>()
  private val wideEntries = ArrayList<Entry>()
  val rasterRegions = objects.filter { it.tool.isRegion && it.tool != EditorTool.COVER }

  init {
    objects.forEachIndexed { index, item ->
      val bounds = item.bounds()
      if (bounds.intersect(0, 0, width, height)) {
        val first = bounds.top / 512
        val last = (bounds.bottom - 1) / 512
        val entry = Entry(index, item, bounds)
        if (last - first > 8) wideEntries.add(entry)
        else for (row in first..last) bands.getOrPut(row) { ArrayList() }.add(entry)
      }
    }
  }

  private fun candidates(area: Rect): List<EditorObject> = buildList {
    for (row in area.top / 512..(area.bottom - 1) / 512) {
      bands[row]?.filterTo(this) { Rect.intersects(it.bounds, area) }
    }
    wideEntries.filterTo(this) { Rect.intersects(it.bounds, area) }
  }.distinctBy { it.index }.sortedBy { it.index }.map { it.item }

  private fun drawBase(bitmap: Bitmap, area: Rect, items: List<EditorObject>) {
    val canvas = Canvas(bitmap)
    canvas.translate(-area.left.toFloat(), -area.top.toFloat())
    for (edit in edits) {
      if (Rect.intersects(area, edit.template.bounds)) canvas.drawBitmap(edit.bitmap, null, edit.template.bounds, null)
    }
    canvas.drawEditorObjects(items, area)
    for (item in items) if (item.tool == EditorTool.COVER) canvas.drawEditorCover(item)
  }

  /** Render exactly [target] in original geometry. The sampling window never depends on a strip edge. */
  fun render(source: EditorPixelSource, target: Rect, checkActive: () -> Unit): Bitmap =
    render(source, target, null, checkActive)

  fun render(
    source: EditorPixelSource, target: Rect, original: ((Bitmap, Int, Int) -> Unit)?, checkActive: () -> Unit
  ): Bitmap {
    val items = candidates(target)
    val filters = items.filter { it.tool.isRegion && it.tool != EditorTool.COVER }
    if (filters.isEmpty()) {
      val result = source.read(target, checkActive)
      try {
        original?.invoke(result, 0, 0)
        drawBase(result, target, items)
        return result
      } catch (failure: Throwable) {
        result.recycle()
        throw failure
      }
    }
    val halo = filters.maxOf {
      if (it.tool == EditorTool.BLUR) it.style.intensity.coerceIn(1, 12) * 3
      else it.style.intensity.coerceIn(2, EDITOR_FILTER_HALO) - 1
    }
    val expanded = Rect(target).apply { inset(-halo, -halo); intersect(0, 0, width, height) }
    val base = source.read(expanded, checkActive)
    try {
      original?.invoke(base, target.left - expanded.left, target.top - expanded.top)
      drawBase(base, expanded, candidates(expanded))
      val output = copyRegion(base, Rect(
        target.left - expanded.left, target.top - expanded.top,
        target.right - expanded.left, target.bottom - expanded.top
      ))
      try {
        val raw = IntArray(base.width * base.height)
        base.getPixels(raw, 0, base.width, 0, 0, base.width, base.height)
        val canvas = Canvas(output)
        canvas.translate(-target.left.toFloat(), -target.top.toFloat())
        val paint = Paint(0).apply { blendMode = BlendMode.SRC }
        for (item in filters) {
          checkActive()
          val limit = item.bounds().apply { intersect(0, 0, width, height) }
          val box = Rect(limit)
          if (!box.intersect(target)) continue
          val pixels = if (item.tool == EditorTool.BLUR) blurred(raw, expanded, limit, box, item.style.intensity, checkActive)
          else pixelated(raw, expanded, limit, box, item.style.intensity, checkActive)
          val patch = Bitmap.createBitmap(pixels, box.width(), box.height(), Bitmap.Config.ARGB_8888)
          try {
            canvas.withSave {
              clipPath(item.regionPath())
              drawBitmap(patch, null, box, paint)
            }
          } finally {
            patch.recycle()
          }
        }
        // Covers also sanitize the filter input above, so a neighboring effect cannot reveal their contents.
        for (item in items) if (item.tool == EditorTool.COVER) canvas.drawEditorCover(item)
        return output
      } catch (failure: Throwable) {
        output.recycle()
        throw failure
      }
    } finally {
      base.recycle()
    }
  }
}

private fun copyRegion(source: Bitmap, area: Rect): Bitmap {
  val result = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
  val paint = Paint(0).apply { blendMode = BlendMode.SRC }
  try {
    Canvas(result).drawBitmap(source, area, Rect(0, 0, result.width, result.height), paint)
    return result
  } catch (failure: Throwable) {
    result.recycle()
    throw failure
  }
}

private fun gaussian(sigma: Int): IntArray {
  val radius = sigma * 3
  val samples = DoubleArray(2 * radius + 1) { i ->
    val distance = (i - radius).toDouble() / sigma
    exp(-distance * distance / 2)
  }
  val sum = samples.sum()
  return IntArray(samples.size) { (KERNEL_SCALE * samples[it] / sum).roundToInt() }.apply {
    this[radius] += KERNEL_SCALE - sum()
  }
}

private fun blurred(
  raw: IntArray, area: Rect, limit: Rect, box: Rect, intensity: Int, checkActive: () -> Unit
): IntArray {
  val kernel = gaussian(intensity.coerceIn(1, 12))
  val radius = kernel.size / 2
  val first = maxOf(limit.top, box.top - radius)
  val last = minOf(limit.bottom, box.bottom + radius)
  val width = box.width()
  val stride = area.width()
  val intermediate = IntArray(width * (last - first))
  for (y in first until last) {
    checkActive()
    val row = (y - area.top) * stride
    for (x in box.left until box.right) {
      var a = 0
      var r = 0
      var g = 0
      var b = 0
      for (k in kernel.indices) {
        val px = (x + k - radius).coerceIn(limit.left, limit.right - 1)
        val argb = raw[row + px - area.left]
        val alpha = argb ushr 24
        val weight = kernel[k]
        val colorWeight = alpha * weight
        a += alpha * weight
        r += (argb ushr 16 and 255) * colorWeight
        g += (argb ushr 8 and 255) * colorWeight
        b += (argb and 255) * colorWeight
      }
      intermediate[(y - first) * width + x - box.left] = pack(
        (a + KERNEL_SCALE / 2) / KERNEL_SCALE, (r + 522240) / 1044480,
        (g + 522240) / 1044480, (b + 522240) / 1044480
      )
    }
  }
  val result = IntArray(width * box.height())
  for (y in box.top until box.bottom) {
    checkActive()
    for (x in 0 until width) {
      var a = 0
      var r = 0
      var g = 0
      var b = 0
      for (k in kernel.indices) {
        val py = (y + k - radius).coerceIn(limit.top, limit.bottom - 1)
        val pixel = intermediate[(py - first) * width + x]
        val weight = kernel[k]
        a += (pixel ushr 24) * weight
        r += (pixel ushr 16 and 255) * weight
        g += (pixel ushr 8 and 255) * weight
        b += (pixel and 255) * weight
      }
      val alpha = (a + KERNEL_SCALE / 2) / KERNEL_SCALE
      if (alpha > 0 && a > 0) result[(y - box.top) * width + x] =
        pack(alpha, (r * 255 + a / 2) / a, (g * 255 + a / 2) / a, (b * 255 + a / 2) / a)
    }
  }
  return result
}

private fun pixelated(
  raw: IntArray, area: Rect, limit: Rect, box: Rect, intensity: Int, checkActive: () -> Unit
): IntArray {
  val block = intensity.coerceIn(2, EDITOR_FILTER_HALO)
  val width = box.width()
  val result = IntArray(width * box.height())
  val x0 = limit.left + (box.left - limit.left) / block * block
  val y0 = limit.top + (box.top - limit.top) / block * block
  for (y in y0 until box.bottom step block) {
    checkActive()
    val bottom = minOf(y + block, limit.bottom)
    for (x in x0 until box.right step block) {
      val right = minOf(x + block, limit.right)
      var a = 0
      var r = 0
      var g = 0
      var b = 0
      for (j in y until bottom) for (i in x until right) {
        val pixel = raw[(j - area.top) * area.width() + i - area.left]
        val alpha = pixel ushr 24
        a += alpha
        r += (pixel ushr 16 and 255) * alpha
        g += (pixel ushr 8 and 255) * alpha
        b += (pixel and 255) * alpha
      }
      val count = (right - x) * (bottom - y)
      val color = if (a == 0) 0 else pack((a + count / 2) / count, (r + a / 2) / a, (g + a / 2) / a, (b + a / 2) / a)
      for (j in maxOf(y, box.top) until minOf(bottom, box.bottom)) {
        val at = (j - box.top) * width - box.left
        result.fill(color, at + maxOf(x, box.left), at + minOf(right, box.right))
      }
    }
  }
  return result
}

private fun pack(a: Int, r: Int, g: Int, b: Int) =
  (a shl 24) or (r.coerceAtMost(255) shl 16) or (g.coerceAtMost(255) shl 8) or b.coerceAtMost(255)
