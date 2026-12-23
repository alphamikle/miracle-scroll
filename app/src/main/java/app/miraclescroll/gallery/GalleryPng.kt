package app.miraclescroll.gallery

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.io.Closeable
import java.io.FileInputStream

// Both home and the gallery may have several tiles entering composition at once.
@OptIn(ExperimentalCoroutinesApi::class)
internal val thumbnailReads = Dispatchers.IO.limitedParallelism(2)

internal inline fun <T> ContentResolver.withPng(uri: Uri, block: (FileInputStream, PngHeader) -> T): T {
  val descriptor = checkNotNull(openFileDescriptor(uri, "r"))
  return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { block(it, PngHeader.read(it)) }
}

internal fun screenshotThumbnail(
  resolver: ContentResolver, uri: Uri, maxWidth: Int, checkActive: () -> Unit
): Bitmap = resolver.withPng(uri) { file, header ->
  GalleryPng(file, header, thumbnail = true).use { image ->
    val height = minOf(header.height, header.width * 5 / 2)
    val area = Rect(0, 0, header.width, height)
    image.decode(area, sampleFor(area, maxWidth, maxWidth * 5 / 2), checkActive)
  }
}

private const val MAX_TILE_PIXELS = 4_194_304L

private fun sampled(size: Int, sample: Int) = (size - 1) / sample + 1

internal fun sampleFor(area: Rect, width: Int = 4096, height: Int = 4096, minimum: Int = 1): Int {
  var sample = minimum
  while (sampled(area.width(), sample) > width || sampled(area.height(), sample) > height ||
    sampled(area.width(), sample).toLong() * sampled(area.height(), sample) > MAX_TILE_PIXELS) {
    sample *= 2
  }
  return sample
}

@Suppress("DEPRECATION")
internal class GalleryPng(
  file: FileInputStream, private val header: PngHeader, thumbnail: Boolean = false,
  private val video: Boolean = false
) : Closeable {
  // Android's InputStream constructor copies the encoded file. Use an FD only
  // within a known byte budget, even on devices that normally mmap the data.
  private val decoder = if (header.fitsBitmap) {
    checkNotNull(BitmapRegionDecoder.newInstance(file.fd, false))
  } else null
  // The next encoder frame overlaps most of the current viewport.
  private val rows = if (decoder == null) PngRows(file, header, when {
    thumbnail -> 0
    video -> 24 shl 20
    else -> 8 shl 20
  }) else null

  fun decode(area: Rect, sample: Int, checkActive: () -> Unit): Bitmap {
    checkActive()
    require(sample > 0 && area.left >= 0 && area.top >= 0 &&
      area.right <= header.width && area.bottom <= header.height && !area.isEmpty)
    val width = sampled(area.width(), sample)
    val height = sampled(area.height(), sample)
    val limit = if (video) 9_000_000L else MAX_TILE_PIXELS
    require(width.toLong() * height <= limit)
    decoder?.let {
      return checkNotNull(it.decodeRegion(area, BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }))
    }
    val source = checkNotNull(rows)
    val pixels = IntArray(width)
    // A deep seek can be superseded many times during a fling.
    source.read(area.top, area.left, sample, pixels, checkActive)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
      bitmap.setPixels(pixels, 0, width, 0, 0, width, 1)
      for (y in 1 until height) {
        checkActive()
        source.read(area.top + y * sample, area.left, sample, pixels, checkActive)
        bitmap.setPixels(pixels, 0, width, 0, y, width, 1)
      }
      return bitmap
    } catch (failure: Throwable) {
      bitmap.recycle()
      throw failure
    }
  }

  override fun close() {
    decoder?.recycle()
    rows?.close()
  }
}
