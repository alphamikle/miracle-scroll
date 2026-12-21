package app.miraclescroll.video

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.net.Uri
import java.io.IOException

internal data class VideoSource(val uri: Uri, val size: FrameSize, val preview: Bitmap) {
  companion object {
    fun read(resolver: ContentResolver, uri: Uri): VideoSource {
      val options = BitmapFactory.Options().apply { inSampleSize = 1; inJustDecodeBounds = true }
      resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
      val size = FrameSize(options.outWidth, options.outHeight)
      options.inJustDecodeBounds = false
      // Only this lightweight copy is ever drawn by Compose.
      while (size.height / options.inSampleSize > 4096 || size.width / options.inSampleSize > 720) {
        options.inSampleSize *= 2
      }
      val preview = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw IOException("Cannot read screenshot")
      return VideoSource(uri, size, preview)
    }
  }

  @Suppress("DEPRECATION")
  fun decoder(resolver: ContentResolver): BitmapRegionDecoder =
    resolver.openInputStream(uri)?.use { BitmapRegionDecoder.newInstance(it, false) }
      ?: throw IOException("Cannot decode screenshot regions")
}
