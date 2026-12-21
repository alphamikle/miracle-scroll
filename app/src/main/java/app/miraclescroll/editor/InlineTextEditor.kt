package app.miraclescroll.editor

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.Layout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.autofill.AutofillValue
import android.view.inputmethod.EditorInfo
import android.view.textclassifier.TextClassifier
import android.widget.EditText
import app.miraclescroll.R
import app.miraclescroll.editor.text.TextRenderer
import app.miraclescroll.editor.text.TextTemplate
import app.miraclescroll.editor.text.patchLayout
import kotlin.math.roundToInt

/** The platform owns selection, handles and the input connection. TextToolLayer paints the ink. */
@SuppressLint("AppCompatCustomView")
internal class InlineTextEditor(context: Context, attrs: AttributeSet?) : EditText(context, attrs) {
  var template: TextTemplate? = null
    private set
  var onSelection: ((Int, Int) -> Unit)? = null
  var onRejected: ((Int) -> Unit)? = null
  var crop: LongScreenshotCropView? = null
  private var pinching = false
  // Android's editor can cache the first cursor drawable across multiple fields.
  private val caret = GradientDrawable().apply {
    setSize((resources.displayMetrics.density * 2).roundToInt().coerceAtLeast(2), 1)
    setTintList(null)
    setColor(Color.BLACK)
  }
  private var caretColor = Color.BLACK

  init {
    textCursorDrawable = caret
    pivotX = 0f
    pivotY = 0f
    minimumWidth = 0
    minimumHeight = 0
    gravity = Gravity.TOP or Gravity.START
    includeFontPadding = false
    setFallbackLineSpacing(false)
    if (Build.VERSION.SDK_INT >= 35) {
      // Match StaticLayout defaults even when the app targets Android 15+.
      setUseBoundsForWidth(false)
      setLocalePreferredLineHeightForMinimumUsed(false)
    }
    breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE
    hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
    textDirection = TEXT_DIRECTION_FIRST_STRONG_LTR
    setTextClassifier(TextClassifier.NO_OP)
    customSelectionActionModeCallback = LocalTextActions
    customInsertionActionModeCallback = LocalTextActions
    setTextColor(Color.TRANSPARENT)
    highlightColor = 0x665393FF
  }

  fun open(t: TextTemplate, value: String, start: Int, end: Int) {
    template = null
    filters = emptyArray()
    val single = t.maxLines == 1
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
      (if (single) 0 else InputType.TYPE_TEXT_FLAG_MULTI_LINE)
    imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
      EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
      (if (single) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NONE)
    // Single-line EditText normally lays out against an effectively infinite width.
    // A finite native width is essential for centered and end-aligned hit testing.
    setHorizontallyScrolling(false)
    maxLines = t.maxLines
    textAlignment = when (t.alignment) {
      Layout.Alignment.ALIGN_CENTER -> TEXT_ALIGNMENT_CENTER
      Layout.Alignment.ALIGN_OPPOSITE -> TEXT_ALIGNMENT_TEXT_END
      else -> TEXT_ALIGNMENT_TEXT_START
    }
    setLineSpacing(t.lineSpacing, 1f)
    paint.set(t.paint)
    paint.clearShadowLayer()
    paint.color = Color.TRANSPARENT
    layoutParams = layoutParams.apply { width = t.layoutWidth }
    minHeight = (t.bounds.height() - t.insetTop).coerceAtLeast(1)
    setText(value)
    filters = arrayOf(constraints)
    template = t
    visibility = VISIBLE
    requestFocus()
    setSelection(start.coerceIn(0, value.length), end.coerceIn(0, value.length))
  }

  fun close() {
    template = null
    filters = emptyArray()
    clearFocus()
    visibility = GONE
    setText("")
  }

