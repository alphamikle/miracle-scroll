package app.miraclescroll.util

/** Opaque client-window pixels for the measured status area, starting at display (0, 0). */
class StatusBarSample(val width: Int, val height: Int, pixels: IntArray) {
  private val colors = if (width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong()) {
    pixels.copyOf().takeIf { copy -> copy.all { it ushr 24 == 255 } }
  } else null

  fun fits(frame: PixelBuffer): Boolean = colors != null && width == frame.width && height < frame.height

  fun copyClientRows(destination: IntArray, at: Int, y: Int, count: Int) {
    val bottom = minOf(y + count, height)
    if (y < bottom) colors?.copyInto(destination, at, y * width, bottom * width)
  }
}

/** The matching reference and pending tail. Rows before [firstOutputRow] are already in the strips. */
data class StitchFrame<T : PixelBuffer>(
  val pixels: T,
  val bounds: StitchBounds?,
  val body: StitchBody,
  val firstOutputRow: Int,
  val signatures: StitchRows?,
  val statusBarSample: StatusBarSample?,
  val hasScrollNode: Boolean,
  val motion: FrameMotion? = null,
  val stripRows: Int = 0,
  val blendedRows: Int = 0
) {
  val outputHeight: Int get() = stripRows + pixels.height - firstOutputRow

  fun previewInfo(): StitchPreviewInfo {
    // The accepted signatures cover the intersection used to match this pair.
    val joinX = signatures?.let { it.left + (it.right - it.left - 1) / 2 }
    return StitchPreviewInfo(pixels.width, outputHeight, stripRows.takeIf { joinX != null }, joinX)
  }
}

/**
 * Plans a join against the last accepted frame. Pixel storage and ownership stay with the caller.
 * [retain] commits the previous tail up to the exclusive cut and keeps the incoming frame for the
 * next comparison. Returning false rejects the join without advancing the reference.
 */
