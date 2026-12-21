package app.miraclescroll.editor

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import kotlin.math.roundToInt

/** Keeps a usable canvas beside or above the independently scrollable crop controls. */
class CropWorkspaceLayout(context: Context, attrs: AttributeSet?) : ViewGroup(context, attrs) {
  private var sideBySide = false

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val width = MeasureSpec.getSize(widthMeasureSpec)
    val height = MeasureSpec.getSize(heightMeasureSpec)
    val density = resources.displayMetrics.density
    sideBySide = width >= 560 * density && width > height
    val canvas = getChildAt(0)
    val controls = getChildAt(1)
    if (sideBySide) {
      val controlsWidth = minOf(width * 0.43f, 380 * density).roundToInt()
      controls.measure(exactly(controlsWidth), exactly(height))
      canvas.measure(exactly(width - controlsWidth), exactly(height))
    } else {
      // Allow the cutout actions and both size lines to fit on a tall phone. The panel
      // still wraps its content, with a minimum canvas reserved at every font scale.
      val minCanvas = if (resources.configuration.fontScale > 1f) height / 3 else (height * 0.42f).roundToInt()
      val maxToolsHeight = height - minCanvas
      controls.measure(exactly(width), MeasureSpec.makeMeasureSpec(maxToolsHeight, MeasureSpec.AT_MOST))
      canvas.measure(exactly(width), exactly(height - controls.measuredHeight))
    }
    setMeasuredDimension(width, height)
  }

  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    val canvas = getChildAt(0)
    val controls = getChildAt(1)
    if (sideBySide) {
      val canvasLeft = if (layoutDirection == LAYOUT_DIRECTION_RTL) controls.measuredWidth else 0
      val toolsLeft = if (canvasLeft == 0) canvas.measuredWidth else 0
      canvas.layout(canvasLeft, 0, canvasLeft + canvas.measuredWidth, height)
      controls.layout(toolsLeft, 0, toolsLeft + controls.measuredWidth, height)
    } else {
      canvas.layout(0, 0, width, canvas.measuredHeight)
      controls.layout(0, canvas.measuredHeight, width, height)
    }
  }

  private fun exactly(size: Int) = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
}
