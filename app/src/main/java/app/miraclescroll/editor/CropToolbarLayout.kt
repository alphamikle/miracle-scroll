package app.miraclescroll.editor

import android.content.Context
import android.icu.text.BreakIterator
import android.text.Layout
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.miraclescroll.R

/** Moves the export action below the title when the inline text breaks inside a word. */
class CropToolbarLayout(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
  private val close by lazy { findViewById<View>(R.id.btnCloseEditor) }
  private val title by lazy { findViewById<TextView>(R.id.cropDimensions) }
  private val action by lazy { findViewById<View>(R.id.btnExportEditor) }
  private var stacked = false

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    stacked = titleSplitsWord()
    if (!stacked) return

    val innerWidth = measuredWidth - paddingLeft - paddingRight
    val verticalPadding = paddingTop + paddingBottom
    val titleWidth = (innerWidth - close.measuredWidth).coerceAtLeast(0)
    title.measure(
      MeasureSpec.makeMeasureSpec(titleWidth, MeasureSpec.EXACTLY),
      getChildMeasureSpec(heightMeasureSpec, verticalPadding, title.layoutParams.height)
    )
    measureChild(action, widthMeasureSpec, heightMeasureSpec)
    val rowsHeight = maxOf(close.measuredHeight, title.measuredHeight) + action.measuredHeight
    val desiredHeight = maxOf(suggestedMinimumHeight, rowsHeight + verticalPadding)
    setMeasuredDimension(measuredWidthAndState, resolveSize(desiredHeight, heightMeasureSpec))
  }

  private fun titleSplitsWord(): Boolean {
    // A cached TextView layout can still describe the wider, stacked placement from the last pass.
    val available = title.measuredWidth - title.compoundPaddingLeft - title.compoundPaddingRight
    val text = title.text
    if (Layout.getDesiredWidth(text, title.paint) <= available) return false
    val words = BreakIterator.getWordInstance(title.textLocale)
    words.setText(text.toString())
    var start = words.first()
    var end = words.next()
    while (end != BreakIterator.DONE) {
      if (Layout.getDesiredWidth(text, start, end, title.paint) > available) return true
      start = end
      end = words.next()
    }
    return false
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    if (!stacked) {
      super.onLayout(changed, left, top, right, bottom)
      return
    }
    val firstHeight = maxOf(close.measuredHeight, title.measuredHeight)
    val freeHeight = height - paddingTop - paddingBottom - firstHeight - action.measuredHeight
    val firstTop = paddingTop + freeHeight.coerceAtLeast(0) / 2
    place(close, 0, firstTop + (firstHeight - close.measuredHeight) / 2)
    place(title, close.measuredWidth, firstTop + (firstHeight - title.measuredHeight) / 2)
    place(action, width - paddingLeft - paddingRight - action.measuredWidth, firstTop + firstHeight)
  }

  private fun place(child: View, start: Int, y: Int) {
    val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - paddingRight - start - child.measuredWidth
      else paddingLeft + start
    child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
  }
}
