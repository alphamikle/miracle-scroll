package app.miraclescroll.editor.text

import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import app.miraclescroll.editor.EditorCaptureSource
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/** Private, optional metadata. Call read and save on a worker thread. */
internal object CaptureTextStore {
  private const val DIRECTORY = "capture-text"
  private const val VERSION = 2
  private const val DIGEST_BYTES = 32
  private const val MAX_IMAGE_BYTES = 320L * 1024 * 1024
  private const val MAX_SIDECAR_BYTES = 384 * 1024
  private const val DAY = 86_400_000L
  private const val MAX_GALLERY = 64
  private const val MAX_TEMP = 12
  private val lock = Any()

  fun read(
    context: Context, file: File, uri: Uri?, width: Int, height: Int, hasAccess: () -> Boolean = { true }
  ): List<TextRegion> {
    return optional(emptyList()) {
      if (!hasAccess()) return@optional emptyList()
      val sidecar = if (uri == null) {
        val source = if (file.parentFile == EditorCaptureSource.directory(context)) {
          File(context.cacheDir, "editor/${file.name}")
        } else file
        temporary(context, source)
      } else gallery(context, uri)
      if (!sidecar.isFile || file.length() !in 1..MAX_IMAGE_BYTES) return@optional emptyList()
      val bytes = synchronized(lock) {
        clean(sidecar.parentFile!!, uri == null)
        val size = sidecar.length()
        if (size !in (DIGEST_BYTES + 1L)..MAX_SIDECAR_BYTES.toLong()) return@optional emptyList()
        ByteArray(size.toInt()).also { sidecar.inputStream().use { input -> DataInputStream(input).readFully(it) } }
      }
      val identity = if (uri == null) file.name else mediaIdentity(context, uri)
      val payload = bytes.size - DIGEST_BYTES
      val input = DataInputStream(bytes.inputStream(0, payload))
      val version = input.readInt()
      if (version !in 1..VERSION || input.readUTF() != identity ||
        input.readInt() != width || input.readInt() != height) return@optional emptyList()
      // The editor opens an exact private copy of a gallery PNG. Verify the bytes it will display.
      val digest = file.inputStream().use { fingerprint(it, width, height, bytes, payload, hasAccess) }
        ?: return@optional emptyList()
      if (!hasAccess()) return@optional emptyList()
      if (!MessageDigest.isEqual(digest, bytes.copyOfRange(payload, bytes.size))) return@optional emptyList()
      val count = input.readInt()
      require(count in 1..MAX_CAPTURE_REGIONS)
      val regions = List(count) { input.readRegion(version) }
      require(input.read() == -1 && regions.all { it.validIn(width, height) })
      val verified = if (version == 1) verifyLegacy(file, width, height, regions, hasAccess) else regions
      if (hasAccess()) verified else emptyList()
    }
  }

  // V1 binds metadata to PNG bytes but predates glyph verification. Never expose a
  // legacy string solely because its sidecar digest matches. Decode bounded strips.
  @Suppress("DEPRECATION")
  private fun verifyLegacy(
    file: File, width: Int, height: Int, regions: List<TextRegion>, hasAccess: () -> Boolean
  ): List<TextRegion> {
    val rows = (2_000_000 / width).coerceAtMost(height)
    if (rows <= 0) return emptyList()
    val verifier = CaptureTextVerifier()
    val decoder = BitmapRegionDecoder.newInstance(file.path, false) ?: return emptyList()
    try {
      val verified = ArrayList<TextRegion>()
      val sorted = regions.sortedBy { it.bounds.top }
      var index = 0
      repeat(8) {
        if (!hasAccess()) return emptyList()
        if (index == sorted.size || verifier.exhausted) return verified
        val top = sorted[index].bounds.top
        val bottom = top + minOf(rows, height - top)
        val strip = decoder.decodeRegion(Rect(0, top, width, bottom), null) ?: return verified
        try {
          while (index < sorted.size) {
            val region = sorted[index]
            if (region.bounds.bottom > bottom && region.bounds.top > top) break
            index++
            if (region.bounds.bottom <= bottom && verifier.matches(strip, region.translated(0, -top))) {
              verified.add(region)
            }
          }
        } finally {
          strip.recycle()
        }
      }
      return verified
    } finally {
      decoder.recycle()
    }
  }

