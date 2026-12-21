package app.miraclescroll.util

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

data class SavedCapture(val uri: Uri, val width: Int, val height: Int, val savedAt: Long)

internal object RecentCaptureStore {
  private const val TAG = "RecentCaptureStore"
  private const val PREFS = "recent_capture"
  private const val URI = "uri"

  fun record(context: Context, capture: SavedCapture) {
    try {
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putString(URI, capture.uri.toString())
        .putInt("width", capture.width)
        .putInt("height", capture.height)
        .putLong("savedAt", capture.savedAt)
        .apply()
    } catch (error: RuntimeException) {
      Log.w(TAG, "Could not remember published screenshot", error)
    } catch (error: OutOfMemoryError) {
      Log.w(TAG, "Could not cache recent screenshot metadata", error)
    }
  }

  fun observe(context: Context): Flow<SavedCapture?> {
    val app = context.applicationContext
    val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return callbackFlow {
      val changed = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == URI || key == null) trySend(Unit)
      }
      val media = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { trySend(Unit) }
      }
      preferences.registerOnSharedPreferenceChangeListener(changed)
      val observingMedia = try {
        app.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, media)
        true
      } catch (_: RuntimeException) { false }
      trySend(Unit)
      awaitClose {
        preferences.unregisterOnSharedPreferenceChangeListener(changed)
        if (observingMedia) app.contentResolver.unregisterContentObserver(media)
      }
    }.conflate().map {
      val saved = preferences.all
      val uri = (saved[URI] as? String)?.let(Uri::parse) ?: return@map null
      val present = try {
        app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
          ?.use { cursor -> cursor.moveToFirst() } == true
      } catch (_: RuntimeException) { false }
      if (present) SavedCapture(uri, saved["width"] as? Int ?: 0, saved["height"] as? Int ?: 0,
        saved["savedAt"] as? Long ?: 0L) else null
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
  }

  suspend fun thumbnail(context: Context, capture: SavedCapture, sizePx: Int): Bitmap? = withContext(Dispatchers.IO) {
    val edge = sizePx.coerceIn(1, 320)
    try {
      context.contentResolver.loadThumbnail(capture.uri, Size(edge, edge), null)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: IOException) {
      null
    } catch (_: RuntimeException) {
      null
    } catch (error: OutOfMemoryError) {
      Log.w(TAG, "Could not allocate gallery thumbnail", error)
      null
    }
  }

  fun open(context: Context, capture: SavedCapture): Boolean {
    val intent = Intent(context, app.miraclescroll.gallery.GalleryActivity::class.java)
      .setAction(Intent.ACTION_VIEW).setDataAndType(capture.uri, "image/png")
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
      context.startActivity(intent)
      true
    } catch (error: RuntimeException) {
      Log.w(TAG, "Could not open saved screenshot", error)
      false
    }
  }
}
