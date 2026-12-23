package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object RecordingStitcher {
  /** The caller owns the returned bitmap. No decoded data leaves this process. */
  suspend fun stitch(context: Context, uri: Uri, access: ImportAccess = context.importAccess(0), progress: (Float) -> Unit): Bitmap {
    return retryReorderedOutput(progress) { rejectedDecoder, report ->
      decode(context, uri, access, rejectedDecoder, report)
    }
  }

  // Only use the legacy bitmap path when there is room for a second,
  // watermarked copy. Tests can set bitmapBudget to zero to exercise disk IO.
  suspend fun save(
    context: Context, uri: Uri, access: ImportAccess, beginCommit: () -> Unit = {},
    bitmapBudget: Long = minOf(48L shl 20, Runtime.getRuntime().maxMemory() / 5),
    progress: (Float) -> Unit
  ): Uri = retryReorderedOutput(progress) { rejected, report ->
    val owner = checkNotNull(currentCoroutineContext()[Job])
    val checkActive = {
      owner.ensureActive()
      access.checkAccess()
    }
    checkActive()
    val small = if (bitmapBudget <= 0) null else try {
      decode(context, uri, access, rejected, { report(it * .93f) }, bitmapBudget)
    } catch (_: NeedsStream) {
      null
    }
    if (small != null) {
      try {
        ImportEngine.saveBitmap(context, small, beginCommit, checkActive, report)
      } finally {
        small.recycle()
      }
    } else {
      checkActive()
      // The caller is already on IO. Finish decoding (including EOS and PTS
      // validation) before opening a pending MediaStore item.
      val decoder = RecordingDecoder(context, uri, access, { owner.ensureActive() }, owner, rejected)
      RecordingSpool.save(context, decoder, owner, beginCommit, checkActive, report)
    }
  }

  private class NeedsStream : Exception()

  // A late frame invalidates the sampled trajectory. Discard the entire attempt
  // and run both passes on the same alternative codec, at most once.
  internal suspend fun <T> retryReorderedOutput(
    progress: (Float) -> Unit, attempt: suspend (String?, (Float) -> Unit) -> T
  ): T {
    var reached = -1f
    val report: (Float) -> Unit = { value ->
      if (value > reached) {
        reached = value
        progress(value)
      }
    }
    return try {
      attempt(null, report)
    } catch (failure: RecordingDecoder.ReorderedOutput) {
      currentCoroutineContext().ensureActive()
      try {
        attempt(failure.decoderName, report)
      } catch (_: RecordingDecoder.ReorderedOutput) {
        throw ImportFailure()
      }
    }
  }

  private suspend fun decode(
    context: Context, uri: Uri, access: ImportAccess, rejectedDecoder: String?, progress: (Float) -> Unit,
    bitmapBudget: Long? = null
  ): Bitmap {
    var pending: Bitmap? = null
    try {
      withContext(Dispatchers.Default) {
        val check = { ensureActive() }
        val decoder = RecordingDecoder(context, uri, access, check,
          checkNotNull(coroutineContext[Job]), rejectedDecoder)
        val heap = Runtime.getRuntime().maxMemory()
        val track = RecordingTrack(minOf(32L shl 20, heap / 10), check)
        // During a flick a single intermediate frame may be the only overlap.
        decoder.read({ _, remainingUs ->
          // Duration only selects the implementation. RecordingDecoder checks
          // the entitlement independently on every pass and decoded timestamp.
          if (bitmapBudget != null && remainingUs > 10_000_000L) throw NeedsStream()
          true
        }) { sample, fraction ->
          try {
            track.observe(sample)
          } catch (error: ImportFailure) {
            // A fast flick can exhaust the bounded tracker even on a short clip.
            if (bitmapBudget != null) throw NeedsStream()
            throw error
          }
          progress(.58f * fraction)
        }
        check()
        val views = track.finish(check)
        val mosaic = RecordingMosaic(views)
        val bytes = mosaic.width.toLong() * mosaic.height * 4
        if (bitmapBudget != null && (bytes > bitmapBudget || mosaic.height > 16_384)) throw NeedsStream()
        if (bytes !in 1L..minOf(192L shl 20, heap / 2)) throw ImportFailure()
        val plan = mosaic.plan(check).toMutableMap()
        val byTime = views.associateBy { it.sample.timeUs }
        progress(.62f)
        check()
        val bitmap = Bitmap.createBitmap(mosaic.width, mosaic.height, Bitmap.Config.ARGB_8888)
        pending = bitmap
        val bands = if (mosaic.fades.isEmpty()) null else RecordingBandRenderer(bitmap, mosaic.fades)
        val scratch = IntArray(mosaic.width * mosaic.step)
        // Use a second sequential pass instead of retaining full-size frames or
        // seeking to approximate keyframes. A changed source invalidates the plan.
        decoder.read({ pts, _ -> pts in plan }) { sample, fraction ->
          val view = byTime.getValue(sample.timeUs)
          if (!sample.luma.contentEquals(view.sample.luma)) throw ImportFailure()
          decoder.loadColor()
          bands?.observe(view, decoder)
          for (patch in plan.remove(sample.timeUs) ?: throw ImportFailure()) {
            check()
            decoder.pixels(patch.x, patch.y - view.position, patch.width, patch.height, scratch)
            bitmap.setPixels(scratch, 0, patch.width, patch.x, patch.y, patch.width, patch.height)
          }
          progress(.62f + .37f * fraction)
        }
        if (plan.isNotEmpty()) throw ImportFailure()
        bands?.finish(check)
        check()
        progress(1f)
      }
      return checkNotNull(pending).also { pending = null }
    } catch (error: NeedsStream) {
      throw error
    } catch (error: CancellationException) {
      throw error
    } catch (error: RecordingDecoder.ReorderedOutput) {
      throw error
    } catch (error: ImportRestricted) {
      throw error
    } catch (_: Exception) {
      throw ImportFailure()
    } catch (_: OutOfMemoryError) {
      if (bitmapBudget != null) throw NeedsStream()
      throw ImportFailure()
    } finally {
      pending?.recycle()
    }
  }
}
