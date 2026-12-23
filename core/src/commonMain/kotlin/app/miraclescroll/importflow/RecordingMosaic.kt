package app.miraclescroll.importflow

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class RecordingPatch(val x: Int, val y: Int, val width: Int, val height: Int)

/** A plan references decoded pixels, never generated or blended pixels. Multiple
 * views of each document patch let us reject screen-space overlays locally. */
class RecordingMosaic @Throws(ImportFailure::class) constructor(private val views: List<RecordingView>) {
  val width = views.first().sample.width
  private val viewport = views.first().sample.height
  val height = viewport + views.last().position
  val step = (width / 32).coerceIn(4, 64)
  private val references = views.distinctBy { it.position }.let { distinct ->
    val count = min(17, distinct.size)
    if (count < 7 || distinct.last().position < viewport / 2) emptyList()
    else List(count) { distinct[it * distinct.lastIndex / (count - 1)].sample }
  }
  private val changes = movingRows(views)
  private val body = excludeFixedEdges(changes)
  private val fixed = fixedDetails()
  val fades = mutableListOf<RecordingFade>()
  private val proposals = views.associateWith { mutableListOf<RecordingPatch>() }

  // A glass toolbar changes as content passes underneath. Its glyphs still
  // produce signed vertical edges at the same screen coordinates. Only trim
  // the search area for interior views. The endpoints keep their full margins.
  private fun excludeFixedEdges(changes: IntRange): IntRange {
    if (references.isEmpty()) return changes
    val margin = viewport / 6
    val pad = max(2, viewport / 100)
    fun fixedRow(y: Int): Boolean {
      var edges = 0
      for (x in 1 until RECORDING_COLUMNS - 1) {
        val i = y * RECORDING_COLUMNS + x
        var up = 0
        var down = 0
        for (ref in references) {
          val delta = ref.value(i + 2 * RECORDING_COLUMNS) - ref.value(i)
          if (delta > 20) up++ else if (delta < -20) down++
        }
        if (max(up, down) * 4 >= references.size * 3 && ++edges >= 2) return true
      }
      return false
    }
    val top = (margin - 1 downTo changes.first).firstOrNull(::fixedRow)
    val bottom = (viewport - margin..min(viewport - 3, changes.last)).firstOrNull(::fixedRow)
    val proposed = (top?.let { it + pad + 2 } ?: changes.first)..(bottom?.let { it - pad } ?: changes.last)
    // A verified fast jump can have less overlap than the estimated glass
    // margins. Keep the measured moving rows in that case. Tile voting still
    // rejects occlusions, and an actual gap in the moving rows still fails.
    val usable = proposed.last - proposed.first + 1
    return if (views.indices.drop(1).any { views[it].position - views[it - 1].position > usable }) changes
    else proposed
  }

  // Screen-fixed, uncommon details (e.g. a floating control) are a poor
  // source even if they win a local vote near the end of the document.
  private fun fixedDetails(): BooleanArray {
    val fixed = BooleanArray(viewport * RECORDING_COLUMNS)
    val frames = references
    if (frames.isEmpty()) return fixed
    for (y in body) {
      for (x in 0 until RECORDING_COLUMNS) {
        val i = y * RECORDING_COLUMNS + x
        val luma = frames[frames.size / 2].value(i)
        var same = 0
        var common = 0
        for (k in frames.indices) {
          val row = body.first + (body.last - body.first) * k / frames.size
          if (abs(frames[k].value(i) - luma) < 14) same++
          if (abs(frames[k].value(row * RECORDING_COLUMNS + x) - luma) < 22) common++
        }
        fixed[i] = same * 5 >= frames.size * 4 && common * 3 < frames.size
      }
    }
    return fixed
  }

  // If a fixed control lies inside the moving body, keep the normal
  // per-patch recovery path so adjacent views can supply its contents.
  // A control extending to the last moving row belongs to the outer footer.
  private fun hasInteriorControl(): Boolean {
    val stride = RECORDING_COLUMNS
    val minimum = max(3, viewport / 120)
    val refs = views.distinctBy { it.position }.let { all ->
      if (all.size <= 15) all else List(15) { all[it * all.lastIndex / 14] }
    }
    // A smooth backdrop gradient can be unusual at a given height but
    // has no persistent left or right edge like a floating control.
    fun edge(i: Int, neighbor: Int): Boolean {
      var votes = 0
      for (view in refs) {
        val delta = view.sample.value(i) - view.sample.value(neighbor)
        if (delta > 20) votes++ else if (delta < -20) votes--
      }
      return abs(votes) * 3 >= refs.size * 2
    }
    var run = 0
    var edges = 0
    for (y in body) {
      val index = y * stride
      var covered = false
      for (i in index + 1 until index + stride - 2) {
        if (!fixed[i] || !fixed[i + 1]) continue
        covered = true
        if (edge(i, i - 1) || edge(i + 1, i + 2)) {
          edges++
          break
        }
      }
      if (covered) run++ else {
        if (run >= minimum && edges * 2 >= minimum &&
            y - run > body.first + minimum && y + minimum < body.last) return true
        run = 0
        edges = 0
      }
    }
    return false
  }

