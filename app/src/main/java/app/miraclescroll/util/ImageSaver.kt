package app.miraclescroll.util

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.VisibleForTesting
import app.miraclescroll.importflow.ImportRestricted
import app.miraclescroll.importflow.writeOpaqueImportPng
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.*

object ImageSaver {

  private const val TAG = "ImageSaver"
  private val publicationLock = Any()

  private val platformPngWriter: (Bitmap, OutputStream) -> Boolean = { bitmap, output ->
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
  }

  /** Instrumentation can replace this gallery-only writer and restore it in a finally block. */
  @VisibleForTesting
  @Volatile
  internal var galleryPngWriter: (Bitmap, OutputStream) -> Boolean = platformPngWriter

  /**
   * Saves a bitmap to the device's gallery
   *
   * Filename format: miracle_scroll_<timestamp>.png
   * Example: miracle_scroll_20241018_143052.png
   *
   * @param context Application context
   * @param bitmap The bitmap to save
   * @return true if successful, false otherwise
   */
  fun saveToGallery(context: Context, bitmap: Bitmap): Boolean =
    publishToGallery(context, bitmap, checkActive = {}) != null

  internal fun publishToGallery(
    context: Context, bitmap: Bitmap, beginCommit: () -> Unit = {}, checkActive: () -> Unit,
    importPng: Boolean = false
  ): SavedCapture? = publishPng(context, bitmap.width, bitmap.height, beginCommit, checkActive) { output ->
    val writer = galleryPngWriter
    (importPng && writer === platformPngWriter && writeOpaqueImportPng(bitmap, output, checkActive)) ||
      writer(bitmap, output)
  }

  /** Both encoders close the output before claiming publication. */
  internal fun publishPng(
    context: Context, width: Int, height: Int, beginCommit: () -> Unit,
    checkActive: () -> Unit, encode: (OutputStream) -> Boolean
  ): SavedCapture? {
    return try {
      checkActive()
      val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
      val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "miracle_scroll_$timestamp.png")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Screenshots")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
      }

      val resolver = context.contentResolver
      val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
      var published = false
      try {
        checkActive()
        val encoded = resolver.openOutputStream(uri)?.use(encode)
        if (encoded != true) return null

        val completed = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        // Editor and overlay exports can encode concurrently. Keep the recent card in publication order.
        synchronized(publicationLock) {
          val capture = SavedCapture(uri, width, height, System.currentTimeMillis())
          published = commitPendingImage(checkActive, beginCommit) { includeDate ->
            if (includeDate) completed.put(MediaStore.MediaColumns.DATE_TAKEN, capture.savedAt)
            else completed.remove(MediaStore.MediaColumns.DATE_TAKEN)
            resolver.update(uri, completed, null, null)
          }
          if (!published) return null
          RecentCaptureStore.record(context, capture)
          capture
        }
      } finally {
        if (!published) {
          try {
            resolver.delete(uri, null, null)
          } catch (e: Exception) {
            Log.w(TAG, "Unable to remove unpublished screenshot", e)
          }
        }
      }
    } catch (e: ImportRestricted) {
      throw e
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Unable to save screenshot", e)
      null
    }
  }

  internal inline fun commitPendingImage(
    checkActive: () -> Unit, beginCommit: () -> Unit, update: (includeDate: Boolean) -> Int
  ): Boolean {
    checkActive()
    // Claim publication once for both provider variants, before either can expose the row.
    beginCommit()
    val count = try {
      update(true)
    } catch (_: IllegalArgumentException) {
      // Some providers reserve the capture date for the media scanner.
      checkActive()
      update(false)
    }
    return count == 1
  }

  /**
   * Saves an intermediate bitmap to the device's gallery for debugging purposes
   *
   * Filename format: <index>_<type>_<original_shift>_<refined_shift>_<timestamp>.png
   * Example: 2_cut_1080_1042_20241018_143052_123.png
   *
   * @param context Application context
   * @param bitmap The bitmap to save
   * @param frameIndex Frame index (1, 2, 3, ...)
   * @param imageType Type of image: "original" or "cut"
   * @param originalShiftPx Original scroll distance in pixels (from gesture)
   * @param refinedShiftPx Refined scroll distance in pixels (after algorithm refinement)
   * @return true if successful, false otherwise
   */
  fun saveIntermediateImage(
    context: Context,
    bitmap: Bitmap,
    frameIndex: Int,
    imageType: String,
    originalShiftPx: Int,
    refinedShiftPx: Int
  ): Boolean {
    return try {
      val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.getDefault()).format(Date())
      // Format: 2_cut_1080_1042_20241018_143052_123.png
      val filename = "${frameIndex}_${imageType}_${originalShiftPx}_${refinedShiftPx}_$timestamp.png"

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        // Use MediaStore for Android 10+
        val contentValues = ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
          put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
          put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Screenshots/Debug")
        }

        val uri = context.contentResolver.insert(
          MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
          contentValues
        )

        uri?.let {
          context.contentResolver.openOutputStream(it)?.use { outputStream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
          }
          true
        } ?: false
      } else {
        // Use legacy file system for older versions
        val picturesDir = Environment.getExternalStoragePublicDirectory(
          Environment.DIRECTORY_PICTURES
        )
        val debugDir = File(picturesDir, "Screenshots/Debug")
        if (!debugDir.exists()) {
          debugDir.mkdirs()
        }

        val file = File(debugDir, filename)
        FileOutputStream(file).use { outputStream ->
          bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
        }

        // Notify media scanner
        val contentValues = ContentValues().apply {
          put(MediaStore.Images.Media.DATA, file.absolutePath)
          put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        context.contentResolver.insert(
          MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
          contentValues
        )

        true
      }
    } catch (e: Exception) {
      e.printStackTrace()
      false
    }
  }
}

