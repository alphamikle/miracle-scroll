package app.miraclescroll.importflow

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A moving foreground over a fixed, nonuniform background has two coordinate
 * systems. A per-tile color vote would fragment the background. Prefer whole
 * rows, changing source only in a shared low-detail gap between objects. */
object RecordingBands {
  private fun references(views: List<RecordingView>): List<RecordingSample> {
    val unique = views.distinctBy { it.position }
    val count = min(15, unique.size)
    return List(count) { unique[it * unique.lastIndex / max(1, count - 1)].sample }
  }

  // Treat a reversal as an overshoot only if the extra area contains no
  // document strokes. Detect the onset of a persistent horizontal footer.
  internal fun emptyTail(views: List<RecordingView>, peak: RecordingView, held: RecordingView): Boolean {
    val distance = peak.position - held.position
    val a = peak.sample
    val h = a.height
    val stride = RECORDING_COLUMNS
    val samples = references(views)
    var end = h
    var strongest = samples.size * stride / 2
    // On a short clip, texture on one row can win a bare majority. Prefer
    // the most persistent separator across all the sampled positions.
    for (y in h * 3 / 4 until h - 2) {
      var positive = 0
      var negative = 0
      for (view in samples) for (x in 0 until stride) {
        val i = y * stride + x
        val d = view.value(i + 2 * stride) - view.value(i)
        if (d > 9) positive++
        if (d < -9) negative++
      }
      val support = max(positive, negative)
      if (support > strongest) {
        strongest = support
        end = y
      }
    }
    // A footer with the same fill as the document need not have a visible
    // separator. Inspect the last moving rows rather than trimming its chrome.
    if (end == h) end = movingRows(views).last + 1
    if (end <= distance) return false
    for (y in end - distance until end) for (x in 2 until stride - 2) {
      val i = y * stride + x
      val c = a.value(i)
      val horizontal = abs(c - a.value(i - 1))
      val vertical = abs(c - a.value(i - stride))
      if (horizontal < 24 && vertical < 18) continue
      // A stationary translucent button can cover the elastic blank area.
      // Require the same local stroke in both endpoint observations.
      val neighbor = if (horizontal >= 24) i - 1 else i - stride
      val direction = c - a.value(neighbor)
      // Full-range decoding can push a faint wallpaper pattern above the
      // horizontal threshold. Only ignore it if the same edge recurs
      // at this screen coordinate. Vertical strokes still veto a trim.
      if (horizontal < 32 && vertical < 18) {
        val matches = samples.count {
          abs(it.value(i) - c) <= 8 && (it.value(i) - it.value(neighbor)) * direction > 72
        }
        if (matches >= 2) continue
      }
      if (abs(c - held.sample.value(i)) <= 10 &&
          abs(a.value(i - 1) - held.sample.value(i - 1)) <= 10 &&
          abs(a.value(i - stride) - held.sample.value(i - stride)) <= 10) {
        // Sparse observations may show a faint screen-fixed decoration only
        // at the two extremes. Strong strokes require additional witnesses.
        if (max(horizontal, vertical) < 32 ||
            samples.count { (it.value(i) - it.value(neighbor)) * direction > 72 } * 2 > samples.size) continue
      }
      if (samples.count { abs(it.value(i) - c) <= 8 } * 4 < samples.size * 3) return false
    }
    return true
  }

  // Translucent panels can preserve text almost exactly while changing
  // the fill over most of the row. Test independently registered stops.
  internal fun translucent(stops: List<RecordingView>, check: () -> Unit): Boolean {
    val stride = RECORDING_COLUMNS
    var tested = 0
    var matched = 0
    for ((a, b) in stops.zipWithNext()) {
      check()
      val h = a.sample.height
      val dy = b.position - a.position
      if (dy !in h / 12..h * 3 / 5) continue
      tested++
      var count = 0
      var shifted = 0
      var outliers = 0
      var powerA = 0.0
      var powerB = 0.0
      var dot = 0.0
      for (y in h / 6 + dy until h - h / 6 - 2 step 2) {
        for (x in 0 until stride) {
          val i = y * stride + x
          val j = i - dy * stride
          val u = a.sample.value(i)
          val v = b.sample.value(j)
          val difference = abs(u - v)
          if (difference in 5..31) shifted++
          if (difference > 45) outliers++
          count++
          val da = (a.sample.value(i + 2 * stride) - u).coerceIn(-60, 60)
          val db = (b.sample.value(j + 2 * stride) - v).coerceIn(-60, 60)
          powerA += da * da
          powerB += db * db
          dot += da * db
        }
      }
      if (shifted * 5 >= count && outliers * 20 < count && min(powerA, powerB) > count * 25 &&
          dot > .85 * kotlin.math.sqrt(powerA * powerB)) matched++
    }
    return matched >= 3 && matched * 3 >= tested * 2
  }

