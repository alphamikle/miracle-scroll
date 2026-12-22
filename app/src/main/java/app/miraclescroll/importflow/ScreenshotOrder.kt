package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import app.miraclescroll.util.StitchRows
import app.miraclescroll.util.asPixelBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Relative document coordinates, independent of picker, clipboard and file order. */
internal data class ScreenshotOrder(val pages: List<Uri>, val positions: List<Int>, val bands: ScreenshotBands? = null,
                                    val gap: Int? = null) {
  companion object {
    suspend fun resolve(
      context: Context, input: List<Uri>, access: ImportAccess,
      offerSections: Boolean = false, progress: (Float) -> Unit = {}
    ): ScreenshotOrder {
      val job = currentCoroutineContext()
      val check = { job.ensureActive() }
      val sketches = ArrayList<ScreenshotSketch>()
      var retained = 0L
      val budget = minOf(Runtime.getRuntime().maxMemory() / 5, 64L shl 20)
      for ((i, uri) in input.withIndex()) {
        check()
        val image = ImportEngine.decode(context, uri, access)
        try {
          val previous = sketches.firstOrNull()?.sample
          if (previous != null && (image.width != previous.width || image.height != previous.height)) {
            throw ImportFailure(i)
          }
          val rows = StitchRows.read(image.asPixelBuffer(), 0, image.width, 1, check).whole
          // Identical viewports carry no extra document rows, even if shared as different files.
          if (sketches.none { it.rows.contentEquals(rows) }) {
            retained += image.height * (RECORDING_COLUMNS + 28L)
            if (retained > budget) throw ImportFailure()
            sketches += ScreenshotSketch(i, rows, sample(image, check))
          }
        } finally { image.recycle() }
        progress(.5f * (i + 1) / input.size)
      }
      val layout = ScreenshotGraph.resolve(sketches, offerSections, check) { progress(.5f + .5f * it) }
      val pages = layout.pages.map { input[it.sourceIndex] }
      val bands = if (layout.cuts.isEmpty()) null else ScreenshotBands(
        layout.pages.first().sample.width, layout.pages.map { it.rows },
        layout.cuts.map { ScreenshotCut(it.before, it.after, it.fade) }, layout.track
      )
      return ScreenshotOrder(pages, layout.positions, bands, layout.gap)
    }

    private fun sample(image: Bitmap, check: () -> Unit): RecordingSample {
      val w = image.width
      val h = image.height
      val luma = ByteArray(RECORDING_COLUMNS * h)
      val row = IntArray(w)
      for (y in 0 until h) {
        if (y % 32 == 0) check()
        image.getPixels(row, 0, w, 0, y, w, 1)
        for (col in 0 until RECORDING_COLUMNS) {
          val pixel = row[((2 * col + 1L) * w / (2 * RECORDING_COLUMNS)).toInt()]
          luma[y * RECORDING_COLUMNS + col] = (((pixel shr 16 and 255) * 77 +
            (pixel shr 8 and 255) * 150 + (pixel and 255) * 29) shr 8).toByte()
        }
      }
      return RecordingSample(0, w, h, luma)
    }
  }
}
