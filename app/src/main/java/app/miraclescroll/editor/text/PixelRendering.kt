package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.text.TextPaint

/** Hardware and software canvases use different coverage and rounding at glyph edges.
 * Decide once per field by reconstructing the OLD string in both, including the background.
 */
internal fun selectRasterizer(template: TextTemplate, source: Bitmap, area: Rect): TextTemplate {
  val patch = template.bounds
  if (!area.contains(patch) || patch.width().toLong() * patch.height() > 1_500_000 ||
    source.colorSpace?.isSrgb == false || template.hardwareText) return template
  val text = template.region.text
  val software = TextRenderer.render(template, text)
  val score = try {
    patchError(source, patch.left - area.left, patch.top - area.top, software)
  } finally {
    software.recycle()
  }
  if (score == 0L) return template
  val candidate = template.copy(hardwareText = true)
  val hardware = renderedOnDevice(candidate, text) ?: return template
  val deviceScore = try {
    patchError(source, patch.left - area.left, patch.top - area.top, hardware)
  } finally {
    hardware.recycle()
  }
  val best = if (deviceScore < score) candidate else template
  if (deviceScore == 0L) return best
  val paper = gradientPaper(best, source, area) ?: return best
  val alternative = best.copy(background = paper)
  val trial = TextRenderer.render(alternative, text)
  val error = try {
    patchError(source, patch.left - area.left, patch.top - area.top, trial)
  } finally {
    trial.recycle()
  }
  if (error < minOf(score, deviceScore)) return alternative
  paper.recycle()
  return best
}

private fun patchError(source: Bitmap, left: Int, top: Int, patch: Bitmap): Long {
  val a = IntArray(patch.width)
  val b = IntArray(patch.width)
  var error = 0L
  for (row in 0 until patch.height) {
    source.getPixels(a, 0, a.size, left, top + row, a.size, 1)
    patch.getPixels(b, 0, b.size, 0, row, b.size, 1)
    for (i in a.indices) if (a[i] != b[i]) error += inkDistance(a[i], b[i])
  }
  return error
}

/** One patch, one submitted frame, one consumer. A device without a working offscreen
 * hardware surface can still export through the software canvas.
 */
internal fun renderedOnDevice(template: TextTemplate, text: String): Bitmap? {
  if (!template.hardwareText || text.isEmpty()) return null
  val w = template.bounds.width()
  val h = template.bounds.height()
  val layout = patchLayout(text, TextPaint(template.paint), template.layoutWidth, template.alignment, template.lineSpacing)
  return deviceBitmap(w, h) { canvas ->
    canvas.drawBitmap(template.background, null, Rect(0, 0, w, h), null)
    canvas.translate(template.insetLeft.toFloat(), template.insetTop.toFloat())
    layout.draw(canvas)
  }
}

internal fun deviceBitmap(w: Int, h: Int, draw: (Canvas) -> Unit): Bitmap? {
  return try {
    ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2,
      HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT).use { reader ->
      val node = RenderNode("Text patch")
      node.setPosition(0, 0, w, h)
      val renderer = HardwareRenderer()
      try {
        renderer.setSurface(reader.surface)
        renderer.isOpaque = false
        renderer.setContentRoot(node)
        val canvas = node.beginRecording()
        try {
          draw(canvas)
        } finally {
          node.endRecording()
        }
        val status = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
        if (status != HardwareRenderer.SYNC_OK && status != HardwareRenderer.SYNC_REDRAW_REQUESTED) return null
        reader.acquireNextImage()?.use { image ->
          image.hardwareBuffer?.use { buffer ->
            val snapshot = Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)) ?: return null
            try {
              snapshot.copy(Bitmap.Config.ARGB_8888, true)
            } finally {
              snapshot.recycle()
            }
          }
        }
      } finally {
        renderer.destroy()
        node.discardDisplayList()
      }
    }
  } catch (_: RuntimeException) {
    null
  } catch (_: OutOfMemoryError) {
    null
  }
}
