package app.miraclescroll.util

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import app.miraclescroll.editor.text.CaptureTextMap
import app.miraclescroll.editor.text.TextRegion
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

private typealias Frame = StitchFrame<BitmapPixelBuffer>
private val Frame.bitmap: Bitmap get() = pixels.bitmap

/** Accumulates exact screenshot rows for one capture session. */
class ImageStitcherOpenCV @JvmOverloads constructor(
  context: Context, private val allowDiagnosticFrames: Boolean = true
) : IImageStitcher {
  private val context = context.applicationContext ?: context
  private val lock = Any()
  private val strips = mutableListOf<Bitmap>()
  private val captureText = CaptureTextMap()
  private var latest: Frame? = null
  private var thumbnail: Bitmap? = null
  private var thumbnailProfile: WatermarkProfile? = null
  private var frameNumber = 0
  private val memoryManager = this.context.getSystemService(ActivityManager::class.java)
  private val memoryInfo = ActivityManager.MemoryInfo()

  override suspend fun addFrame(
    frame: Bitmap,
    expectedShift: Int,
    scrollBounds: Rect?,
    windowBounds: Rect?
  ): StitchResult = addFrame(frame, expectedShift, scrollBounds, windowBounds, null)

  internal suspend fun addFrame(
    frame: Bitmap, expectedShift: Int, scrollBounds: Rect?, windowBounds: Rect?, statusBarSample: StatusBarSample?,
    panelBoundsKnown: Boolean = false, motion: FrameMotion? = null, textRegions: List<TextRegion> = emptyList()
  ): StitchResult {
    val jobContext = currentCoroutineContext()
    val checkActive = { jobContext.ensureActive() }
    return synchronized(lock) {
      var converted: Bitmap? = null
      val result = try {
        val planner = StitchPlanner(
          latest,
          preciseStitching = { SettingsManager.getPreciseStitching(context) },
          footerHeightPercent = { SettingsManager.getFooterHeightPercent(context) },
          fitsInMemory = ::fitsInMemory,
          checkActive = checkActive
        ) { next, cut, blend -> accept(next, frame, cut, checkActive, blend) }
        val readable = frame.config == Bitmap.Config.ARGB_8888
        planner.plan(
          frame.asPixelBuffer(), expectedShift, scrollBounds?.toStitchBounds(), windowBounds?.toStitchBounds(),
          statusBarSample, panelBoundsKnown, motion, allowLayered = readable
        ) { input ->
          if (readable) input else {
            converted = frame.copy(Bitmap.Config.ARGB_8888, false)
            converted?.asPixelBuffer()
          }
        }
      } catch (error: OutOfMemoryError) {
        Log.w(TAG, "Could not retain the captured frame", error)
        StitchResult.MemoryLimit
      } finally {
        if (converted !== latest?.bitmap) converted?.recycle()
      }
      if (result is StitchResult.Accepted) latest?.let { accepted ->
        captureText.accept(textRegions, frame.width, frame.height, accepted.firstOutputRow, accepted.stripRows, accepted.blendedRows)
      }
      frameNumber++
      if (allowDiagnosticFrames && SettingsManager.getSaveIntermediateImages(context)) {
        saveDebugFrame(frame, expectedShift, (result as? StitchResult.Accepted)?.newRows ?: 0)
      }
      result
    }
  }

  private fun accept(
    frame: Frame,
    borrowed: Bitmap,
    cut: Int,
    checkActive: () -> Unit,
    blend: LayeredOverlap.Join?
  ): Boolean {
    val previous = latest
    val previousRows = previous?.let { cut - it.firstOutputRow } ?: 0
    var owned: Bitmap? = null
    var strip: Bitmap? = null
    try {
      val bitmap = if (frame.bitmap !== borrowed) frame.bitmap else {
        borrowed.copy(Bitmap.Config.ARGB_8888, false) ?: return false
      }
      owned = bitmap
      val next = if (bitmap === frame.bitmap) frame else frame.copy(pixels = bitmap.asPixelBuffer())
      if (previous != null && previousRows > 0) {
        if (blend == null) {
          strip = Bitmap.createBitmap(previous.bitmap, 0, previous.firstOutputRow, bitmap.width, previousRows)
        } else {
          strip = Bitmap.createBitmap(bitmap.width, previousRows, Bitmap.Config.ARGB_8888)
          val source = Rect(0, previous.firstOutputRow, bitmap.width, cut)
          Canvas(strip).drawBitmap(previous.bitmap, source, Rect(0, 0, bitmap.width, previousRows), null)
          LayeredOverlap.blend(strip.asPixelBuffer(), next.pixels, blend, checkActive) { row, pixels ->
            strip.setPixels(pixels, 0, bitmap.width, 0, row, bitmap.width, 1)
          }
        }
      }
      checkActive()
      if (strip != null) strips.add(strip)
      latest = next
      if (previous?.bitmap !== strip) previous?.bitmap?.recycle()
      clearThumbnail()
      return true
    } finally {
      if (owned !== latest?.bitmap) {
        if (owned !== frame.bitmap) owned?.recycle()
        if (strip !== previous?.bitmap) strip?.recycle()
      }
    }
  }

  override fun getFinalScreenshot(): Bitmap? = renderExport(false)

  internal fun renderExport(
    watermarked: Boolean, onText: ((List<TextRegion>) -> Unit)? = null
  ): Bitmap? = synchronized(lock) {
    val frame = latest ?: return@synchronized null
    val width = frame.bitmap.width
    val plan = if (watermarked) CaptureWatermark.plan(width, WatermarkStore.current(context)) else null
    val area = Rect(0, 0, width, Math.addExact(frame.outputHeight, plan?.extra ?: 0))
    render(frame, area, plan = plan)?.also { onText?.invoke(captureText.snapshot(plan?.above ?: 0)) }
  }

  override fun previewInfo(): StitchPreviewInfo? = synchronized(lock) {
    latest?.previewInfo()
  }

  override fun createJoinPreview(maxWidth: Int, maxHeight: Int): Bitmap? = synchronized(lock) {
    val frame = latest ?: return@synchronized null
    if (maxWidth < 1 || maxHeight < 1) return@synchronized null
    val info = frame.previewInfo()
    val join = info.lastJoinY ?: return@synchronized null
    val width = minOf(maxWidth, info.width)
    val height = minOf(maxHeight, info.height)
    val left = info.sampleLeft(width)
    val top = (join - height / 2).coerceIn(0, info.height - height)
    render(frame, Rect(left, top, left + width, top + height))
  }

  override fun createThumbnail(
    maxWidth: Int, maxHeight: Int, watermarked: Boolean
  ): Bitmap? = synchronized(lock) {
    val frame = latest ?: return@synchronized null
    if (maxWidth < 1 || maxHeight < 1) return@synchronized null
    val width = frame.bitmap.width
    val profile = if (watermarked) WatermarkStore.current(context) else WatermarkProfile.off
    val plan = CaptureWatermark.plan(width, profile)
    val height = Math.addExact(frame.outputHeight, plan.extra)
    val scale = minOf(1.0, maxWidth.toDouble() / width, maxHeight.toDouble() / height)
    val scaledWidth = (width * scale).roundToInt().coerceIn(1, maxWidth)
    val scaledHeight = (height * scale).roundToInt().coerceIn(1, maxHeight)
    thumbnail?.let {
      if (it.width == scaledWidth && it.height == scaledHeight && thumbnailProfile == profile) {
        return@synchronized it
      }
    }
    clearThumbnail()
    render(frame, Rect(0, 0, width, height), scaledWidth, scaledHeight, plan).also {
      thumbnail = it
      thumbnailProfile = profile
    }
  }

  override fun reset() = synchronized(lock) {
    clearThumbnail()
    latest?.bitmap?.recycle()
    latest = null
    strips.forEach { it.recycle() }
    strips.clear()
    captureText.clear()
    frameNumber = 0
  }

  private fun clearThumbnail() {
    thumbnail?.recycle()
    thumbnail = null
    thumbnailProfile = null
  }

  private fun render(
    frame: Frame,
    area: Rect,
    width: Int = area.width(),
    height: Int = area.height(),
    plan: CaptureWatermark.Plan? = null
  ): Bitmap? {
    var result: Bitmap? = null
    try {
      val colorSpace = frame.bitmap.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
      val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true, colorSpace)
      result = bitmap
      val canvas = Canvas(bitmap)
      val filtered = width != area.width() || height != area.height()
      if (filtered) canvas.scale(width.toFloat() / area.width(), height.toFloat() / area.height())
      val source = Rect()
      val destination = Rect()
      val paint = if (filtered) Paint(Paint.FILTER_BITMAP_FLAG) else null
      fun drawRows(bitmap: Bitmap, firstRow: Int, outputTop: Int) {
        val top = maxOf(area.top, outputTop)
        val bottom = minOf(area.bottom, outputTop + (bitmap.height - firstRow))
        if (top >= bottom) return
        source.set(area.left, firstRow + (top - outputTop), area.right, firstRow + (bottom - outputTop))
        val offset = (plan?.above ?: 0) - area.top
        destination.set(0, top + offset, area.width(), bottom + offset)
        canvas.drawBitmap(bitmap, source, destination, paint)
      }

      var index = 0
      var y = 0
      if (area.top > 0) {
        // A crop at the last join usually needs only the final committed strip.
        index = strips.size
        y = frame.stripRows
        while (index > 0 && y > area.top) y -= strips[--index].height
      }
      while (index < strips.size && y < area.bottom) {
        val strip = strips[index++]
        drawRows(strip, 0, y)
        y += strip.height
      }
      drawRows(frame.bitmap, frame.firstOutputRow, frame.stripRows)
      plan?.draw(context, canvas, frame.outputHeight, strips.firstOrNull() ?: frame.bitmap, frame.bitmap)
      result = null
      return bitmap
    } catch (error: OutOfMemoryError) {
      Log.w(TAG, "Could not compose screenshot at ${width}x$height", error)
      return null
    } finally {
      result?.recycle()
    }
  }

  private fun fitsInMemory(width: Int, retainedRows: Long, outputRows: Long): Boolean {
    val rowBytes = width.toLong() * 4
    val rowsWithWatermark = outputRows + CaptureWatermark.plan(width, WatermarkStore.current(context)).extra
    if (rowsWithWatermark > Int.MAX_VALUE / rowBytes) return false

    // The capture exports strips and the optional signature into one destination bitmap.
    val exportBytes = rowsWithWatermark * rowBytes
    val peakBytes = retainedRows * rowBytes + exportBytes
    val manager = memoryManager ?: return peakBytes <= Runtime.getRuntime().maxMemory()
    manager.getMemoryInfo(memoryInfo)
    val bitmapBudget = minOf(memoryInfo.totalMem / 8, MAX_BITMAP_BYTES)
    return peakBytes <= bitmapBudget && exportBytes <= memoryInfo.availMem - memoryInfo.threshold
  }

  private fun saveDebugFrame(bitmap: Bitmap, expectedShift: Int, actualShift: Int) {
    try {
      ImageSaver.saveIntermediateImage(context, bitmap, frameNumber, "original", expectedShift, actualShift)
    } catch (error: OutOfMemoryError) {
      Log.w(TAG, "Could not save an intermediate screenshot", error)
    }
  }

  private companion object {
    const val TAG = "ImageStitcherOpenCV"
    const val MAX_BITMAP_BYTES = 512L * 1024 * 1024
  }
}
