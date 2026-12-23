package app.miraclescroll.gallery

import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.miraclescroll.editor.text.CaptureTextStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class GalleryItem(
  val uri: Uri, val generation: Long, val name: String, val path: String,
  val added: Long, val modified: Long, val bytes: Long, val width: Int, val height: Int,
  val duration: Long, val video: Boolean
) {
  val key get() = "$uri#$generation"
  // A hint for actions only. The editor and exporter verify the actual file.
  val supportsTools get() = !video && bytes > 0L
  val mime get() = if (video) "video/mp4" else "image/png"
}

/** MediaStore owns the originals. Local preferences store favorite IDs only. */
internal class GalleryStore(context: Context) {
  private val app = context.applicationContext
  private val resolver = context.contentResolver
  private val owner = context.packageName
  private val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
  private val videos = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
  private val predicate = "${M.OWNER_PACKAGE_NAME}=? AND ${M.IS_PENDING}=0 AND ${M.IS_TRASHED}=0"
  private val fields = arrayOf(M._ID, M.GENERATION_ADDED, M.DISPLAY_NAME, M.RELATIVE_PATH,
    M.DATE_ADDED, M.DATE_MODIFIED, M.SIZE, M.WIDTH, M.HEIGHT, M.DURATION, M.OWNER_PACKAGE_NAME, M.MIME_TYPE,
    M.DATE_TAKEN)

  fun load(): List<GalleryItem> = buildList {
    for (collection in listOf(images, videos)) {
      val video = collection == videos
      val mime = if (video) "video/mp4" else "image/png"
      // Keep the owner check even if the user has granted access to other media.
      checkNotNull(resolver.query(collection, fields, predicate, arrayOf(owner), null)).use { rows ->
        while (rows.moveToNext()) {
          if (rows.getString(10) != owner || rows.getString(11) != mime) continue
          val name = rows.getString(2) ?: continue
          val path = rows.getString(3).orEmpty()
          if (!isPublishedOutput(video, path, name) || rows.getLong(6) <= 0L) continue
          val inserted = rows.getLong(4) * 1000
          val published = rows.getLong(12).takeIf { it >= inserted && it <= System.currentTimeMillis() } ?: inserted
          add(GalleryItem(ContentUris.withAppendedId(collection, rows.getLong(0)),
            rows.getLong(1), name, path, published, rows.getLong(5), rows.getLong(6),
            rows.getInt(7), rows.getInt(8), rows.getLong(9), video))
        }
      }
    }
  }.sortedWith(compareByDescending<GalleryItem> { it.added }.thenByDescending { it.generation }
    .thenByDescending { ContentUris.parseId(it.uri) })

  fun changes() = callbackFlow {
    val observer = object : ContentObserver(null) {
      override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    try {
      // A denied observer must not prevent explicit reloads or the initial query.
      for (uri in listOf(images, videos)) {
        try { resolver.registerContentObserver(uri, true, observer) }
        catch (e: RuntimeException) { android.util.Log.w("GalleryStore", "Observer unavailable", e) }
      }
      trySend(Unit)
      awaitClose()
    } finally {
      runCatching { resolver.unregisterContentObserver(observer) }
    }
  }.conflate()

  fun delete(item: GalleryItem): Boolean {
    if (!isPublishedOutput(item.video, item.path, item.name)) return false
    val collection = if (item.video) videos else images
    if (ContentUris.withAppendedId(collection, ContentUris.parseId(item.uri)) != item.uri) return false
    // Match the exact row the user confirmed, even if the library changed meanwhile.
    val where = "$predicate AND ${M.GENERATION_ADDED}=? AND ${M.MIME_TYPE}=? AND ${M.DISPLAY_NAME}=? AND ${M.RELATIVE_PATH}=?"
    return try {
      val deleted = resolver.delete(item.uri, where, arrayOf(owner, item.generation.toString(), item.mime, item.name, item.path)) == 1
      if (deleted && !item.video) CaptureTextStore.remove(app, item.uri)
      deleted
    } catch (_: SecurityException) {
      // Some providers report a stale generation or lost ownership as access denied.
      false
    }
  }

  private companion object {
    // MediaStore appends a numeric suffix when two captures land in the same second.
    val imageName = Regex("""miracle_scroll_\p{Nd}{8}_\p{Nd}{6}(?: \([0-9]+\))?\.png""")
    val videoName = Regex("""Scroll_[0-9]{13}(?: \([0-9]+\))?\.mp4""")
    fun isPublishedOutput(video: Boolean, path: String, name: String): Boolean =
      if (video) path.trimEnd('/') == "Movies/Miracle Scroll" && videoName.matches(name)
      else path.trimEnd('/') == "Pictures/Screenshots" && imageName.matches(name)
  }
}

internal class GalleryModel(app: Application) : AndroidViewModel(app) {
  private val store = GalleryStore(app)
  private val preferences = app.getSharedPreferences("miracle_gallery", Context.MODE_PRIVATE)
  private val refresh = MutableStateFlow(0)
  private val stars = MutableStateFlow(preferences.getStringSet("favorites", emptySet()).orEmpty().toSet())
  val favorites = stars.asStateFlow()
  val items = combine(store.changes(), refresh) { _, _ -> Unit }.conflate().map {
    try {
      Result.success(store.load())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

  fun reload() { refresh.value++ }

  fun favorite(item: GalleryItem) {
    val current = stars.value
    saveStars(if (item.key in current) current - item.key else current + item.key)
  }

  private fun saveStars(ids: Set<String>) {
    stars.value = ids
    preferences.edit().putStringSet("favorites", ids).apply()
  }

  private val deleting = MutableStateFlow(false)
  val busy = deleting.asStateFlow()

  fun delete(selection: List<GalleryItem>) {
    if (deleting.value || selection.isEmpty()) return
    deleting.value = true
    viewModelScope.launch {
      try {
        val removed = withContext(Dispatchers.IO) {
          selection.filter { item ->
            try { store.delete(item) } catch (_: RuntimeException) { false }
          }.map { it.key }.toSet()
        }
        saveStars(stars.value - removed)
        if (removed.size != selection.size) {
          android.widget.Toast.makeText(getApplication(), app.miraclescroll.R.string.gallery_delete_error,
            android.widget.Toast.LENGTH_LONG).show()
        }
      } finally {
        deleting.value = false
        reload()
      }
    }
  }
}
