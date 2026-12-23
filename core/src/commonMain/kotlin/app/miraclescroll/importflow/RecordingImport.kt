package app.miraclescroll.importflow

import kotlin.coroutines.cancellation.CancellationException

/**
 * Single-use, sequential recording session. Feed samples in playback order.
 * Only retained spatial references carry an input index. The tracker budgets
 * 32 MiB of estimated samples per run, independent of elapsed video duration.
 * The output plan and temporary mosaic storage scale with document size.
 */
class RecordingImport {
  // The tracker lives across frames, but each cancellation callback belongs to one observation.
  private var observationCheck: (() -> Unit)? = null
  private var track: RecordingTrack? = RecordingTrack(32L shl 20) { observationCheck?.invoke() }
  private var previousTimeUs: Long? = null

  /** A failed observation ends the session. Retained luma must not be reused or modified. */
  @Throws(ImportFailure::class)
  fun observe(sample: RecordingSample) = observe(sample) { false }

  /** A cancelled observation also ends the session, even if tracking was only partially updated. */
  @Throws(ImportFailure::class, CancellationException::class)
  fun observe(sample: RecordingSample, isCancelled: () -> Boolean) {
    val active = track ?: throw ImportFailure()
    track = null
    val checkActive = importCancellationCheck(isCancelled)
    observationCheck = checkActive
    try {
      checkActive()
      val previous = previousTimeUs
      if (previous != null && sample.timeUs <= previous) throw ImportFailure(active.observedCount)
      active.observe(sample)
      checkActive()
      previousTimeUs = sample.timeUs
      track = active
    } finally {
      observationCheck = null
    }
  }

  /** Consume the session and release all references to the sampled frames. */
  @Throws(ImportFailure::class)
  fun finish(): ImportPlan = finish { false }

  /** Cancellation consumes the session just like a completed plan. */
  @Throws(ImportFailure::class, CancellationException::class)
  fun finish(isCancelled: () -> Boolean): ImportPlan {
    val track = this.track ?: throw ImportFailure()
    this.track = null
    val checkActive = importCancellationCheck(isCancelled)
    checkActive()
    return recordingPlan(track.finish(checkActive), checkActive)
  }
}

internal fun recordingPlan(
  views: List<RecordingView>, checkActive: () -> Unit, start: Int = 0,
  end: Int = views.last().position + views.last().sample.height
): ImportPlan {
  checkActive()
  val mosaic = RecordingMosaic(views)
  checkActive()
  val patches = mosaic.planRows(start, end, checkActive)
  val pages = views.mapNotNull { view ->
    checkActive()
    val time = view.sample.timeUs
    val pieces = patches[time] ?: return@mapNotNull null
    ImportPage(view.sourceIndex, time, view.position, pieces.map {
      ImportPatch(it.x, it.y - view.position, it.y, it.width, it.height)
    })
  }
  val fades = mosaic.fades.map {
    ImportFade(it.before.sourceIndex, it.after.sourceIndex, it.start, it.end)
  }
  checkActive()
  return ImportPlan(mosaic.width, mosaic.height, pages, fades)
}
