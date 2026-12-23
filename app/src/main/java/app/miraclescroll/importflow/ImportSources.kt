package app.miraclescroll.importflow

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import java.util.concurrent.FutureTask
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

internal data class ImportRequest(val recording: Boolean, val uris: List<Uri> = emptyList())

// Bound both the incoming provider work and the amount of state sent back through Binder.
private const val MAX_URI_CHARS = 64 * 1024

internal fun ImportRequest.checkSize() {
  require(uris.sumOf { it.toString().length.toLong() } <= MAX_URI_CHARS)
}

@Suppress("DEPRECATION")
internal fun Intent.importRequest(): ImportRequest {
  val recording = action == Intent.ACTION_SEND
  require(recording || action == Intent.ACTION_SEND_MULTIPLE)
  require(type?.startsWith(if (recording) "video/" else "image/", ignoreCase = true) == true)
  val sources = linkedSetOf<Uri>()
  // Read as untyped data first. A third-party sender may supply a malformed list.
  when (val stream = extras?.get(Intent.EXTRA_STREAM)) {
    null -> Unit
    is Uri -> sources.add(stream)
    is List<*> -> stream.forEach { sources.add(it as Uri) }
    else -> error("Invalid stream")
  }
  clipData?.let { clip ->
    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(sources::add)
  }
  require(if (recording) sources.size == 1 else sources.isNotEmpty())
  return ImportRequest(recording, sources.toList()).also { it.checkSize() }
}

internal data class ImportSource(val uri: Uri, val durationMs: Long = 0, val poster: Bitmap? = null, val taken: Long? = null)

@Suppress("DEPRECATION")
private fun Context.checkSource(uri: Uri, recording: Boolean) {
  require(uri.scheme == "content")
  val authority = requireNotNull(uri.authority).substringAfterLast('@')
  require(authority.isNotBlank() && !authority.equals("$packageName.fileprovider", true))
  // Never act on a request to use BLS's own standing access to a private provider.
  require(checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    == PackageManager.PERMISSION_GRANTED)
  require(packageManager.resolveContentProvider(authority, 0)?.applicationInfo?.uid != Process.myUid())
  val type = requireNotNull(contentResolver.getType(uri))
  require(type.startsWith(if (recording) "video/" else "image/", ignoreCase = true))
}

// A provider can ignore CancellationSignal or block in getType or a native decoder.
// Limit abandoned reads, and disconnect them from their caller on cancellation.
// Only read-only operations belong here. Creation stays in the ViewModel job.
@OptIn(ExperimentalCoroutinesApi::class)
private val sourceReads = Dispatchers.IO.limitedParallelism(4).asExecutor()

// If a provider ignores cancellation, its native call still owns this worker.
// No queue: drop speculative frames while it is busy, including after a resume.
private val posterReads = ThreadPoolExecutor(0, 1, 15L, TimeUnit.SECONDS, SynchronousQueue())

internal suspend fun <T> readSource(speculative: Boolean = false, read: (CancellationSignal) -> T): T =
  suspendCancellableCoroutine { continuation ->
    val waiter = AtomicReference(continuation)
    val signal = CancellationSignal()
    val task = FutureTask<Unit> {
      if (waiter.get() != null) {
        val result = runCatching { read(signal) }
        waiter.getAndSet(null)?.resumeWith(result)
      }
    }
    continuation.invokeOnCancellation {
      waiter.set(null)
      // Both provider callbacks and thread interruption can block the cancelling thread.
      Dispatchers.IO.asExecutor().execute {
        try {
          signal.cancel()
        } finally {
          task.cancel(true)
        }
      }
    }
    if (speculative) posterReads.execute(task) else sourceReads.execute(task)
  }

private inline fun <T> Context.readAsset(
  uri: Uri, signal: CancellationSignal, read: (AssetFileDescriptor) -> T
): T {
  signal.throwIfCanceled()
  return requireNotNull(contentResolver.openAssetFileDescriptor(uri, "r", signal)).use { file ->
    signal.throwIfCanceled()
    read(file)
  }
}

internal suspend fun Context.inspectSource(
  uri: Uri, recording: Boolean, access: ImportAccess, preview: Boolean = false
): ImportSource =
  readSource { signal ->
    checkSource(uri, recording)
    readAsset(uri, signal) { file ->
      if (recording) file.withRecording(signal) {
        val duration = extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        require(duration in 1..Long.MAX_VALUE / 1000L)
        signal.throwIfCanceled()
        access.recording(duration * 1000L)
        ImportSource(uri, duration, frame(0))
      } else {
        // Decode the descriptor we just opened; using the URI here would reopen it without the signal.
        // Reuse the validation read for at most three panels. Never reopen a provider during export.
        val sample = ImageDecoder.decodeBitmap(ImageDecoder.createSource { file }) { decoder, info, _ ->
          signal.throwIfCanceled()
          require(!info.isAnimated && info.size.width.toLong() * info.size.height <= 48_000_000L)
          access.screenshot(info.size.height)
          val longestSide = maxOf(info.size.width, info.size.height)
          decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          decoder.setOnPartialImageListener { false }
          if (preview) decoder.setTargetSampleSize((longestSide + 359) / 360)
          else decoder.setTargetSampleSize((longestSide / 96).coerceAtLeast(1))
        }
        if (!preview) sample.recycle()
        ImportSource(uri, poster = sample.takeIf { preview }, taken = ScreenshotDates.read(this@inspectSource, uri, signal))
      }
    }
  }

internal suspend fun Context.verifyAccess(sources: List<ImportSource>, recording: Boolean) {
  for (source in sources) {
    currentCoroutineContext().ensureActive()
    val uri = source.uri
    readSource { signal ->
      checkSource(uri, recording)
      readAsset(uri, signal) { Unit }
    }
  }
}

internal suspend fun Context.previewFrame(uri: Uri, positionMs: Long, speculative: Boolean = false): Bitmap =
  readSource(speculative) { signal ->
    val edge = if (speculative) 360 else 720
    readAsset(uri, signal) { file -> file.withRecording(signal) { frame(positionMs, edge) } }
  }

private inline fun <T> AssetFileDescriptor.withRecording(
  signal: CancellationSignal, read: MediaMetadataRetriever.() -> T
): T {
  val retriever = MediaMetadataRetriever()
  try {
    if (declaredLength < 0) retriever.setDataSource(fileDescriptor)
    else retriever.setDataSource(fileDescriptor, startOffset, declaredLength)
    signal.throwIfCanceled()
    return retriever.read()
  } finally {
    retriever.release()
  }
}

private fun MediaMetadataRetriever.frame(positionMs: Long, edge: Int = 720): Bitmap =
  requireNotNull(getScaledFrameAtTime(positionMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, edge, edge))
