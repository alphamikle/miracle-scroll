package app.miraclescroll.gallery

import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.*
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.miraclescroll.R
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.*

@Composable
internal fun GalleryPhoto(
  item: GalleryItem, modifier: Modifier, overview: Boolean, onReturn: () -> Unit,
  page: Int, onPage: (Int) -> Unit, onTap: () -> Unit
) {
  AndroidView(
    modifier = modifier, factory = { PhotoView(it, item) },
    update = {
      it.page = page
      it.onPage = onPage
      it.onTap = onTap
      it.onReturn = onReturn
      it.overview = overview
    },
    onRelease = { it.release() }
  )
}

/**
 * Resolve the visible pixels serially. Only prefetch the whole-image overview
 * for ordinary screenshots. A streamed overview can take a full sequential pass.
 */
private class PhotoView(context: Context, val item: GalleryItem) : View(context) {
  var onTap: () -> Unit = {}
  var page = 0
  var onPage: (Int) -> Unit = {}
  var onReturn: () -> Unit = {}
  private var zoomAnimation: ValueAnimator? = null
  var overview = false
    set(value) {
      if (value != field) {
        field = value
        fling.forceFinished(true)
        zoomAnimation?.cancel()
        request()
        invalidate()
      }
    }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val requests = Channel<Region>(Channel.CONFLATED)
  private data class Region(val rect: Rect, val sample: Int, val whole: Boolean = false)
  private class Superseded : Exception()
  private var preview: Bitmap? = null
  private var detail: Pair<Region, Bitmap>? = null
  @Volatile private var lastRequest: Region? = null
  private var failed = false
  private var sourceWidth = 0
  private var sourceHeight = 0
  private var zoom = 1f
  private var dx = 0f
  private var dy = 0.0
  private var flingOrigin = 0.0
  private val density = resources.displayMetrics.density
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val dest = RectF()
  private val fling = OverScroller(context)
  private val factor get() = width * zoom / sourceWidth.coerceAtLeast(1)
  private val maxX get() = (width * zoom - width).coerceAtLeast(0f)
  private val maxY get() = (sourceHeight * factor.toDouble() - height).coerceAtLeast(0.0)
  private val pad get() = max(0f, (height - sourceHeight * factor) / 2f)
  private val thumb get() = (height * height.toDouble() / (height + maxY)).toFloat().coerceAtLeast(38 * density)
  private enum class Drag { Pending, Pan, Page, Thumb, Pinch }
  private var drag = Drag.Pending
  private var downX = 0f
  private var downY = 0f
  private var flingX = 0f
  private val slop = ViewConfiguration.get(context).scaledTouchSlop
  private val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
  private fun report(event: String) {
    if (debug) Log.d("BlsGallery",
      "event=$event index=$page y=${dy.roundToInt()} maxY=${maxY.roundToInt()} zoom=$zoom drag=$drag")
  }

