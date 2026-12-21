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

/** Opaque client-window pixels for the measured status area, starting at display (0, 0). */
internal class StatusBarSample(val width: Int, val height: Int, pixels: IntArray) {
  private val colors = if (width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong()) {
    pixels.copyOf().takeIf { copy -> copy.all { it ushr 24 == 255 } }
  } else null

  fun fits(frame: Bitmap): Boolean = colors != null && width == frame.width && height < frame.height

  fun copyClientRows(destination: IntArray, at: Int, y: Int, count: Int) {
    val bottom = minOf(y + count, height)
    if (y < bottom) colors?.copyInto(destination, at, y * width, bottom * width)
  }
}

/** Accumulates exact screenshot rows for one capture session. */
class ImageStitcherOpenCV @JvmOverloads constructor(
  context: Context, private val allowDiagnosticFrames: Boolean = true
) : IImageStitcher {
  private val context = context.applicationContext ?: context
  private val lock = Any()
  private val strips = mutableListOf<Bitmap>()
  private val captureText = CaptureTextMap()
  private var stripRows = 0
  private var latest: Frame? = null
  private var thumbnail: Bitmap? = null
  private var thumbnailProfile: WatermarkProfile? = null
  private var frameNumber = 0
  private val memoryManager = this.context.getSystemService(ActivityManager::class.java)
  private val memoryInfo = ActivityManager.MemoryInfo()

  // The last viewport provides the matching reference and the pending output tail, including
  // its bottom panel. Only rows before the next viewport's suffix are committed as a strip.
  private data class Frame(
    val bitmap: Bitmap,
    val bounds: Rect?,
    val body: StitchBody,
    val firstOutputRow: Int,
    val signatures: StitchRows?,
    val statusBarSample: StatusBarSample?,
    val hasScrollNode: Boolean,
    var motion: FrameMotion? = null,
    var blendedRows: Int = 0
  )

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
      checkActive()
      val result = try {
        val status = statusBarSample?.takeIf { it.fits(frame) }
        val previous = latest
        val animated = motion != null || previous?.motion != null
        val primary = if (animated && previous != null && previous.bounds == (scrollBounds ?: windowBounds) &&
            previous.bitmap.width == frame.width && previous.bitmap.height == frame.height &&
            previous.body.top >= 0 && previous.body.bottom <= frame.height &&
            frame.config == Bitmap.Config.ARGB_8888 && (previous.bounds == null ||
              (previous.bounds.left == 0 && previous.bounds.right == frame.width))) {
          appendLayered(previous, frame, status, checkActive, motion)
        } else append(frame, expectedShift, scrollBounds, windowBounds, status, panelBoundsKnown, checkActive)
        if (!animated && primary == StitchResult.Uncertain && previous != null && scrollBounds != null &&
            previous.hasScrollNode && !panelBoundsKnown && previous.bounds == scrollBounds &&
            scrollBounds.left == 0 && scrollBounds.right == frame.width &&
            previous.bitmap.height == frame.height && frame.config == Bitmap.Config.ARGB_8888) {
          appendLayered(previous, frame, status, checkActive)
        } else primary
      } catch (error: OutOfMemoryError) {
        Log.w(TAG, "Could not retain the captured frame", error)
        StitchResult.MemoryLimit
      }
      if (result is StitchResult.Accepted) latest?.let { accepted ->
        accepted.motion = motion
        captureText.accept(textRegions, frame.width, frame.height, accepted.firstOutputRow, stripRows, accepted.blendedRows)
      }
      frameNumber++
      if (allowDiagnosticFrames && SettingsManager.getSaveIntermediateImages(context)) {
        saveDebugFrame(frame, expectedShift, (result as? StitchResult.Accepted)?.newRows ?: 0)
      }
      result
    }
  }

  private fun append(
    input: Bitmap,
    expectedShift: Int,
    scrollBounds: Rect?,
    windowBounds: Rect?,
    statusBarSample: StatusBarSample?,
    panelBoundsKnown: Boolean,
    checkActive: () -> Unit
  ): StitchResult {
    val previous = latest
    val width = input.width
    val height = input.height
    val bounds = (scrollBounds ?: windowBounds)?.let { Rect(it) }
    if (bounds != null) {
      if (windowBounds != null && !bounds.intersect(windowBounds)) return StitchResult.GeometryChanged
      if (bounds.isEmpty || !bounds.intersect(0, 0, width, height)) return StitchResult.GeometryChanged
    }
    val resized = previous != null && previous.bitmap.height != height
    if (previous != null && previous.bitmap.width != width) return StitchResult.GeometryChanged
    if (resized && (previous?.bounds == null || bounds == null)) return StitchResult.GeometryChanged
    val viewport = StitchBody(bounds?.top ?: 0, bounds?.bottom ?: height)
    if (previous == null && !fitsInMemory(width, height.toLong(), height.toLong())) {
      return StitchResult.MemoryLimit
    }

    val software = if (input.config == Bitmap.Config.ARGB_8888) input else {
      input.copy(Bitmap.Config.ARGB_8888, false) ?: return StitchResult.MemoryLimit
    }
    try {
      if (previous == null) {
        return accept(Frame(software, bounds, viewport, 0, null, statusBarSample, scrollBounds != null), input, height, 0, checkActive)
      }

      val left = maxOf(previous.bounds?.left ?: 0, bounds?.left ?: 0)
      val right = minOf(previous.bounds?.right ?: width, bounds?.right ?: width)
      if (left >= right) return StitchResult.GeometryChanged
      val bandCount = minOf(right - left, if (SettingsManager.getPreciseStitching(context)) 8 else 4)
      val old = previous.signatures?.takeIf { it.left == left && it.right == right && it.bands.size == bandCount }
        ?: StitchRows.read(previous.bitmap, left, right, bandCount, checkActive)
      val next = StitchRows.read(software, left, right, bandCount, checkActive)
      val previousViewport = StitchBody(previous.bounds?.top ?: 0, previous.bounds?.bottom ?: previous.bitmap.height)
      if (panelBoundsKnown && !resized && bounds == previous.bounds && left == 0 && right == width) {
        val shift = PanelOverlap.displacement(old.whole, next.whole, viewport, checkActive)
        if (shift == 0) return StitchResult.EndReached
        if (shift != null) {
          val cut = PanelOverlap.cut(previous.bitmap, software, old.whole, next.whole, viewport, shift, checkActive)
            ?: return StitchResult.Uncertain
          if (cut <= previous.firstOutputRow) return StitchResult.Uncertain
          val retained = stripRows.toLong() + cut - previous.firstOutputRow + height
          if (!fitsInMemory(width, retained, retained - cut + shift)) return StitchResult.MemoryLimit
          return accept(Frame(software, bounds, viewport, cut - shift, next, statusBarSample, scrollBounds != null), input, cut, shift, checkActive)
        }
        return StitchResult.Uncertain
      }
      val percent = SettingsManager.getFooterHeightPercent(context).coerceIn(0, 45)
      val panels = StitchFixedPanels(old.whole, next.whole, previousViewport, viewport, percent, checkActive)
      val raster by lazy(LazyThreadSafetyMode.NONE) {
        if (!resized && left == 0 && right == width) {
          StitchRasterOverlap.find(previous.bitmap, software, previous.body, viewport, checkActive)
        } else null
      }
      var rasterShift = false
      val matcher = StitchOverlapMatcher(old, next, previous.body, viewport, panels, checkActive)
      // Repeating row icons can agree at several offsets. Let unique full-list
      // rows disambiguate them before scoring individual vertical strips.
      val insetList = !resized && left > 0 && right < width && right - left >= width * 3 / 4 &&
        previous.hasScrollNode && scrollBounds != null && previous.bounds?.left == left &&
        previous.bounds.right == right && bounds?.left == left && bounds.right == right
      val listShift = if (insetList) PanelOverlap.displacement(
        old.whole, next.whole, StitchBody(viewport.top, previous.body.bottom), checkActive
      ) else null
      val measured = matcher.findShift(expectedShift) { raster?.shift?.also { rasterShift = true } }
      // A stationary screen needs confirmation from the normal matcher. An
      // alternative motion must pass the independent native-pixel check below.
      val alternative = listShift?.takeIf { it > 0 && it != measured && measured != 0 }
      val shift = alternative ?: measured
        ?: return if (resized || previous.bounds != bounds) StitchResult.GeometryChanged else StitchResult.Uncertain
      checkActive()
      if (shift == 0 && viewport.bottom <= previousViewport.bottom) {
        return if (resized) StitchResult.GeometryChanged else StitchResult.EndReached
      }
      val footers = panels.footerStarts(shift, previous.body)
      // A repaint can look like several footer starts. An interior cut can exclude
      // the old footer without estimating its height. Keep any previously established boundary.
      if (footers == null && (previous.body.bottom != previousViewport.bottom ||
          (!insetList && raster?.shift != shift))) {
        return StitchResult.Uncertain
      }
      val previousBottom = footers?.first ?: previous.body.bottom
      val currentBottom = footers?.second ?: viewport.bottom
      if (shift == 0 && currentBottom <= previousBottom) {
        return if (resized) StitchResult.GeometryChanged else StitchResult.EndReached
      }

      val previousBody = previous.body.copy(bottom = previousBottom)
      val currentBody = StitchBody(panels.headerBottom(shift, previousBody), currentBottom)
      val newRows = height - previous.bitmap.height + shift
      if (newRows < 0) return StitchResult.GeometryChanged
      val seam = StitchSeam(old, next, previousBody, currentBody, checkActive)
      val exactCut = if (footers != null && alternative == null) {
        seam.sourceCut(previous.bitmap, software, previous.firstOutputRow, shift)
      } else null
      val bracketed = if (exactCut != null && !rasterShift && !resized && left == 0 && right == width) {
        matcher.bracketedExact(shift, previousBody, currentBody)
      } else null
      val cut = if (exactCut != null && !rasterShift && bracketed == null) {
        exactCut
      } else if (insetList) {
        InsetListOverlap.cut(
          previous.bitmap, software, old, next, previousBody, currentBody, shift, previous.firstOutputRow, checkActive
        ) ?: return StitchResult.Uncertain
      } else {
        val match = bracketed ?: raster?.takeIf { it.shift == shift } ?: return StitchResult.Uncertain
        val fixedRules = seam.fixedRuleRows(previous.bitmap, software, shift)
        val supported = !match.needsPaintProof && StitchRasterOverlap.supportsCut(
          previous.bitmap, software, old, next, previousBody, currentBody, match, fixedRules, checkActive
        )
        val verified = if (supported) match else {
          val motion = raster?.takeIf { it.shift == shift } ?: return StitchResult.Uncertain
          StitchPaintedEdges.verify(
            previous.bitmap, software, old, next, previousBody, currentBody, motion,
            previous.statusBarSample, statusBarSample, checkActive
          ) ?: return StitchResult.Uncertain
        }
        val rasterCut = seam.rasterCut(
          previous.bitmap, software, previous.firstOutputRow, verified, preferredCut = exactCut, fixedRules = fixedRules
        ) ?: return StitchResult.Uncertain
        if (!supported && StitchPaintedEdges.duplicatesControl(
            previous.bitmap, software, previousBody, currentBody, shift, rasterCut, checkActive
          )) return StitchResult.Uncertain
        rasterCut
      }
      val firstOutputRow = cut - shift
      val committedRows = stripRows.toLong() + cut - previous.firstOutputRow
      if (!fitsInMemory(width, committedRows + height, committedRows + height - firstOutputRow)) {
        return StitchResult.MemoryLimit
      }
      val frame = Frame(software, bounds, currentBody, firstOutputRow, next, statusBarSample, scrollBounds != null)
      return accept(frame, input, cut, newRows, checkActive)
    } finally {
      if (software !== input && software !== latest?.bitmap) software.recycle()
    }
  }

  private fun appendLayered(
    previous: Frame, input: Bitmap, status: StatusBarSample?, checkActive: () -> Unit, motion: FrameMotion? = null
  ): StitchResult {
    val animated = previous.motion != null || motion != null
    val join = if (animated) {
      ForegroundOverlap.find(previous.bitmap, input, previous.body, previous.firstOutputRow, checkActive,
        previous.motion, motion)
    } else {
      LayeredOverlap.find(previous.bitmap, input, previous.body, previous.firstOutputRow, checkActive)
        ?: ForegroundOverlap.find(previous.bitmap, input, previous.body, previous.firstOutputRow, checkActive)
    } ?: return StitchResult.Uncertain
    val retained = stripRows.toLong() + join.end - previous.firstOutputRow + input.height
    if (!fitsInMemory(input.width, retained, retained - join.end + join.shift)) return StitchResult.MemoryLimit
    val frame = Frame(input, previous.bounds, previous.body, join.end - join.shift, null, status, previous.hasScrollNode)
    return accept(frame, input, join.end, join.shift, checkActive, join)
  }

  private fun accept(
    frame: Frame,
    borrowed: Bitmap,
    cut: Int,
    newRows: Int,
    checkActive: () -> Unit,
    blend: LayeredOverlap.Join? = null
  ): StitchResult {
    val previous = latest
    val previousRows = previous?.let { cut - it.firstOutputRow } ?: 0
    var owned: Bitmap? = null
    var strip: Bitmap? = null
    try {
      val bitmap = if (frame.bitmap !== borrowed) frame.bitmap else {
        borrowed.copy(Bitmap.Config.ARGB_8888, false) ?: return StitchResult.MemoryLimit
      }
      owned = bitmap
      if (previous != null && previousRows > 0) {
        if (blend == null) {
          strip = Bitmap.createBitmap(previous.bitmap, 0, previous.firstOutputRow, bitmap.width, previousRows)
        } else {
          strip = Bitmap.createBitmap(bitmap.width, previousRows, Bitmap.Config.ARGB_8888)
          val source = Rect(0, previous.firstOutputRow, bitmap.width, cut)
          Canvas(strip).drawBitmap(previous.bitmap, source, Rect(0, 0, bitmap.width, previousRows), null)
          LayeredOverlap.blend(strip, bitmap, blend, checkActive)
        }
      }
      val next = if (bitmap === frame.bitmap) frame else frame.copy(bitmap = bitmap)
      val result = StitchResult.Accepted(newRows)
      checkActive()
      if (strip != null) strips.add(strip)
      stripRows += previousRows
      next.blendedRows = blend?.let { it.end - it.start } ?: 0
      latest = next
      if (previous?.bitmap !== strip) previous?.bitmap?.recycle()
      clearThumbnail()
      return result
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
    val area = Rect(0, 0, width, Math.addExact(outputHeight(frame), plan?.extra ?: 0))
    render(frame, area, plan = plan)?.also { onText?.invoke(captureText.snapshot(plan?.above ?: 0)) }
  }

  override fun previewInfo(): StitchPreviewInfo? = synchronized(lock) {
    latest?.let(::previewInfo)
  }

  private fun previewInfo(frame: Frame): StitchPreviewInfo {
    // The accepted signatures cover the intersection used to match this pair.
    val joinX = frame.signatures?.let { it.left + (it.right - it.left - 1) / 2 }
    return StitchPreviewInfo(frame.bitmap.width, outputHeight(frame), stripRows.takeIf { joinX != null }, joinX)
  }

  override fun createJoinPreview(maxWidth: Int, maxHeight: Int): Bitmap? = synchronized(lock) {
    val frame = latest ?: return@synchronized null
    if (maxWidth < 1 || maxHeight < 1) return@synchronized null
    val info = previewInfo(frame)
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
    val height = Math.addExact(outputHeight(frame), plan.extra)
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
    stripRows = 0
    frameNumber = 0
  }

  private fun clearThumbnail() {
    thumbnail?.recycle()
    thumbnail = null
    thumbnailProfile = null
  }

  private fun outputHeight(frame: Frame): Int = stripRows + frame.bitmap.height - frame.firstOutputRow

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
        y = stripRows
        while (index > 0 && y > area.top) y -= strips[--index].height
      }
      while (index < strips.size && y < area.bottom) {
        val strip = strips[index++]
        drawRows(strip, 0, y)
        y += strip.height
      }
      drawRows(frame.bitmap, frame.firstOutputRow, stripRows)
      plan?.draw(context, canvas, outputHeight(frame), strips.firstOrNull() ?: frame.bitmap, frame.bitmap)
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
