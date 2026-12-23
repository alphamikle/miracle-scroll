package app.miraclescroll.importflow

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Optional, single-owner scratch space between ordering and rendering. Store only
 * opaque sRGB pixels, for which getPixels/setPixels is an exact round trip.
 * No descriptor to a provider, encoded input or Bitmap survives the ordering pass.
 */
internal class ScreenshotCache : Closeable {
  private class Page(val offset: Long, val width: Int, val height: Int, val size: Int, val digest: ByteArray)

  private val pages = HashMap<Uri, Page>()
  private var file: RandomAccessFile? = null
  private var limit = 0L
  private var disabled = false
  private var encoded = ByteArray(0)
  private var spare: Bitmap? = null
  private var block = IntArray(0)
  private val bytes = ByteArray(SCREENSHOT_BLOCK_PIXELS * 4)
  private val packed = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer()

  private fun length(asset: AssetFileDescriptor): Int {
    val stat = Os.fstat(asset.fileDescriptor)
    val size = stat.st_size
    if (!OsConstants.S_ISREG(stat.st_mode) || asset.startOffset != 0L ||
      (asset.declaredLength >= 0 && asset.declaredLength != size) || size !in 8L..MAX_ENCODED) return 0
    return size.toInt()
  }

  /** Decode the same bounded snapshot that we hash. A provider can replace a
   * regular file's contents even while its descriptor remains open. */
  private fun snapshot(asset: AssetFileDescriptor, check: () -> Unit): Int {
    val fd = asset.fileDescriptor
    try {
      val size = length(asset)
      if (size == 0 || Os.pread(fd, bytes, 0, 8, 0L) != 8 ||
        ByteBuffer.wrap(bytes).long != PNG_SIGNATURE) return 0
      if (encoded.size < size) {
        val capacity = Integer.highestOneBit(size - 1) * 2
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
        if (free < 4L * capacity) return 0
        encoded = ByteArray(capacity)
      }
      var at = 0
      while (at < size) {
        check()
        val n = Os.pread(fd, encoded, at, minOf(size - at, bytes.size), at.toLong())
        if (n <= 0) return 0
        at += n
      }
      return if (length(asset) == size && ByteBuffer.wrap(encoded).long == PNG_SIGNATURE) size else 0
    } catch (_: ErrnoException) {
      return 0
    }
  }

  private fun matches(asset: AssetFileDescriptor, page: Page, check: () -> Unit): Boolean {
    try {
      if (length(asset) != page.size) return false
      val hash = MessageDigest.getInstance("SHA-256")
      var at = 0
      while (at < page.size) {
        check()
        val n = Os.pread(asset.fileDescriptor, bytes, 0, minOf(page.size - at, bytes.size), at.toLong())
        if (n <= 0) return false
        hash.update(bytes, 0, n)
        at += n
      }
      return length(asset) == page.size && MessageDigest.isEqual(page.digest, hash.digest())
    } catch (_: ErrnoException) {
      return false
    }
  }

  private fun digest(size: Int): ByteArray = MessageDigest.getInstance("SHA-256").run {
    update(encoded, 0, size)
    digest()
  }

  private fun open(context: Context): RandomAccessFile? {
    val directory = context.cacheDir
    // Leave room for publication and for other users of the cache volume.
    limit = minOf(MAX_RASTER, (directory.usableSpace - MAX_RASTER) / 4)
    if (limit <= 0) return null
    val path = File.createTempFile("screenshots-", ".tmp", directory)
    val scratch = try {
      RandomAccessFile(path, "rw")
    } catch (error: Throwable) {
      path.delete()
      throw error
    }
    if (path.delete()) return scratch
    scratch.close()
    return null
  }

