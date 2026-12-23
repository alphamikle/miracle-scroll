package app.miraclescroll.importflow

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class RecordingView(
  val sample: RecordingSample, val position: Int, val still: Boolean = false, val steady: Int = 0,
  val translucent: Boolean = false, val sourceIndex: Int = -1
)

/**
 * Keep a reference over many frames to avoid integrating small errors during slow
 * motion. A foreign segment may be ignored only if we subsequently match back into
 * the original coordinate system. Never concatenate independently measured runs.
 */
class RecordingTrack(private val budget: Long, private val checkActive: () -> Unit = {}) {
  // A continuation must stay in the coordinate system of its shared first frame.
  internal var continuation = false
    private set

  private var priorExtent = 0L

  internal fun continueFrom(previous: RecordingTrack, priorExtent: Long = 0L) {
    this.priorExtent = priorExtent
    continuation = true
    opening = previous.opening
  }

  internal fun atBoundary(span: Int): Boolean =
    !disconnected && detached == null && document?.atBoundary(span) == true

  // Short bitmap imports can retry through the window journal on a verified revision.
  val hasRevision get() = revision != null
  internal var revision: RecordingRevision? = null
    private set
  private var beforeLoad: RecordingView? = null
  private var pendingLoad: RecordingRevision? = null

  internal var observedCount = 0
    private set
  private var document: Run? = null
  private var detached: Run? = null
  private var opening: RecordingSample? = null
  private var disconnected = false

  @Throws(ImportFailure::class)
  fun observe(sample: RecordingSample) {
    if (observedCount == Int.MAX_VALUE) throw ImportFailure()
    val index = observedCount++
    val primary = document
    if (primary == null) {
      document = Run(sample, index)
      return
    }
    if (primary.add(sample, index)) {
      detached?.let { primary.reconcile(it) }
      detached = null
      disconnected = false
      return
    }
    beforeLoad = null
    pendingLoad = null
    val candidate = detached
    if (candidate != null && candidate.add(sample, index)) {
      if (!continuation && !primary.moving && candidate.moving) {
        // A recording can begin on a detailed launcher or in another app.
        // Keep its identity for verifying the return, never its pixels.
        if (primary.unresolvedPage) {
          opening = primary.stationarySample() ?: throw ImportFailure()
        }
        document = candidate
        detached = null
        disconnected = false
      }
      return
    }
    // Do not forget an unbridged document just because a later frame
    // happens to match the opening screen. Only a proven return can clear it.
    if (candidate?.unresolvedPage == true) disconnected = true
    detached = Run(sample, index)
  }

  @Throws(ImportFailure::class)
  fun finish(checkActive: () -> Unit): List<RecordingView> = finishWindow(checkActive, false)

  internal fun finishWindow(checkActive: () -> Unit, intermediate: Boolean): List<RecordingView> {
    val run = document ?: throw ImportFailure()
    if ((!continuation && !run.moving) || disconnected) throw ImportFailure()
    val end = detached
    if (end?.unresolvedPage == true) {
      val last = end.stationarySample() ?: throw ImportFailure()
      // A held unrelated page can also be the far side of a missed jump.
      // Only discard it when it is the screen that preceded the scroll.
      if (opening?.offset(last) != 0) throw ImportFailure()
    }
    if (continuation && run.stationary) return emptyList()
    val prefix = if (intermediate) revision?.let { run.prefix(it.before) } else null
    if (prefix?.stationary == true) return emptyList()
    return (prefix ?: run).views(checkActive, !continuation && opening != null, intermediate)
  }

