package app.miraclescroll.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.core.graphics.withClip
import androidx.core.graphics.withSave
import app.miraclescroll.R
import app.miraclescroll.editor.CropCutoutOverlay.Area
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.WatermarkStore
import app.miraclescroll.gallery.GalleryPng
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.sampleFor
import app.miraclescroll.util.FinalImageExporter
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

class LongScreenshotCropView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null
) : View(context, attrs) {

  internal class Image private constructor(
    val path: String,
    val preview: Bitmap,
    val width: Int,
    val height: Int,
    val previewSample: Int,
    val streamed: Boolean = false
  ) {
    @Volatile var snapIndex: CropSnapIndex? = null
      private set

    fun prepareSnapping(check: () -> Unit) {
      if (snapIndex == null) snapIndex = CropSnapIndex.build(this, check)
    }

    companion object {
      private const val MAX_PREVIEW_SIDE = 2048
      private const val MAX_PREVIEW_PIXELS = 2_000_000

      fun openGallery(file: File, check: () -> Unit): Image? = file.inputStream().use { input ->
        val header = PngHeader.read(input)
        if (header.fitsBitmap) return decode(file)
        require(header.supportsTools)
        val area = Rect(0, 0, header.width, header.height)
        val sample = sampleFor(area, MAX_PREVIEW_SIDE, MAX_PREVIEW_SIDE)
        val preview = GalleryPng(input, header, thumbnail = true).use { it.decode(area, sample, check) }
        Image(file.absolutePath, preview, header.width, header.height, sample, streamed = true)
      }

      fun decode(file: File): Image? {
        val path = file.absolutePath
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        val width = options.outWidth
        val height = options.outHeight
        if (width <= 0 || height <= 0) return null

        val longestSide = maxOf(width, height)
        val pixels = width.toLong() * height
        var sampleSize = 1
        while (longestSide > MAX_PREVIEW_SIDE.toLong() * sampleSize ||
          pixels / sampleSize / sampleSize > MAX_PREVIEW_PIXELS
        ) {
          sampleSize *= 2
        }

        options.inJustDecodeBounds = false
        options.inSampleSize = sampleSize
        options.inScaled = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        val preview = BitmapFactory.decodeFile(path, options) ?: return null
        return Image(path, preview, width, height, sampleSize).also {
          // Small sources are ready on the very first touch. Large sources
          // are indexed by the editor session after displaying the preview.
          if (pixels <= 3L * 1024 * 1024) it.prepareSnapping {}
        }
      }
    }
  }

  internal class Crop(
    private val image: Image,
    val rows: List<CropRows>,
    private val cutoutAccess: AtomicBoolean? = null
  ) {
    val usesCutouts get() = cutoutAccess != null

    fun exportRows(context: Context, edits: List<TextEdit>, checkActive: () -> Unit): FinalImageExporter.Result.Saved? =
      exportGalleryRows(context, image, rows, edits) {
        checkActive()
        check(cutoutAccess?.get() != false)
      }

    fun exportObjects(
      context: Context, edits: List<TextEdit>, objects: List<EditorObject>, watermark: Boolean, checkActive: () -> Unit
    ): FinalImageExporter.Result? = exportEditedRows(context, image, rows, edits, objects, watermark) {
      checkActive()
      check(cutoutAccess?.get() != false)
    }

    constructor(image: Image, top: Int, bottom: Int) : this(image, listOf(CropRows(top, bottom)))

    fun <T> withBitmap(export: (Bitmap) -> T): T? = withBitmap({}, export)

    fun <T> withBitmap(checkActive: () -> Unit, export: (Bitmap) -> T): T? =
      withKeptBitmap(image, rows, {
        checkActive()
        cutoutAccess?.get() != false
      }, export)

    fun <T> withBitmap(checkActive: () -> Unit, edits: List<TextEdit>, export: (Bitmap) -> T): T? =
      withKeptBitmap(image, rows, {
        checkActive()
        cutoutAccess?.get() != false
      }, edits, export)
  }

  internal enum class Zoom { WHOLE, FIT_WIDTH, NATIVE, CUSTOM }
  internal enum class Edge { TOP, BOTTOM }

  internal data class Selection @JvmOverloads constructor(
    val width: Int, val height: Int, val top: Int, val bottom: Int, val signatureHeight: Int,
    private val cutouts: List<Cutout> = emptyList()
  ) {
    private val plan = CropPlan(top, bottom, cutouts, signatureHeight)
    val keptRows: List<CropRows> get() = plan.keptRows
    val keptHeight: Int get() = plan.keptHeight
    val outputHeight: Long get() = plan.outputHeight
    fun trim(edge: Edge): Int = if (edge == Edge.TOP) top else height - bottom
  }

  internal var onCutoutsCleared: (() -> Unit)? = null
  internal var onCutoutAccessRevoked: (() -> Unit)? = null
  internal var onGeometryCommit: ((EditorCropSnapshot, EditorCropSnapshot) -> Unit)? = null
  private var geometryBeforeDrag: EditorCropSnapshot? = null

  internal var onControlsChanged: (() -> Unit)? = null
  internal var onSelectionDragChanged: ((Boolean) -> Unit)? = null
  internal var onDetailStatus: ((CropTileLayer.Status) -> Unit)? = null
  internal var textLayer: TextToolLayer? = null
  internal var editorInteraction: EditorInteraction? = null
  internal var editorEdits: (() -> List<TextEdit>)? = null
  internal var onRasterStatus: ((EditorRasterPreview.Status) -> Unit)? = null
  private var rasterPreview: EditorRasterPreview? = null
  private var renderPlan: EditorRenderPlan? = null
  private var editorVisible = Rect()
  private var editorPointer = false
  private var editorMultitouch = false
  private var editorDown = EditorPoint(0f, 0f)
  private var editorCursor: EditorPoint? = null

  internal fun editorModeChanged() {
    endDrag()
    pendingBadge = null
    val active = editorInteraction?.isActive == true
    contentDescription = when {
      active -> "Image editor canvas"
      onTextTap != null -> context.getString(R.string.text_tool_canvas)
      else -> context.getString(R.string.crop_canvas)
    }
    invalidate()
  }

  internal fun centerOn(point: EditorPoint) {
    if (zoom == Zoom.WHOLE) {
      zoom = Zoom.FIT_WIDTH
      applyZoomToSize()
    }
    centerX = point.x.toDouble()
    centerY = point.y.toDouble()
    updateViewport()
  }

  internal fun editorScale(): Float = scale.toFloat()

  internal fun retryEditorRaster() = rasterPreview?.retry()

  internal var onTextTap: ((Double, Double) -> Unit)? = null
    set(value) {
      if ((field == null) != (value == null)) {
        endDrag()
        pendingBadge = null
        tappingText = false
        textCursorX = null
        contentDescription = context.getString(if (value == null) R.string.crop_canvas else R.string.text_tool_canvas)
        invalidate()
      }
      field = value
    }
  internal var zoom = Zoom.FIT_WIDTH
    private set
  internal var selectedEdge = Edge.TOP
    private set
  internal var selectedCutoutId: Int? = null
    private set
  internal var cutouts: List<Cutout> = emptyList()
    private set
  internal var selection: Selection? = null
    private set

  private val selectedCutout get() = cutouts.firstOrNull { it.id == selectedCutoutId }
  private var cutoutAccess: AtomicBoolean? = null
  private val keptRows get() = selection?.keptRows.orEmpty()

  private var image: Image? = null
  private var details: CropTileLayer? = null
  private var magnifier: CropMagnifier? = null
  private var magnifierVisible = false
  private val endFeedback = Runnable { hideMagnifier() }
  // Watermark height is export metadata only. The viewport contains just the source.
  private var cropTop = 0
  private var cropBottom = 0
  private var signatureHeight = 0
  private var scale = 1.0
  private var requestedFocusX: Double? = null
  private var centerX = 0.0
  private var centerY = 0.0
  private var left = 0.0
  private var top = 0.0
  private val imageRect = RectF()
  private val overlay = CropCutoutOverlay(this, imageRect)
  private val gutterY = dp(29f)
  private val viewWidth get() = width.coerceAtLeast(1).toDouble()
  private val viewHeight get() = (height - 2 * gutterY).coerceAtLeast(1f).toDouble()

  private val bitmapPaint = Paint()
  private val maskPaint = Paint().apply { color = context.getColor(R.color.crop_mask) }
  private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = context.getColor(R.color.crop_hatch)
    strokeWidth = dp(1f)
  }
  private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
  private val darkInk = context.getColor(R.color.crop_handle_ink)
  private val lightInk = context.getColor(R.color.crop_handle_light)
  private val activeGrip = context.getColor(R.color.editor_azure)

  internal val textBoundary = TextBoundaryOverlay(resources.displayMetrics.density, activeGrip)

  private data class Drag(val cutoutId: Int?, val edge: Edge?, val row: Int, val y: Float, val scale: Double) {
    var locked: Int? = null
  }
  private var drag: Drag? = null
    set(value) {
      val wasActive = field != null
      val nowActive = value != null
      if (field?.locked != null) invalidate()
      if (!wasActive && nowActive) geometryBeforeDrag = editorCropSnapshot()
      field = value
      if (wasActive != nowActive) onSelectionDragChanged?.invoke(nowActive)
      if (wasActive && !nowActive) {
        geometryBeforeDrag?.let(::recordGeometry)
        geometryBeforeDrag = null
      }
    }
  private val loupe = CropLoupe(this)
  private val badges = CanvasBadges(this)
  private val slots = intArrayOf(R.id.cropCutoutSlot1, R.id.cropCutoutSlot2, R.id.cropCutoutSlot3,
    R.id.cropCutoutSlot4, R.id.cropCutoutSlot5)
  private var pendingBadge: CanvasBadges.Action? = null
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private var tappingText = false
  private var textCursorX: Float? = null
  private var textCursorY = 0f
  private var snapping = false
  private var rawScale = 1.0
  private var lastDragScreenY = 0f
  private var lastX = 0f
  private var lastY = 0f
  private var lastFocusX = 0f
  private var lastFocusY = 0f

  private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
      rawScale = scale
      snapping = false
      lastFocusX = detector.focusX
      lastFocusY = detector.focusY
      endDrag()
      return true
    }

    override fun onScale(detector: ScaleGestureDetector): Boolean {
      val source = image ?: return false
      val factor = detector.scaleFactor.toDouble()
      if (!factor.isFinite() || factor <= 0) return false
      val sourceX = (lastFocusX - left) / scale
      val sourceY = (lastFocusY - top) / scale
      val fit = viewWidth / source.width
      rawScale = limitScale(source, rawScale * factor)
      val distance = abs(rawScale / fit - 1)
      // Hysteresis lets the fingers keep moving through the detent without
      // vibrating repeatedly. Keep accumulating unsnapped pinch motion.
      val wasSnapping = snapping
      snapping = distance <= if (snapping) .095 else .045
      if (!wasSnapping && snapping && abs(scale - fit) > 1e-6) {
        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
      }
      scale = if (snapping) fit else rawScale
      centerX = sourceX + (width / 2.0 - detector.focusX) / scale
      centerY = sourceY + (height / 2.0 - detector.focusY) / scale
      lastFocusX = detector.focusX
      lastFocusY = detector.focusY
      val previousZoom = zoom
      zoom = when (scale) {
        fit -> Zoom.FIT_WIDTH
        1.0 -> Zoom.NATIVE
        wholeScale(source) -> Zoom.WHOLE
        else -> Zoom.CUSTOM
      }
      updateViewport()
      if (zoom != previousZoom) onControlsChanged?.invoke()
      return true
    }
  }).apply { isQuickScaleEnabled = false }

  internal fun showImage(image: Image, watermark: Boolean, focusRow: Int?, saved: Bundle?, focusColumn: Int? = null) {
    endDrag()
    details?.close()
    details = null
    loupe.close()
    magnifier?.close()
    magnifier = null
    this.image = image
    signatureHeight = if (watermark) CaptureWatermark.plan(image.width, WatermarkStore.current(context)).extra else 0
    cropTop = (saved?.getInt("top") ?: 0).coerceIn(0, image.height - 1)
    cropBottom = (saved?.getInt("bottom", image.height) ?: image.height).coerceIn(cropTop + 1, image.height)
    val restoredCutouts = restoreCutouts(saved, image.height)
    cutouts = if (cutoutAccess != null) restoredCutouts else emptyList()
    if (cutoutAccess == null && restoredCutouts.isNotEmpty()) onCutoutsCleared?.invoke()
    selectedCutoutId = saved?.getInt("selectedCutoutId", -1)?.takeIf { id -> cutouts.any { it.id == id } }
    selectedEdge = Edge.entries.firstOrNull { it.name == saved?.getString("edge") } ?: Edge.TOP
    zoom = Zoom.entries.firstOrNull { it.name == saved?.getString("zoom") }
      ?: if (focusRow != null || focusColumn != null) Zoom.NATIVE else Zoom.FIT_WIDTH
    scale = saved?.getDouble("scale", 1.0) ?: 1.0
    requestedFocusX = focusColumn?.coerceIn(0, image.width - 1)?.plus(0.5)
    val initialX = requestedFocusX ?: (image.width / 2.0)
    val initialY = focusRow?.coerceIn(0, image.height - 1)?.plus(0.5) ?: 0.0
    centerX = saved?.getDouble("x", initialX) ?: initialX
    centerY = saved?.getDouble("y", initialY) ?: initialY
    updateSelection()
    if (isAttachedToWindow) startDetails()
    applyZoomToSize()
    onControlsChanged?.invoke()
  }

  private fun restoreCutouts(saved: Bundle?, sourceHeight: Int): List<Cutout> {
    val triples = saved?.getIntArray("cutouts") ?: return emptyList()
    if (triples.size % 3 != 0 || triples.size > 3 * CutoutGeometry.MAX_CUTOUTS) return emptyList()
    return buildList {
      for (i in triples.indices step 3) {
        val id = triples[i]
        val start = triples[i + 1]
        val end = triples[i + 2]
        if (id in 0 until CutoutGeometry.MAX_CUTOUTS && none { it.id == id } &&
          start in 0 until end && end <= sourceHeight) add(Cutout(id, start, end))
      }
    }
  }

  internal fun saveCropState(): Bundle? = image?.let {
    Bundle().apply {
      putInt("top", cropTop)
      putInt("bottom", cropBottom)
      val triples = IntArray(3 * cutouts.size)
      cutouts.forEachIndexed { i, cut ->
        triples[3 * i] = cut.id
        triples[3 * i + 1] = cut.top
        triples[3 * i + 2] = cut.bottom
      }
      putIntArray("cutouts", triples)
      putInt("selectedCutoutId", selectedCutoutId ?: -1)
      putString("edge", selectedEdge.name)
      putString("zoom", zoom.name)
      putDouble("scale", scale)
      putDouble("x", centerX)
      putDouble("y", centerY)
    }
  }

  internal fun getCrop(): Crop? {
    val source = image ?: return null
    if (keptRows.isEmpty()) return null
    return Crop(source, keptRows, if (cutouts.isEmpty()) null else cutoutAccess)
  }

  internal fun refreshWatermarkHeight() {
    val source = image ?: return
    signatureHeight = CaptureWatermark.plan(source.width, WatermarkStore.current(context)).extra
    updateSelection()
  }

  internal fun setCutoutsEnabled(enabled: Boolean) {
    if (enabled == (cutoutAccess != null)) return
    cutoutAccess?.set(false)
    cutoutAccess = if (enabled) AtomicBoolean(true) else null
    if (!enabled) {
      endDrag()
      onCutoutAccessRevoked?.invoke()
      if (cutouts.isNotEmpty()) {
        cutouts = emptyList()
        selectedCutoutId = null
        onCutoutsCleared?.invoke()
        cropChanged()
        return
      }
    }
    onControlsChanged?.invoke()
  }

  internal fun addCutout(): Boolean {
    if (cutoutAccess == null || image == null) return false
    val slot = (0 until CutoutGeometry.MAX_CUTOUTS).firstOrNull { id -> cutouts.none { it.id == id } } ?: return false
    endDrag()
    val before = editorCropSnapshot()
    val cut = placeCutout(slot)
    cutouts = cutouts + cut
    selectedCutoutId = slot
    selectedEdge = Edge.TOP
    cropChanged(reveal = true)
    recordGeometry(before)
    return true
  }

  private fun placeCutout(id: Int): Cutout {
    var start = cropTop
    var end = cropBottom
    if (height > 2 * gutterY) {
      val first = floor((gutterY - top) / scale).toInt()
      val last = ceil((height - gutterY - top) / scale).toInt()
      // If the user panned past the outer crop, use its nearest screenful.
      val span = (viewHeight / scale).roundToInt().coerceIn(1, end - start)
      when {
        last <= start -> end = start + span
        first >= end -> start = end - span
        else -> {
          start = maxOf(start, first)
          end = minOf(end, last)
        }
      }
    }
    return CutoutGeometry.place(id, start, end, (dp(48f) / scale).roundToInt(), cutouts)
  }

  internal fun selectCutout(id: Int, edge: Edge = Edge.TOP) {
    if (cutoutAccess == null || cutouts.none { it.id == id }) return
    selectBoundary(id, edge)
  }

  internal fun removeSelectedCutout(): Boolean {
    val id = selectedCutoutId ?: return false
    if (cutoutAccess == null) return false
    endDrag()
    val before = editorCropSnapshot()
    cutouts = cutouts.filterNot { it.id == id }
    selectedCutoutId = null
    cropChanged()
    recordGeometry(before)
    return true
  }

  internal fun setZoomMode(mode: Zoom) {
    endDrag()
    zoom = mode
    applyZoomToSize()
    onControlsChanged?.invoke()
  }

  internal fun selectEdge(edge: Edge) = selectBoundary(null, edge)

  private fun selectBoundary(id: Int?, edge: Edge) {
    drag = null
    selectedCutoutId = id
    selectedEdge = edge
    revealEdge()
    showMagnifier(brief = true)
    onControlsChanged?.invoke()
  }

  private fun boundaryRow(cut: Cutout?, edge: Edge): Int =
    if (edge == Edge.TOP) cut?.top ?: cropTop else cut?.bottom ?: cropBottom

  private val removedAbove: Boolean
    get() = if (selectedCutoutId == null) selectedEdge == Edge.TOP else selectedEdge == Edge.BOTTOM

  private fun clampBoundary(row: Long, cut: Cutout?, edge: Edge): Int {
    return CutoutGeometry.clampBoundary(row, edge == Edge.TOP, cut?.top ?: cropTop,
      cut?.bottom ?: cropBottom, checkNotNull(image).height)
  }

  private fun nudgedRow(delta: Int): Int {
    val cut = selectedCutout
    val offset = if (removedAbove) delta.toLong() else -delta.toLong()
    return clampBoundary(boundaryRow(cut, selectedEdge) + offset, cut, selectedEdge)
  }

  internal fun adjustTrim(delta: Int): Boolean {
    if (image == null) return false
    drag = null
    val moved = moveBoundary(nudgedRow(delta), reveal = true)
    showMagnifier(brief = true)
    return moved
  }

  internal fun resetEdge(edge: Edge) {
    val source = image ?: return
    endDrag()
    selectedCutoutId = null
    selectedEdge = edge
    moveBoundary(if (edge == Edge.TOP) 0 else source.height, reveal = true)
  }

  internal fun resetCrop() {
    val source = image ?: return
    endDrag()
    val before = editorCropSnapshot()
    cropTop = 0
    cropBottom = source.height
    cutouts = emptyList()
    selectedCutoutId = null
    cropChanged(reveal = true)
    recordGeometry(before)
  }

  internal fun retryDetails() = details?.retry()

  private fun moveBoundary(row: Int, reveal: Boolean): Boolean {
    val cut = selectedCutout
    if (row == boundaryRow(cut, selectedEdge)) return false
    val before = editorCropSnapshot().takeIf { drag == null }
    if (cut == null) {
      if (selectedEdge == Edge.TOP) cropTop = row else cropBottom = row
    } else {
      if (cutoutAccess == null) return false
      replaceCutout(if (selectedEdge == Edge.TOP) cut.copy(top = row) else cut.copy(bottom = row))
    }
    cropChanged(reveal)
    before?.let(::recordGeometry)
    return true
  }

  private fun editorCropSnapshot() = EditorCropSnapshot(cropTop, cropBottom, cutouts, selectedCutoutId, selectedEdge)

  private fun recordGeometry(before: EditorCropSnapshot) {
    val after = editorCropSnapshot()
    if (!before.samePixels(after)) onGeometryCommit?.invoke(before, after)
  }

  internal fun applyGeometry(snapshot: EditorCropSnapshot): Boolean {
    if (image == null || drag != null || (snapshot.cutouts.isNotEmpty() && cutoutAccess == null)) return false
    cropTop = snapshot.top
    cropBottom = snapshot.bottom
    cutouts = snapshot.cutouts
    selectedCutoutId = snapshot.cutoutId
    selectedEdge = snapshot.edge
    cropChanged(reveal = onTextTap == null && editorInteraction?.isActive != true)
    return true
  }

  private fun replaceCutout(updated: Cutout) {
    cutouts = cutouts.map { if (it.id == updated.id) updated else it }
  }

  private fun updateSelection() {
    val source = image ?: return
    selection = Selection(source.width, source.height, cropTop, cropBottom, signatureHeight, cutouts)
  }

  private fun cropChanged(reveal: Boolean = false) {
    updateSelection()
    if (reveal) revealEdge() else updateViewport()
    onControlsChanged?.invoke()
  }

  private fun revealEdge() {
    val row = boundaryRow(selectedCutout, selectedEdge)
    val y = viewY(row)
    if (y < gutterY || y > height - gutterY) centerY = row.toDouble()
    updateViewport()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    startDetails()
    updateViewport()
  }

  override fun onDetachedFromWindow() {
    endDrag()
    loupe.close()
    magnifier?.close()
    magnifier = null
    details?.close()
    details = null
    rasterPreview?.close()
    rasterPreview = null
    renderPlan = null
    super.onDetachedFromWindow()
  }

  private fun startDetails() {
    val source = image ?: return
    details = CropTileLayer(source, ::postInvalidateOnAnimation) { onDetailStatus?.invoke(it) }
    rasterPreview?.close()
    rasterPreview = EditorRasterPreview(source, ::postInvalidateOnAnimation) { status ->
      post { if (isAttachedToWindow) onRasterStatus?.invoke(status) }
    }
    renderPlan = null
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    applyZoomToSize()
    // A configuration change can resize the canvas while a finger is down.
    val target = drag
    if (target != null && target.scale != scale) {
      drag = target.copy(row = boundaryRow(selectedCutout, target.edge ?: Edge.TOP), y = lastDragScreenY, scale = scale)
    }
    if (target?.edge != null) showMagnifier(brief = false) else hideMagnifier()
  }

  private fun wholeScale(source: Image) =
    minOf(viewWidth / source.width, viewHeight / (source.height.toDouble()))

  private fun limitScale(source: Image, requested: Double) =
    requested.coerceIn(minOf(1.0, wholeScale(source)), maxOf(4.0, viewWidth / source.width))

  private fun applyZoomToSize() {
    val source = image ?: return
    if (width == 0 || height == 0) return
    scale = when (zoom) {
      Zoom.WHOLE -> wholeScale(source)
      Zoom.FIT_WIDTH -> viewWidth / source.width
      Zoom.NATIVE -> 1.0
      Zoom.CUSTOM -> limitScale(source, scale)
    }
    updateViewport()
  }

  private fun clampCenter(position: Double, length: Double, viewport: Double): Double {
    val half = viewport / (2 * scale)
    return if (2 * half >= length) length / 2 else position.coerceIn(half, length - half)
  }

  private fun horizontalCenters(sourceWidth: Int): ClosedFloatingPointRange<Double> {
    val first = minOf(sourceWidth / 2.0, viewWidth / (2 * scale))
    val last = sourceWidth - first
    // A join near the side needs extra margin to stay centered during native inspection.
    val focus = requestedFocusX
    return if (focus != null && (zoom == Zoom.NATIVE || zoom == Zoom.CUSTOM)) {
      minOf(first, focus)..maxOf(last, focus)
    } else first..last
  }

  private fun updateViewport() {
    val source = image ?: return
    if (width == 0 || height == 0) return
    centerX = centerX.coerceIn(horizontalCenters(source.width))
    centerY = clampCenter(centerY, source.height.toDouble(), viewHeight)
    left = width / 2.0 - centerX * scale
    top = height / 2.0 - centerY * scale
    if (scale == 1.0) {
      // A half-pixel translation would blend adjacent original pixels even at native zoom.
      left = floor(left + 0.5)
      top = floor(top + 0.5)
    }
    imageRect.set(left.toFloat(), top.toFloat(), (left + source.width * scale).toFloat(), viewY(source.height))
    val visible = Rect(
      floor(-left / scale).toInt().coerceIn(0, source.width),
      floor(-top / scale).toInt().coerceIn(0, source.height),
      ceil((width - left) / scale).toInt().coerceIn(0, source.width),
      ceil((height - top) / scale).toInt().coerceIn(0, source.height)
    )
    editorVisible = visible
    details?.update(visible, scale, null)
    positionTextEditor()
    invalidate()
  }

  internal fun positionTextEditor() {
    textLayer?.position(left, top, scale)
  }

  /** Keep the whole edit visible if it fits, otherwise follow the insertion point. */
  internal fun revealText(bounds: Rect, caret: Rect) {
    if (width == 0 || height == 0) return
    fun shift(origin: Double, size: Int, start: Int, end: Int, near: Int, far: Int): Float {
      val margin = minOf(dp(22f), size / 5f)
      val space = size - 2 * margin
      val fits = (end - start) * scale <= space
      val first = origin + (if (fits) start else near) * scale
      val last = origin + (if (fits) end else far) * scale
      return when {
        last - first > space -> (first + last - size) / 2
        first < margin -> first - margin
        last > size - margin -> last - size + margin
        else -> 0.0
      }.toFloat()
    }
    val dx = shift(left, width, bounds.left, bounds.right, caret.left, caret.right)
    val dy = shift(top, height, bounds.top, bounds.bottom, caret.top, caret.bottom)
    if (abs(dx) >= .5f || abs(dy) >= .5f) panBy(dx, dy)
  }

  private fun showMagnifier(brief: Boolean) {
    val source = image ?: return
    val row = boundaryRow(selectedCutout, selectedEdge)
    val y = viewY(row)
    if (!brief && drag?.edge != null && isAttachedToWindow) {
      loupe.hold()
      loupe.update(source, (lastX - left) / scale, row, scale, lastX, lastY,
        selectedCutout?.let { cutoutColor(it.id) } ?: activeGrip)
    }
    if (!isAttachedToWindow || source.width * scale >= viewWidth - 0.5 || y < 0f || y > height) {
      hideMagnifier()
      return
    }
    val layer = magnifier ?: CropMagnifier(source, ::postInvalidateOnAnimation).also { magnifier = it }
    magnifierVisible = true
    layer.update(width, height, row, y)
    invalidate()
    if (brief) {
      removeCallbacks(endFeedback)
      postDelayed(endFeedback, 700L)
    }
  }

  private fun hideMagnifier() {
    if (!magnifierVisible) return
    removeCallbacks(endFeedback)
    magnifierVisible = false
    magnifier?.hide()
    invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val source = image ?: return
    val active = selectedCutout
    if (magnifierVisible) canvas.withSave {
      clipOutRect(imageRect)
      magnifier?.draw(this, active?.let { cutoutColor(it.id) } ?: lightInk, removedAbove)
    }
    val interaction = editorInteraction
    val committed = interaction?.document?.items.orEmpty()
    val edits = editorEdits?.invoke().orEmpty()
    if (renderPlan?.objects !== committed || renderPlan?.edits !== edits) {
      renderPlan = EditorRenderPlan(source.width, source.height, edits, committed)
    }
    val plan = renderPlan?.takeIf { it.rasterRegions.isNotEmpty() }
    rasterPreview?.update(editorVisible, plan)
    val items = interaction?.items.orEmpty()
    // Native preview tiles replace exactly their composited pixels, including translucent pixels.
    val sceneLayer = if (rasterPreview?.hasTiles == true && items.isNotEmpty()) {
      canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
    } else -1
    // At native zoom a missing tile stays on the neutral canvas until its original pixels arrive.
    if (source.previewSample == 1 || scale < 1.0) {
      bitmapPaint.isFilterBitmap = scale < 1.0
      canvas.drawBitmap(source.preview, null, imageRect, bitmapPaint)
    }
    details?.draw(canvas, left, top, scale)
    textLayer?.draw(canvas, left, top, scale)
    if (items.isNotEmpty()) canvas.withSave {
      clipRect(imageRect)
      translate(left.toFloat(), top.toFloat())
      scale(this@LongScreenshotCropView.scale.toFloat(), this@LongScreenshotCropView.scale.toFloat())
      drawEditorObjects(items, editorVisible)
      rasterPreview?.draw(this, editorVisible, items, scale < 1.0, stable = items === committed || items == committed)
    }
    if (sceneLayer >= 0) canvas.restoreToCount(sceneLayer)

    val first = viewY(cropTop)
    val end = viewY(cropBottom)
    if (cropTop > 0) drawMask(canvas, imageRect.top, first)
    if (cropBottom < source.height) drawMask(canvas, end, imageRect.bottom)
    for (cut in cutouts) {
      if (cut.id != selectedCutoutId) overlay.fill(canvas, cut.id, viewY(cut.top), viewY(cut.bottom), false)
    }
    if (active != null) overlay.fill(canvas, active.id, viewY(active.top), viewY(active.bottom), true)
    badges.clear()
    if (onTextTap != null) {
      textBoundary.draw(canvas, imageRect, left, top, scale)
      return
    }
    if (interaction?.isActive == true) {
      if (interaction.tool != EditorTool.PAN && interaction.pickColor == null) {
        interaction.drawSelection(canvas, left, top, scale.toFloat(), activeGrip)
      }
      return
    }
    if (active != null || selectedEdge != Edge.TOP) drawEdge(canvas, first, false, Edge.TOP)
    if (active != null || selectedEdge != Edge.BOTTOM) drawEdge(canvas, end, false, Edge.BOTTOM)
    for (cut in cutouts) {
      if (cut.id != selectedCutoutId) overlay.handles(canvas, cut.id, viewY(cut.top), viewY(cut.bottom), null)
    }
    if (active != null) overlay.handles(canvas, active.id, viewY(active.top), viewY(active.bottom), selectedEdge)
    else drawEdge(canvas, if (selectedEdge == Edge.TOP) first else end, true)
    val resetX = width - dp(26f)
    if (drag == null && cropTop > 0) badges.button(canvas, CanvasBadges.Action.RESET_TOP, resetX, first.coerceAtMost(height / 2f - dp(22f)), lightInk)
    if (drag == null && cropBottom < source.height) badges.button(canvas, CanvasBadges.Action.RESET_BOTTOM,
      resetX, end.coerceAtLeast(height / 2f + dp(22f)), lightInk)
    if (active != null) {
      val upper = viewY(active.top)
      val lower = viewY(active.bottom)
      val color = cutoutColor(active.id)
      // Center idle labels in a tighter gutter before covering neighboring cut boundaries.
      val labelInset = minOf(dp(46f), imageRect.left / 2f)
      val labelX = if (drag == null && labelInset >= dp(36f)) imageRect.left - labelInset else width / 2f
      if (upper in dp(24f)..height.toFloat()) badges.label(canvas, labelX, upper - dp(13f), active.top, color, snapped(Edge.TOP))
      if (lower in 0f..height - dp(24f)) badges.label(canvas, labelX, lower + dp(13f), active.bottom, color, snapped(Edge.BOTTOM))
      if (drag == null && lower > 0 && upper < height) {
        val y = (upper.coerceAtLeast(0f) + lower.coerceAtMost(height.toFloat())) / 2
        val x = overlay.markerX(active.id)
        val away = if (x < width / 2f) width - dp(28f) else dp(28f)
        val deleteX = if (abs(y - first) < dp(42f) || abs(y - end) < dp(42f)) width * .73f else away
        badges.button(canvas, CanvasBadges.Action.DELETE, deleteX, y, color)
      }
    }
    loupe.draw(canvas)
  }

  private fun drawMask(canvas: Canvas, start: Float, end: Float) {
    val x0 = imageRect.left.coerceAtLeast(0f)
    val x1 = imageRect.right.coerceAtMost(width.toFloat())
    val y0 = start.coerceAtLeast(0f)
    val y1 = end.coerceAtMost(height.toFloat())
    if (x1 <= x0 || y1 <= y0) return
    canvas.drawRect(x0, y0, x1, y1, maskPaint)
    canvas.withClip(x0, y0, x1, y1) {
      val span = y1 - y0
      var x = x0 - span
      while (x < x1) {
        drawLine(x, y1, x + span, y0, hatchPaint)
        x += dp(14f)
      }
    }
  }

  private fun drawEdge(canvas: Canvas, y: Float, selected: Boolean, edge: Edge = selectedEdge) {
    if (y < -gutterY || y > height + gutterY) return
    val x0 = imageRect.left.coerceAtLeast(0f)
    val x1 = imageRect.right.coerceAtMost(width.toFloat())
    val middle = (x0 + x1) / 2
    handlePaint.color = darkInk
    handlePaint.strokeWidth = dp(if (selected) 4f else 3f)
    canvas.drawLine(x0, y, x1, y, handlePaint)
    handlePaint.color = lightInk
    handlePaint.strokeWidth = dp(if (selected) 2f else 1f)
    canvas.drawLine(x0, y, x1, y, handlePaint)
    val trim = selection?.trim(edge) ?: 0
    val labelY = y + if (edge == Edge.TOP) -dp(14f) else dp(14f)
    if (labelY in dp(10f)..height - dp(10f)) badges.label(canvas, middle, labelY, trim, 0xFFE5EFFF.toInt(), selected && snapped(edge))
    val half = dp(if (selected) 22f else 15f)
    handlePaint.color = darkInk
    handlePaint.strokeWidth = dp(if (selected) 10f else 7f)
    canvas.drawLine(middle - half, y, middle + half, y, handlePaint)
    if (selected) {
      handlePaint.color = activeGrip
      handlePaint.strokeWidth = dp(8f)
      canvas.drawLine(middle - half, y, middle + half, y, handlePaint)
    }
    handlePaint.color = lightInk
    handlePaint.strokeWidth = dp(if (selected) 4f else 2f)
    canvas.drawLine(middle - half, y, middle + half, y, handlePaint)
  }

  private fun edgeAt(x: Float, y: Float): Edge? {
    val hit = dp(24f)
    if (x < imageRect.left - hit || x > imageRect.right + hit) return null
    val first = abs(y - viewY(cropTop))
    val last = abs(y - viewY(cropBottom))
    return when {
      minOf(first, last) > hit -> null
      first == last -> selectedEdge
      first < last -> Edge.TOP
      else -> Edge.BOTTOM
    }
  }

  private fun dragAt(x: Float, y: Float, screenY: Float): Drag? {
    var best = edgeAt(x, y)?.let { Drag(null, it, boundaryRow(null, it), screenY, scale) }
    var area = if (best != null && abs(y - viewY(best.row)) <= dp(3f)) Area.BAND else Area.MARGIN
    for (cut in cutouts) {
      val hit = overlay.hit(cut.id, viewY(cut.top), viewY(cut.bottom), x, y, cut.id == selectedCutoutId) ?: continue
      // Visible grips beat a band's interior, which beats another edge's generous touch margin.
      // Equal hits belong to the selected object, then the frontmost painted slot.
      if (best != null && (hit.area < area || (hit.area == area && best.cutoutId == selectedCutoutId))) continue
      val row = if (hit.part == CropCutoutOverlay.Part.BOTTOM) cut.bottom else cut.top
      best = Drag(cut.id, hit.part.edge, row, screenY, scale)
      area = hit.area
    }
    return best
  }

  private fun beginDrag(event: MotionEvent) {
    lastDragScreenY = event.rawY
    val target = dragAt(event.x, event.y, lastDragScreenY)
    drag = target
    if (target == null) {
      hideMagnifier()
      return
    }
    val edge = target.edge ?: if (target.cutoutId == selectedCutoutId) selectedEdge else Edge.TOP
    val changed = target.cutoutId != selectedCutoutId || edge != selectedEdge
    selectedCutoutId = target.cutoutId
    selectedEdge = edge
    if (target.edge != null) {
      removeCallbacks(endFeedback)
      showMagnifier(brief = false)
    } else hideMagnifier()
    if (changed) onControlsChanged?.invoke()
    invalidate()
  }

  private fun snapped(edge: Edge) = drag?.locked != null && selectedEdge == edge

  private fun snapBoundary(target: Drag, raw: Int, cut: Cutout?, edge: Edge): Int {
    val source = checkNotNull(image)
    val first = if (edge == Edge.TOP) 0 else (cut?.top ?: cropTop) + 1
    val last = if (edge == Edge.BOTTOM) source.height else (cut?.bottom ?: cropBottom) - 1
    val row = raw.coerceIn(first, last)
    val previous = target.locked
    val movement = abs(row - target.row) * target.scale
    val next = when {
      // Keep the hard limits reachable, even with an edge just inside them.
      row == first || row == last || movement <= dp(1f) -> null
      previous != null && abs(row - previous) * target.scale <= dp(10f) -> previous
      // Small adjustments from the initial grab stay under direct control.
      movement < dp(8f) -> null
      else -> source.snapIndex?.nearest(row, dp(6f) / target.scale, first, last)
    }
    if (previous != next) {
      target.locked = next
      if (next != null) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
      invalidate()
    }
    return next ?: row
  }

  private fun dragTo(target: Drag, screenY: Float) {
    lastDragScreenY = screenY
    val source = image ?: return
    val cut = selectedCutout
    if (target.cutoutId != cut?.id || (cut != null && cutoutAccess == null)) return
    // Always measure from the original grab. Fractional row movements survive across events.
    val row = (target.row + (screenY.toDouble() - target.y) / target.scale).roundToInt()
    if (target.edge != null) {
      moveBoundary(snapBoundary(target, row, cut, target.edge), reveal = false)
      showMagnifier(brief = false)
    } else if (cut != null) {
      val moved = cut.movedTo(row, source.height)
      if (moved.top != cut.top) {
        replaceCutout(moved)
        cropChanged()
      }
    }
  }

  private fun endDrag() {
    loupe.release()
    drag = null
    hideMagnifier()
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (!isEnabled || image == null) {
      endDrag()
      return false
    }
    val interaction = editorInteraction?.takeIf { it.isActive && onTextTap == null }
    if (interaction != null && handleEditorTouch(event, interaction)) return true
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      tappingText = onTextTap != null
      if (tappingText) textBoundary.down(event, left, top, scale)
      pendingBadge = if (tappingText) null else badges.action(event.x, event.y)
    }
    if (event.pointerCount > 1 && event.actionMasked != MotionEvent.ACTION_CANCEL) {
      textBoundary.release(cancelled = true)
      pendingBadge = null
      tappingText = false
    }
    if (tappingText && event.actionMasked != MotionEvent.ACTION_DOWN &&
      (abs(event.x - lastX) > touchSlop || abs(event.y - lastY) > touchSlop)
    ) tappingText = false
    scaleDetector.onTouchEvent(event)
    pendingBadge?.let { action ->
      if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
        pendingBadge = null
        if (event.actionMasked == MotionEvent.ACTION_UP && badges.action(event.x, event.y) == action) {
          performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
          when (action) {
            CanvasBadges.Action.DELETE -> removeSelectedCutout()
            CanvasBadges.Action.RESET_TOP -> resetEdge(Edge.TOP)
            CanvasBadges.Action.RESET_BOTTOM -> resetEdge(Edge.BOTTOM)
          }
        }
      }
      return true
    }
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        parent?.requestDisallowInterceptTouchEvent(true)
        lastX = event.x
        lastY = event.y
        if (!tappingText) beginDrag(event)
      }
      MotionEvent.ACTION_POINTER_DOWN -> {
        endDrag()
        trackFocus(event, pan = false)
      }
      MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
        // Keep the original DOWN as the reference until the finger actually pans.
        if (tappingText || textBoundary.move(event)) return true
        val target = drag
        if (target == null) panBy(lastX - event.x, lastY - event.y)
        lastX = event.x
        lastY = event.y
        if (target != null) dragTo(target, event.rawY)
      } else if (!scaleDetector.isInProgress) {
        trackFocus(event, pan = true)
      }
      MotionEvent.ACTION_POINTER_UP -> if (event.pointerCount == 2) {
        val remaining = 1 - event.actionIndex
        lastX = event.getX(remaining)
        lastY = event.getY(remaining)
      } else {
        trackFocus(event, pan = false, skip = event.actionIndex)
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        if (!tappingText && event.actionMasked == MotionEvent.ACTION_UP) textBoundary.move(event)
        textBoundary.release(cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL)
        if (event.actionMasked == MotionEvent.ACTION_UP && event.rawY != lastDragScreenY) drag?.let { dragTo(it, event.rawY) }
        endDrag()
        parent?.requestDisallowInterceptTouchEvent(false)
        if (tappingText && event.actionMasked == MotionEvent.ACTION_UP) {
          textCursorX = event.x
          textCursorY = event.y
          performClick()
        }
        tappingText = false
      }
    }
    return true
  }

  private fun editorPoint(x: Float, y: Float) =
    EditorPoint(((x - left) / scale).toFloat(), ((y - top) / scale).toFloat())

  private fun handleEditorTouch(event: MotionEvent, interaction: EditorInteraction): Boolean {
    val point = editorPoint(event.x, event.y)
    val factor = scale.toFloat()
    scaleDetector.onTouchEvent(event)
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        parent?.requestDisallowInterceptTouchEvent(true)
        lastX = event.x
        lastY = event.y
        editorDown = point
        editorPointer = interaction.down(point, factor)
        editorMultitouch = false
      }
      MotionEvent.ACTION_POINTER_DOWN -> {
        editorPointer = false
        editorMultitouch = true
        interaction.cancel()
        trackFocus(event, pan = false)
      }
      MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
        if (editorPointer) {
          for (i in 0 until event.historySize) if (interaction.tool?.isInk == true) {
            interaction.move(editorPoint(event.getHistoricalX(i), event.getHistoricalY(i)), factor)
          }
          interaction.move(point, factor)
        } else {
          panBy(lastX - event.x, lastY - event.y)
        }
        lastX = event.x
        lastY = event.y
      } else if (!scaleDetector.isInProgress) {
        trackFocus(event, pan = true)
      }
      MotionEvent.ACTION_POINTER_UP -> if (event.pointerCount == 2) {
        val remaining = 1 - event.actionIndex
        lastX = event.getX(remaining)
        lastY = event.getY(remaining)
      } else {
        trackFocus(event, pan = false, skip = event.actionIndex)
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        parent?.requestDisallowInterceptTouchEvent(false)
        if (editorPointer && !editorMultitouch && event.actionMasked == MotionEvent.ACTION_UP) {
          interaction.up(point, factor, allowColor = point.distance(editorDown) * factor <= touchSlop)
        } else interaction.cancel()
        editorPointer = false
      }
    }
    return true
  }

  override fun onHoverEvent(event: MotionEvent): Boolean {
    // Touch exploration delivers a hover at the point inspected, followed by ACTION_CLICK.
    if (onTextTap != null && event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) {
      textCursorX = event.x
      textCursorY = event.y
    }
    if (editorInteraction?.isActive == true && event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) {
      editorCursor = editorPoint(event.x, event.y)
    }
    return super.onHoverEvent(event)
  }

  override fun performClick(): Boolean {
    val tap = onTextTap
    if (!isEnabled) return super.performClick()
    if (tap == null) {
      val interaction = editorInteraction?.takeIf { it.isActive } ?: return super.performClick()
      val point = editorCursor ?: editorPoint(width / 2f, height / 2f)
      editorCursor = null
      return interaction.click(point, scale.toFloat()) || super.performClick()
    }
    super.performClick()
    val x = textCursorX ?: (width / 2f)
    val y = if (textCursorX != null) textCursorY else height / 2f
    textCursorX = null
    val sourcePoint = editorPoint(x, y)
    if (editorInteraction?.document?.items.orEmpty().none { it.tool.isRegion && it.hit(sourcePoint, 0f) }) {
      tap((x - left) / scale, (y - top) / scale)
    }
    return true
  }

  private fun trackFocus(event: MotionEvent, pan: Boolean, skip: Int = -1) {
    var x = 0f
    var y = 0f
    val count = if (skip < 0) event.pointerCount else event.pointerCount - 1
    for (index in 0 until event.pointerCount) if (index != skip) {
      x += event.getX(index)
      y += event.getY(index)
    }
    x /= count
    y /= count
    if (pan) panBy(lastFocusX - x, lastFocusY - y)
    lastFocusX = x
    lastFocusY = y
  }

  private fun panBy(dx: Float, dy: Float): Boolean {
    hideMagnifier()
    val previousX = centerX
    val previousY = centerY
    centerX += dx / scale
    centerY += dy / scale
    updateViewport()
    return previousX != centerX || previousY != centerY
  }

  override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
    super.onInitializeAccessibilityNodeInfo(info)
    info.className = "android.widget.ImageView"
    val crop = selection ?: return
    val cut = selectedCutout
    val row = boundaryRow(cut, selectedEdge)
    val edge = context.getString(if (selectedEdge == Edge.TOP) R.string.crop_top else R.string.crop_bottom)
    val trimmed = if (cut != null) cut.bottom - cut.top else crop.trim(selectedEdge)
    val state = resources.getString(R.string.crop_canvas_state, edge, trimmed,
      crop.width, crop.outputHeight, (scale * 100).roundToInt())
    info.stateDescription = if (cut == null) state else {
      val label = if (selectedEdge == Edge.TOP) R.string.crop_cutout_start_description else R.string.crop_cutout_end_description
      context.getString(label, cut.id + 1, row) + ". " + state
    }
    if (!isEnabled) return
    fun action(id: Int, label: Int, vararg args: Any) =
      info.addAction(AccessibilityAction(id, context.getString(label, *args)))
    action(R.id.cropWhole, R.string.crop_whole)
    action(R.id.cropFitWidth, R.string.crop_fit_width)
    action(R.id.cropNative, R.string.crop_native_description)
    addScrollActions(info, crop)
    if (onTextTap != null) {
      info.stateDescription = context.getString(R.string.text_tool_pick)
      info.isClickable = true
      action(AccessibilityNodeInfo.ACTION_CLICK, R.string.text_tool_edit_here)
      return
    }
    editorInteraction?.takeIf { it.isActive }?.let { interaction ->
      info.stateDescription = interaction.document.selected?.tool?.label ?: interaction.tool?.label
      if (interaction.tool != EditorTool.PAN) {
        info.isClickable = true
        info.addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "Use tool here"))
      }
      return
    }
    for (item in cutouts) action(slots[item.id], R.string.crop_cutout_range, item.id + 1, item.top, item.bottom)
    if (cutouts.isNotEmpty()) action(R.id.cropWholeScreenshot, R.string.crop_cutout_frame)
    if (cut != null) {
      action(R.id.cropRemoveCutout, R.string.crop_cutout_remove_slot, cut.id + 1)
    }
    action(R.id.cropTop, R.string.crop_select_top)
    action(R.id.cropBottom, R.string.crop_select_bottom)
    if (nudgedRow(1) != row) {
      if (cut == null) action(R.id.cropIncrease, R.string.crop_remove_pixel)
      else action(R.id.cropIncrease,
        if (selectedEdge == Edge.TOP) R.string.crop_cutout_expand_top else R.string.crop_cutout_expand_bottom, cut.id + 1)
    }
    if (nudgedRow(-1) != row) {
      if (cut == null) action(R.id.cropDecrease, R.string.crop_restore_pixel)
      else action(R.id.cropDecrease,
        if (selectedEdge == Edge.TOP) R.string.crop_cutout_shrink_top else R.string.crop_cutout_shrink_bottom, cut.id + 1)
    }
    if (cutouts.isNotEmpty() || crop.top != 0 || crop.bottom != crop.height) action(R.id.cropReset, R.string.crop_reset)
  }

  private fun addScrollActions(info: AccessibilityNodeInfo, crop: Selection) {
    val horizontal = horizontalCenters(crop.width)
    val yLimit = viewHeight / (2 * scale)
    val canLeft = centerX > horizontal.start
    val canRight = centerX < horizontal.endInclusive
    val canUp = centerY > yLimit
    val canDown = centerY < crop.height.toDouble() - yLimit
    info.isScrollable = canLeft || canRight || canUp || canDown
    if (canLeft) info.addAction(AccessibilityAction.ACTION_SCROLL_LEFT)
    if (canRight) info.addAction(AccessibilityAction.ACTION_SCROLL_RIGHT)
    if (canUp) {
      info.addAction(AccessibilityAction.ACTION_SCROLL_UP)
      info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }
    if (canDown) {
      info.addAction(AccessibilityAction.ACTION_SCROLL_DOWN)
      info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
    }
  }

  override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
    if (!isEnabled || image == null) return super.performAccessibilityAction(action, arguments)
    if (onTextTap != null) when (action) {
      AccessibilityNodeInfo.ACTION_CLICK -> return performClick()
      R.id.cropWholeScreenshot, R.id.cropRemoveCutout, in slots, R.id.cropTop, R.id.cropBottom,
      R.id.cropIncrease, R.id.cropDecrease, R.id.cropReset -> return false
    }
    if (editorInteraction?.isActive == true) when (action) {
      AccessibilityNodeInfo.ACTION_CLICK -> return performClick()
      R.id.cropWholeScreenshot, R.id.cropRemoveCutout, in slots, R.id.cropTop, R.id.cropBottom,
      R.id.cropIncrease, R.id.cropDecrease, R.id.cropReset -> return false
    }
    when (action) {
      R.id.cropWhole -> setZoomMode(Zoom.WHOLE)
      R.id.cropFitWidth -> setZoomMode(Zoom.FIT_WIDTH)
      R.id.cropNative -> setZoomMode(Zoom.NATIVE)
      R.id.cropWholeScreenshot -> selectEdge(selectedEdge)
      R.id.cropRemoveCutout -> return removeSelectedCutout()
      in slots -> selectCutout(slots.indexOf(action))
      R.id.cropTop -> selectBoundary(selectedCutoutId, Edge.TOP)
      R.id.cropBottom -> selectBoundary(selectedCutoutId, Edge.BOTTOM)
      R.id.cropIncrease -> return adjustTrim(1)
      R.id.cropDecrease -> return adjustTrim(-1)
      R.id.cropReset -> resetCrop()
      android.R.id.accessibilityActionScrollLeft -> return panBy(-width * 0.8f, 0f)
      android.R.id.accessibilityActionScrollRight -> return panBy(width * 0.8f, 0f)
      android.R.id.accessibilityActionScrollUp, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> return panBy(0f, -height * 0.8f)
      android.R.id.accessibilityActionScrollDown, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> return panBy(0f, height * 0.8f)
      else -> return super.performAccessibilityAction(action, arguments)
    }
    return true
  }

  override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
    if (isEnabled && image != null) {
      val handled = when (keyCode) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> (onTextTap != null || editorInteraction?.isActive == true) && performClick()
        KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> onTextTap == null && editorInteraction?.isActive != true && adjustTrim(1)
        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> onTextTap == null && editorInteraction?.isActive != true && adjustTrim(-1)
        KeyEvent.KEYCODE_DPAD_LEFT -> panBy(-width * 0.25f, 0f)
        KeyEvent.KEYCODE_DPAD_RIGHT -> panBy(width * 0.25f, 0f)
        KeyEvent.KEYCODE_DPAD_UP -> panBy(0f, -height * 0.25f)
        KeyEvent.KEYCODE_DPAD_DOWN -> panBy(0f, height * 0.25f)
        else -> false
      }
      if (handled) return true
    }
    return super.onKeyDown(keyCode, event)
  }

  private fun viewY(row: Int) = (top + row * scale).toFloat()
  private fun dp(value: Float) = value * resources.displayMetrics.density
}
