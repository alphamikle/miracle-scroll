package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import app.miraclescroll.util.FinalImageExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext


/** Propagate cancellation even when the worker is waiting for a remote provider. */
internal fun Context.openImport(uri: Uri, owner: Job): android.content.res.AssetFileDescriptor {
  owner.ensureActive()
  val signal = CancellationSignal()
  val opening = Job(owner)
  opening.invokeOnCompletion { cause ->
    if (cause != null) Dispatchers.IO.asExecutor().execute { signal.cancel() }
  }
  try {
    return contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw ImportFailure()
  } finally {
    opening.complete()
  }
}

internal object ImportEngine {
  suspend fun create(
    context: Context, uris: List<Uri>, recording: Boolean, access: ImportAccess,
    order: ScreenshotOrder? = null, manual: Boolean = false,
    beginCommit: () -> Unit = {}, progress: (Float) -> Unit
  ): Uri {
    val sources = uris.distinct()
    if (sources.any { it.scheme != "content" } ||
      (if (recording) sources.size != 1 else sources.size < 2)) throw ImportFailure()
    access.checkAccess()
    if (recording) {
      return RecordingStitcher.save(context, sources.single(), access, beginCommit, progress = progress)
    }
    val job = currentCoroutineContext()
    val checkActive = {
      job.ensureActive()
      access.checkAccess()
    }
    val report = { value: Float -> job.ensureActive(); progress(value * .93f) }
    var result: Bitmap? = null
    try {
      withContext(Dispatchers.Default) {
        result = assemble(context, sources, order, manual, access, report)
      }
      return saveBitmap(context, checkNotNull(result), beginCommit, checkActive, progress)
    } finally {
      result?.recycle()
    }
  }

  internal fun saveBitmap(
    context: Context, image: Bitmap, beginCommit: () -> Unit, checkActive: () -> Unit, progress: (Float) -> Unit
  ): Uri {
    checkActive()
    if (context.filesDir.usableSpace < image.width.toLong() * image.height * 4 + 1_048_576) throw ImportFailure()
    progress(.95f)
    // Keep publication on the caller's IO dispatcher. A dispatcher switch after
    // beginCommit could discard a saved URI when cancellation races the update.
    val output = FinalImageExporter.export(context, image, applyWatermark = true,
      beginCommit = beginCommit, checkActive = checkActive, importPng = true)
    return (output as? FinalImageExporter.Result.Saved)?.capture?.uri ?: throw ImportFailure()
  }

  internal suspend fun decode(context: Context, uri: Uri, access: ImportAccess): Bitmap {
    val owner = checkNotNull(currentCoroutineContext()[Job])
    val source = ImageDecoder.createSource(java.util.concurrent.Callable { context.openImport(uri, owner) })
    return decodeScreenshot(source, access)
  }

  internal fun decodeScreenshot(
    source: ImageDecoder.Source, access: ImportAccess, header: (Int) -> Unit = {}
  ): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
      access.screenshot(info.size.height)
      if (info.size.width.toLong() * info.size.height > 48_000_000L || info.isAnimated) throw ImportFailure()
      header(info.size.height)
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      decoder.setOnPartialImageListener { false }
    }

  internal suspend fun assemble(
    context: Context, sources: List<Uri>, order: ScreenshotOrder? = null,
    manual: Boolean = false, access: ImportAccess = context.importAccess(sources.size), report: (Float) -> Unit
  ): Bitmap {
    access.checkAccess()
    val reviewed = order?.takeIf { !manual && it.pages == sources }
    val scratch = if (reviewed != null) reviewed.takeCache() else ScreenshotCache()
    return scratch.use { cache ->
      val plan = when {
        manual -> try {
          ScreenshotOrder.plan(context, sources, access, cache).takeIf { it.pages == sources }
        } catch (_: ImportFailure) {
          cache?.finishOrdering()
          null
        }
        reviewed != null -> reviewed
        else -> ScreenshotOrder.plan(context, sources, access, cache) { report(.35f * it) }
      }
      val start = if (plan != null && plan !== order) .35f else 0f
      val progress = { fraction: Float -> report(start + (1 - start) * fraction) }
      if (plan?.bands != null) plan.bands.renderPages(context, plan, access, cache, progress)
      else ScreenshotRenderer.render(context, plan?.pages ?: sources, plan?.positions, access, cache, progress)
    }
  }
}
