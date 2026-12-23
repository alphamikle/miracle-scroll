package app.miraclescroll.importflow

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Rect
import android.net.Uri
import app.miraclescroll.util.BitmapPixelBuffer
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.SettingsManager
import app.miraclescroll.util.StitchBounds
import app.miraclescroll.util.StitchFrame
import app.miraclescroll.util.StitchPlanner
import app.miraclescroll.util.StitchResult
import app.miraclescroll.util.WatermarkStore
import app.miraclescroll.util.asPixelBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

/** Imported frames have a single owner. Keep the actual decoder output as the
 * next matching reference and draw committed rows straight into the result. */
internal object ScreenshotRenderer {
  suspend fun render(
    context: Context, pages: List<Uri>, positions: List<Int>?, access: ImportAccess,
    cache: ScreenshotCache?, progress: (Float) -> Unit
  ): Bitmap {
    val job = currentCoroutineContext()
    val check = { job.ensureActive() }
    val output = Output(context, positions, check)
    var previous: StitchFrame<BitmapPixelBuffer>? = null
    try {
      for ((index, uri) in pages.withIndex()) {
        check()
        val image = cache?.read(context, uri, access, check) ?: ImportEngine.decode(context, uri, access)
        var converted: Bitmap? = null
        try {
          val old = previous
          if (old != null && (old.pixels.width != image.width || old.pixels.height != image.height))
            throw ImportFailure(index)
          val expected = if (index == 0) 0 else positions?.let { it[index] - it[index - 1] }
          val planner = StitchPlanner(
            old, { SettingsManager.getPreciseStitching(context) },
            { SettingsManager.getFooterHeightPercent(context) }, output::fits, check
          ) { next, cut, blend ->
            // No motion or scroll-node geometry is supplied for imports.
            if (blend != null) throw ImportFailure(index)
            if (old != null && output.commit(old, cut, next, index == pages.lastIndex)) {
              cache?.release(old.pixels.bitmap) ?: old.pixels.bitmap.recycle()
            }
            previous = next
            true
          }
          val readable = image.config == Bitmap.Config.ARGB_8888
          val match = planner.plan(
            image.asPixelBuffer(), expected ?: (image.height / 2),
            windowBounds = StitchBounds(0, 0, image.width, image.height), allowLayered = readable
          ) { input ->
            if (readable) input else {
              converted = image.copy(Bitmap.Config.ARGB_8888, false)
              converted?.asPixelBuffer()
            }
          }
          if (match is StitchResult.MemoryLimit) throw ImportFailure()
          if (match !is StitchResult.Accepted || (index > 0 && match.newRows <= 0)) throw ImportFailure(index)
          if (expected != null && abs(match.newRows - expected) > 1) throw ImportFailure(index)
        } finally {
          val retained = previous?.pixels?.bitmap
          if (image !== retained) image.recycle()
          if (converted !== retained) converted?.recycle()
        }
        progress((index + 1f) / pages.size)
      }
      cache?.discardSpare()
      return output.finish(previous ?: throw ImportFailure())
    } finally {
      previous?.pixels?.bitmap?.recycle()
      output.clear()
    }
  }

  private class Output(
    private val context: Context, private val positions: List<Int>?, private val check: () -> Unit
  ) {
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val info = ActivityManager.MemoryInfo()
    private val strips = mutableListOf<Bitmap>()
    private var destination: Bitmap? = null
    private val sourceRect = Rect()
    private val targetRect = Rect()

    // Keep the stitcher's limits, including space for the optional watermark.
    fun fits(width: Int, retained: Long, rows: Long): Boolean =
      fits(width, retained, rows, destination?.allocationByteCount ?: 0)

    private fun fits(width: Int, retained: Long, rows: Long, reserved: Int): Boolean {
      val stride = width * 4L
      val total = rows + CaptureWatermark.plan(width, WatermarkStore.current(context)).extra
      if (total !in 1..Int.MAX_VALUE / stride) return false
      val export = total * stride
      val peak = retained * stride + export
      val memory = manager ?: return peak <= Runtime.getRuntime().maxMemory()
      memory.getMemoryInfo(info)
      return peak <= minOf(info.totalMem / 8, 512L shl 20) &&
        export <= info.availMem - info.threshold + reserved
    }

    /** Returns whether the caller may release the old matching reference. */
    fun commit(
      old: StitchFrame<BitmapPixelBuffer>, cut: Int, next: StitchFrame<BitmapPixelBuffer>, last: Boolean
    ): Boolean {
      val image = old.pixels.bitmap
      val width = image.width
      val count = cut - old.firstOutputRow
      if (count <= 0) throw ImportFailure()
      if (old.stripRows == 0 && image.colorSpace == next.pixels.bitmap.colorSpace) {
        val estimate = when {
          last -> next.outputHeight.toLong()
          positions != null -> image.height.toLong() + positions.last() - positions.first()
          else -> 0L
        }
        // A later refinement can shift each join by a pixel. Allow the
        // final resize to coexist with this reservation and the last frame.
        val correction = if (last) 0L else (positions?.lastIndex ?: 0).toLong()
        val retained = if (last) 2L * image.height else estimate + image.height
        if (estimate >= next.outputHeight && fits(width, retained, estimate + correction)) {
          destination = allocate(image, estimate.toInt())
        }
      }
      val direct = destination
      if (direct != null) {
        if (next.stripRows <= direct.height && next.pixels.bitmap.colorSpace == direct.colorSpace) {
          draw(Canvas(direct), image, old.firstOutputRow, old.stripRows, count)
          return true
        }
        // Preserve individual source color spaces if a later page changes gamut.
        if (old.stripRows == 0 || retainRows(direct, 0, old.stripRows)) direct.recycle()
        destination = null
      }
      return retainRows(image, old.firstOutputRow, count)
    }

    private fun retainRows(image: Bitmap, start: Int, count: Int): Boolean {
      val strip = Bitmap.createBitmap(image, 0, start, image.width, count)
      strips += strip
      return strip !== image
    }

    private fun allocate(image: Bitmap, rows: Int) =
      Bitmap.createBitmap(image.width, rows, Bitmap.Config.ARGB_8888, true,
        image.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))

    private fun draw(canvas: Canvas, image: Bitmap, start: Int, dest: Int, count: Int) {
      check()
      sourceRect.set(0, start, image.width, start + count)
      targetRect.set(0, dest, image.width, dest + count)
      canvas.drawBitmap(image, sourceRect, targetRect, null)
    }

    fun finish(last: StitchFrame<BitmapPixelBuffer>): Bitmap {
      check()
      val image = last.pixels.bitmap
      val direct = destination
      // The matcher may refine a graph delta by one pixel. Always use the
      // measured height, including when no order estimate was available.
      if (direct != null && direct.height != last.outputHeight &&
        !fits(image.width, direct.height.toLong() + image.height, last.outputHeight.toLong(), 0)) {
        throw ImportFailure()
      }
      val result = direct?.takeIf { it.height == last.outputHeight } ?: allocate(image, last.outputHeight)
      try {
        val canvas = Canvas(result)
        if (direct != null && direct !== result) draw(canvas, direct, 0, 0, last.stripRows)
        var y = 0
        for (strip in strips) {
          draw(canvas, strip, 0, y, strip.height)
          y += strip.height
        }
        draw(canvas, image, last.firstOutputRow, last.stripRows, image.height - last.firstOutputRow)
        check()
        if (result === direct) destination = null
        return result
      } catch (error: Throwable) {
        if (result !== direct) result.recycle()
        throw error
      }
    }

    fun clear() {
      destination?.recycle()
      strips.forEach { it.recycle() }
    }
  }
}