  @Throws(ImportFailure::class)
  fun plan(checkActive: () -> Unit): Map<Long, List<RecordingPatch>> = planRows(0, height, checkActive)

  internal fun planRows(startY: Int, endY: Int, checkActive: () -> Unit): Map<Long, List<RecordingPatch>> {
    if (RecordingBands.detect(views) || (views.first().translucent && !hasInteriorControl())) {
      return RecordingBands.plan(views, body, step, checkActive, fades) ?: throw ImportFailure()
    }
    if (body != changes && !hasInteriorControl()) {
      // Prefer coherent strips over a patchwork of different instants in
      // animated content. If no complete path exists, retain the tile checks.
      RecordingBands.plan(views, body, step, checkActive, fades, aligned = true)?.let { return it }
    }
    var first = 0
    var end = 0
    val total = views.last().position
    // The previous window owns the other half of a shared viewport. Its
    // fixed bars can be animated or translucent. Never veto a join over
    // pixels that are not used in this output.
    var y = startY
    while (y < endY) {
      checkActive()
      while (end < views.size) {
        val pos = views[end].position
        if (pos != 0 && y - pos < body.first) break
        end++
      }
      // A narrow overlap can straddle the tile grid. End the strip at the
      // last visible row instead of rejecting two genuinely connected views.
      if (end == 0) throw ImportFailure()
      val last = views[end - 1].position
      val limit = if (last == total) height else last + body.last + 1
      val h = minOf(step, limit - y, endY - y)
      if (h <= 0) throw ImportFailure()
      while (first < views.size) {
        val pos = views[first].position
        if (pos == total || y + h - 1 - pos <= body.last) break
        first++
      }
      if (first >= end) throw ImportFailure()
      val candidates = views.subList(first, end)
      val owners = select(candidates, y, h)
      var column = 0
      while (column < owners.size) {
        val view = candidates[owners[column]]
        val x = column * width / owners.size
        do {
          column++
        } while (column < owners.size && candidates[owners[column]] === view)
        proposals.getValue(view) += RecordingPatch(x, y, column * width / owners.size - x, h)
      }
      y += h
    }
    return proposals.filterValues { it.isNotEmpty() }.mapKeys { it.key.sample.timeUs }
  }

  private fun select(candidates: List<RecordingView>, y: Int, h: Int): IntArray {
    val n = candidates.size
    val owners = IntArray(RECORDING_COLUMNS / 2)
    // Evaluate a halo as well as the patch itself. Otherwise a finger or a
    // round button between sample columns leaves a crescent at the boundary.
    val penalties = Array(n) { IntArray(owners.size) }
    val contested = IntArray(owners.size)
    val diff = IntArray(owners.size)
    val top = max(candidates.last().position, y - h / 3)
    val bottom = min(candidates.first().position + viewport, y + h + h / 3)
    for (a in 0 until n - 1) {
      val u = candidates[a]
      for (b in a + 1 until n) {
        val v = candidates[b]
        diff.fill(0)
        for (row in top until bottom step 2) {
          val i = (row - u.position) * RECORDING_COLUMNS
          val j = (row - v.position) * RECORDING_COLUMNS
          for (col in 0 until RECORDING_COLUMNS) {
            val delta = abs(u.sample.value(i + col) - v.sample.value(j + col))
            if (delta > 14) diff[col / 2] += min(48, delta - 14)
          }
        }
        for (col in diff.indices) {
          val distance = diff[col] * 2 + (if (col > 0) diff[col - 1] else 0) +
            (if (col < diff.lastIndex) diff[col + 1] else 0)
          val penalty = min(h * 16, distance)
          penalties[a][col] += penalty
          penalties[b][col] += penalty
          if (penalty >= h * 10) contested[col]++
        }
      }
    }
    val blocked = IntArray(owners.size)
    val coverage = IntArray(owners.size)
    for (k in candidates.indices) {
      coverage.fill(0)
      val position = candidates[k].position
      for (row in top until bottom step 2) {
        val i = (row - position) * RECORDING_COLUMNS
        for (x in 0 until RECORDING_COLUMNS) {
          if (!fixed[i + x]) continue
          val col = x / 2
          if (row >= y && row < y + h) coverage[col]++
          penalties[k][col] += 48 * n
          if (col > 0) penalties[k][col - 1] += 12 * n
          if (col < owners.lastIndex) penalties[k][col + 1] += 12 * n
        }
      }
      for (col in coverage.indices) if (coverage[col] * 4 >= 3 * h) blocked[col]++
    }
    // A wide, persistent floating surface covering the same document area
    // in every observation leaves a hole that cannot be reconstructed.
    if ((1..blocked.lastIndex).any { blocked[it - 1] == n && blocked[it] == n }) throw ImportFailure()
    var uncertain = 0
    for (col in owners.indices) {
      var best = Int.MAX_VALUE
      for (k in candidates.indices) {
        val local = y + h / 2 - candidates[k].position
        val centerCost = abs(2 * local - viewport) * h * n / viewport
        val score = penalties[k][col] + centerCost
        if (score < best) {
          owners[col] = k
          best = score
        }
      }
      if (contested[col] > n * (n - 1) / 3 && best >= h * 10 * (n - 1)) uncertain++
    }
    // No consistent observation of most of this line, e.g. an overlay
    // spanning the entire overlap. Do not substitute a different document.
    if (uncertain > owners.size * 2 / 3 && !sameTexture(candidates, y, h)) {
      if (n == 2 && revealsFooter(candidates[0], candidates[1], y, h)) owners.fill(1)
      else throw ImportFailure()
    }
    return owners
  }

