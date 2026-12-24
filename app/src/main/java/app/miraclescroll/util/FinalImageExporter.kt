package app.miraclescroll.util

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import app.miraclescroll.video.VideoActions
import app.miraclescroll.R
import app.miraclescroll.importflow.ImportRestricted
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FinalImageExporter {
  private const val TAG = "FinalImageExporter"

  sealed interface Result {
    data class Saved(val capture: SavedCapture, val topInset: Int = 0) : Result
    data object Shared : Result
    data class Error(val message: String) : Result
  }

  /** The caller retains ownership of [bitmap] on every outcome. */
  fun export(context: Context, bitmap: Bitmap, applyWatermark: Boolean): Result =
    export(context, bitmap, applyWatermark, forceShare = false)

  internal fun export(
    context: Context,
    bitmap: Bitmap,
    applyWatermark: Boolean,
    forceShare: Boolean = false,
    importPng: Boolean = false,
    beginCommit: () -> Unit = {},
    checkActive: () -> Unit = {}
  ): Result {
    return try {
      checkActive()
      val plan = if (applyWatermark) CaptureWatermark.plan(bitmap.width, WatermarkStore.current(context)) else null
      val bitmapFinal = if (plan != null) withWatermark(context, bitmap, plan) else bitmap

      try {
        if (!forceShare && PermissionManager.hasStoragePermission(context)) {
          ImageSaver.publishToGallery(context, bitmapFinal, beginCommit, checkActive, importPng)
            ?.let { Result.Saved(it, plan?.above ?: 0) }
            ?: Result.Error(context.captureLanguage().getString(R.string.export_write_failed))
        } else {
          if (shareBitmap(context, bitmapFinal, checkActive)) {
            Result.Shared
          } else {
            Result.Error(context.captureLanguage().getString(R.string.export_share_failed))
          }
        }
      } finally {
        if (bitmapFinal !== bitmap) bitmapFinal.recycle()
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (e: RuntimeException) {
      Log.e(TAG, "Could not prepare exported screenshot", e)
      Result.Error(context.captureLanguage().getString(R.string.capture_export_failed))
    } catch (e: OutOfMemoryError) {
      Log.e(TAG, "Unable to allocate export image", e)
      Result.Error(context.captureLanguage().getString(R.string.export_memory_failed))
    }
  }

  /** Publishes a fresh PNG without materializing the rendered screenshot as one bitmap. */
  internal fun exportPng(
    context: Context, width: Int, height: Int, topInset: Int, checkActive: () -> Unit,
    encode: (OutputStream) -> Unit
  ): Result = if (PermissionManager.hasStoragePermission(context)) {
    ImageSaver.publishPng(context, width, height, {}, checkActive) { output ->
      encode(output)
      true
    }?.let { Result.Saved(it, topInset) }
      ?: Result.Error(context.captureLanguage().getString(R.string.export_write_failed))
  } else if (sharePng(context, checkActive, chooseFormat = false) { output ->
    encode(output)
    true
  }) {
    Result.Shared
  } else {
    Result.Error(context.captureLanguage().getString(R.string.export_share_failed))
  }

  internal fun shareOptions(context: Context, bitmap: Bitmap, checkActive: () -> Unit): Result =
    if (shareBitmap(context, bitmap, checkActive, chooseFormat = true)) Result.Shared
    else Result.Error(context.captureLanguage().getString(R.string.export_share_failed))

  private fun shareBitmap(
    context: Context, bitmap: Bitmap, checkActive: () -> Unit, chooseFormat: Boolean = false
  ): Boolean = sharePng(context, checkActive, chooseFormat) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

  private fun sharePng(
    context: Context, checkActive: () -> Unit, chooseFormat: Boolean, encode: (OutputStream) -> Boolean
  ): Boolean {
    return try {
      checkActive()
      val dir = File(context.cacheDir, "shared").apply { if (!exists()) mkdirs() }
      val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
      val outFile = File.createTempFile("miracle_scroll_${timestamp}_", ".png", dir)
      var shared = false
      try {
        val encoded = outFile.outputStream().use(encode)
        if (!encoded) return false
        checkActive()

        val uri: Uri = FileProvider.getUriForFile(
          context,
          "${context.packageName}.fileprovider",
          outFile
        )

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
          type = "image/png"
          putExtra(Intent.EXTRA_STREAM, uri)
          clipData = ClipData.newUri(context.contentResolver, outFile.name, uri)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, context.captureLanguage().getString(R.string.share_chooser_title))
        if (context !is Activity) {
          chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        checkActive()
        if (chooseFormat) VideoActions.share(context, uri) else context.startActivity(chooser)
        VideoActions.expire(outFile)
        shared = true
        true
      } finally {
        if (!shared) outFile.delete()
      }
    } catch (e: ImportRestricted) {
      throw e
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Could not share PNG", e)
      false
    }
  }

  private fun withWatermark(context: Context, src: Bitmap, plan: CaptureWatermark.Plan): Bitmap {
    if (plan.extra == 0) return src
    val height = Math.addExact(src.height, plan.extra)
    val result = Bitmap.createBitmap(src.width, height, Bitmap.Config.ARGB_8888, true,
      src.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
    return try {
      val canvas = Canvas(result)
      canvas.drawBitmap(src, null, Rect(0, plan.above, src.width, plan.above + src.height), null)
      plan.draw(context, canvas, src.height, src, src)
      result
    } catch (error: Throwable) {
      result.recycle()
      throw error
    }
  }
}