  private inner class Run(first: RecordingSample, index: Int) {
    private val height = first.height
    private val bin = max(4, height / 11)
    private var anchor = RecordingView(first, 0, sourceIndex = index)
    private var previousAnchor: RecordingView? = null
    private var latest = anchor
    private var low = anchor
    private var high = anchor
    private val samples = mutableMapOf<Int, RecordingView>()
    private val bridges = mutableMapOf<Int, RecordingView>()
    private val pauses = mutableMapOf<Int, RecordingView>()
    private val edgeDepth = bin * 2
    private val edgeSamples = mutableMapOf<Int, RecordingView>()
    private var lowHold: RecordingView? = null
    private var highHold: RecordingView? = null
    private var settledFrames = 1
    private var returning = false
    private var stationarySince = first.timeUs
    private var settledBottom: RecordingView? = null
    private var beforeGap: RecordingView? = null
    private val bytesPerView = height * (RECORDING_COLUMNS + 20L)

    val stationary get() = high.position == low.position

    // A reconciled reverse pass can extend the document with the current
    // frame in its interior. Flush immediately, keeping that frame as anchor.
    fun atBoundary(span: Int) = high.position - low.position >= span

    val moving get() = high.position - low.position >= max(12, height / 12)

    val unresolvedPage get() = moving || (low.sample.hasContent && latest !== low)

    fun stationarySample(): RecordingSample? {
      if (high.position != low.position || settledFrames < 3) return null
      return pauses.values.maxByOrNull { it.steady }?.sample
    }

    init {
      samples[0] = anchor
    }

    fun add(sample: RecordingSample, index: Int): Boolean {
      val connected = this === document && detached == null && !disconnected
      val atEnd = latest.position == high.position && latest.position >= priorExtent && (moving || continuation)
      val atStop = connected && latest.still && (atEnd || high.position - latest.position >= height / 8)
      val position = locate(sample) ?: run {
        if (!atStop || pendingLoad != null || sample.sharedPrefixEnd((beforeLoad ?: latest).sample) == 0)
          return false
        latest.position
      }
      settledFrames = if (abs(position - latest.position) <= 1) settledFrames + 1 else 1
      // Scrolling may have stopped while a finger marker is still fading.
      // Rank by consecutive stable observations, not by a fixed wait time.
      val steady = if (position == latest.position && sample.stableBody(latest.sample)) latest.steady + 1 else 0
      val current = RecordingView(sample, position, settledFrames >= 3, steady, sourceIndex = index)
      // Reconciliation can promote a stretched intermediate frame to the
      // furthest position and evict the last rigid view from its spatial bin.
      if (this === document && detached != null && latest === high) beforeGap = high
      if (connected) observeRevision(current, atStop)
      if (position > high.position) returning = true
      // An elastic turn can sit at the same pixel for several decoded frames.
      // A sustained pause at the extreme, unlike a short plateau, is a deliberate visit.
      else if (position > latest.position + 2 ||
          (position == high.position && sample.timeUs - high.sample.timeUs >= 150_000L)) returning = false
      // A later swipe back can end far from the elastic turn. Remember the
      // first sustained stop after it, while the peak is still an unheld
      // extreme. A subsequent visit beyond that stop invalidates it.
      if (position != latest.position) stationarySince = sample.timeUs
      if (position > (settledBottom?.position ?: Int.MAX_VALUE)) settledBottom = null
      if (returning && settledBottom == null && current.still &&
          high.position - position in 2..height / 6 &&
          stationarySince - high.sample.timeUs in 1L..1_000_000L &&
          sample.timeUs - stationarySince >= 150_000L) {
        settledBottom = current
      }
      // The last frame before a large jump may be the only one with enough
      // overlap. A bin centered slightly earlier must not displace that frame.
      if (abs(position - latest.position) >= height / 3) {
        val key = (latest.position + bin / 2).floorDiv(bin)
        if (samples[key]?.sourceIndex != latest.sourceIndex) bridges[key] = latest
      }
      latest = current
      if (abs(position - anchor.position) >= bin * 2) {
        previousAnchor = anchor
        anchor = current
      }
      // Until both regions move together, a pinned sheet can masquerade as
      // a replacement. Keep tracking it without evicting unobscured views
      // of the already captured interior. Never skip a new extreme.
      if (position !in (low.position + 1) until high.position || (beforeLoad == null && pendingLoad == null))
        retain(current)
      return true
    }

    private fun observeRevision(current: RecordingView, atStop: Boolean) {
      if (current.position == latest.position) {
        if (pendingLoad != null) return
        if (current.steady == 0 && atStop) {
          val before = beforeLoad ?: latest
          beforeLoad = before.takeIf { current.sample.sharedPrefixEnd(it.sample) > 0 }
        }
        return
      }
      // Wait through loading animations and use the last stationary frame.
      val update = pendingLoad ?: beforeLoad?.let {
        RecordingRevision(it, latest.sample, atEnd = it.position == high.position && it.position >= priorExtent)
      } ?: return
      beforeLoad = null
      pendingLoad = null
      val shift = current.position - update.before.position
      if (current.position < latest.position || shift !in 1..height / 2) return
      // Establish motion while the two views still have broad overlap.
      // Keep that bridge until a full eighth of a viewport of new rows
      // is visible below the old screen, excluding bottom controls.
      if (update.bridge == null) {
        if (shift > height / 3) return
        // With a tall replacement the old text can scroll behind the
        // header before the usual one-sixth viewport displacement.
        val travel = min(height / 6, (update.splice - height / 8) / 3)
        if (shift < travel || !update.continues(current.sample, shift)) {
          pendingLoad = update
          return
        }
        if (shift < height / 4) update.bridge = current
      }
      if (shift < height / 4) {
        pendingLoad = update
        return
      }
      update.bridge?.let { bridge ->
        val travel = bridge.sample.videoOffset(current.sample) ?: return
        if (abs(bridge.position + travel - current.position) > 1) return
      }
      // At the furthest captured row there is no earlier continuation to
      // discard. Verify the full travel directly from the loaded frame.
      if (update.atEnd) {
        val travel = update.loaded.videoOffset(current.sample) ?: return
        if (abs(travel - shift) <= 1) revision = update
        return
      }
      // A new inline image travels too. Check the newly exposed rows against
      // the previous visit before discarding any of the captured document.
      val witness = samples.values.asSequence().filter {
        it.sourceIndex < update.before.sourceIndex &&
          it.position - update.before.position in height / 3..height * 3 / 4
      }.minByOrNull { abs(it.position - update.before.position - height / 2) } ?: return
      if (update.replacesContinuation(current, witness)) revision = update
    }

    // Re-register the prefix without the obsolete (possibly stretched) peak.
    // Position zero is the shared frame even when the stop lies above it.
    fun prefix(stop: RecordingView): Run {
      val first = samples.getValue(0)
      val prefix = Run(first.sample, first.sourceIndex)
      val limit = max(0, stop.position)
      fun keep(view: RecordingView) = view.position <= limit && view.sourceIndex <= stop.sourceIndex
      for (view in stored() + pauses.values) if (keep(view)) prefix.retain(view)
      prefix.bridges.putAll(bridges.filterValues(::keep))
      prefix.retain(stop)
      prefix.latest = stop
      return prefix
    }

    // A reverse pass can close a previously unobserved gap. The returning
    // frame must match both coordinate systems. An unrelated interlude has
    // no such match and contributes no pixels.
    fun reconcile(other: Run) {
      val shared = other.locate(latest.sample) ?: return
      val translation = latest.position - shared
      if (other.low.position + translation >= low.position &&
          other.high.position + translation <= high.position) return

      // Check all nearby witnesses before extending either end. Keep the
      // live tracking reference at the return frame, not the remote extreme.
      val retained = (other.stored() + other.latest).distinctBy { it.sample.timeUs }
      var confirmed = false
      for (view in retained) {
        val expected = shared - view.position
        if (abs(expected) > view.sample.maxTravel) continue
        checkActive()
        val match = view.sample.videoOffset(latest.sample) ?: continue
        if (abs(match - expected) > 3) throw ImportFailure()
        confirmed = true
      }
      if (!confirmed) throw ImportFailure()
      val covered = low.position..high.position
      for (view in retained) {
        checkActive()
        val position = view.position + translation
        if (position !in covered) retain(view.copy(position = position))
      }
    }

    private fun retain(current: RecordingView) {
      val position = current.position
      if (position < low.position) {
        low = current
        lowHold = null
      } else if (position == low.position) lowHold = current
      if (position > high.position) {
        settledBottom = null
        high = current
        highHold = null
      } else if (position == high.position) highHold = current

      val key = (position + bin / 2).floorDiv(bin)
      val old = samples[key]
      if (old == null || abs(position - key * bin) < abs(old.position - key * bin)) {
        samples[key] = current
      }
      // A notification during a later pause must not evict the original
      // observation used for ordinary document voting.
      if (current.still && current.steady > (pauses[key]?.steady ?: -1)) {
        if (key in pauses || pauses.size < budget / bytesPerView / 4) pauses[key] = current
      }
      // Near the ends a small shift can be the only unobscured view of
      // pixels hidden behind a floating button. Preserve finer spacing there.
      edgeSamples.values.removeAll { it.position - low.position > edgeDepth && high.position - it.position > edgeDepth }
      if (position - low.position <= edgeDepth || high.position - position <= edgeDepth) {
        val finer = max(1, bin / 4)
        val edge = (position + finer / 2).floorDiv(finer)
        val previous = edgeSamples[edge]
        if (previous == null || abs(position - edge * finer) < abs(previous.position - edge * finer)) {
          edgeSamples[edge] = current
        }
      }
      val extra = if (beforeGap == null) 0 else 1
      while ((samples.size + edgeSamples.size + pauses.size + bridges.size + 6 + extra) * bytesPerView > budget) {
        when {
          pauses.isNotEmpty() -> pauses.remove(pauses.keys.first())
          bridges.isNotEmpty() -> bridges.remove(bridges.keys.first())
          else -> throw ImportFailure()
        }
      }
    }

    private fun locate(sample: RecordingSample): Int? {
      val position = matchPosition(sample) ?: return null
      if (abs(position - latest.position) < height / 2 || previousAnchor == null) return position
      // A repeated title can match a narrow overlap a whole card away.
      // Override a jump only when two distinct references agree on a
      // nearby position and the latest frame confirms it across the body.
      val votes = mutableListOf<Pair<Int, Int>>()
      for (ref in listOfNotNull(previousAnchor, latest) + samples.values) {
        if (ref === anchor || abs(ref.position - latest.position) > height / 2) continue
        checkActive()
        val shift = ref.sample.videoOffset(sample) ?: continue
        val alternate = ref.position + shift
        val step = alternate - latest.position
        if (abs(step) !in 1..height / 8 || abs(shift) > height / 2) continue
        if (votes.any { (at, vote) -> abs(at - ref.position) >= height / 16 && abs(vote - alternate) <= 1 } &&
            latest.sample.agreesAcrossBody(sample, step)) return alternate
        votes += ref.position to alternate
      }
      return position
    }

    private fun RecordingSample.agreesAcrossBody(next: RecordingSample, step: Int): Boolean {
      val start = (height / 6 + max(0, step)) * RECORDING_COLUMNS
      val end = (height * 5 / 6 + min(0, step)) * RECORDING_COLUMNS
      var error = 0L
      for (i in start until end) error += abs(value(i) - next.value(i - step * RECORDING_COLUMNS))
      return error <= (end - start) * 6L
    }

    private fun matchPosition(sample: RecordingSample): Int? {
      val fromAnchor = anchor.sample.videoOffset(sample)
      if (fromAnchor != null) return anchor.position + fromAnchor
      if (latest !== anchor) {
        val fromLatest = latest.sample.videoOffset(sample)
        if (fromLatest != null) return latest.position + fromLatest
      }
      // With sparse frame rates the first match at the bottom can already
      // be stretched. Re-register the resting frame from the prior anchor,
      // but only when the displaced peak exhibits the elastic row pattern.
      val previous = previousAnchor
      if (previous != null && anchor === high && previous.position < anchor.position &&
          sample.timeUs - anchor.sample.timeUs in 1L..1_000_000L) {
        val offset = previous.sample.videoOffset(sample)
        if (offset != null) {
          val position = previous.position + offset
          if (anchor.sample.stretchedAbove(sample, anchor.position - position, checkActive)) return position
        }
      }
      // On a reversal or a return from another app the last frame can be
      // contaminated. Try the nearest spatial reference away from it.
      val key = (latest.position + bin / 2).floorDiv(bin)
      val backup = samples[key - 2] ?: samples[key + 2]
      if (backup != null && backup !== anchor && backup !== latest) {
        backup.sample.offset(sample)?.let { return backup.position + it }
      }
      return relocate(sample)
    }

    // A seek can jump over many screens in either direction. Search the
    // retained spatial index only after local tracking fails. Two separated
    // references must independently agree, and a competing location vetoes
    // the result. Never extend either end of the document via a global match.
    private fun relocate(sample: RecordingSample): Int? {
      if (!sample.hasContent || high.position - low.position < height / 2) return null
      val references = (samples.values + low + high).distinctBy { it.position }.sortedBy { it.position }
      var previous = Int.MIN_VALUE
      var firstReference = 0
      var firstVote: Int? = null
      var sum = 0L
      var count = 0
      for (ref in references) {
        if (previous != Int.MIN_VALUE && ref.position - previous < bin * 3 / 2 && ref.position != high.position) continue
        previous = ref.position
        checkActive()
        val shift = ref.sample.offset(sample, revisit = true) ?: continue
        val position = ref.position + shift
        if (position !in low.position - 2..high.position + 2) continue
        if (firstVote != null && abs(position - firstVote) > 2) return null
        if (firstVote == null) {
          firstVote = position
          firstReference = ref.position
        } else if (ref.position - firstReference < bin) continue
        sum += position
        count++
      }
      if (count < 2) return null
      return (sum.toDouble() / count).roundToInt().coerceIn(low.position, high.position)
    }

    private fun stored() =
      (samples.values + bridges.values + edgeSamples.values + listOfNotNull(low, lowHold, high, highHold))
        .distinctBy { it.sample.timeUs }

    private fun rapidReturn(base: List<RecordingView>, distance: Int): Boolean {
      if (latest.sample.timeUs - high.sample.timeUs !in 1L..100_000L) return false
      if (base.none { high.sample.timeUs - it.sample.timeUs in 1L..100_000L &&
          high.position - it.position >= height / 5 }) return false
      val reverse = high.sample.videoOffset(latest.sample) ?: return false
      return abs(reverse + distance) <= 1
    }

    fun views(checkActive: () -> Unit, entered: Boolean, intermediate: Boolean): List<RecordingView> {
      val base = (if (intermediate) (stored() + latest).distinctBy { it.sample.timeUs } else stored())
        .sortedBy { it.position }
      val layered = RecordingBands.detect(base)
      val stops = pauses.values.sortedBy { it.position }
      val translucent = !layered && RecordingBands.translucent(stops, checkActive)
      val retained = if (layered || translucent) (base + stops).distinctBy { it.sample.timeUs } else base
      // A compressed flick may end on the very first frame after the bounce.
      // Without a hold, require both a rapid approach and a direct reverse
      // match against the peak. Never remove rows containing new detail.
      val candidate = if (intermediate) null else settledBottom ?: latest.takeIf {
        val distance = high.position - it.position
        returning && distance in 2..height / 6 && (settledFrames >= 2 || rapidReturn(base, distance))
      }
      // A held return can also resolve a non-rigid overscroll. Never render
      // the warped peak. The settled frame must still pass the ordinary
      // registration against the preceding document views below.
      val rebound = candidate?.takeIf { stop ->
        if (stop.position <= low.position || (continuation && stop.position < 0)) return@takeIf false
        val distance = high.position - stop.position
        val rigid = stop === latest || high.sample.videoOffset(stop.sample)?.let { abs(distance + it) <= 1 } == true
        (rigid && RecordingBands.emptyTail(base, high, stop)) ||
          (stop === settledBottom && high.sample.stretchedAbove(stop.sample, distance, checkActive))
      } ?: stops.lastOrNull { stop ->
        // At high frame rates the user can swipe back before the usual
        // hold timeout. Require actual non-rigid stretch and a stable view
        // of the resting edge. Keep both shared window anchors intact.
        val distance = high.position - stop.position
        stop.steady >= 2 && distance in 2..height / 10 &&
          stop.position > low.position && (!continuation || stop.position > 0) &&
          (!intermediate || stop.position > latest.position) &&
          stop.sample.timeUs - high.sample.timeUs in 1L..1_000_000L &&
          high.sample.stretchedAbove(stop.sample, distance, checkActive)
      } ?: beforeGap?.takeIf { stop ->
        // A second swipe can begin before even one stationary frame. Use
        // the pre-fling edge only for a verified non-rigid peak on return.
        val distance = high.position - stop.position
        distance in 2..height / 10 && latest.position < stop.position &&
          stop.position > low.position && (!continuation || stop.position > 0) &&
          high.sample.timeUs - stop.sample.timeUs in 1L..1_000_000L &&
          high.sample.stretchedAbove(stop.sample, distance, checkActive)
      }
      val endpoint = rebound?.let { stop -> stops.lastOrNull { it.position == stop.position } ?: stop } ?: high
      // A sheet settling into place can move a few pixels before any swipe.
      val start = stops.firstOrNull()?.takeIf { entered && translucent &&
        it.position - low.position in 1..height / 100 && it.sample.timeUs > low.sample.timeUs }
      val ordered = (retained.filter { (start == null || it.position > start.position) &&
        (rebound == null || it.position < endpoint.position) } + listOfNotNull(start, endpoint.takeIf { rebound != null }))
        .sortedBy { it.position }
      // Independently validate each spatial seam, including visits out of
      // chronological order. Tracking continuity alone is not seam evidence.
      val result = mutableListOf(ordered.first())
      val offsets = mutableListOf(0.0)
      for (view in ordered.drop(1)) {
        checkActive()
        // Re-register against several independent neighbors. An overlap must
        // still have a unique match. Only minor rounding drift is correctable.
        val estimates = mutableListOf<Double>()
        for (i in result.lastIndex downTo max(0, result.size - 5)) {
          val prev = result[i]
          val distance = view.position - prev.position
          if (distance > prev.sample.maxTravel) break
          val match = prev.sample.videoOffset(view.sample) ?: continue
          if (abs(match - distance) > 3) continue
          estimates += offsets[i] + prev.sample.refinedOffset(view.sample, match)
          if (estimates.size == 3) break
        }
        if (estimates.isEmpty()) continue
        estimates.sort()
        if (estimates.last() - estimates.first() > 1.25) continue
        val measured = estimates.average()
        if (measured < offsets.last() - .5) continue
        result += view
        offsets += max(measured, offsets.last())
      }
      if (result.last().position != endpoint.position) throw ImportFailure()
      return result.mapIndexed { i, v -> v.copy(position = offsets[i].roundToInt(), translucent = translucent) }
    }
  }
}
