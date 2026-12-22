package app.miraclescroll.importflow

import app.miraclescroll.util.PixelBuffer
import app.miraclescroll.util.StitchRows
import kotlin.coroutines.cancellation.CancellationException

internal fun importCancellationCheck(isCancelled: () -> Boolean): () -> Unit = {
  if (isCancelled()) throw CancellationException("Import cancelled")
}

/** Copy a rectangle at its original scale. The source and destination share [x]. */
class ImportPatch internal constructor(
  val x: Int, val sourceY: Int, val destinationY: Int, val width: Int, val height: Int
)

/** [sourceIndex] is the zero-based input or observation index. [position] is the document
 * coordinate of viewport row zero, including any fixed header. */
class ImportPage internal constructor(
  val sourceIndex: Int, val timeUs: Long, val position: Int, val patches: List<ImportPatch>
)

/** Optional full-width blend between two input sources over [startY, endY) in output rows. */
class ImportFade internal constructor(
  val beforeSourceIndex: Int, val afterSourceIndex: Int, val startY: Int, val endY: Int
)

/** Pages in document order. Patches alone cover the output exactly once and
 * can be drawn in decode order. Apply optional fades after copying. */
class ImportPlan internal constructor(
  val width: Int, val height: Int, val pages: List<ImportPage>, val fades: List<ImportFade>
)

/** Planning from sampled brightness only. Neither images nor samples are retained in the result. */
object ImportPlanner {
  val columns: Int get() = RECORDING_COLUMNS

  /** Supply frames in playback order with strictly increasing presentation times. */
  @Throws(ImportFailure::class)
  fun recording(samples: List<RecordingSample>): ImportPlan {
    val session = RecordingImport()
    for (sample in samples) session.observe(sample)
    return session.finish()
  }

  /** Input order and timestamps are arbitrary. Keep the first copy of each
   * identical viewport and require a continuous, unambiguous document. */
  @Throws(ImportFailure::class)
  fun screenshots(samples: List<RecordingSample>): ImportPlan = orderedScreenshots(samples, manualOrder = false)

  /** In manual mode keep every page in the supplied order. Each adjacent
   * pair must demonstrate forward motion. ImportFailure.pair identifies
   * the incoming page of an invalid join. False selects automatic ordering. */
  @Throws(ImportFailure::class)
  fun orderedScreenshots(samples: List<RecordingSample>, manualOrder: Boolean = true): ImportPlan =
    orderedScreenshots(samples, manualOrder) { false }

  /** Poll [isCancelled] during row sampling, overlap search and plan construction. */
  @Throws(ImportFailure::class, CancellationException::class)
  fun orderedScreenshots(
    samples: List<RecordingSample>, manualOrder: Boolean, isCancelled: () -> Boolean
  ): ImportPlan {
    val checkActive = importCancellationCheck(isCancelled)
    checkActive()
    val sketches = mutableListOf<ScreenshotSketch>()
    for ((i, sample) in samples.withIndex()) {
      checkActive()
      if (sample.width != samples.first().width || sample.height != samples.first().height)
        throw ImportFailure(i)
      if (!manualOrder && sketches.any {
          checkActive()
          it.sample.luma.contentEquals(sample.luma)
        }) continue
      val rows = StitchRows.read(LumaBuffer(sample), 0, RECORDING_COLUMNS, 1, checkActive).whole
      sketches += ScreenshotSketch(i, rows, sample)
    }
    val layout = ScreenshotGraph.resolve(sketches, false, checkActive, {}, manualOrder)
    checkActive()
    val origin = layout.positions.first()
    val first = layout.pages.first().sample
    val height = layout.positions.last().toLong() - origin + first.height
    if (height !in 1..Int.MAX_VALUE) throw ImportFailure()
    val views = layout.pages.mapIndexed { i, page ->
      RecordingView(page.sample, layout.positions[i] - origin)
    }
    val fades = mutableListOf<ImportFade>()
    val boundaries = mutableListOf(0)
    if (layout.cuts.isEmpty()) {
      // Only the extreme pages may supply fixed chrome. Change sources
      // halfway through the shared moving body of each adjacent pair.
      val body = movingRows(views)
      for (i in 1 until views.size) {
        val a = views[i - 1]
        val b = views[i]
        val top = b.position + body.first
        val bottom = a.position + body.last + 1
        if (top >= bottom) throw ImportFailure(layout.pages[i].sourceIndex)
        boundaries += top + (bottom - top) / 2
      }
    } else {
      for ((i, cut) in layout.cuts.withIndex()) {
        val start = views[i].position + cut.before
        boundaries += start + cut.fade / 2
        fades += ImportFade(layout.pages[i].sourceIndex, layout.pages[i + 1].sourceIndex,
          start, start + cut.fade)
      }
    }
    boundaries += height.toInt()
    val pages = views.mapIndexed { i, view ->
      checkActive()
      val start = boundaries[i]
      val end = boundaries[i + 1]
      if (start < view.position || start >= end || end > view.position + first.height) throw ImportFailure(i)
      val patch = ImportPatch(0, start - view.position, start, first.width, end - start)
      ImportPage(layout.pages[i].sourceIndex, view.sample.timeUs, view.position, listOf(patch))
    }
    return ImportPlan(first.width, height.toInt(), pages, fades)
  }

  private class LumaBuffer(val sample: RecordingSample) : PixelBuffer {
    override val width = RECORDING_COLUMNS
    override val height = sample.height

    override fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
      for (row in 0 until height) for (col in 0 until width) {
        val value = sample.value((y + row) * RECORDING_COLUMNS + x + col)
        pixels[offset + row * stride + col] = 0xff000000.toInt() or (value * 0x010101)
      }
    }
  }
}
