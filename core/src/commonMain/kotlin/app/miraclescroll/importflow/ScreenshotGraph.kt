package app.miraclescroll.importflow

import app.miraclescroll.util.PanelOverlap
import app.miraclescroll.util.StitchBody
import kotlin.math.abs

/** One distinct viewport, with a fingerprint for each full-resolution row. */
class ScreenshotSketch(val sourceIndex: Int, val rows: LongArray, val sample: RecordingSample)

class ScreenshotSeam(val before: Int, val after: Int, val fade: Int)

/** Positions are relative to the first input for ordinary overlaps, or the first
 * output page for bands. A gap identifies the first page after an explicit break. */
class ScreenshotLayout internal constructor(
  val pages: List<ScreenshotSketch>,
  val positions: List<Int>,
  val cuts: List<ScreenshotSeam> = emptyList(),
  val track: ScreenshotTrack? = null,
  val gap: Int? = null
)

object ScreenshotGraph {
  @Throws(ImportFailure::class)
  fun resolve(
    sketches: List<ScreenshotSketch>,
    offerSections: Boolean,
    check: () -> Unit,
    progress: (Float) -> Unit
  ): ScreenshotLayout = resolve(sketches, offerSections, check, progress, manualOrder = false)

  internal fun resolve(
    sketches: List<ScreenshotSketch>,
    offerSections: Boolean,
    check: () -> Unit,
    progress: (Float) -> Unit,
    manualOrder: Boolean
  ): ScreenshotLayout {
    if (sketches.size < 2) throw ImportFailure()
    val first = sketches.first().sample
    for (sketch in sketches) {
      if (sketch.sample.width != first.width || sketch.sample.height != first.height ||
          sketch.rows.size != first.height) throw ImportFailure(sketch.sourceIndex)
    }

    // Anchor any one page at zero. Overlaps establish signed displacements;
    // pages before the anchor have negative positions. Check all graph cycles
    // instead of picking a nearest neighbour and silently losing a branch.
    val shortEdges = mutableSetOf<Pair<Int, Int>>()
    val coordinates = arrayOfNulls<Int>(sketches.size)
    coordinates[0] = 0
    val body = StitchBody(0, sketches.first().rows.size)
    fun compare(i: Int, j: Int, poll: () -> Unit): Pair<Int, Boolean>? {
      val a = sketches[i]
      val b = sketches[j]
      val forward = PanelOverlap.displacement(a.rows, b.rows, body, poll)
      val reverse = PanelOverlap.displacement(b.rows, a.rows, body, poll)
      if (forward != null && reverse == null) return forward to false
      if (reverse != null && forward == null) return -reverse to false
      val votes = a.sample.displacementVotes(b.sample, first.height * 2 / 3)
      val ordinary = a.sample.screenshotOffset(b.sample, votes)
      if (ordinary != null && ordinary != 0) return ordinary to false
      return ScreenshotOverlap.displacement(a.sample, b.sample, poll, votes)?.let { it to true }
    }

    fun record(i: Int, j: Int, edge: Pair<Int, Boolean>?): Int? {
      if (edge?.second == true) shortEdges += minOf(i, j) to maxOf(i, j)
      return edge?.first
    }

    fun measure(i: Int, j: Int): Int? = record(i, j, compare(i, j, check))

    if (manualOrder) {
      // Only adjacent joins establish the supplied path. A match elsewhere
      // must never repair, skip or reorder a failed user-selected join.
      for (j in 1 until sketches.size) {
        check()
        val delta = measure(j - 1, j)
        if (delta == null || delta <= 0) throw ImportFailure(sketches[j].sourceIndex)
        coordinates[j] = coordinate(coordinates[j - 1]!!.toLong() + delta)
      }
    } else {
      val queue = ArrayDeque<Int>()
      val visited = BooleanArray(sketches.size)
      queue.add(0)
      var done = 0
      while (queue.isNotEmpty()) {
        val i = queue.removeFirst()
        visited[i] = true
        val candidates = sketches.indices.filterNot { visited[it] }
        // Complete a small batch before the next cancellation check. Process
        // results in exactly the sequential order, including contradictory cycles.
        for (batch in candidates.chunked(8)) {
          check()
          val results = arrayOfNulls<Result<Pair<Int, Boolean>?>>(batch.size)
          if (batch.size >= 3 && first.height in 256..8192) {
            compareInParallel(batch.size) { k ->
              results[k] = runCatching { compare(i, batch[k]) {} }
            }
          } else {
            for (k in batch.indices) results[k] = Result.success(compare(i, batch[k], check))
          }
          for (k in batch.indices) {
            check()
            val j = batch[k]
            val delta = record(i, j, results[k]!!.getOrThrow()) ?: continue
            val position = coordinate(coordinates[i]!!.toLong() + delta)
            val existing = coordinates[j]
            if (existing == null) {
              coordinates[j] = position
              queue.add(j)
            } else if (abs(position.toLong() - existing) > 1) throw ImportFailure()
          }
        }
        progress(++done / sketches.size.toFloat())
      }
    }
    val missing = coordinates.indexOfFirst { it == null }
    val h = body.height
    val track = ScreenshotTrack.find(sketches.map { it.sample }, check)
    val order = when {
      manualOrder -> sketches.indices.toList()
      missing < 0 -> sketches.indices.sortedBy { coordinates[it] }
      offerSections && track != null -> sketches.indices.sortedBy { track.thumbs[it].first }
      else -> throw ImportFailure(sketches[missing].sourceIndex)
    }
    val sorted = order.map { sketches[it] }
    val neighbors = order.zipWithNext()
    val ordinary = missing < 0 && neighbors.none { (i, j) -> (minOf(i, j) to maxOf(i, j)) in shortEdges }
    val steps = neighbors.map { (i, j) ->
      if (missing < 0) coordinate(coordinates[j]!!.toLong() - coordinates[i]!!) else measure(i, j)
    }.toMutableList()
    if (steps.any { it != null && it <= 0 }) throw ImportFailure()
    // Independent evidence from the scroll thumb can veto a spurious
    // match between repeated rows. Never use it to invent missing pixels.
    val scrollbar = track?.calibrate(order, steps, h)
    val gap = steps.indexOf(null).takeIf { it >= 0 }
    if (gap != null && (!offerSections || scrollbar == null || gap == 0 || gap == steps.lastIndex ||
        steps.count { it == null } != 1)) throw ImportFailure(gap + 1)
    if (ordinary && gap == null) return ScreenshotLayout(sorted, order.map { coordinates[it]!! })
    if (!manualOrder && missing < 0) neighbors.forEachIndexed { k, (i, j) ->
      if (k != gap && measure(i, j) != steps[k]) throw ImportFailure(k + 1)
    }
    val cuts = sorted.zipWithNext().mapIndexed { k, (a, b) ->
      val shift = steps[k]
      (if (shift == null) breakBetween(a.sample, b.sample)
      else cut(a.sample, b.sample, shift)) ?: throw ImportFailure(k + 1)
    }
    val positions = cuts.runningFold(0) { y, c -> coordinate(y.toLong() + c.before - c.after) }
    return ScreenshotLayout(sorted, positions, cuts, scrollbar, gap?.plus(1))
  }