  fun detect(views: List<RecordingView>): Boolean {
    val h = views.first().sample.height
    val stride = RECORDING_COLUMNS
    var anchor = views.first()
    var tested = 0
    var fixed = 0
    for (view in views.drop(1)) {
      val dy = view.position - anchor.position
      if (dy < h / 7) continue
      val a = anchor.sample
      val b = view.sample
      anchor = view
      if (dy > h / 2) continue
      var total = 0
      var still = 0
      var low = 255
      var high = 0
      var lanes = 0
      for (y in h / 7 + dy until h - h / 7 step 5) {
        for (x in 0 until stride step 2) {
          val i = y * stride + x
          val color = a.value(i)
          total++
          if (abs(color - b.value(i)) > 7 || abs(color - a.value(i - stride * 3)) > 9 ||
              abs(color - b.value(i - dy * stride)) < 18) continue
          still++
          low = min(low, color)
          high = max(high, color)
          lanes = lanes or (1 shl (4 * x / stride))
        }
      }
      if (total > 0 && still * 7 > total && high - low >= 40 && lanes.countOneBits() >= 3) fixed++
      tested++
    }
    return tested >= 2 && fixed * 3 >= tested * 2
  }

  private class Gap(val start: Int, val end: Int, val penalty: Int)
  private class Node(val view: RecordingView, val quiet: BooleanArray) {
    var cost = Long.MAX_VALUE
    var prior: Node? = null
    var gap: Gap? = null
  }

  private fun spaces(sample: RecordingSample, refs: List<RecordingSample>): BooleanArray {
    val stride = RECORDING_COLUMNS
    val clear = BooleanArray(sample.height)
    for (y in 2 until sample.height - 2) {
      val row = y * stride
      var quiet = true
      for (x in 2 until stride - 2) {
        val i = row + x
        val value = sample.value(i)
        if (abs(value - sample.value(i - 2 * stride)) > 13 ||
            abs(value - sample.value(i + 2 * stride)) > 13 ||
            (abs(value - sample.value(i - 1)) > 25 && refs.count {
              abs(value - it.value(i)) <= 8 && abs(sample.value(i - 1) - it.value(i - 1)) <= 8
            } * 4 < refs.size * 3)) {
          quiet = false
          break
        }
      }
      clear[y] = quiet
    }
    return clear
  }

  // A very short gutter between pictures can still be a good cut when the
  // surrounding rows are registered. Ignore the two outer scroll tracks.
  private fun plainRows(sample: RecordingSample) = BooleanArray(sample.height) { y ->
    var low = 255
    var high = 0
    for (x in 1 until RECORDING_COLUMNS - 1) {
      val value = sample.value(y * RECORDING_COLUMNS + x)
      low = min(low, value)
      high = max(high, value)
      if (high - low > 32) break
    }
    high - low <= 32
  }

  // Static images can carry a seam across matched detail. Moving objects
  // cannot: require agreement across the registered row, leaving room for a
  // narrow scroll indicator. Prefer whitespace to cutting through a glyph.
  private fun alignedRow(a: RecordingSample, b: RecordingSample, y: Int, delta: Int): Boolean {
    val start = y * RECORDING_COLUMNS
    val shift = delta * RECORDING_COLUMNS
    var outliers = 0
    for (i in start until start + RECORDING_COLUMNS) {
      if (abs(a.value(i + shift) - b.value(i)) > 28 && ++outliers > 1) return false
    }
    return true
  }