class StitchPlanner<T : PixelBuffer>(
  private val previous: StitchFrame<T>?,
  private val preciseStitching: () -> Boolean,
  private val footerHeightPercent: () -> Int,
  private val fitsInMemory: (width: Int, retainedRows: Long, outputRows: Long) -> Boolean,
  private val checkActive: () -> Unit,
  private val retain: (frame: StitchFrame<T>, cut: Int, blend: LayeredOverlap.Join?) -> Boolean
) {
  private val stripRows = previous?.stripRows ?: 0

  /** [prepare] can convert an unreadable input after geometry and initial memory checks. */
  fun plan(
    frame: T,
    expectedShift: Int,
    scrollBounds: StitchBounds? = null,
    windowBounds: StitchBounds? = null,
    statusBarSample: StatusBarSample? = null,
    panelBoundsKnown: Boolean = false,
    motion: FrameMotion? = null,
    allowLayered: Boolean = true,
    prepare: (T) -> T? = { it }
  ): StitchResult {
    checkActive()
    val status = statusBarSample?.takeIf { it.fits(frame) }
    val animated = motion != null || previous?.motion != null
    val primary = if (animated && previous != null && previous.bounds == (scrollBounds ?: windowBounds) &&
        previous.pixels.width == frame.width && previous.pixels.height == frame.height &&
        previous.body.top >= 0 && previous.body.bottom <= frame.height &&
        allowLayered && (previous.bounds == null ||
          (previous.bounds.left == 0 && previous.bounds.right == frame.width))) {
      appendLayered(previous, frame, status, checkActive, motion)
    } else append(frame, expectedShift, scrollBounds, windowBounds, status, panelBoundsKnown, motion, prepare)
    return if (!animated && primary == StitchResult.Uncertain && previous != null && scrollBounds != null &&
        previous.hasScrollNode && !panelBoundsKnown && previous.bounds == scrollBounds &&
        scrollBounds.left == 0 && scrollBounds.right == frame.width &&
        previous.pixels.height == frame.height && allowLayered) {
      appendLayered(previous, frame, status, checkActive)
    } else primary
  }

  private fun append(
    input: T,
    expectedShift: Int,
    scrollBounds: StitchBounds?,
    windowBounds: StitchBounds?,
    statusBarSample: StatusBarSample?,
    panelBoundsKnown: Boolean,
    motion: FrameMotion?,
    prepare: (T) -> T?
  ): StitchResult {
    val width = input.width
    val height = input.height
    val bounds = (scrollBounds ?: windowBounds)?.let { requested ->
      val clipped = if (windowBounds == null) requested else {
        requested.intersect(windowBounds) ?: return StitchResult.GeometryChanged
      }
      clipped.intersect(StitchBounds(0, 0, width, height)) ?: return StitchResult.GeometryChanged
    }
    val resized = previous != null && previous.pixels.height != height
    if (previous != null && previous.pixels.width != width) return StitchResult.GeometryChanged
    if (resized && (previous?.bounds == null || bounds == null)) return StitchResult.GeometryChanged
    val viewport = StitchBody(bounds?.top ?: 0, bounds?.bottom ?: height)
    if (previous == null && !fitsInMemory(width, height.toLong(), height.toLong())) {
      return StitchResult.MemoryLimit
    }

    val software = prepare(input) ?: return StitchResult.MemoryLimit
    if (previous == null) {
      return accept(StitchFrame(software, bounds, viewport, 0, null, statusBarSample, scrollBounds != null, motion), height, 0)
    }

    val left = maxOf(previous.bounds?.left ?: 0, bounds?.left ?: 0)
    val right = minOf(previous.bounds?.right ?: width, bounds?.right ?: width)
    if (left >= right) return StitchResult.GeometryChanged
    val bandCount = minOf(right - left, if (preciseStitching()) 8 else 4)
    val old = previous.signatures?.takeIf { it.left == left && it.right == right && it.bands.size == bandCount }
      ?: StitchRows.read(previous.pixels, left, right, bandCount, checkActive)
    val next = StitchRows.read(software, left, right, bandCount, checkActive)
    val previousViewport = StitchBody(previous.bounds?.top ?: 0, previous.bounds?.bottom ?: previous.pixels.height)
    if (panelBoundsKnown && !resized && bounds == previous.bounds && left == 0 && right == width) {
      val shift = PanelOverlap.displacement(old.whole, next.whole, viewport, checkActive)
      if (shift == 0) return StitchResult.EndReached
      if (shift != null) {
        val cut = PanelOverlap.cut(previous.pixels, software, old.whole, next.whole, viewport, shift, checkActive)
          ?: return StitchResult.Uncertain
        if (cut <= previous.firstOutputRow) return StitchResult.Uncertain
        val retained = stripRows.toLong() + cut - previous.firstOutputRow + height
        if (!fitsInMemory(width, retained, retained - cut + shift)) return StitchResult.MemoryLimit
        return accept(StitchFrame(software, bounds, viewport, cut - shift, next, statusBarSample, scrollBounds != null, motion), cut, shift)
      }
      return StitchResult.Uncertain
    }
    val percent = footerHeightPercent().coerceIn(0, 45)
    val panels = StitchFixedPanels(old.whole, next.whole, previousViewport, viewport, percent, checkActive)
    val raster by lazy(LazyThreadSafetyMode.NONE) {
      if (!resized && left == 0 && right == width) {
        StitchRasterOverlap.find(previous.pixels, software, previous.body, viewport, checkActive)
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
    val newRows = height - previous.pixels.height + shift
    if (newRows < 0) return StitchResult.GeometryChanged
    val seam = StitchSeam(old, next, previousBody, currentBody, checkActive)
    val exactCut = if (footers != null && alternative == null) {
      seam.sourceCut(previous.pixels, software, previous.firstOutputRow, shift)
    } else null
    val bracketed = if (exactCut != null && !rasterShift && !resized && left == 0 && right == width) {
      matcher.bracketedExact(shift, previousBody, currentBody)
    } else null
    val cut = if (exactCut != null && !rasterShift && bracketed == null) {
      exactCut
    } else if (insetList) {
      InsetListOverlap.cut(
        previous.pixels, software, old, next, previousBody, currentBody, shift, previous.firstOutputRow, checkActive
      ) ?: return StitchResult.Uncertain
    } else {
      val match = bracketed ?: raster?.takeIf { it.shift == shift } ?: return StitchResult.Uncertain
      val fixedRules = seam.fixedRuleRows(previous.pixels, software, shift)
      val supported = !match.needsPaintProof && StitchRasterOverlap.supportsCut(
        previous.pixels, software, old, next, previousBody, currentBody, match, fixedRules, checkActive
      )
      val verified = if (supported) match else {
        val motion = raster?.takeIf { it.shift == shift } ?: return StitchResult.Uncertain
        StitchPaintedEdges.verify(
          previous.pixels, software, old, next, previousBody, currentBody, motion,
          previous.statusBarSample, statusBarSample, checkActive
        ) ?: return StitchResult.Uncertain
      }
      val rasterCut = seam.rasterCut(
        previous.pixels, software, previous.firstOutputRow, verified, preferredCut = exactCut, fixedRules = fixedRules
      ) ?: return StitchResult.Uncertain
      if (!supported && StitchPaintedEdges.duplicatesControl(
          previous.pixels, software, previousBody, currentBody, shift, rasterCut, checkActive
        )) return StitchResult.Uncertain
      rasterCut
    }
    val firstOutputRow = cut - shift
    val committedRows = stripRows.toLong() + cut - previous.firstOutputRow
    if (!fitsInMemory(width, committedRows + height, committedRows + height - firstOutputRow)) {
      return StitchResult.MemoryLimit
    }
    val frame = StitchFrame(software, bounds, currentBody, firstOutputRow, next, statusBarSample, scrollBounds != null, motion)
    return accept(frame, cut, newRows)
  }

  private fun appendLayered(
    previous: StitchFrame<T>, input: T, status: StatusBarSample?, checkActive: () -> Unit, motion: FrameMotion? = null
  ): StitchResult {
    val animated = previous.motion != null || motion != null
    val join = if (animated) {
      ForegroundOverlap.find(previous.pixels, input, previous.body, previous.firstOutputRow, checkActive,
        previous.motion, motion)
    } else {
      LayeredOverlap.find(previous.pixels, input, previous.body, previous.firstOutputRow, checkActive)
        ?: ForegroundOverlap.find(previous.pixels, input, previous.body, previous.firstOutputRow, checkActive)
    } ?: return StitchResult.Uncertain
    val retained = stripRows.toLong() + join.end - previous.firstOutputRow + input.height
    if (!fitsInMemory(input.width, retained, retained - join.end + join.shift)) return StitchResult.MemoryLimit
    val frame = StitchFrame(input, previous.bounds, previous.body, join.end - join.shift, null, status, previous.hasScrollNode, motion)
    return accept(frame, join.end, join.shift, join)
  }

  private fun accept(
    frame: StitchFrame<T>, cut: Int, newRows: Int, blend: LayeredOverlap.Join? = null
  ): StitchResult {
    val committed = previous?.let { cut - it.firstOutputRow } ?: 0
    val next = frame.copy(
      stripRows = stripRows + committed,
      blendedRows = blend?.let { it.end - it.start } ?: 0
    )
    val result = StitchResult.Accepted(newRows)
    checkActive()
    return if (retain(next, cut, blend)) result else StitchResult.MemoryLimit
  }
}
