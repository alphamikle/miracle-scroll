package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Relative document coordinates, independent of picker, clipboard and file order. */
internal data class ScreenshotOrder(val pages: List<Uri>, val positions: List<Int>, val bands: ScreenshotBands? = null,
                                    val gap: Int? = null) {
  // A review may outlive a cancelled attempt. Transfer the scratch file to
  // exactly one worker, even if a new selection replaces the old one meanwhile.
  private var scratch: ScreenshotCache? = null

  @Synchronized fun attach(cache: ScreenshotCache) { scratch = cache }
  @Synchronized fun takeCache(): ScreenshotCache? = scratch.also { scratch = null }

  companion object {
    suspend fun resolve(
      context: Context, input: List<Uri>, access: ImportAccess,
      offerSections: Boolean = false, progress: (Float) -> Unit = {}
    ): ScreenshotOrder = plan(context, input, access, null, offerSections, progress)

    suspend fun plan(
      context: Context, input: List<Uri>, access: ImportAccess, cache: ScreenshotCache?,
      offerSections: Boolean = false, progress: (Float) -> Unit = {}
    ): ScreenshotOrder {
      val job = currentCoroutineContext()
      val check = { job.ensureActive() }
      val sketches = ArrayList<ScreenshotSketch>()
      var reader: ScreenshotRows? = null
      val budget = minOf(Runtime.getRuntime().maxMemory() / 5, 64L shl 20)
      for ((i, uri) in input.withIndex()) {
        check()
        fun visit(image: Bitmap, store: ((IntArray, Int) -> Unit)?): Boolean {
          val cost = image.height * (RECORDING_COLUMNS + 28L)
          if (cost > budget) throw ImportFailure()
          val rows = reader ?: ScreenshotRows(image.width, image.height).also { reader = it }
          return rows.sketch(image, i, sketches, (sketches.size + 1) * cost <= budget, check, store)
        }
        if (cache != null) cache.inspect(context, uri, access, check, ::visit)
        else {
          val image = ImportEngine.decode(context, uri, access)
          try { visit(image, null) } finally { image.recycle() }
        }
        progress(.5f * (i + 1) / input.size)
      }
      cache?.finishOrdering()
      val layout = ScreenshotGraph.resolve(sketches, offerSections, check) { progress(.5f + .5f * it) }
      val pages = layout.pages.map { input[it.sourceIndex] }
      val bands = if (layout.cuts.isEmpty()) null else ScreenshotBands(
        layout.pages.first().sample.width, layout.pages.map { it.rows },
        layout.cuts.map { ScreenshotCut(it.before, it.after, it.fade) }, layout.track
      )
      return ScreenshotOrder(pages, layout.positions, bands, layout.gap)
    }
  }
}