  private fun gap(a: Node, b: Node, body: IntRange, matchRows: Boolean): Gap? {
    val h = a.quiet.size
    val delta = b.view.position - a.view.position
    val inset = when {
      delta > h * 3 / 5 -> h / 50
      matchRows -> h / 8
      else -> h / 6
    }
    val end = min(body.last + 1, h - inset) - delta
    val first = maxOf(body.first, inset, (a.gap?.end ?: 0) - b.view.position + h / 12)
    val center = (first + end) / 2
    val minimum = when {
      matchRows -> max(6, h / 80)
      a.view.translucent -> max(5, h / 190)
      else -> max(5, h / 110)
    }
    fun quiet(y: Int) = b.quiet[y] && a.quiet[y + delta]
    var start = first
    var best: Gap? = null
    for (y in first..end) {
      if (y < end) {
        val matches = if (matchRows) alignedRow(a.view.sample, b.view.sample, y, delta) else quiet(y)
        if (matches) continue
      }
      val length = y - start
      if (length >= minimum) {
        val mid = (start + y) / 2
        var difference = 0
        for (x in 0 until RECORDING_COLUMNS) {
          val index = mid * RECORDING_COLUMNS + x
          difference += abs(a.view.sample.value(index + delta * RECORDING_COLUMNS) - b.view.sample.value(index))
        }
        val penalty = abs(mid - center) + difference / 4 + h * minimum / length
        if (matchRows) {
          // A cut through agreed texture is safe but a quiet gutter is better.
          val pad = minimum / 3
          var seam = -1
          for (at in start + pad..y - pad) {
            if (quiet(at - 2) && quiet(at - 1) && quiet(at) && quiet(at + 1) &&
                (seam < 0 || abs(at - mid) < abs(seam - mid))) seam = at
          }
          val cost = penalty + if (seam < 0) 2 * h else 0
          val cut = (if (seam < 0) mid else seam) + b.view.position
          if (best == null || cost < best.penalty) best = Gap(cut, cut, cost)
        } else if (best == null || penalty < best.penalty) {
          val pad = max(1, length / 8)
          best = Gap(start + pad + b.view.position, y - pad + b.view.position, penalty)
        }
      }
      start = y + 1
    }
    return best
  }

  internal fun plan(views: List<RecordingView>, body: IntRange, step: Int, check: () -> Unit,
           fades: MutableList<RecordingFade>, aligned: Boolean = false): Map<Long, List<RecordingPatch>>? {
    val height = views.first().sample.height
    val width = views.first().sample.width
    val refs = references(views)
    // A notification may appear while scrolling stops. Evaluate the exposed
    // chrome separately from motion stability at the same document position.
    fun chromePenalty(view: RecordingView): Int {
      val start = if (view.position == 0) 0 else height - height / 8
      var conflicts = 0
      for (y in start until start + height / 8 step 4) for (x in 0 until RECORDING_COLUMNS step 2) {
        val i = y * RECORDING_COLUMNS + x
        if (refs.count { abs(it.value(i) - view.sample.value(i)) > 22 } * 4 > refs.size * 3) conflicts++
      }
      return conflicts
    }
    val nodes = views.groupBy { it.position }.values.map { group ->
      check()
      val view = if (group.size > 1 && (group.first().position == 0 || group.first().position == views.last().position))
        group.minWith(compareBy<RecordingView> { chromePenalty(it) }.thenByDescending { it.steady })
      else group.filter { it.still }.maxByOrNull { it.steady } ?: group.first()
      Node(view, if (aligned) plainRows(view.sample) else spaces(view.sample, refs))
    }
    nodes.first().cost = 0L
    for (j in 1 until nodes.size) {
      val b = nodes[j]
      for (i in j - 1 downTo 0) {
        check()
        val a = nodes[i]
        val delta = b.view.position - a.view.position
        // Cross a short overlap only when there is no intermediate view.
        if (delta > a.view.sample.maxTravel || (delta > height * 3 / 5 && j > i + 1)) break
        if (a.cost == Long.MAX_VALUE) continue
        val gap = gap(a, b, body, aligned) ?: continue
        // Prefer pauses, when touch indicators and fling artifacts are least
        // likely. A pause is never sufficient evidence to establish a match.
        val motionCost = if (b.view.still) 0L else height * 10L
        val cost = a.cost + gap.penalty + height / 4 + 16L * delta * delta / height + motionCost
        if (cost >= b.cost) continue
        b.cost = cost
        b.gap = gap
        b.prior = a
      }
    }
    if (nodes.last().prior == null) return null
    val result = mutableMapOf<Long, List<RecordingPatch>>()
    var end = height + nodes.last().view.position
    var current = nodes.last()
    while (true) {
      val gap = current.gap
      val start = if (gap == null) 0 else (gap.start + gap.end) / 2
      if (start >= end) throw ImportFailure()
      result[current.view.sample.timeUs] = (start until end step step).map { y ->
        RecordingPatch(0, y, width, min(step, end - y))
      }
      val prior = current.prior ?: break
      if (gap != null && gap.start < gap.end) fades += RecordingFade(prior.view, current.view, gap.start, gap.end)
      end = start
      current = prior
    }
    return result
  }
}

data class RecordingFade(
  val before: RecordingView, val after: RecordingView, val start: Int, val end: Int
)