  fun save(
    context: Context, uri: Uri, width: Int, height: Int, regions: List<TextRegion>,
    hasAccess: () -> Boolean = { true }
  ) {
    optional(Unit) {
      if (!hasAccess()) return@optional
      val sidecar = gallery(context, uri)
      if (regions.isEmpty()) return@optional remove(context, uri)
      val identity = mediaIdentity(context, uri)
      val data = encode(identity, width, height, regions) ?: return@optional remove(context, uri)
      val digest = requireNotNull(context.contentResolver.openInputStream(uri)).use {
        fingerprint(it, width, height, data, data.size, hasAccess)
      } ?: return@optional
      if (hasAccess() && mediaIdentity(context, uri) == identity) {
        write(sidecar, data, digest, temporary = false, hasAccess = hasAccess)
      }
    }
  }

  fun save(
    context: Context, file: File, width: Int, height: Int, regions: List<TextRegion>,
    hasAccess: () -> Boolean = { true }
  ) {
    optional(Unit) {
      if (!hasAccess()) return@optional
      val sidecar = temporary(context, file)
      if (regions.isEmpty()) return@optional remove(file)
      require(file.length() in 1..MAX_IMAGE_BYTES)
      val data = encode(file.name, width, height, regions) ?: return@optional remove(file)
      val digest = file.inputStream().use { fingerprint(it, width, height, data, data.size, hasAccess) }
        ?: return@optional
      write(sidecar, data, digest, temporary = true, hasAccess = hasAccess)
    }
  }

  fun remove(context: Context, uri: Uri) {
    optional(Unit) { synchronized(lock) { gallery(context, uri).delete() } }
  }

  fun remove(file: File) {
    optional(Unit) { synchronized(lock) { temporaryFile(file).delete() } }
  }

  private fun temporary(context: Context, file: File): File {
    val cache = context.cacheDir.canonicalFile
    val directory = file.canonicalFile.parentFile
    require(directory == File(cache, "editor") || directory == cache)
    return temporaryFile(file)
  }

  private fun temporaryFile(file: File): File {
    val directory = requireNotNull(file.parentFile)
    require(directory.name == "cache" || (directory.name == "editor" && directory.parentFile?.name == "cache"))
    return File(File(directory, DIRECTORY), "${file.name}.bin")
  }

