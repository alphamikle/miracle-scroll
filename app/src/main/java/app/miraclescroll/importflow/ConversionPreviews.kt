package app.miraclescroll.importflow

import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.miraclescroll.gallery.GalleryPng
import app.miraclescroll.gallery.sampleFor
import app.miraclescroll.gallery.thumbnailReads
import app.miraclescroll.gallery.withPng
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun ImportState.posters() = sources.asSequence().mapNotNull { it.poster }.take(3).toList()

@Composable
internal fun rememberConversionPanels(state: ImportState): List<Bitmap> {
  var panels by remember(state.sources) { mutableStateOf(state.posters()) }
  // The existing poster is available even on an immediate tap. Seek only during review,
  // one frame at a time. Conversion never waits for a speculative seek.
  if (state.recording && state.canCreate) {
    val source = state.sources.single()
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(source, lifecycle) {
      lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        for (position in listOf(.50, .93).drop((panels.size - 1).coerceAtLeast(0))) {
          val frame = optionalPreview {
            withTimeoutOrNull(3000L) {
              context.previewFrame(source.uri, (source.durationMs * position).toLong(), speculative = true)
            }
          } ?: break
          panels = panels + frame
        }
      }
    }
  }
  return panels
}

internal data class PublishedPreview(val width: Int, val height: Int, val image: Bitmap?)

// A failed thumbnail must never turn a successful publication into an import failure.
private inline fun <T> optionalPreview(load: () -> T): T? = try {
  load()
} catch (cancelled: CancellationException) {
  throw cancelled
} catch (_: Exception) {
  null
} catch (_: OutOfMemoryError) {
  null
}

@Composable
internal fun rememberPublishedPreview(uri: Uri?): PublishedPreview? {
  var preview by remember(uri) { mutableStateOf<PublishedPreview?>(null) }
  val resolver = LocalContext.current.applicationContext.contentResolver
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(uri, lifecycle) {
    if (uri == null) return@LaunchedEffect
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      if (preview?.image != null) return@repeatOnLifecycle
      withContext(thumbnailReads) {
        optionalPreview {
          resolver.withPng(uri) { file, header ->
            val dimensions = PublishedPreview(header.width, header.height, null)
            withContext(Dispatchers.Main.immediate) { preview = dimensions }
            // Sampling a streaming PNG still inflates every row. Keep the joined
            // source panels for those files and for exceptionally tall documents.
            if (!header.fitsBitmap || header.height > 32_768) return@withPng
            ensureActive()
            val full = Rect(0, 0, header.width, header.height)
            val image = GalleryPng(file, header, thumbnail = true).use { png ->
              png.decode(full, sampleFor(full, 540, 1200)) { ensureActive() }
            }
            withContext(Dispatchers.Main.immediate) { preview = dimensions.copy(image = image) }
          }
        }
      }
    }
  }
  return preview
}
