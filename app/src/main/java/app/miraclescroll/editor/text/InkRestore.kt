package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Canvas
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

internal class InkRestore(private val sample: InkSample, private val plan: FontLayout) {
  private val rect = plan.rect
  private val width = rect.width()
  private val height = rect.height()
  private val em = plan.layout.paint.textSize.roundToInt()
  val pixels = IntArray(width * height)
  lateinit var background: RestoredInk
    private set
  val textured get() = this::background.isInitialized && background.textured

  fun restore(context: CoroutineContext): Bitmap {
    val patch = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(patch)
    canvas.translate(plan.x.toFloat(), plan.y.toFloat())
    plan.layout.draw(canvas)
    patch.getPixels(pixels, 0, width, 0, 0, width, height)
    background = InkRestoration.restoreChecked(sample.measurement, rect.inkRect(), pixels, em, plan.score) {
      context.ensureActive()
    }
    patch.setPixels(pixels, 0, width, 0, 0, width, height)
    return patch
  }
}
