package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import app.miraclescroll.util.PanelOverlap
import app.miraclescroll.util.StitchBody
import app.miraclescroll.util.StitchRows
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

/** Relative document coordinates, independent of picker, clipboard and file order. */
internal data class ScreenshotOrder(val pages: List<Uri>, val positions: List<Int>, val bands: ScreenshotBands? = null,
                                    val gap: Int? = null) {
  companion object {
    private class Sketch(val uri: Uri, val rows: LongArray, val sample: RecordingSample)

    suspend fun resolve(context: Context, input: List<Uri>, offerSections: Boolean = false, progress: (Float) -> Unit = {}): ScreenshotOrder {
      val job = currentCoroutineContext()
      val check = { job.ensureActive() }
      val sketches = ArrayList<Sketch>()
      var retained = 0L
      val budget = minOf(Runtime.getRuntime().maxMemory() / 5, 64L shl 20)
      for ((i, uri) in input.withIndex()) {
        check()
        val image = ImportEngine.decode(context, uri)
        try {
          val previous = sketches.firstOrNull()?.sample
          if (previous != null && (image.width != previous.width || image.height != previous.height)) {
            throw ImportFailure(i)
          }
          val rows = StitchRows.read(image, 0, image.width, 1, check).whole
          // Identical viewports carry no extra document rows, even if shared as different files.
          if (sketches.none { it.rows.contentEquals(rows) }) {
            retained += image.height * (RECORDING_COLUMNS + 28L)
            if (retained > budget) throw ImportFailure()
            sketches += Sketch(uri, rows, sample(image, check))
          }
        } finally { image.recycle() }
        progress(.5f * (i + 1) / input.size)
      }
      if (sketches.size < 2) throw ImportFailure()

      // Anchor any one page at zero. Overlaps establish signed displacements;
      // pages before the anchor have negative positions. Check all graph cycles
      // instead of picking a nearest neighbour and silently losing a branch.
      val shortEdges = mutableSetOf<Pair<Int, Int>>()
      val coordinates = arrayOfNulls<Int>(sketches.size)
      val queue = ArrayDeque<Int>()
      val visited = BooleanArray(sketches.size)
      coordinates[0] = 0
      queue.add(0)
      var done = 0
      val body = StitchBody(0, sketches.first().rows.size)
      fun measure(i: Int, j: Int): Int? {
        val a = sketches[i]
        val b = sketches[j]
        val forward = PanelOverlap.displacement(a.rows, b.rows, body, check)
        val reverse = PanelOverlap.displacement(b.rows, a.rows, body, check)
        val ordinary = when {
          forward != null && reverse == null -> forward
          reverse != null && forward == null -> -reverse
          else -> a.sample.offset(b.sample)
        }
        if (ordinary != null && ordinary != 0) return ordinary
        return ScreenshotOverlap.displacement(a.sample, b.sample, check)?.also {
          shortEdges += minOf(i, j) to maxOf(i, j)
        }
      }

      while (queue.isNotEmpty()) {
        val i = queue.removeFirst()
        visited[i] = true
        for (j in sketches.indices) {
          if (visited[j]) continue
          check()
          val delta = measure(i, j) ?: continue
          val position = Math.addExact(coordinates[i]!!, delta)
          val existing = coordinates[j]
          if (existing == null) {
            coordinates[j] = position
            queue.add(j)
          } else if (abs(position - existing) > 1) throw ImportFailure()
        }
        progress(.5f + .5f * ++done / sketches.size)
      }
      val missing = coordinates.indexOfFirst { it == null }
      val h = body.height
      val track = ScreenshotTrack.find(sketches.map { it.sample }, check)
      val order = if (missing < 0) sketches.indices.sortedBy { coordinates[it] }
        else if (offerSections && track != null) sketches.indices.sortedBy { track.thumbs[it].first }
        else throw ImportFailure(input.indexOf(sketches[missing].uri))
      val sorted = order.map { sketches[it] }
      val pages = sorted.map { it.uri }
      val neighbors = order.zipWithNext()
      val ordinary = missing < 0 && neighbors.none { (i, j) -> (minOf(i, j) to maxOf(i, j)) in shortEdges }
      val steps = neighbors.map { (i, j) ->
        if (missing < 0) coordinates[j]!! - coordinates[i]!! else measure(i, j)
      }.toMutableList()
      if (steps.any { it != null && it <= 0 }) throw ImportFailure()
      // Independent evidence from the scroll thumb can veto a spurious
      // match between repeated rows. Never use it to invent missing pixels.
      val scrollbar = track?.calibrate(order, steps, h)
      val gap = steps.indexOf(null).takeIf { it >= 0 }
      if (gap != null && (!offerSections || scrollbar == null || gap == 0 || gap == steps.lastIndex ||
          steps.count { it == null } != 1)) throw ImportFailure(gap + 1)
      if (ordinary && gap == null) return ScreenshotOrder(pages, order.map { coordinates[it]!! })
      if (missing < 0) neighbors.forEachIndexed { k, (i, j) ->
        if (k != gap && measure(i, j) != steps[k]) throw ImportFailure(k + 1)
      }
      val cuts = sorted.zipWithNext().mapIndexed { k, (a, b) ->
        val shift = steps[k]
        (if (shift == null) ScreenshotBands.breakBetween(a.sample, b.sample)
        else ScreenshotBands.cut(a.sample, b.sample, shift)) ?: throw ImportFailure(k + 1)
      }
      val bands = ScreenshotBands(sorted.first().sample.width, sorted.map { it.rows }, cuts,
        scrollbar)
      return ScreenshotOrder(pages, cuts.runningFold(0) { y, c -> y + c.before - c.after }, bands, gap?.plus(1))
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
