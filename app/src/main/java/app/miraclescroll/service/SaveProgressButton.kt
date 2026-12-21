package app.miraclescroll.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.SystemClock
import com.google.android.material.button.MaterialButton

/** The deadline survives replacement of the button and never depends on drawing a frame. */
internal class CaptureTimeout(
  private val handler: Handler,
  private val durationMs: Long,
  onTimeout: () -> Unit
) {
  private val expire = Runnable(onTimeout)
  private var deadline: Long? = null

  val running: Boolean get() = deadline != null
  val fraction: Float
    get() {
      val end = deadline ?: return 0f
      val elapsed = durationMs - (end - SystemClock.uptimeMillis())
      return (elapsed.toFloat() / durationMs).coerceIn(0f, 1f)
    }

  fun setInteracting(touching: Boolean) {
    stop()
    if (touching) return
    val end = SystemClock.uptimeMillis() + durationMs
    deadline = end
    handler.postAtTime(expire, end)
  }

  fun stop() {
    handler.removeCallbacks(expire)
    deadline = null
  }
}

internal class SaveProgressButton(context: Context, fillColor: Int) : MaterialButton(context) {
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
  var timeout: CaptureTimeout? = null
    set(value) {
      field = value
      invalidate()
    }
  val progressFraction: Float? get() = timeout?.fraction

  override fun onDraw(canvas: Canvas) {
    timeout?.let { timer ->
      val fraction = timer.fraction
      val w = width.toFloat()
      val h = height.toFloat()
      val edge = w * fraction
      val radius = cornerRadius.toFloat()
      val checkpoint = canvas.save()
      if (layoutDirection == LAYOUT_DIRECTION_RTL) canvas.clipRect(w - edge, 0f, w, h)
      else canvas.clipRect(0f, 0f, edge, h)
      canvas.drawRoundRect(0f, 0f, w, h, radius, radius, fill)
      canvas.restoreToCount(checkpoint)
      if (timer.running && fraction < 1f) postInvalidateOnAnimation()
    }
    super.onDraw(canvas)
  }
}
