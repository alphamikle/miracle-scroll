package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.CancellationSignal
import app.miraclescroll.util.FinalImageExporter
import app.miraclescroll.util.ImageStitcherOpenCV
import app.miraclescroll.util.StitchResult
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
      beginCommit = beginCommit, checkActive = checkActive)
    return (output as? FinalImageExporter.Result.Saved)?.capture?.uri ?: throw ImportFailure()
  }

  internal suspend fun decode(context: Context, uri: Uri, access: ImportAccess): Bitmap {
    val owner = checkNotNull(currentCoroutineContext()[Job])
    val source = ImageDecoder.createSource(java.util.concurrent.Callable { context.openImport(uri, owner) })
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
      access.screenshot(info.size.height)
      if (info.size.width.toLong() * info.size.height > 48_000_000L || info.isAnimated) throw ImportFailure()
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      decoder.setOnPartialImageListener { false }
    }
  }

  internal suspend fun assemble(
    context: Context, sources: List<Uri>, order: ScreenshotOrder? = null,
    manual: Boolean = false, access: ImportAccess = context.importAccess(sources.size), report: (Float) -> Unit
  ): Bitmap {
    access.checkAccess()
    val plan = when {
      manual -> try {
        ScreenshotOrder.resolve(context, sources, access).takeIf { it.pages == sources }
      } catch (_: ImportFailure) { null }
      order?.pages == sources -> order
      else -> ScreenshotOrder.resolve(context, sources, access) { report(.35f * it) }
    }
    val pages = plan?.pages ?: sources
    val start = if (plan != null && plan !== order) .35f else 0f
    if (plan?.bands != null) return plan.bands.render(context, plan, access) { report(start + (1 - start) * it) }
    val engine = ImageStitcherOpenCV(context, allowDiagnosticFrames = false)
    var bounds: Rect? = null
    try {
      for ((index, uri) in pages.withIndex()) {
        currentCoroutineContext().ensureActive()
        val image = decode(context, uri, access)
        try {
          val area = Rect(0, 0, image.width, image.height)
          if (bounds != null && bounds != area) throw ImportFailure(index)
          bounds = area
          // No accessibility geometry is available for imported images. Let the
          // matcher search the complete display, without blended animation frames.
          val expected = if (index == 0) 0 else plan?.positions?.let { it[index] - it[index - 1] }
          val match = engine.addFrame(image, expected ?: (image.height / 2), null, area)
          if (match is StitchResult.MemoryLimit) throw ImportFailure()
          if (match !is StitchResult.Accepted || (index > 0 && match.newRows <= 0)) throw ImportFailure(index)
          if (expected != null && kotlin.math.abs(match.newRows - expected) > 1) throw ImportFailure(index)
        } finally {
          image.recycle()
        }
        report(start + (1 - start) * (index + 1f) / pages.size)
      }
      return engine.getFinalScreenshot() ?: throw ImportFailure()
    } finally {
      engine.reset()
    }
  }
}