  private fun coordinate(value: Long): Int {
    if (value !in Int.MIN_VALUE..Int.MAX_VALUE) throw ImportFailure()
    return value.toInt()
  }

  // Change sources only inside shared whitespace. Keep all foreground
  // pixels at their original resolution, including compressed text.
  private fun quiet(a: RecordingSample, y: Int): Boolean {
    val stride = RECORDING_COLUMNS
    for (x in 2 until stride - 2) {
      val i = y * stride + x
      if (abs(a.value(i) - a.value(i + 2 * stride)) > 14 ||
          abs(a.value(i) - a.value(i - 2 * stride)) > 14 ||
          abs(a.value(i) - a.value(i - 1)) > 28) return false
    }
    return true
  }

  // A marked break is only available by explicit request. The clean
  // margins remove partial rows behind the fixed header and footer.
  private fun breakBetween(a: RecordingSample, b: RecordingSample): ScreenshotSeam? {
    val h = a.height
    fun space(frame: RecordingSample, range: IntRange, last: Boolean): Int? {
      var start = range.first
      var best: Int? = null
      for (y in range) {
        if (y != range.last && quiet(frame, y)) continue
        if (y - start >= maxOf(6, h / 100)) {
          best = (start + y) / 2
          if (!last) break
        }
        start = y + 1
      }
      return best
    }
    return ScreenshotSeam(space(a, h * 4 / 5..h * 91 / 100, true) ?: return null,
      space(b, h * 4 / 25..h / 4, false) ?: return null, 0)
  }

  private fun cut(a: RecordingSample, b: RecordingSample, shift: Int): ScreenshotSeam? {
    val h = a.height
    val first = h * 4 / 25
    val end = h - h / 10 - shift
    var start = first
    var best: ScreenshotSeam? = null
    for (y in first..end) {
      if (y < end && quiet(a, y + shift) && quiet(b, y)) continue
      val pad = maxOf(1, h / 600)
      val length = y - start - 2 * pad
      if (length >= maxOf(4, h / 240) && length > (best?.fade ?: 0)) {
        best = ScreenshotSeam(start + shift + pad, start + pad, length)
      }
      start = y + 1
    }
    return best
  }
}
