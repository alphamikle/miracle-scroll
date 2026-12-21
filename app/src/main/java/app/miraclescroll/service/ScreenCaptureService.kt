package app.miraclescroll.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.WindowMetrics
import java.nio.ByteBuffer

class ScreenCaptureService(private val context: Context) {

  companion object {
    private const val TAG = "ScreenCaptureService"
  }

  private var mediaProjection: MediaProjection? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var imageReader: ImageReader? = null

  private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

  private fun getDisplayMetrics(): DisplayMetrics {
    val metrics = DisplayMetrics()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val windowMetrics: WindowMetrics = windowManager.currentWindowMetrics
      metrics.widthPixels = windowMetrics.bounds.width()
      metrics.heightPixels = windowMetrics.bounds.height()
      metrics.densityDpi = context.resources.displayMetrics.densityDpi
    } else {
      @Suppress("DEPRECATION")
      windowManager.defaultDisplay.getMetrics(metrics)
    }
    return metrics
  }

  /**
   * Initializes the media projection with the result from the permission request
   */
  fun initMediaProjection(resultCode: Int, data: Intent) {
    Log.d(TAG, "initMediaProjection() resultCode=$resultCode")
    val mediaProjectionManager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
      as MediaProjectionManager
    mediaProjection = mediaProjectionManager.getMediaProjection(resultCode, data)
    Log.d(TAG, "MediaProjection initialized: ${mediaProjection != null}")
  }

  /**
   * Captures a screenshot
   * @param callback Called with the captured bitmap
   */
  fun captureScreen(callback: (Bitmap?) -> Unit) {
    if (mediaProjection == null) {
      callback(null)
      return
    }

    val metrics = getDisplayMetrics()
    val width = metrics.widthPixels
    val height = metrics.heightPixels
    val density = metrics.densityDpi

    imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

    virtualDisplay = mediaProjection?.createVirtualDisplay(
      "ScreenCapture",
      width,
      height,
      density,
      DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
      imageReader?.surface,
      null,
      null
    )

    // Wait a bit for the virtual display to be ready
    Handler(Looper.getMainLooper()).postDelayed({
      val image = imageReader?.acquireLatestImage()
      val bitmap = image?.let { convertImageToBitmap(it) }
      image?.close()

      // Clean up
      virtualDisplay?.release()
      virtualDisplay = null
      imageReader?.close()
      imageReader = null

      callback(bitmap)
    }, 100)
  }

  /**
   * Converts an Image to a Bitmap
   */
  private fun convertImageToBitmap(image: Image): Bitmap {
    val planes = image.planes
    val buffer: ByteBuffer = planes[0].buffer
    val pixelStride = planes[0].pixelStride
    val rowStride = planes[0].rowStride
    val rowPadding = rowStride - pixelStride * image.width

    val bitmap = Bitmap.createBitmap(
      image.width + rowPadding / pixelStride,
      image.height,
      Bitmap.Config.ARGB_8888
    )
    bitmap.copyPixelsFromBuffer(buffer)

    // Crop if there's padding
    return if (rowPadding > 0) {
      Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
    } else {
      bitmap
    }
  }

  /**
   * Releases all resources
   */
  fun release() {
    virtualDisplay?.release()
    virtualDisplay = null
    imageReader?.close()
    imageReader = null
    mediaProjection?.stop()
    mediaProjection = null
  }

  fun isReady(): Boolean {
    val ready = mediaProjection != null
    Log.d(TAG, "isReady() = $ready")
    return ready
  }
}

