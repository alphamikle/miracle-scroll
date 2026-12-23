package app.miraclescroll.editor

import android.content.Context
import androidx.core.graphics.ColorUtils
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.PngRows
import app.miraclescroll.importflow.writeRgbPng
import app.miraclescroll.util.FinalImageExporter
import app.miraclescroll.util.ImageSaver
import java.io.FileInputStream
import java.io.OutputStream

/** The source is the immutable private copy made when opening a gallery item. */
internal fun <T> LongScreenshotCropView.Image.withRows(block: (PngRows, PngHeader) -> T): T =
  FileInputStream(path).use { file ->
    val header = PngHeader.read(file)
    require(width == header.width && height == header.height && header.channels > 0)
    PngRows(file, header, 0).use { block(it, header) }
  }

internal fun exportGalleryRows(
  context: Context, image: LongScreenshotCropView.Image, rows: List<CropRows>,
  edits: List<TextEdit>, checkActive: () -> Unit
): FinalImageExporter.Result.Saved? {
  checkActive()
  val kept = CutoutGeometry.union(0, image.height, rows)
  val height = kept.sumOf { it.height }
  if (height == 0) return null
  val width = image.width
  val saved = ImageSaver.publishPng(context, width, height, {}, checkActive) { output ->
    writeGalleryRows(output, image, kept, edits, checkActive)
    true
  } ?: return null
  return FinalImageExporter.Result.Saved(saved)
}

internal fun writeGalleryRows(
  output: OutputStream, image: LongScreenshotCropView.Image, kept: List<CropRows>,
  edits: List<TextEdit>, checkActive: () -> Unit
) {
  val width = image.width
  val height = kept.sumOf { it.height }
  image.withRows { source, header ->
    writeRgbPng(output, width, height, checkActive, alpha = header.channels == 4) { emit ->
      val row = IntArray(width)
      val patch = IntArray(edits.maxOfOrNull { it.template.bounds.width() } ?: 0)
      for (range in kept) {
        for (y in range.top until range.bottom) {
          checkActive()
          source.read(y, 0, 1, row, checkActive)
          // Composite in paint order. Sending the entire scanline through a
          // premultiplied bitmap would round unedited translucent pixels.
          for (edit in edits) {
            val bounds = edit.template.bounds
            if (y !in bounds.top until bounds.bottom) continue
            val count = bounds.width()
            edit.bitmap.getPixels(patch, 0, count, 0, y - bounds.top, count, 1)
            for (x in 0 until count) {
              val pixel = patch[x]
              val at = bounds.left + x
              when (pixel ushr 24) {
                0 -> continue
                255 -> row[at] = pixel
                else -> row[at] = ColorUtils.compositeColors(pixel, row[at])
              }
            }
          }
          emit(row, 0)
        }
      }
    }
  }
}
