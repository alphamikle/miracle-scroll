package app.miraclescroll.video

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.gallery.withPng
import app.miraclescroll.util.ImageSaver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.File

internal sealed interface VideoExport {
  data object Idle : VideoExport
  data class Running(val progress: Float, val original: Boolean = false) : VideoExport
  data object SavingImage : VideoExport
  data object SaveFailed : VideoExport
  data object Cancelling : VideoExport
  data object Failed : VideoExport
  data object Locked : VideoExport
  data class Saved(val uri: Uri) : VideoExport
  data class Share(val uri: Uri, val movie: File? = null) : VideoExport

  val busy get() = this is Running || this == SavingImage || this == Cancelling
}

internal class ScrollVideoModel(private val app: Application) : AndroidViewModel(app) {
  private val state = MutableStateFlow<VideoExport>(VideoExport.Idle)
  val export = state.asStateFlow()
  val premium = PremiumManager.isPremium
  private var task: Job? = null

  fun create(image: VideoSource, encoder: VideoEncoder, seconds: Int) {
    start { job, progress ->
      VideoActions.checkSource(app, image.uri, sharing = false)
      val uri = ScrollVideoExporter.export(app, image, encoder, seconds, job, premium, progress)
      VideoExport.Saved(uri)
    }
  }

  fun shareVideo(uri: Uri, frame: FrameSize) {
    start { job, progress ->
      VideoActions.checkSource(app, uri, sharing = true)
      val image = VideoSource.read(app.contentResolver, uri)
      val encoder = ScrollVideoExporter.encoderFor(frame)
      val movie = ScrollVideoExporter.temporary(app, image, encoder, 4, job, premium, progress)
      try {
        job.ensureActive()
        check(PremiumManager.access.canExportVideo)
        VideoExport.Share(VideoActions.contentUri(app, movie), movie)
      } catch (error: Throwable) {
        movie.delete()
        throw error
      }
    }
  }

  fun shareOriginal(uri: Uri) {
    start(video = false) { job, _ ->
      VideoActions.checkSource(app, uri, sharing = true)
      job.ensureActive()
      VideoExport.Share(uri)
    }
  }

  fun saveImage(uri: Uri) {
    start(video = false, savingImage = true) { job, _ ->
      require(VideoActions.isPrivateCapture(app, uri))
      VideoActions.checkSource(app, uri, sharing = true)
      job.ensureActive()
      // The private PNG already includes any required watermark. Publish its exact bytes.
      app.contentResolver.withPng(uri) { input, header ->
        val capture = ImageSaver.publishPng(app, header.width, header.height, {}, { job.ensureActive() }) { output ->
          val buffer = ByteArray(65536)
          var copied = 0L
          while (true) {
            job.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            copied += count
          }
          copied == header.bytes
        }
        VideoExport.Saved(checkNotNull(capture).uri)
      }
    }
  }

  fun shareFailed() {
    state.compareAndSet(VideoExport.Idle, VideoExport.Failed)
  }

  private fun start(
    video: Boolean = true, savingImage: Boolean = false, action: (Job, (Float) -> Unit) -> VideoExport
  ) {
    if (task?.isCompleted == false || state.value is VideoExport.Saved || state.value is VideoExport.Share) return
    if (video && !PremiumManager.access.canExportVideo) {
      state.value = VideoExport.Locked
      return
    }
    val failure = if (savingImage) VideoExport.SaveFailed else VideoExport.Failed
    state.value = if (savingImage) VideoExport.SavingImage else VideoExport.Running(0f, original = !video)
    val work = viewModelScope.launch(Dispatchers.IO) {
      try {
        val result = action(coroutineContext.job) { progress ->
          state.update { if (it is VideoExport.Running) VideoExport.Running(progress) else it }
        }
        // A published row is final. An unshared cache file can still be cancelled.
        if (result is VideoExport.Share) {
          val previous = state.getAndUpdate { if (it is VideoExport.Running) result else it }
          if (previous !is VideoExport.Running) result.movie?.delete()
        } else {
          state.value = result
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        Log.w("ScrollVideo", "Video operation failed", error)
        coroutineContext.ensureActive()
        state.value = if (video && !PremiumManager.access.canExportVideo) VideoExport.Locked else failure
      } catch (_: OutOfMemoryError) {
        state.value = failure
      }
    }
    task = work
    work.invokeOnCompletion {
      if (work.isCancelled && state.value !is VideoExport.Saved) state.value = VideoExport.Idle
    }
  }

  fun cancel() {
    val previous = state.getAndUpdate { if (it.busy) VideoExport.Cancelling else it }
    if (previous.busy) task?.cancel()
  }

  fun consume(result: VideoExport) = state.compareAndSet(result, VideoExport.Idle)

  fun reset() {
    if (task?.isCompleted != false) state.value = VideoExport.Idle
  }

  override fun onCleared() {
    (state.getAndUpdate { VideoExport.Idle } as? VideoExport.Share)?.movie?.delete()
  }
}
