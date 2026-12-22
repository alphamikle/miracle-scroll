package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object RecordingStitcher {
  /** The caller owns the returned bitmap. No decoded data leaves this process. */
  suspend fun stitch(context: Context, uri: Uri, access: ImportAccess = context.importAccess(0), progress: (Float) -> Unit): Bitmap {
    var pending: Bitmap? = null
    try {
      withContext(Dispatchers.Default) {
        val check = { ensureActive() }
        val decoder = RecordingDecoder(context, uri, access, check, checkNotNull(coroutineContext[kotlinx.coroutines.Job]))
        val heap = Runtime.getRuntime().maxMemory()
        val track = RecordingTrack(minOf(32L shl 20, heap / 10), check)
        var last: Long? = null
        // Include the final sample even if recording stops mid-fling.
        val intervalUs = 30_000L
        decoder.read({ pts, remaining -> remaining <= intervalUs || last?.let { pts - it >= intervalUs } != false }) { sample, fraction ->
          last = sample.timeUs
          track.observe(sample)
          progress(.58f * fraction)
        }
        check()
        val views = track.finish(check)
        val mosaic = RecordingMosaic(views)
        val bytes = mosaic.width.toLong() * mosaic.height * 4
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
    } catch (error: CancellationException) {
      throw error
    } catch (error: ImportRestricted) {
      throw error
    } catch (_: Exception) {
      throw ImportFailure()
    } catch (_: OutOfMemoryError) {
      throw ImportFailure()
    } finally {
      pending?.recycle()
    }
  }
}