  // Measure in original pixels even when the keyboard leaves a viewport smaller than the label.
  // Scrolling belongs to the crop view and must move the caret and background together.
  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
  }

  override fun onSelectionChanged(selStart: Int, selEnd: Int) {
    super.onSelectionChanged(selStart, selEnd)
    if (template != null && selStart >= 0 && selEnd >= 0) onSelection?.invoke(selStart, selEnd)
  }

  fun revealSelection() {
    val t = template ?: return
    val lines = layout ?: return
    val offset = selectionEnd.coerceIn(0, lines.text.length)
    val line = lines.getLineForOffset(offset)
    val x = t.bounds.left + t.insetLeft + lines.getPrimaryHorizontal(offset).roundToInt()
    val y = t.bounds.top + t.insetTop
    val bounds = Rect(x, y + lines.getLineTop(line), x + 1, y + lines.getLineBottom(line))
    val background = t.background.getPixel(
      (x - t.bounds.left).coerceIn(0, t.background.width - 1),
      (bounds.centerY() - t.bounds.top).coerceIn(0, t.background.height - 1)
    )
    // The white and black contrast ratios cross at luminance sqrt(1.05 * .05) - .05.
    val color = if (Color.luminance(background) < .17913f) Color.WHITE else Color.BLACK
    if (color != caretColor) {
      caretColor = color
      caret.setTintList(null)
      caret.clearColorFilter()
      caret.setColor(color)
      invalidate()
    }
    crop?.revealText(t.bounds, bounds)
  }

  override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
    super.onInitializeAccessibilityNodeInfo(info)
    info.hintText = context.getString(R.string.text_tool_editing)
    template?.let { info.maxTextLength = it.region.maxLength }
  }

  override fun getAutofillType(): Int = AUTOFILL_TYPE_NONE
  override fun getAutofillValue(): AutofillValue? = null

  override fun onTextContextMenuItem(id: Int): Boolean {
    if (id == android.R.id.shareText) return false
    // Rich clipboard styling must never change geometry or paint over the rendered patch.
    return super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)
  }

  private val constraints = InputFilter { source, start, end, dest, from, to ->
    val t = template ?: return@InputFilter null
    val added = end - start
    val resultingLength = dest.length.toLong() - (to - from) + added
    val limit = t.region.maxLength
    val error = try {
      if (limit >= 0 && resultingLength > limit) R.string.text_tool_limit else {
        val proposed = buildString {
          append(dest, 0, from)
          append(source, start, end)
          append(dest, to, dest.length)
        }
        when {
          proposed == t.region.text -> return@InputFilter null
          t.maxLines == 1 && ('\n' in proposed || '\r' in proposed) -> R.string.text_tool_one_line
          t.acceptsInput(proposed) -> return@InputFilter null
          else -> R.string.text_tool_overflow
        }
      }
    } catch (_: RuntimeException) {
      R.string.text_tool_save_failed
    } catch (_: OutOfMemoryError) {
      R.string.text_tool_save_failed
    }
    onRejected?.invoke(error)
    // Reject the whole replacement. Returning "" for a failed paste would delete the selection.
    if (dest === editableText) dest.subSequence(from, to) else editableText.toString()
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    val canvas = crop ?: return super.onTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      pinching = false
      // The fitted layout can extend beyond the patch when its origin is negative.
      // Let the canvas handle taps outside the highlighted area.
      val t = template ?: return false
      val x = event.x + t.insetLeft
      val y = event.y + t.insetTop
      if (x < 0 || x >= t.bounds.width() || y < 0 || y >= t.bounds.height()) return false
    }
    val beginPinch = event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && !pinching
    if (beginPinch) {
      val cancel = MotionEvent.obtain(event)
      cancel.action = MotionEvent.ACTION_CANCEL
      super.onTouchEvent(cancel)
      cancel.recycle()
      pinching = true
    }
    if (!pinching) return super.onTouchEvent(event)
    // A pinch may start with its first finger on the field. Transfer the stream to the
    // same detector as the rest of the image, in coordinates relative to the shared parent.
    val copy = MotionEvent.obtain(event)
    copy.transform(matrix)
    if (beginPinch) {
      val down = MotionEvent.obtain(copy.downTime, copy.eventTime, MotionEvent.ACTION_DOWN,
        copy.x, copy.y, copy.metaState)
      canvas.onTouchEvent(down)
      down.recycle()
    }
    canvas.onTouchEvent(copy)
    copy.recycle()
    return true
  }
}

private fun TextTemplate.acceptsInput(value: String): Boolean {
  if (!largePatch) return TextRenderer.fits(this, value)
  // Reject extra lines and oversized glyphs immediately. The pixel-level edge probe runs
  // alongside the large preview and is checked again by the document before commit.
  val lines = patchLayout(value, TextPaint(paint), layoutWidth, alignment, lineSpacing)
  return lines.lineCount <= maxLines && lines.getLineEnd(lines.lineCount - 1) == value.length &&
    (0 until lines.lineCount).all { lines.getLineMax(it) <= layoutWidth + .01f }
}

/** Resolve the first tap before EditText has a layout. Android handles glyph clusters and bidi. */
internal fun TextTemplate.offsetAt(value: String, x: Double, y: Double): Int {
  val lines = patchLayout(value, TextPaint(paint), layoutWidth, alignment, lineSpacing)
  val line = lines.getLineForVertical((y - bounds.top - insetTop).toInt())
  return lines.getOffsetForHorizontal(line, (x - bounds.left - insetLeft).toFloat())
}

private object LocalTextActions : ActionMode.Callback {
  override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = true
  override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
    var changed = false
    for (i in menu.size() - 1 downTo 0) {
      val item = menu.getItem(i)
      if (item.itemId == android.R.id.shareText || item.intent?.action == Intent.ACTION_PROCESS_TEXT) {
        menu.removeItem(item.itemId)
        changed = true
      }
    }
    return changed
  }
  override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
  override fun onDestroyActionMode(mode: ActionMode) = Unit
}