  private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScale(detector: ScaleGestureDetector): Boolean {
      zoomAt(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
      return true
    }
  }).apply { isQuickScaleEnabled = false }

  private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
    override fun onDown(e: MotionEvent) = true
    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
      if (drag == Drag.Thumb) return false
      if (overview) return jump(e.y)
      return performClick()
    }
    override fun onDoubleTap(e: MotionEvent): Boolean {
      if (drag == Drag.Thumb) return false
      if (overview) return jump(e.y)
      val x = e.x
      val y = e.y
      zoomAnimation = ValueAnimator.ofFloat(zoom, if (zoom > 1f) 1f else 2.5f).apply {
        duration = 220
        addUpdateListener { zoomAt(it.animatedValue as Float, x, y) }
        start()
      }
      return true
    }
    override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
      if (drag == Drag.Pan && !overview && e2.pointerCount == 1) {
        pan(dx + distanceX, dy + distanceY)
      }
      return true
    }
    override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
      if (drag == Drag.Page) {
        flingX = velocityX
        return true
      }
      if (overview || drag != Drag.Pan) return false
      // OverScroller works in Int pixels. Keep its Y relative even on billion-row documents.
      flingOrigin = dy
      fling.fling(dx.toInt(), 0, -velocityX.toInt(), -velocityY.toInt(), 0, maxX.toInt(),
        (-dy).toInt(), (maxY - dy).toInt())
      postInvalidateOnAnimation()
      return true
    }
  }).apply { setIsLongpressEnabled(false) }

  init {
    contentDescription = item.name
    isClickable = true
    isFocusable = true
    scope.launch(Dispatchers.IO) {
      try {
        context.contentResolver.withPng(item.uri) { file, header ->
          GalleryPng(file, header).use { image ->
            val full = Rect(0, 0, header.width, header.height)
            // Don't make the first viewport wait for a scan to the last row.
            val initial = if (header.fitsBitmap) {
              image.decode(full, sampleFor(full, 720, 4096)) { ensureActive() }
            } else null
            withContext(Dispatchers.Main) {
              sourceWidth = header.width
              sourceHeight = header.height
              preview = initial
              request()
              report("ready")
              invalidate()
            }
            for (area in requests) {
              val bitmap = try {
                image.decode(area.rect, area.sample) {
                  ensureActive()
                  if (area !== lastRequest) throw Superseded()
                }
              } catch (_: Superseded) { continue }
              withContext(Dispatchers.Main) {
                if (area.whole) preview = bitmap else detail = area to bitmap
                invalidate()
              }
            }
          }
        }
      } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { withContext(Dispatchers.Main) { showFailure() } }
      catch (_: OutOfMemoryError) { withContext(Dispatchers.Main) { showFailure() } }
    }
  }

  private fun showFailure() {
    failed = true
    invalidate()
  }

  private fun request() {
    if (width == 0 || height == 0 || sourceWidth == 0) return
    if (overview && preview == null) {
      if (lastRequest?.whole != true) {
        val full = Rect(0, 0, sourceWidth, sourceHeight)
        val area = Region(full, sampleFor(full, 720, 4096), whole = true)
        lastRequest = area
        requests.trySend(area)
      }
      return
    }
    val k = factor
    var sample = 1
    while (sample * k <= .5f) sample *= 2
    val rect = Rect(
      max(0, floor(dx / k).toInt()), max(0, floor(dy / k).toInt()),
      min(sourceWidth, ceil((dx + width) / k).toInt()),
      min(sourceHeight, ceil((dy + height) / k).toInt())
    )
    if (rect.isEmpty) return
    val margin = rect.height() / 4
    val padded = Rect(max(0, rect.left - rect.width() / 10), max(0, rect.top - margin),
      min(sourceWidth, rect.right + rect.width() / 10), rect.bottom + min(sourceHeight - rect.bottom, margin))
    sample = sampleFor(padded, minimum = sample)
    if (lastRequest?.let { !it.whole && it.sample == sample && it.rect.contains(rect) } == true) return
    val area = Region(padded, sample)
    lastRequest = area
    requests.trySend(area)
  }

  private fun zoomAt(next: Float, x: Float, y: Float) {
    val old = zoom
    val previousPad = pad
    zoom = next.coerceIn(1f, 5f)
    pan((dx + x) * zoom / old - x, (dy + y - previousPad) * zoom / old - y + pad)
  }

  private fun pan(x: Float, y: Double) {
    dx = x.coerceIn(0f, maxX)
    dy = y.coerceIn(0.0, maxY)
    request()
    invalidate()
  }

  private fun jump(y: Float): Boolean {
    if (sourceHeight > 0) {
      val h = minOf(height.toFloat(), sourceHeight.toFloat() * width / sourceWidth)
      val position = ((y - (height - h) / 2f) / h).coerceIn(0f, 1f)
      zoom = 1f
      pan(0f, position.toDouble() * sourceHeight * factor - height / 2f)
    }
    report("jump")
    onReturn()
    return true
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    fling.forceFinished(true)
    pan(dx, dy)
  }

  override fun computeScroll() {
    if (fling.computeScrollOffset()) {
      pan(fling.currX.toFloat(), flingOrigin + fling.currY)
      if (fling.isFinished) report("settled") else postInvalidateOnAnimation()
    }
  }

  override fun performClick(): Boolean {
    super.performClick()
    onTap()
    return true
  }

  private fun lockDirection(x: Float, y: Float) {
    if (zoom > 1f || (abs(y) >= slop && abs(x) < 2f * abs(y))) drag = Drag.Pan
    else if (abs(x) >= 2 * slop) drag = Drag.Page
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    val action = event.actionMasked
    if (action == MotionEvent.ACTION_DOWN) {
      // Own the entire stream, including moves at a vertical boundary. The
      // pager is driven explicitly on release, never by unconsumed drift.
      parent?.requestDisallowInterceptTouchEvent(true)
      zoomAnimation?.cancel()
      fling.forceFinished(true)
      downX = event.x
      downY = event.y
      flingX = 0f
      drag = when {
        !overview && maxY > 0 && downX > width - 26 * density -> Drag.Thumb
        zoom > 1f || overview -> Drag.Pan
        else -> Drag.Pending
      }
    }
    val x = event.x - downX
    val y = event.y - downY
    if (event.pointerCount > 1) {
      zoomAnimation?.cancel()
      drag = Drag.Pinch
    } else if (drag == Drag.Pending && action == MotionEvent.ACTION_MOVE) {
      // Bias ambiguous diagonals toward reading. Wait for a clear sideways
      // commitment, but lock vertical as soon as the finger clears slop.
      for (i in 0 until event.historySize) {
        lockDirection(event.getHistoricalX(i) - downX, event.getHistoricalY(i) - downY)
        if (drag != Drag.Pending) break
      }
      if (drag == Drag.Pending) lockDirection(x, y)
    }
    if (!overview) scale.onTouchEvent(event)
    if (drag == Drag.Thumb) {
      if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_DOWN) {
        pan(dx, (event.y - thumb / 2f) * maxY / max(1f, height - thumb))
      }
    }
    gesture.onTouchEvent(event)
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      report(if (action == MotionEvent.ACTION_UP) "up" else "cancel")
      if (action == MotionEvent.ACTION_UP && drag == Drag.Page && zoom == 1f &&
        abs(x) > 1.5f * abs(y) &&
        (abs(x) >= width * .2f || (abs(x) >= 3 * slop && abs(flingX) >= 500 * density && flingX * x > 0))) {
        onPage(if (x < 0) 1 else -1)
      }
      parent?.requestDisallowInterceptTouchEvent(false)
    }
    return true
  }

  override fun onDraw(canvas: Canvas) {
    canvas.clipRect(0, 0, width, height)
    if (overview && preview != null) {
      val fit = min(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
      val x = (width - max(1f, sourceWidth * fit)) / 2
      val y = (height - sourceHeight * fit) / 2
      dest.set(x, y, width - x, height - y)
      paint.alpha = 255
      canvas.drawBitmap(checkNotNull(preview), null, dest, paint)
      return
    }
    val k = factor
    dest.set(-dx, (pad - dy).toFloat(), width * zoom - dx, (pad - dy + sourceHeight * k.toDouble()).toFloat())
    paint.alpha = 255
    preview?.let { canvas.drawBitmap(it, null, dest, paint) }
    detail?.let { (region, image) ->
      val r = region.rect
      dest.set(r.left * k - dx, (pad + r.top * k.toDouble() - dy).toFloat(),
        r.right * k - dx, (pad + r.bottom * k.toDouble() - dy).toFloat())
      canvas.drawBitmap(image, null, dest, paint)
    }
    if (maxY > 0f) {
      val y = (dy / maxY * (height - thumb)).toFloat()
      val x = width - density * 7
      paint.color = 0x77000000
      canvas.drawRoundRect(x - 2.5f * density, y, x + 2.5f * density, y + thumb, 3 * density, 3 * density, paint)
      paint.color = 0xe6ffffff.toInt()
      canvas.drawRoundRect(x - 1.5f * density, y + density, x + 1.5f * density, y + thumb - density, 2 * density, 2 * density, paint)
    }
    if (preview == null && (overview || detail == null || !dest.intersects(0f, 0f, width.toFloat(), height.toFloat()))) {
      paint.color = Color.WHITE
      paint.textSize = density * 15
      paint.textAlign = Paint.Align.CENTER
      canvas.drawText(if (failed) context.getString(R.string.gallery_image_error) else "…", width / 2f, height / 2f, paint)
    }
  }

  fun release() {
    zoomAnimation?.cancel()
    scope.cancel()
    requests.close()
    fling.forceFinished(true)
    detail = null
    preview = null
  }
}
