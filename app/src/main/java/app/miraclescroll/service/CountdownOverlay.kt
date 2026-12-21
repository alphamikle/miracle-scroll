package app.miraclescroll.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.graphics.ColorUtils
import app.miraclescroll.R
import app.miraclescroll.util.captureLanguage
import kotlin.math.ceil
import kotlin.math.roundToInt

class CountdownOverlay(private val context: Context) {
  private val window = context.getSystemService(WindowManager::class.java)
  private val handler = Handler(Looper.getMainLooper())
  private var badge: CountdownView? = null
  private var tick: Runnable? = null
  private var completion: Runnable? = null

  fun show(durationSeconds: Int = 2, onComplete: () -> Unit) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      handler.post { show(durationSeconds, onComplete) }
      return
    }
    hide()
    if (durationSeconds <= 0) {
      completeAfterRemoval(onComplete)
      return
    }
    val indicator = CountdownView(context.captureLanguage())
    val density = context.resources.displayMetrics.density
    val size = (62 * density).roundToInt()
    val params = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
      PixelFormat.TRANSLUCENT).apply {
      gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
      val insets = window.maximumWindowMetrics.windowInsets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
      y = insets.top + (12 * density).roundToInt()
    }
    window.addView(indicator, params)
    badge = indicator
    val durationMs = durationSeconds * 1000L
    val deadline = SystemClock.uptimeMillis() + durationMs
    val update = object : Runnable {
      override fun run() {
        if (badge !== indicator) return
        val remaining = deadline - SystemClock.uptimeMillis()
        if (remaining <= 0) {
          hide()
          completeAfterRemoval(onComplete)
        } else {
          indicator.update(ceil(remaining / 1000.0).toInt(), remaining.toFloat() / durationMs)
          handler.postDelayed(this, 32)
        }
      }
    }
    tick = update
    update.run()
  }

  private fun completeAfterRemoval(action: () -> Unit) {
    completion = Runnable { completion = null; action() }.also { handler.postDelayed(it, 200) }
  }

  fun hide() {
    tick?.let(handler::removeCallbacks)
    completion?.let(handler::removeCallbacks)
    tick = null
    completion = null
    val view = badge
    badge = null
    if (view?.parent != null) window.removeViewImmediate(view)
  }

  private class CountdownView(context: Context) : View(context) {
    private val fill = context.getColor(R.color.palette_ink)
    private val content = context.getColor(R.color.palette_on_ink)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arc = RectF()
    private var label = ""
    private var fraction = 1f
    private var lastChange = 0L
    private var glass: Shader? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
      glass = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
        ColorUtils.blendARGB(fill, Color.WHITE, .31f), fill, Shader.TileMode.CLAMP)
    }

    fun update(seconds: Int, progress: Float) {
      val next = seconds.toString()
      if (next != label) {
        label = next
        lastChange = SystemClock.uptimeMillis()
        contentDescription = resources.getQuantityString(R.plurals.capture_countdown_seconds, seconds, seconds)
      }
      fraction = progress
      invalidate()
    }

    override fun onDraw(canvas: Canvas) {
      val center = width / 2f
      val radius = minOf(width, height) / 2f
      paint.style = Paint.Style.FILL
      paint.shader = glass
      canvas.drawCircle(center, height / 2f, radius - 1f, paint)
      paint.shader = null
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = radius * .032f
      paint.color = ColorUtils.setAlphaComponent(Color.WHITE, 175)
      canvas.drawCircle(center, height / 2f, radius - paint.strokeWidth, paint)
      val inset = radius * 0.14f
      arc.set(inset, inset, width - inset, height - inset)
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = radius * 0.085f
      paint.strokeCap = Paint.Cap.ROUND
      paint.color = ColorUtils.setAlphaComponent(content, 72)
      canvas.drawOval(arc, paint)
      paint.color = content
      canvas.drawArc(arc, -90f, 360f * fraction, false, paint)
      paint.style = Paint.Style.FILL
      paint.textAlign = Paint.Align.CENTER
      paint.typeface = Typeface.DEFAULT_BOLD
      val tick = if (ValueAnimator.areAnimatorsEnabled()) {
        (1f - (SystemClock.uptimeMillis() - lastChange) / 240f).coerceIn(0f, 1f)
      } else 0f
      paint.textSize = radius * (.86f + .18f * tick * tick)
      canvas.drawText(label, center, (height - paint.ascent() - paint.descent()) / 2f, paint)
    }
  }
}
