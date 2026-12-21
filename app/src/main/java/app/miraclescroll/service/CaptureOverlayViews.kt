package app.miraclescroll.service

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.children
import kotlin.math.roundToInt

internal fun Context.overlayDp(value: Int): Int =
  (value * resources.displayMetrics.density).roundToInt()

/** Only DOWN must miss the tray. The document owns the rest of the stroke. */
internal fun SwipePlan.avoidTray(panel: Rect?, viewport: Rect, density: Float): SwipePlan? {
  if (panel == null || panel.isEmpty || x !in panel.left - 2f..panel.right + 2f ||
      startY !in panel.top - 2f..panel.bottom + 2f) return this
  val below = panel.bottom + 3f
  if (below < viewport.bottom - 8 * density) {
    return copy(startY = below, endY = endY + below - startY)
  }
  val above = panel.top - 3f
  return if (above - endY >= 12 * density + backPx) copy(startY = above) else null
}

/** The bitmap is a native-resolution witness with the latest join at its center. */
internal class JoinSampleView(context: Context) : View(context) {
  var sample: Bitmap? = null
    set(value) {
      field = value
      invalidate()
    }
  var focusXInSample: Int? = null
    set(value) {
      field = value
      invalidate()
    }

  private val source = Rect()
  private val destination = Rect()
  private val paint = Paint().apply { isFilterBitmap = false }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val bitmap = sample ?: return
    val w = minOf(width, bitmap.width)
    val h = minOf(height, bitmap.height)
    val x = focusXInSample?.let { (it - w / 2).coerceIn(0, bitmap.width - w) } ?: ((bitmap.width - w) / 2)
    val y = (bitmap.height - h) / 2
    source.set(x, y, x + w, y + h)
    destination.set(source)
    destination.offsetTo((width - w) / 2, (height - h) / 2)
    // Equal integer rectangles also bypass Canvas's implicit bitmap-density scaling.
    canvas.drawBitmap(bitmap, source, destination, paint)
  }
}

/** Pack as many accessible targets as fit per row, in reading order. */
internal class OverlayActionRows(context: Context) : ViewGroup(context) {
  private val gap = context.overlayDp(2)
  private val positions = mutableMapOf<View, Rect>()

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val views = children.filter { it.visibility != GONE }.toList()
    val unconstrained = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
    val preferred = views.map {
      it.measure(unconstrained, unconstrained)
      it.measuredWidth
    }
    val desired = preferred.sum() + gap * (views.size - 1).coerceAtLeast(0)
    val width = resolveSize(desired, widthMeasureSpec)
    positions.clear()
    var top = 0
    var first = 0
    while (first < views.size) {
      var count = 1
      var remaining = width - preferred[first]
      while (first + count < views.size && remaining >= preferred[first + count] + gap) {
        remaining -= preferred[first + count] + gap
        count++
      }
      val end = first + count
      val extra = (width - preferred.subList(first, end).sum() - gap * (count - 1)).coerceAtLeast(0)
      var start = 0
      var rowHeight = 0
      for (index in first until end) {
        val child = views[index]
        val cellWidth = if (index == end - 1) width - start else preferred[index] + extra / count
        child.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY), unconstrained)
        positions[child] = Rect(start, top, start + cellWidth, top + child.measuredHeight)
        rowHeight = maxOf(rowHeight, child.measuredHeight)
        start += cellWidth + gap
      }
      for (index in first until end) {
        val cell = positions.getValue(views[index])
        cell.offset(0, (rowHeight - cell.height()) / 2)
      }
      top += rowHeight
      if (end < views.size) top += gap
      first = end
    }
    setMeasuredDimension(width, resolveSize(top, heightMeasureSpec))
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    positions.forEach { (child, cell) ->
      val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - cell.right else cell.left
      child.layout(x, cell.top, x + cell.width(), cell.bottom)
    }
  }
}

/** Scroll only when the intrinsic panel height exceeds the safe window, e.g. in landscape. */
internal class OverlaySurface(context: Context) : ScrollView(context) {
  var gripColor: Int = 0
  private val grip = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    strokeWidth = context.overlayDp(3).toFloat()
    strokeCap = Paint.Cap.ROUND
  }

  override fun dispatchDraw(canvas: Canvas) {
    super.dispatchDraw(canvas)
    if (gripColor == 0 || scrollY > 0) return
    val x = width / 2f
    val y = paddingTop / 2f
    val half = context.overlayDp(15)
    grip.color = gripColor
    canvas.drawLine(x - half, y, x + half, y, grip)
  }
  var refreshContent: (() -> Unit)? = null
  var onInteraction: ((Boolean) -> Unit)? = null
  private var directTouch = false
  private var previewTouch = false
  val touching get() = directTouch || previewTouch

  fun previewInteraction(held: Boolean) {
    previewTouch = held
    onInteraction?.invoke(touching)
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> directTouch = true
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> directTouch = false
      else -> return super.dispatchTouchEvent(event)
    }
    onInteraction?.invoke(touching)
    return super.dispatchTouchEvent(event)
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    post { if (isAttachedToWindow) refreshContent?.invoke() }
  }

  var onBack: (() -> Unit)? = null
    set(value) {
      field = value
      if (Build.VERSION.SDK_INT >= 33 && isAttachedToWindow) updateBackCallback()
    }

  private var registeredBack: OnBackInvokedCallback? = null

  @androidx.annotation.RequiresApi(33)
  private fun updateBackCallback() {
    val dispatcher = findOnBackInvokedDispatcher() ?: return
    registeredBack?.let(dispatcher::unregisterOnBackInvokedCallback)
    registeredBack = onBack?.let { action ->
      OnBackInvokedCallback { action() }.also {
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
      }
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (Build.VERSION.SDK_INT >= 33) updateBackCallback()
  }

  override fun onDetachedFromWindow() {
    onBack = null
    super.onDetachedFromWindow()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.action == KeyEvent.ACTION_DOWN) onInteraction?.invoke(touching)
    val back = onBack
    if (back != null && (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE)) {
      if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) back()
      return true
    }
    return super.dispatchKeyEvent(event)
  }
}
