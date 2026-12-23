package app.miraclescroll.importflow

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.miraclescroll.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ImportError(val message: Int, val pair: Int? = null, val premium: Boolean = false, val maxHeight: Long? = null)
internal enum class ImportPhase { Ready, Checking, Creating, Committing, Saved }

internal data class ImportState(
  val recording: Boolean = false,
  val sources: List<ImportSource> = emptyList(),
  val order: ScreenshotOrder? = null,
  val manual: Boolean = false,
  val originalOrder: ScreenshotOrder? = null,
  val phase: ImportPhase = ImportPhase.Ready,
  val progress: Float = 0f,
  val error: ImportError? = null,
  val published: Uri? = null,
  val attempt: ImportAttempt? = null
) {
  val busy get() = phase != ImportPhase.Ready
  val canCreate get() = !busy && sources.size >= (if (recording) 1 else 2)
  val request get() = ImportRequest(recording, sources.map { it.uri })
}

// Cancel and publication compete for the same Creating state. Never wait for MediaStore on the UI thread.
internal class ImportAttempt(private val state: MutableStateFlow<ImportState>) {
  fun beginCommit() {
    state.update {
      if (it.attempt !== this || it.phase != ImportPhase.Creating) throw CancellationException()
      it.copy(phase = ImportPhase.Committing)
    }
  }

  fun cancel(): Boolean {
    state.update {
      if (it.attempt !== this || it.phase != ImportPhase.Creating) return false
      it.copy(phase = ImportPhase.Ready, progress = 0f, attempt = null)
    }
    return true
  }

  fun finish(result: ImportState) {
    state.update { if (it.attempt === this) result else it }
  }
}

internal class ImportModel(private val app: Application) : AndroidViewModel(app) {
  private val mutable = MutableStateFlow(ImportState())
  val state = mutable.asStateFlow()
  @Volatile var displayId: Int? = null
  private var work: Job? = null
  private class Validation(val request: ImportRequest, val fallback: ImportState)
  private var checking: Validation? = null
  val snapshot get() = checking?.request ?: state.value.request
  var initialized = false
    private set

  // Closing the last handle to an unlinked raster can release many disk blocks.
  private fun discard(cache: ScreenshotCache?) {
    if (cache != null) Dispatchers.IO.asExecutor().execute { cache.close() }
  }

  // Process recreation during the reveal must not recreate the already published file.
  fun restore(request: ImportRequest, published: Uri?) {
    if (initialized) return
    if (published == null) {
      receive(request, request.recording)
      return
    }
    initialized = true
    mutable.value = ImportState(recording = request.recording, sources = request.uris.map { ImportSource(it) },
      phase = ImportPhase.Saved, published = published)
  }

  // A new share replaces an earlier selection, never appends to it. Protect an in-flight save.
  fun receive(request: ImportRequest?, recording: Boolean): Boolean {
    if (state.value.phase == ImportPhase.Checking) cancel()
    val old = state.value
    if (old.busy) return false
    initialized = true
    if (request == null) {
      mutable.value = old.copy(recording = if (old.sources.isEmpty()) recording else old.recording,
        phase = ImportPhase.Ready, error = ImportError(R.string.import_invalid))
    } else if (request.uris.isEmpty()) {
      discard(old.order?.takeCache())
      mutable.value = ImportState(request.recording)
    } else {
      check(request, if (old.sources.isEmpty()) ImportState(request.recording) else old.copy(error = null))
    }
    return true
  }

  fun picked(uris: List<Uri>, recording: Boolean) {
    val old = state.value
    if (old.busy || recording != old.recording || uris.isEmpty()) return
    val request = ImportRequest(recording, if (recording) uris else (old.request.uris + uris).distinct())
    check(request, old)
  }

  private fun check(request: ImportRequest, fallback: ImportState) {
    discard(fallback.order?.takeCache())
    val validation = Validation(request, fallback)
    checking = validation
    mutable.value = ImportState(request.recording, phase = ImportPhase.Checking)
    work = viewModelScope.launch {
      var pending: ScreenshotCache? = null
      try {
        val access = app.importAccess(if (request.recording) 0 else request.uris.size) { displayId }
        val checked = withContext(Dispatchers.IO) {
          request.checkSize()
          access.checkAccess()
          request.uris.mapIndexedNotNull { index, uri ->
            try {
              val preview = index == 0 || index == request.uris.size / 2 || index == request.uris.lastIndex
              app.inspectSource(uri, request.recording, access, preview)
            } catch (e: CancellationException) {
              throw e
            } catch (e: ImportRestricted) {
              throw e
            } catch (_: Exception) {
              null
            }
          }
        }
        val order = if (!request.recording && checked.size >= 2) {
          try {
            val cache = ScreenshotCache()
            pending = cache
            withContext(Dispatchers.Default) {
              ScreenshotOrder.plan(app, ScreenshotDates.suggested(checked).map { it.uri }, access, cache, offerSections = true)
            }
          } catch (_: ImportFailure) { null }
        } else null
        val byUri = checked.associateBy { it.uri }
        val result = if (checked.isEmpty() && fallback.sources.isNotEmpty()) fallback
          else ImportState(request.recording, order?.pages?.map(byUri::getValue) ?: checked, order)
        if (checking !== validation) return@launch
        if (order != null) {
          order.attach(checkNotNull(pending))
          pending = null
        }
        mutable.value = if (checked.size == request.uris.size) result
          else result.copy(error = ImportError(R.string.import_invalid))
      } catch (e: CancellationException) {
        if (checking === validation) mutable.value = fallback
        throw e
      } catch (e: ImportRestricted) {
        if (checking === validation) mutable.value = fallback.copy(error = e.messageForUser())
      } catch (_: Exception) {
        if (checking === validation) mutable.value = fallback.copy(error = ImportError(R.string.import_invalid))
      } catch (_: OutOfMemoryError) {
        if (checking === validation) mutable.value = fallback.copy(error = ImportError(R.string.import_failed))
      } finally {
        discard(pending)
        if (checking === validation) checking = null
      }
    }
  }

