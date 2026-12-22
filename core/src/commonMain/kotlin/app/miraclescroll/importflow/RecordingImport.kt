package app.miraclescroll.importflow

/**
 * Single-use, sequential recording session. Feed samples in playback order.
 * Only retained spatial references carry an input index. The tracker budgets
 * 32 MiB of estimated samples per run, independent of elapsed video duration.
 * The output plan and temporary mosaic storage scale with document size.
 */
class RecordingImport {
  private var track: RecordingTrack? = RecordingTrack(32L shl 20)
  private var previousTimeUs: Long? = null

  /** A failed observation ends the session. Retained luma must not be reused or modified. */
  @Throws(ImportFailure::class)
  fun observe(sample: RecordingSample) {
    val active = track ?: throw ImportFailure()
    try {
      val previous = previousTimeUs
      if (previous != null && sample.timeUs <= previous) throw ImportFailure(active.observedCount)
      active.observe(sample)
      previousTimeUs = sample.timeUs
    } catch (failure: ImportFailure) {
      track = null
      throw failure
    }
  }

  /** Consume the session and release all references to the sampled frames. */
  @Throws(ImportFailure::class)
  fun finish(): ImportPlan {
    val track = this.track ?: throw ImportFailure()
    this.track = null
    val views = track.finish {}
    val mosaic = RecordingMosaic(views)
    val patches = mosaic.plan {}
    val pages = views.mapNotNull { view ->
      val time = view.sample.timeUs
      val pieces = patches[time] ?: return@mapNotNull null
      ImportPage(view.sourceIndex, time, view.position, pieces.map {
        ImportPatch(it.x, it.y - view.position, it.y, it.width, it.height)
      })
    }
    val fades = mosaic.fades.map {
      ImportFade(it.before.sourceIndex, it.after.sourceIndex, it.start, it.end)
    }
    return ImportPlan(mosaic.width, mosaic.height, pages, fades)
  }
}
