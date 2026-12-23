package app.miraclescroll.importflow

import kotlin.coroutines.cancellation.CancellationException

/**
 * Keep a spatially bounded run, regardless of playback duration. Flush each
 * connected run at the spatial budget, sharing its last frame with the next
 * run. At a verified feed revision only the unchanged upper body is shared.
 * The caller journals emitted windows before feeding the next frame.
 */
class RecordingStream {
  private var check: (() -> Unit)? = null
  private fun tracker() = RecordingTrack(32L shl 20) { check?.invoke() }
  private var active: RecordingTrack? = tracker()
  private var previous: Long? = null
  private var viewport = 0
  private var span = 0
  private var anchor = 0L
  private var revisedBottom: Long? = null
  private var revisionStart: Long? = null

  var width = 0
    private set
  var height = 0
    private set
  var top = 0L
    private set

  @Throws(ImportFailure::class, CancellationException::class)
  fun observe(sample: RecordingSample, isCancelled: () -> Boolean): RecordingWindow? =
    consume(isCancelled) { track, poll ->
      if (previous == null) {
        width = sample.width
        viewport = sample.height
        if (width !in 96..8192 || viewport !in 96..8192 || width.toLong() * viewport > 10_000_000)
          throw ImportFailure()
        // Bound both retained luma (spatial bins) and the local color canvas.
        // Allow for up to one more decoded scroll step beyond this threshold.
        span = minOf(6 * viewport, 10_000, maxOf(viewport / 2, 12_582_912 / width - viewport))
      } else if (sample.width != width || sample.height != viewport || sample.timeUs <= previous!!) {
        throw ImportFailure()
      }
      previous = sample.timeUs
      track.observe(sample)
      val revision = track.revision
      if (revision != null) {
        val window = flush(track, revision.before.sample, poll)
        // Only the verified prefix is shared across this change.
        // Earlier windows may already have written part of the obsolete footer.
        revisedBottom = anchor + viewport
        revisionStart = anchor + revision.splice
        active = tracker().also {
          it.continueFrom(track)
          it.observe(revision.loaded)
          revision.bridge?.let { bridge -> it.observe(bridge.sample) }
          it.observe(sample)
        }
        window
      } else if (!track.atBoundary(span)) {
        active = track
        null
      } else {
        val window = flush(track, sample, poll)
        active = tracker().also {
          it.continueFrom(track, top + height - anchor - viewport)
          it.observe(sample)
        }
        window
      }
    }

  @Throws(ImportFailure::class, CancellationException::class)
  fun finish(isCancelled: () -> Boolean): RecordingWindow? =
    consume(isCancelled) { track, poll ->
      val tail = flush(track, null, poll)
      // Already journaled windows cannot be shortened by either raster writer.
      // Never leave the previous footer below a partially rewritten feed.
      if (revisedBottom != null) throw ImportFailure()
      tail
    }

  private fun consume(
    isCancelled: () -> Boolean, operation: (RecordingTrack, () -> Unit) -> RecordingWindow?
  ): RecordingWindow? {
    val track = active ?: throw ImportFailure()
    active = null
    val poll = importCancellationCheck(isCancelled)
    check = poll
    try {
      poll()
      val window = operation(track, poll)
      poll()
      return window
    } catch (error: Exception) {
      active = null
      throw error
    } finally {
      check = null
    }
  }

  private fun flush(track: RecordingTrack, next: RecordingSample?, poll: () -> Unit): RecordingWindow? {
    val views = track.finishWindow(poll, next != null)
    if (views.isEmpty()) return null
    val origin = if (track.continuation) {
      val shared = views.firstOrNull { it.sourceIndex == 0 } ?: throw ImportFailure()
      anchor - shared.position
    } else 0L
    if (next != null) {
      val endpoint = views.firstOrNull { it.sample === next } ?: throw ImportFailure()
      anchor = origin + endpoint.position
    }

    val rows = viewport + views.last().position
    val bottom = origin + rows
    val oldBottom = revisedBottom ?: (top + height)
    if (height != 0 && origin >= top && bottom <= oldBottom) return null
    // A revised suffix starts at the first changed row. Ordinary extensions
    // replace half the shared viewport to remove interior fixed toolbars.
    val seam = revisionStart ?: (oldBottom - viewport / 2)
    val start = if (height == 0 || origin < top) 0 else (seam - origin).toInt()
    if (bottom > oldBottom) revisionStart = null
    val end = if (height == 0 || bottom > oldBottom) rows else (top - origin).toInt() + viewport / 2
    if (start < 0 || end > rows || start >= end) throw ImportFailure()
    val previousEnd = top + height
    top = minOf(top, origin)
    val total = maxOf(previousEnd, bottom) - top
    revisedBottom = maxOf(oldBottom, bottom).takeIf { it < previousEnd }
    if (total > Int.MAX_VALUE) throw ImportFailure()
    height = total.toInt()
    val plan = recordingPlan(views, poll, start, end)
    val hashes = views.associate { it.sample.timeUs to it.sample.luma.contentHashCode() }
    return RecordingWindow(plan, origin, start, end, plan.pages.associate { it.timeUs to hashes.getValue(it.timeUs) })
  }
}

/** Write local rows [start, end) at global output row origin - stream.top + start. */
class RecordingWindow internal constructor(
  val plan: ImportPlan, val origin: Long, val start: Int, val end: Int,
  internal val hashes: Map<Long, Int>
) {
  fun matches(sample: RecordingSample): Boolean =
    plan.width == sample.width && hashes[sample.timeUs] == sample.luma.contentHashCode()

  fun encode(): ByteArray = WindowCodec.encode(this)
}