  fun change(uri: Uri, offset: Int) {
    val old = state.value
    if (old.busy || old.recording) return
    val list = old.sources.toMutableList()
    val index = list.indexOfFirst { it.uri == uri }
    if (index !in list.indices || index + offset !in list.indices) return
    discard(old.order?.takeCache())
    val source = list.removeAt(index)
    if (offset != 0) list.add(index + offset, source)
    if (offset == 0 && !old.manual && list.size >= 2) {
      check(ImportRequest(false, list.map { it.uri }), old)
    } else {
      val original = if (offset != 0) old.order ?: old.originalOrder else null
      val restored = original?.takeIf { it.pages == list.map { item -> item.uri } }
      mutable.value = old.copy(sources = list, order = restored, originalOrder = original,
        manual = restored == null, error = null)
    }
  }

  fun create() {
    val old = state.value
    if (!old.canCreate) return
    // Cancellation can return to selection before an uncooperative native read unwinds.
    // Progress, errors and completion must all belong to this particular attempt.
    val attempt = ImportAttempt(mutable)
    mutable.value = old.copy(phase = ImportPhase.Creating, progress = 0f, error = null, attempt = attempt)
    // Keep the result transition on the worker. Once the engine publishes a URI,
    // a late cancellation must not discard it on a dispatcher switch.
    val task = viewModelScope.launch(Dispatchers.IO) {
      var failure = ImportError(R.string.import_invalid)
      try {
        app.verifyAccess(old.sources, old.recording)
        ensureActive()
        failure = ImportError(if (old.recording) R.string.import_recording_failed else R.string.import_failed)
        val access = app.importAccess(if (old.recording) 0 else old.sources.size) { displayId }
        if (old.recording) access.recording(old.sources.single().durationMs * 1000L)
        val uri = ImportEngine.create(app, old.request.uris, old.recording, access, old.order, old.manual,
          beginCommit = attempt::beginCommit) { fraction ->
          if (fraction.isFinite()) mutable.update {
            if (it.attempt === attempt && it.phase == ImportPhase.Creating && fraction > it.progress)
              it.copy(progress = fraction.coerceAtMost(1f)) else it
          }
        }
        attempt.finish(old.copy(phase = ImportPhase.Saved, published = uri))
      } catch (e: CancellationException) {
        throw e
      } catch (e: ImportRestricted) {
        attempt.finish(old.copy(error = e.messageForUser()))
      } catch (e: ImportFailure) {
        ensureActive()
        val pair = e.pair
        if (!old.recording && pair != null && pair in 1 until old.sources.size) {
          failure = ImportError(R.string.import_pair_failed, pair)
        }
        attempt.finish(old.copy(error = failure))
      } catch (_: SecurityException) {
        ensureActive()
        attempt.finish(old.copy(error = ImportError(R.string.import_invalid)))
      } catch (_: Exception) {
        ensureActive()
        attempt.finish(old.copy(error = failure))
      } catch (_: OutOfMemoryError) {
        ensureActive()
        attempt.finish(old.copy(error = ImportError(R.string.import_failed)))
      }
    }
    work = task
    task.invokeOnCompletion {
      if (task.isCancelled) attempt.finish(old)
    }
  }

  override fun onCleared() {
    discard(state.value.order?.takeCache())
    super.onCleared()
  }

  fun requestClose(): Boolean {
    cancel()
    return !state.value.busy
  }

  fun cancel() {
    val current = state.value
    val task = work
    if (current.phase == ImportPhase.Checking) {
      val restore = checking?.fallback ?: return
      checking = null
      mutable.value = restore
    } else if (current.attempt?.cancel() != true) return
    if (work === task) work = null
    task?.cancel()
  }

  fun error(message: Int?) {
    mutable.update { it.copy(error = message?.let { id -> ImportError(id) }) }
  }
}
