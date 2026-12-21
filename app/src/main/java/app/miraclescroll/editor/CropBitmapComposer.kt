package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import app.miraclescroll.editor.text.TextEdit
import java.io.FileInputStream

// 4 MiB per ARGB_8888 strip, or 8 MiB for RGBA_F16. Always decode at least one row.
private const val MAX_STRIP_PIXELS = 1024 * 1024

/** Borrows the preview or owns the composed bitmap for the duration of [export]. */
internal fun <T> withKeptBitmap(
  image: LongScreenshotCropView.Image,
  rows: List<CropRows>,
  export: (Bitmap) -> T
): T? = withKeptBitmap(image, rows, { true }, export)

internal fun <T> withKeptBitmap(
  image: LongScreenshotCropView.Image,
  rows: List<CropRows>,
  mayContinue: () -> Boolean,
  export: (Bitmap) -> T
): T? = withKeptBitmap(image, rows, mayContinue, emptyList(), export)

internal fun <T> withKeptBitmap(
  image: LongScreenshotCropView.Image,
  rows: List<CropRows>,
  mayContinue: () -> Boolean,
  edits: List<TextEdit>,
  export: (Bitmap) -> T
): T? {
  if (!mayContinue()) return null
  val kept = CutoutGeometry.union(0, image.height, rows)
  if (kept.isEmpty()) return null

  val preview = image.preview
  val height = kept.sumOf { it.height } // Disjoint intervals fit within image.height.
  val single = kept.singleOrNull()
  val nativePreview = image.previewSample == 1
  if (nativePreview && height == image.height && edits.isEmpty()) return export(preview)

  // Android can report a named color space for a slightly different embedded ICC profile.
  // A native copy retains the exact profile. The editor bounds unsampled previews to 2 MP.
  val copyPreview = nativePreview && (preview.colorSpace?.isSrgb == false || edits.isNotEmpty())
  // Region decoders can ignore inMutable for a subrectangle. Decode into the
  // output allocation itself, as for disjoint ranges, when it must be writable.
  val useStrips = single == null || (edits.isNotEmpty() && height < image.height)
  val config = preview.config ?: Bitmap.Config.ARGB_8888
  val bitmap = when {
    copyPreview -> preview.copy(config, true)
    single != null && !useStrips -> decodeSingleRange(image, single, mutable = edits.isNotEmpty())
    else -> Bitmap.createBitmap(image.width, height, config,
      preview.hasAlpha(), preview.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
  } ?: return null
  try {
    if (copyPreview) bitmap.reconfigure(image.width, height, config)
    if (bitmap.width != image.width || bitmap.height != height) return null

    if (nativePreview && (copyPreview || single == null)) {
      val writer = RowWriter(bitmap, 0)
      for (range in kept) {
        if (!mayContinue()) return null
        writer.append(preview, range.top, range.height)
      }
    } else if (!nativePreview && useStrips && !copyPngRows(image, kept, bitmap, mayContinue)) {
      return null
    }
    if (!mayContinue()) return null
    bitmap.density = preview.density
    if (edits.isNotEmpty()) {
      val canvas = Canvas(bitmap)
      var nextRow = 0
      val src = Rect()
      val dst = Rect()
      for (part in kept) {
        if (!mayContinue()) return null
        for (edit in edits) {
          val bounds = edit.template.bounds
          val top = maxOf(bounds.top, part.top)
          val end = minOf(bounds.bottom, part.bottom)
          if (top >= end) continue
          src.set(0, top - bounds.top, bounds.width(), end - bounds.top)
          dst.set(bounds.left, nextRow + top - part.top, bounds.right, nextRow + end - part.top)
          canvas.drawBitmap(edit.bitmap, src, dst, null)
        }
        nextRow += part.height
      }
    }
    return export(bitmap)
  } finally {
    bitmap.recycle()
  }
}

private fun decodeSingleRange(image: LongScreenshotCropView.Image, rows: CropRows, mutable: Boolean): Bitmap? {
  if (image.previewSample == 1) {
    return Bitmap.createBitmap(image.preview, 0, rows.top, image.width, rows.height)
  }

  val options = nativeOptions(image.preview).apply { inMutable = mutable }
  if (rows.height == image.height) return BitmapFactory.decodeFile(image.path, options)
  return withRegionDecoder(image) { decoder ->
    decoder.decodeRegion(Rect(0, rows.top, image.width, rows.bottom), options)
  }
}

private class RowWriter(output: Bitmap, private var nextRow: Int) {
  private val canvas = Canvas(output)
  private val src = Rect()
  private val dst = Rect()
  private val paint = Paint(0).apply {
    isFilterBitmap = false
    blendMode = BlendMode.SRC
  }

  fun append(bitmap: Bitmap, first: Int, count: Int) {
    src.set(0, first, bitmap.width, first + count)
    dst.set(0, nextRow, bitmap.width, nextRow + count)
    canvas.drawBitmap(bitmap, src, dst, paint)
    nextRow += count
  }
}

private fun copyPngRows(
  image: LongScreenshotCropView.Image, kept: List<CropRows>, output: Bitmap, mayContinue: () -> Boolean
): Boolean = withRegionDecoder(image) { decoder ->
  val stripRows = maxOf(1, MAX_STRIP_PIXELS / image.width)
  val first = kept.first()
  val firstCount = minOf(stripRows, first.height)
  val region = Rect(0, first.top, image.width, first.top + firstCount)
  val options = nativeOptions(image.preview)

  // Region decoding into inBitmap keeps its dimensions and assigns the PNG's native profile.
  // Create the Canvas afterwards so all subsequent blits use the same profile as the source.
  options.inBitmap = output
  if (!mayContinue()) return@withRegionDecoder false
  val seeded = decoder.decodeRegion(region, options) ?: return@withRegionDecoder false
  if (seeded !== output) {
    seeded.recycle()
    return@withRegionDecoder false
  }
  options.inBitmap = null
  val writer = RowWriter(output, firstCount)
  for (range in kept) {
    var top = if (range === first) range.top + firstCount else range.top
    while (top < range.bottom) {
      if (!mayContinue()) return@withRegionDecoder false
      val count = minOf(stripRows, range.bottom - top)
      region.set(0, top, image.width, top + count)
      val strip = decoder.decodeRegion(region, options) ?: return@withRegionDecoder false
      try {
        if (strip.width != image.width || strip.height != count) return@withRegionDecoder false
        writer.append(strip, 0, count)
      } finally {
        strip.recycle()
      }
      top += count
    }
  }
  true
} == true

private fun nativeOptions(preview: Bitmap) = BitmapFactory.Options().apply {
  inSampleSize = 1
  inScaled = false
  inPreferredConfig = preview.config ?: Bitmap.Config.ARGB_8888
}

@Suppress("DEPRECATION") // The file descriptor overload with isShareable supports API 30.
internal inline fun <T> withRegionDecoder(
  image: LongScreenshotCropView.Image, read: (BitmapRegionDecoder) -> T
): T? = FileInputStream(image.path).use { file ->
  val decoder = BitmapRegionDecoder.newInstance(file.fd, false)
  try {
    if (decoder.width == image.width && decoder.height == image.height) read(decoder) else null
  } finally {
    decoder.recycle()
  }
}