  // A translucent footer can be counted as moving content. When only two
  // views cover a disputed strip, require a clear transition from document
  // motion above it to screen-fixed pixels below it. Use the unobscured view.
  private fun revealsFooter(a: RecordingView, b: RecordingView, y: Int, h: Int): Boolean {
    val row = y - a.position
    val delta = b.position - a.position
    if (row < viewport * 5 / 6 || delta < viewport / 32 ||
        (b.position != views.last().position && row - delta + h > viewport * 7 / 8) ||
        row - delta - viewport / 8 < body.first) return false
    fun agrees(start: Int, end: Int, stationary: Boolean): Boolean {
      if (end - start < viewport / 32) return false
      var votes = 0
      var contrary = 0
      var columns = 0L
      for (r in start until end step 2) {
        for (x in 0 until RECORDING_COLUMNS) {
          val i = r * RECORDING_COLUMNS + x
          val value = a.sample.value(i)
          val fixedError = abs(value - b.sample.value(i))
          val movingError = abs(value - b.sample.value(i - delta * RECORDING_COLUMNS))
          val error = if (stationary) fixedError else movingError
          val other = if (stationary) movingError else fixedError
          if (error <= 9 && other > 24) {
            votes++
            columns = columns or (1L shl x)
          } else if (other <= 9 && error > 24) contrary++
        }
      }
      return votes >= end - start && votes > 3 * contrary && columns.countOneBits() >= RECORDING_COLUMNS / 4
    }
    // Several strips can cross the same panel. Locate the transition in
    // screen coordinates, including when the last view owns the final footer.
    val first = maxOf(viewport * 5 / 6, body.first + delta + viewport / 8)
    return (row downTo first step max(1, viewport / 100)).any { edge ->
      agrees(edge - viewport / 8, edge - viewport / 40, false) &&
        agrees(edge + h, min(viewport, edge + viewport / 16), true)
    }
  }

  // High-rate recordings can have strong quantization noise. Only override
  // the color veto if every view still agrees on detailed, signed texture.
  private fun sameTexture(views: List<RecordingView>, y: Int, h: Int): Boolean {
    val first = views.first()
    val pixels = h * (RECORDING_COLUMNS - 1)
    for (k in 1 until views.size) {
      val other = views[k]
      var left = 0L
      var right = 0L
      var dot = 0L
      var error = 0L
      for (row in y until y + h) {
        val a = (row - first.position) * RECORDING_COLUMNS
        val b = (row - other.position) * RECORDING_COLUMNS
        for (x in 1 until RECORDING_COLUMNS) {
          val u = first.sample.value(a + x)
          val v = other.sample.value(b + x)
          val du = u - first.sample.value(a + x - 1)
          val dv = v - other.sample.value(b + x - 1)
          left += du * du
          right += dv * dv
          dot += du * dv
          error += (u - v) * (u - v)
        }
      }
      if (error > pixels * 28L * 28 || min(left, right) < pixels * 32L * 32 ||
          dot < .88 * kotlin.math.sqrt(left.toDouble() * right)) return false
    }
    return true
  }
}

internal fun movingRows(views: List<RecordingView>): IntRange {
  val viewport = views.first().sample.height
  // Locate the stationary margins using changes at *screen* coordinates.
  // Compare spatially distinct observations, not consecutive timestamps:
  // otherwise long pauses would look like fixed toolbars.
  val distinct = views.distinctBy { it.position }
  val pairs = distinct.zipWithNext()
  val votes = IntArray(viewport)
  for ((a, b) in pairs) {
    val minimum = max(1, min(4, (b.position - a.position) / 3))
    for (y in votes.indices) {
      val base = y * RECORDING_COLUMNS
      var changed = 0
      for (x in 0 until RECORDING_COLUMNS) {
        if (abs(a.sample.value(base + x) - b.sample.value(base + x)) > 22 && ++changed >= minimum) {
          votes[y]++
          break
        }
      }
    }
  }
  val threshold = max(1, (pairs.size + 2) / 3)
  val band = max(3, viewport / 120)
  fun boundary(indices: IntProgression): Int {
    var run = 0
    for (i in indices) {
      run = if (votes[i] >= threshold) run + 1 else 0
      if (run >= band) return i
    }
    throw ImportFailure()
  }
  val top = boundary(votes.indices)
  val bottom = boundary(votes.indices.reversed())
  if (bottom - top < viewport / 4) throw ImportFailure()
  return top..bottom
}
