package app.miraclescroll.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.importflow.writeRgbPng
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.PngRows
import java.io.FileInputStream
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.FinalImageExporter
import app.miraclescroll.util.WatermarkStore
import java.io.OutputStream

internal fun exportEditedRows(
  context: Context,
  image: LongScreenshotCropView.Image,
  rows: List<CropRows>,
  edits: List<TextEdit>,
  objects: List<EditorObject>,
  watermark: Boolean,
  checkActive: () -> Unit
): FinalImageExporter.Result? {
  val kept = CutoutGeometry.union(0, image.height, rows)
  if (kept.isEmpty()) return null
  val signature = if (watermark) CaptureWatermark.plan(image.width, WatermarkStore.current(context)) else null
  val height = Math.addExact(kept.sumOf { it.height }, signature?.extra ?: 0)
  return FinalImageExporter.exportPng(context, image.width, height, signature?.above ?: 0, checkActive) { output ->
    writeEditedRows(output, image, kept, edits, objects, checkActive, context, signature)
  }
}

/** The output contains only freshly encoded pixels. The renderer never sees output-relative coordinates. */
internal fun writeEditedRows(
  output: OutputStream,
  image: LongScreenshotCropView.Image,
  kept: List<CropRows>,
  edits: List<TextEdit>,
  objects: List<EditorObject>,
  checkActive: () -> Unit,
  context: Context? = null,
  signature: CaptureWatermark.Plan? = null
) {
  val width = image.width
  val height = Math.addExact(kept.sumOf { it.height }, signature?.extra ?: 0)
  val plan = EditorRenderPlan(width, image.height, edits, objects)
  val stripRows = (524_288 / width).coerceIn(1, 256)
  require(kept.isNotEmpty() && kept.all { it.top >= 0 && it.top < it.bottom && it.bottom <= image.height } &&
    kept.zipWithNext().all { (left, right) -> left.bottom <= right.top })
  fun encode(native: PngRows?) = EditorPixelSource(image).use { source ->
    writeRgbPng(output, width, height, checkActive, alpha = image.preview.hasAlpha()) { emit ->
      val row = IntArray(width)
      val nativeRow = native?.let { IntArray(width) }
      val original = native?.let { IntArray(width * stripRows) }
      val protected = native?.let { IntArray(width) }
      val masks = objects.filter { it.tool.isRegion }.map { it to it.bounds() }
      fun watermark(band: CaptureWatermark.Band) {
        var red = 0L
        var green = 0L
        var blue = 0L
        for (pixel in row) {
          red += Color.red(pixel)
          green += Color.green(pixel)
          blue += Color.blue(pixel)
        }
        val color = Color.rgb((red / width).toInt(), (green / width).toInt(), (blue / width).toInt())
        val bitmap = Bitmap.createBitmap(width, band.height(width), Bitmap.Config.ARGB_8888)
        try {
          CaptureWatermark.drawBand(requireNotNull(context), Canvas(bitmap), band, width, 0, color)
          val bandRow = IntArray(width)
          for (y in 0 until bitmap.height) {
            checkActive()
            bitmap.getPixels(bandRow, 0, width, 0, y, width, 1)
            emit(bandRow, 0)
          }
        } finally {
          bitmap.recycle()
        }
      }
      var firstRow = true
      for (range in kept) {
        var top = range.top
        while (top < range.bottom) {
          checkActive()
          val bottom = minOf(range.bottom, top + stripRows)
          val rect = Rect(0, top, width, bottom)
          val tile = plan.render(source, rect, { base, x, y ->
            original?.let { base.getPixels(it, 0, width, x, y, width, rect.height()) }
          }, checkActive)
          var mask: Bitmap? = null
          try {
            if (native != null) {
              val inStrip = masks.filter { Rect.intersects(it.second, rect) }
              if (inStrip.isNotEmpty()) {
                mask = Bitmap.createBitmap(width, rect.height(), Bitmap.Config.ALPHA_8)
                val canvas = Canvas(mask)
                canvas.translate(0f, -top.toFloat())
                for ((item, _) in inStrip) canvas.drawEditorCover(item, Color.WHITE)
              }
            }
            for (y in 0 until tile.height) {
              checkActive()
              tile.getPixels(row, 0, width, 0, y, width, 1)
              if (native != null && nativeRow != null && original != null && protected != null) {
                native.read(top + y, 0, 1, nativeRow, checkActive)
                mask?.getPixels(protected, 0, width, 0, y, width, 1)
                val offset = y * width
                for (x in 0 until width) {
                  // Reuse native RGBA only outside privacy regions and only where the bitmap was unchanged.
                  if ((mask == null || protected[x] ushr 24 == 0) && row[x] == original[offset + x]) {
                    row[x] = nativeRow[x]
                  }
                }
              }
              if (firstRow) {
                firstRow = false
                signature?.top?.let(::watermark)
              }
              emit(row, 0)
            }
          } finally {
            mask?.recycle()
            tile.recycle()
          }
          top = bottom
        }
      }
      signature?.bottom?.let { watermark(it) }
    }
  }
  if (image.preview.hasAlpha() && image.preview.colorSpace?.isSrgb != false) {
    FileInputStream(image.path).use { file ->
      val header = PngHeader.read(file)
      if (header.channels == 4) PngRows(file, header, 0).use { encode(it) }
      else encode(null)
    }
  } else encode(null)
}
