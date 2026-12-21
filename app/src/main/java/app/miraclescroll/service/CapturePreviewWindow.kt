package app.miraclescroll.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import app.miraclescroll.R
import kotlin.math.roundToInt

/** A separate touch target so the empty space above the toolbar never intercepts swipes. */
internal class CapturePreviewWindow(private val context: Context, val interaction: (Boolean) -> Unit) {
  private val manager = context.getSystemService(WindowManager::class.java)
  val bounds = Rect()
  private val host = object : FrameLayout(context) {
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> interaction(true)
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> interaction(false)
      }
      super.dispatchTouchEvent(event)
      // Keep receiving UP/CANCEL even when a single frame has no join to open.
      return true
    }
  }
  private var preview: View? = null
  private var aspect = 1f

  fun bind(view: View?, bitmap: Bitmap?) {
    if (view == null || bitmap == null) {
      hide()
      return
    }
    preview = view
    aspect = bitmap.width.toFloat() / bitmap.height
    host.removeAllViews()
    host.addView(view, FrameLayout.LayoutParams(-1, -1))
  }

  fun position(panel: Rect, dockedTop: Boolean) {
    val tile = preview ?: return
    val metrics = manager.currentWindowMetrics
    val safe = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    val screen = metrics.bounds
    val gap = context.overlayDp(8)
    val bottom = if (dockedTop) screen.height() - safe.bottom - gap else panel.top - gap
    val ceiling = maxOf((screen.height() + 1) / 2, if (dockedTop) panel.bottom + gap else 0)
    val available = bottom - ceiling
    if (available < context.overlayDp(32)) {
      detach()
      return
    }
    val border = context.overlayDp(2)
    val w = minOf(context.overlayDp(60), screen.width() / 5)
    val height = minOf(available, (w / aspect).roundToInt() + 2 * border)
    val width = ((height - 2 * border) * aspect).roundToInt().coerceIn(1, w)
    val hitWidth = maxOf(context.overlayDp(48), width + 2 * border)
    val hitHeight = maxOf(context.overlayDp(48), height).coerceAtMost(available)
    val x = panel.left.coerceIn(safe.left, maxOf(safe.left, screen.width() - safe.right - hitWidth))
    val target = Rect(x, bottom - hitHeight, x + hitWidth, bottom)
    val image = (tile as FrameLayout).getChildAt(0) as ImageView
    val radius = minOf(context.overlayDp(12), width / 3).toFloat()
    image.apply {
      layoutParams = FrameLayout.LayoutParams(width, height - 2 * border, Gravity.CENTER)
      background = GradientDrawable().apply { setColor(context.getColor(R.color.palette_surface)); cornerRadius = radius }
      clipToOutline = true
    }
    tile.background = null
    tile.clipToOutline = false
    host.background = null
    val frame = GradientDrawable().apply {
      setColor(context.getColor(R.color.palette_surface))
      cornerRadius = radius + border
    }
    val dx = (hitWidth - width - 2 * border) / 2
    val dy = (hitHeight - height) / 2
    tile.background = android.graphics.drawable.InsetDrawable(frame, dx, dy, dx, dy)
    tile.elevation = context.overlayDp(4).toFloat()
    if (bounds == target && host.parent != null) return
    val params = WindowManager.LayoutParams(hitWidth, hitHeight,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
      gravity = Gravity.TOP or Gravity.LEFT
      setFitInsetsTypes(0)
      this.x = target.left
      y = target.top
      title = "Screenshot preview"
      if (android.os.Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
    }
    if (host.parent == null) manager.addView(host, params) else manager.updateViewLayout(host, params)
    bounds.set(target)
  }

  private fun detach() {
    bounds.setEmpty()
    if (host.parent != null) manager.removeViewImmediate(host)
  }

  fun hide() {
    detach()
    host.removeAllViews()
    preview = null
  }
}
