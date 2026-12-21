package app.miraclescroll.service

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils
import androidx.core.animation.doOnEnd
import app.miraclescroll.R
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt

/** A floating window lets Android blur only the content under the rounded capture panel. */
internal class CaptureTray(
  context: Context,
  private val surface: OverlaySurface,
  private val placement: TrayPlacement,
  private val moving: (Boolean) -> Unit
) :
  Dialog(context, R.style.CaptureTrayTheme) {
  private val manager = context.getSystemService(WindowManager::class.java)
  private val panel = requireNotNull(window)
  private var capturing = false
  private var dragging = false
  private var canDrag = false
  private var downY = 0f
  private var offset = 0
  private var travel = 0
  private var snap: ValueAnimator? = null
  private val slop = ViewConfiguration.get(context).scaledTouchSlop
  private val margin = context.overlayDp(8)
  private val blurChanged = Consumer<Boolean> { refreshGlass(it) }

  // Yield focus to the captured application during the gesture without
  // detaching the tray. The accessibility guard owns input while we work.
  fun setCapturing(capturing: Boolean) {
    if (this.capturing == capturing) return
    this.capturing = capturing
    // Keep the disabled surface touchable. A pass-through application overlay
    // can be dimmed by the compositor and can block the injected gesture.
    val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    if (capturing) panel.addFlags(flags) else panel.clearFlags(flags)
    refreshGlass(Build.VERSION.SDK_INT >= 31 && manager.isCrossWindowBlurEnabled)
  }

  init {
    requestWindowFeature(Window.FEATURE_NO_TITLE)
    setCancelable(false)
    panel.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
    panel.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    panel.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
    panel.attributes = panel.attributes.apply {
      gravity = Gravity.BOTTOM
      setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
      setFitInsetsIgnoringVisibility(true)
      // The tray and its input shield must move in lockstep. Only our own
      // drag animation should interpolate the window position.
      if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
      windowAnimations = 0
    }
    setContentView(surface)
    panel.decorView.setPadding(0, 0, 0, 0)
  }

  fun updatePanel() {
    if (dragging) finishDrag(cancelled = true)
    snap?.end()
    val metrics = manager.currentWindowMetrics
    val safe = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    val width = metrics.bounds.width() - safe.left - safe.right
    panel.attributes = panel.attributes.apply {
      val max = if (placement.movable) 312 else 352
      this.width = (width - context.overlayDp(20)).coerceIn(1, context.overlayDp(max))
      height = WindowManager.LayoutParams.WRAP_CONTENT
      gravity = if (placement.top) Gravity.TOP else Gravity.BOTTOM
      y = margin
      title = surface.accessibilityPaneTitle
    }
    refreshGlass(Build.VERSION.SDK_INT >= 31 && manager.isCrossWindowBlurEnabled)
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    if (snap != null) {
      // A long press can start docking before the finger is lifted. Its
      // release must still reach the surface to resume the idle timer.
      if (surface.touching && (event.actionMasked == MotionEvent.ACTION_UP ||
          event.actionMasked == MotionEvent.ACTION_CANCEL)) super.dispatchTouchEvent(event)
      return true
    }
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downY = event.rawY
        // Let an overflowing panel scroll normally below the grip.
        canDrag = placement.movable && !capturing &&
          (event.y < context.overlayDp(24) ||
            (!surface.canScrollVertically(-1) && !surface.canScrollVertically(1)))
      }
      MotionEvent.ACTION_MOVE -> {
        val dy = event.rawY - downY
        if (canDrag && !dragging && abs(dy) > slop) {
          val cancel = MotionEvent.obtain(event)
          cancel.action = MotionEvent.ACTION_CANCEL
          super.dispatchTouchEvent(cancel)
          cancel.recycle()
          startDrag()
        }
        if (dragging) {
          position((if (placement.top) 0 else travel) + dy.roundToInt())
          return true
        }
      }
      MotionEvent.ACTION_POINTER_DOWN -> if (!dragging) canDrag = false
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
        finishDrag(event.actionMasked == MotionEvent.ACTION_CANCEL)
        return true
      }
    }
    return super.dispatchTouchEvent(event)
  }

  private fun startDrag() {
    val metrics = manager.currentWindowMetrics
    val safe = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    travel = (metrics.bounds.height() - safe.top - safe.bottom - panel.decorView.height - 2 * margin).coerceAtLeast(0)
    dragging = true
    surface.onInteraction?.invoke(true)
    moving(true)
  }

  private fun position(value: Int) {
    offset = value.coerceIn(0, travel)
    panel.attributes = panel.attributes.apply {
      gravity = Gravity.TOP
      y = margin + offset
    }
  }

  fun switchEdge() {
    if (capturing || dragging || snap != null) return
    startDrag()
    offset = if (placement.top) 0 else travel
    dock(!placement.top)
  }

  private fun finishDrag(cancelled: Boolean) {
    val distance = if (placement.top) offset else travel - offset
    val change = !cancelled && distance > minOf(context.overlayDp(56), travel / 2)
    dock(if (change) !placement.top else placement.top)
  }

  private fun dock(top: Boolean) {
    dragging = false
    canDrag = false
    val end = if (top) 0 else travel
    fun settled() {
      snap = null
      placement.top = top
      panel.attributes = panel.attributes.apply {
        gravity = if (top) Gravity.TOP else Gravity.BOTTOM
        y = margin
      }
      surface.onInteraction?.invoke(surface.touching)
      moving(false)
    }
    if (offset == end || !ValueAnimator.areAnimatorsEnabled()) return settled()
    snap = ValueAnimator.ofInt(offset, end).apply {
      duration = 220
      interpolator = DecelerateInterpolator(1.6f)
      addUpdateListener { position(it.animatedValue as Int) }
      doOnEnd { settled() }
    }
    snap?.start()
  }

  private fun refreshGlass(blur: Boolean) {
    val base = context.getColor(R.color.palette_surface)
    val dark = ColorUtils.calculateLuminance(base) < 0.4
    // Some compositors suspend blur when focus moves back to the client.
    val alpha = if (!blur) 249 else if (capturing) 239 else 201
    val highlight = ColorUtils.blendARGB(base, if (dark) Color.WHITE else context.getColor(R.color.palette_tint), .09f)
    val lower = ColorUtils.blendARGB(base, context.getColor(R.color.palette_tint), .19f)
    val glass = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
      ColorUtils.setAlphaComponent(highlight, minOf(255, alpha + 13)),
      ColorUtils.setAlphaComponent(base, alpha),
      ColorUtils.setAlphaComponent(lower, minOf(255, alpha + 6))
    )).apply {
      cornerRadius = context.overlayDp(31).toFloat()
      setStroke(maxOf(1, context.overlayDp(1)), ColorUtils.setAlphaComponent(Color.WHITE, if (dark) 67 else 223))
    }
    panel.setBackgroundDrawable(glass)
    panel.decorView.clipToOutline = true
    panel.setElevation(context.overlayDp(14).toFloat())
    if (Build.VERSION.SDK_INT >= 31) panel.setBackgroundBlurRadius(if (blur) context.overlayDp(28) else 0)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (Build.VERSION.SDK_INT >= 31) manager.addCrossWindowBlurEnabledListener(blurChanged)
  }

  override fun onDetachedFromWindow() {
    snap?.removeAllListeners()
    snap?.cancel()
    snap = null
    if (Build.VERSION.SDK_INT >= 31) manager.removeCrossWindowBlurEnabledListener(blurChanged)
    super.onDetachedFromWindow()
  }

  fun appear() {
    val decor = panel.decorView
    if (!ValueAnimator.areAnimatorsEnabled()) return
    decor.alpha = 0f
    decor.scaleX = .97f
    decor.scaleY = .96f
    decor.translationY = context.overlayDp(if (placement.top) -12 else 12).toFloat()
    decor.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
      .setDuration(210).setInterpolator(DecelerateInterpolator(1.6f)).start()
  }

  fun disappear(onEnd: () -> Unit) {
    if (!isShowing || !ValueAnimator.areAnimatorsEnabled()) return onEnd()
    panel.decorView.animate().alpha(0f).translationY(context.overlayDp(if (placement.top) -10 else 10).toFloat())
      .scaleX(.97f).scaleY(.95f).setDuration(120).withEndAction(onEnd).start()
  }
}

internal class TrayPlacement {
  var top = false
  var movable = false
}