  // Insert may return external_primary while GalleryStore enumerates the synthetic external volume.
  // The row ID is also available after deletion, when a resolver query can no longer succeed.
  private fun gallery(context: Context, uri: Uri): File {
    val id = ContentUris.parseId(uri)
    require(id > 0 && (uri == ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id) ||
      uri == ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), id)))
    return File(File(context.noBackupFilesDir, DIRECTORY), "$id.bin")
  }

  private fun mediaIdentity(context: Context, uri: Uri): String {
    val columns = arrayOf(MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.MIME_TYPE, MediaColumns.IS_PENDING,
      MediaColumns.IS_TRASHED, MediaColumns.VOLUME_NAME, MediaColumns.GENERATION_ADDED, MediaColumns.GENERATION_MODIFIED)
    return requireNotNull(context.contentResolver.query(uri, columns, null, null, null)).use { row ->
      require(row.moveToFirst() && row.getString(0) == context.packageName && row.getString(1) == "image/png" &&
        row.getInt(2) == 0 && row.getInt(3) == 0)
      "${row.getString(4)}/${ContentUris.parseId(uri)}/${row.getLong(5)}/${row.getLong(6)}"
    }
  }

  /** Bind the metadata, including geometry, to the complete encoded PNG without allocating a second bitmap. */
  private fun fingerprint(
    source: InputStream, width: Int, height: Int, bytes: ByteArray, payload: Int,
    hasAccess: () -> Boolean
  ): ByteArray? {
    if (!hasAccess()) return null
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(bytes, 0, payload)
    val input = DataInputStream(DigestInputStream(source, digest))
    require(input.readLong() == 0x89504e470d0a1a0aUL.toLong() && input.readInt() == 13 &&
      input.readInt() == 0x49484452 && input.readInt() == width && input.readInt() == height)
    val buffer = ByteArray(64 * 1024)
    var length = 24L
    while (true) {
      if (!hasAccess()) return null
      val size = input.read(buffer)
      if (size < 0) break
      length += size
      require(size > 0 && length <= MAX_IMAGE_BYTES)
    }
    return digest.digest()
  }

  private fun encode(identity: String, width: Int, height: Int, regions: List<TextRegion>): ByteArray? {
    val selected = regions.boundedRegions(width, height)
    if (selected.isEmpty()) return null
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
      output.writeInt(VERSION)
      output.writeUTF(identity)
      output.writeInt(width)
      output.writeInt(height)
      output.writeInt(selected.size)
      for (region in selected) with(output) {
        writeUTF(region.text)
        writeRect(region.bounds)
        writeFloat(region.textSizePx)
        writeInt(region.maxLength)
        writeFloat(region.confidence)
        writeBoolean(region.captured)
        writeBoolean(region.color != null)
        region.color?.let { writeInt(it) }
        writeInt(region.lines.size)
        region.lines.forEach { writeRect(it) }
        writeInt(region.maxLines)
      }
    }
    require(bytes.size() + DIGEST_BYTES <= MAX_SIDECAR_BYTES)
    return bytes.toByteArray()
  }

  private fun DataOutputStream.writeRect(rect: Rect) {
    writeInt(rect.left)
    writeInt(rect.top)
    writeInt(rect.right)
    writeInt(rect.bottom)
  }

  private fun DataInputStream.readRegion(version: Int): TextRegion {
    fun rect() = Rect(readInt(), readInt(), readInt(), readInt())
    val text = readUTF()
    val bounds = rect()
    val size = readFloat()
    val limit = readInt()
    val confidence = readFloat()
    val captured = readBoolean()
    val color = if (readBoolean()) readInt() else null
    val count = readInt()
    require(count in 0..MAX_REGION_LINES)
    val lines = List(count) { rect() }
    val maxLines = if (version >= 2) readInt() else -1
    return TextRegion(text, bounds, size, limit, confidence, lines, color, captured, maxLines)
  }

  private fun write(
    sidecar: File, data: ByteArray, digest: ByteArray, temporary: Boolean,
    hasAccess: () -> Boolean
  ) = synchronized(lock) {
    if (!hasAccess()) return@synchronized
    val directory = requireNotNull(sidecar.parentFile)
    if (!directory.isDirectory && !directory.mkdirs()) return@synchronized
    val temp = File.createTempFile("pending-", ".tmp", directory)
    try {
      temp.outputStream().use {
        it.write(data)
        it.write(digest)
      }
      if (hasAccess() && temp.renameTo(sidecar)) clean(directory, temporary)
    } finally {
      temp.delete()
    }
  }

  private fun clean(directory: File, temporary: Boolean) {
    val now = System.currentTimeMillis()
    val age = if (temporary) DAY else 30 * DAY
    val limit = if (temporary) MAX_TEMP else MAX_GALLERY
    val entries = directory.listFiles { file ->
      if (file.extension == "tmp") file.delete()
      file.extension == "bin"
    } ?: return
    for ((index, file) in entries.sortedByDescending { it.lastModified() }.withIndex()) {
      val orphan = temporary && !File(directory.parentFile, file.nameWithoutExtension).isFile
      if (orphan || index >= limit || file.lastModified() !in (now - age)..(now + 60_000) ||
        file.length() > MAX_SIDECAR_BYTES) file.delete()
    }
  }

  // Metadata failures must never fail a screenshot, or log the contents of a provider exception.
  private inline fun <T> optional(fallback: T, action: () -> T): T = try {
    action()
  } catch (_: Exception) {
    fallback
  } catch (_: OutOfMemoryError) {
    fallback
  }
}
