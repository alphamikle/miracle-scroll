package app.miraclescroll.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.withSave
import app.miraclescroll.R
import kotlin.math.roundToInt

/** One reference layout keeps preview, thumbnail and native export line breaks identical. */
internal object CaptureWatermark {
  private const val WIDTH = 1080
  private const val PAD = 36
  private const val ICON = 84
  private const val GAP = 30
  private const val VERTICAL = 21
  private const val TEXT = WIDTH - 2 * PAD - ICON - GAP
  private const val MAX_LINES = 3
  private const val MIN_SIZE = 36
  private const val MAX_SIZE = 42

  class Band(val layout: StaticLayout, val logo: String?) {
    val referenceHeight = maxOf(ICON, layout.height) + 2 * VERTICAL
    fun height(width: Int) = (referenceHeight * (width.toFloat() / WIDTH)).roundToInt().coerceAtLeast(1)
  }

  class Plan(val width: Int, val top: Band?, val bottom: Band?) {
    val above = top?.height(width) ?: 0
    val below = bottom?.height(width) ?: 0
    val extra = above + below

    fun draw(context: Context, canvas: Canvas, bodyHeight: Int, first: Bitmap, last: Bitmap) {
      top?.let { drawBand(context, canvas, it, width, 0, edgeColor(first, 0)) }
      bottom?.let { drawBand(context, canvas, it, width, above + bodyHeight, edgeColor(last)) }
    }
  }

  fun plan(width: Int, profile: WatermarkProfile): Plan {
    val top = profile.topContent?.let(::band)
    val bottom = if (profile.linked && top != null && profile.showBottom) top else profile.bottomContent?.let(::band)
    return Plan(width, top, bottom)
  }

  private fun band(content: WatermarkContent): Band {
    // Bound shaping work for very long pasted input, retaining more than can fit.
    val text = content.text.trim().ifEmpty { DEFAULT_WATERMARK_TEXT }
    val input = if (text.length > 4096) text.take(4096).trimEnd { it.isHighSurrogate() } + "..." else text
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    fun measure(value: String): StaticLayout =
      StaticLayout.Builder.obtain(value, 0, value.length, paint, TEXT)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
        .setMaxLines(MAX_LINES + 1)
        .build()

    for (size in MAX_SIZE downTo MIN_SIZE) {
      paint.textSize = size.toFloat()
      val lines = measure(input)
      if (lines.lineCount <= MAX_LINES && lines.getLineEnd(lines.lineCount - 1) == input.length) {
        return Band(lines, content.logo)
      }
      if (size == MIN_SIZE) {
        // Truncate only at grapheme boundaries, including emoji and joining marks.
        val breaks = BreakIterator.getCharacterInstance().apply { setText(input) }
        var end = lines.getLineEnd(MAX_LINES - 1)
        while (end > 0) {
          val label = input.substring(0, end).trimEnd() + "..."
          val candidate = measure(label)
          if (candidate.lineCount <= MAX_LINES) return Band(candidate, content.logo)
          end = breaks.preceding(end)
        }
      }
    }
    return Band(measure("..."), content.logo)
  }

  fun edgeColor(bitmap: Bitmap, row: Int = bitmap.height - 1): Int {
    val pixels = IntArray(bitmap.width)
    bitmap.getPixels(pixels, 0, pixels.size, 0, row.coerceIn(0, bitmap.height - 1), pixels.size, 1)
    var red = 0L
    var green = 0L
    var blue = 0L
    for (pixel in pixels) {
      red += Color.red(pixel)
      green += Color.green(pixel)
      blue += Color.blue(pixel)
    }
    return Color.rgb((red / pixels.size).toInt(), (green / pixels.size).toInt(), (blue / pixels.size).toInt())
  }

  fun drawBand(context: Context, canvas: Canvas, band: Band, width: Int, y: Int, background: Int) {
    val h = band.height(width)
    canvas.withSave {
      translate(0f, y.toFloat())
      clipRect(0, 0, width, h)
      drawColor(background)
      val scale = width.toFloat() / WIDTH
      scale(scale, scale)
      val mid = h / (2 * scale)
      val icon = band.logo?.let(WatermarkStore::decodeLogo)
      if (icon == null) {
        val drawable = requireNotNull(context.getDrawable(R.mipmap.ic_launcher))
        val top = (mid - ICON / 2f).roundToInt()
        drawable.setBounds(PAD, top, PAD + ICON, top + ICON)
        drawable.draw(this)
      } else {
        val ratio = ICON.toFloat() / maxOf(icon.width, icon.height)
        val x = PAD + (ICON - icon.width * ratio) / 2
        val top = mid - icon.height * ratio / 2
        drawBitmap(icon, null, RectF(x, top, x + icon.width * ratio, top + icon.height * ratio),
          Paint(Paint.FILTER_BITMAP_FLAG))
      }
      translate((PAD + ICON + GAP).toFloat(), mid - band.layout.height / 2f)
      band.layout.paint.color = if (Color.luminance(background) > .179f) Color.BLACK else Color.WHITE
      band.layout.draw(this)
    }
  }
}