  suspend fun inspect(
    context: Context, uri: Uri, access: ImportAccess, check: () -> Unit,
    visit: (Bitmap, ((IntArray, Int) -> Unit)?) -> Boolean
  ) {
    if (!disabled && file == null) {
      file = try { open(context) } catch (_: IOException) { null }
      disabled = file == null
    }
    val scratch = file
    if (disabled || scratch == null) {
      val image = ImportEngine.decode(context, uri, access)
      try { visit(image, null) } finally { image.recycle() }
      return
    }
    val owner = checkNotNull(currentCoroutineContext()[Job])
    var headerHeight = 0
    val size: Int
    val image = context.openImport(uri, owner).use { asset ->
      size = snapshot(asset, check)
      val source = if (size == 0) ImageDecoder.createSource { asset }
        else ImageDecoder.createSource(ByteBuffer.wrap(encoded, 0, size).slice())
      ImportEngine.decodeScreenshot(source, access) { headerHeight = it }
    }
    try {
      val length = image.width.toLong() * image.height * 4
      val offset = try { scratch.filePointer } catch (_: IOException) { disabled = true; limit }
      if (offset + length > limit) disabled = true
      if (disabled || size == 0 || image.width > packed.capacity() || image.height != headerHeight ||
        image.config != Bitmap.Config.ARGB_8888 ||
        image.colorSpace?.isSrgb != true || (Build.VERSION.SDK_INT >= 34 && image.hasGainmap())) {
        visit(image, null)
        return
      }
      val keep = visit(image) { pixels, count ->
        if (!disabled) try {
          packed.rewind()
          packed.put(pixels, 0, count)
          scratch.write(bytes, 0, count * 4)
        } catch (_: IOException) {
          disabled = true
        }
      }
      if (!disabled) {
        if (keep) pages[uri] = Page(offset, image.width, image.height, size, digest(size))
        else try { scratch.seek(offset) } catch (_: IOException) { disabled = true }
      }
    } finally {
      image.recycle()
    }
  }

  fun finishOrdering() {
    encoded = ByteArray(0)
    if (pages.isEmpty()) close()
  }

  /** Only bitmaps allocated here are mutable. Reuse at most the just-retired
   * matching reference, and release it before any ordinary decoder allocation. */
  fun release(image: Bitmap) {
    if (!image.isMutable || spare != null || pages.isEmpty()) image.recycle()
    else spare = image
  }

  fun discardSpare() {
    spare?.recycle()
    spare = null
  }

  suspend fun read(context: Context, uri: Uri, access: ImportAccess, check: () -> Unit): Bitmap {
    val page = pages[uri]
    if (page == null) {
      discardSpare()
      return ImportEngine.decode(context, uri, access)
    }
    val scratch = checkNotNull(file)
    val owner = checkNotNull(currentCoroutineContext()[Job])
    return context.openImport(uri, owner).use { asset ->
      if (!matches(asset, page, check)) {
        // Re-run header, access and pixel checks on new input.
        discardSpare()
        return@use ImportEngine.decodeScreenshot(ImageDecoder.createSource { asset }, access)
      }
      check()
      access.screenshot(page.height)
      if (spare != null && (spare?.width != page.width || spare?.height != page.height)) discardSpare()
      val image = spare?.also { spare = null }
        ?: Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
      try {
        image.setHasAlpha(false)
        scratch.seek(page.offset)
        val rows = minOf(page.height, packed.capacity() / page.width)
        if (block.size < page.width * rows) block = IntArray(page.width * rows)
        for (y in 0 until page.height step rows) {
          check()
          val count = minOf(rows, page.height - y)
          scratch.readFully(bytes, 0, page.width * count * 4)
          packed.rewind()
          packed.get(block, 0, page.width * count)
          image.setPixels(block, 0, page.width, 0, y, page.width, count)
        }
        image
      } catch (error: Throwable) {
        image.recycle()
        if (error !is IOException) throw error
        ImportEngine.decodeScreenshot(ImageDecoder.createSource { asset }, access)
      }
    }
  }

  override fun close() {
    discardSpare()
    pages.clear()
    encoded = ByteArray(0)
    try { file?.close() } catch (_: IOException) {}
    file = null
  }

  private companion object {
    val PNG_SIGNATURE = 0x89504e470d0a1a0aUL.toLong()
    const val MAX_RASTER = 192L * 1024 * 1024
    const val MAX_ENCODED = 4L * 1024 * 1024
  }
}
