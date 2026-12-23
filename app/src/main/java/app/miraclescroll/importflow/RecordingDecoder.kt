package app.miraclescroll.importflow

import android.content.Context
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Seek-free decoding. Input access units can be reordered, so only output PTS
 * are used to identify a frame. No persistent cache or temporary frames. */
internal class RecordingDecoder(
  private val context: Context,
  private val uri: Uri,
  private val access: ImportAccess,
  private val checkActive: () -> Unit,
  private val owner: kotlinx.coroutines.Job,
  private val rejectedDecoder: String?
) {
  class ReorderedOutput(val decoderName: String) : Exception()

  private fun createDecoder(format: MediaFormat): MediaCodec {
    val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
    if (rejectedDecoder == null) return MediaCodec.createDecoderByType(mime)

    // Software codecs can recover streams for which a hardware decoder
    // reports decode-order timestamps instead of presentation timestamps.
    val alternate = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
      !info.isEncoder && info.isSoftwareOnly && info.canonicalName != rejectedDecoder &&
        info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
        info.getCapabilitiesForType(mime).isFormatSupported(format)
    } ?: throw ImportFailure()
    return MediaCodec.createByCodecName(alternate.name)
  }

  private val planes = Array(3) { Plane() }

  /** Keep the codec fed while matching the preceding immutable samples in
   * order. No codec buffer crosses a thread boundary. Backpressure limits
   * the queue to two frames, including the one being matched. */
  fun analyze(
    onFormat: (Long) -> Unit = {},
    observe: (RecordingSample, Float) -> Unit
  ) {
    val worker = Executors.newSingleThreadExecutor()
    val pending = ArrayDeque<Future<*>>()
    fun awaitFirst() {
      try {
        pending.removeFirst().get()
      } catch (error: ExecutionException) {
        throw error.cause ?: error
      }
    }
    try {
      read({ _, _ -> true }, onFormat) { sample, fraction ->
        if (pending.size == 2) awaitFirst()
        pending.addLast(worker.submit { observe(sample, fraction) })
      }
      while (pending.isNotEmpty()) awaitFirst()
    } finally {
      // The journal and tracker are owned by the caller. Finish writing
      // before a failed decoder is retried or its scratch files are closed.
      worker.shutdownNow()
      var interrupted = false
      while (!worker.isTerminated) {
        try {
          worker.awaitTermination(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
          interrupted = true
        }
      }
      if (interrupted) Thread.currentThread().interrupt()
    }
  }

  fun read(
    wanted: (Long, Long) -> Boolean,
    onFormat: (Long) -> Unit = {},
    frame: (RecordingSample, Float) -> Unit
  ) {
    val extractor = MediaExtractor()
    try {
      context.openImport(uri, owner).use { file ->
        extractor.setDataSource(file)
        val index = (0 until extractor.trackCount).firstOrNull {
          extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: throw ImportFailure()
        extractor.selectTrack(index)
        val format = extractor.getTrackFormat(index)
        validateSize(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT))
        val duration = format.getLong(MediaFormat.KEY_DURATION, 0L)
        if (duration <= 0L) throw ImportFailure()
        access.recording(duration)
        onFormat(duration)
        val rotation = format.getInteger(MediaFormat.KEY_ROTATION, 0)
        if (rotation !in listOf(0, 90, 180, 270)) throw ImportFailure()
        format.setInteger(MediaFormat.KEY_ROTATION, 0)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val decoder = createDecoder(format)
        try {
          decoder.configure(format, null, null, 0)
          decoder.start()
          drain(extractor, decoder, duration, rotation, wanted, frame)
        } finally {
          decoder.release()
        }
      }
    } finally {
      extractor.release()
    }
  }

  private fun drain(
    input: MediaExtractor, codec: MediaCodec, duration: Long, rotation: Int,
    wanted: (Long, Long) -> Boolean, frame: (RecordingSample, Float) -> Unit
  ) {
    val info = MediaCodec.BufferInfo()
    var eos = false
    var firstUs = Long.MIN_VALUE
    var previous = Long.MIN_VALUE
    var frameInterval = 0L
    var idleSince = System.nanoTime()
    var queued = 0L
    var decoded = 0L
    while (true) {
      checkActive()
      if (System.nanoTime() - idleSince > 10_000_000_000L) throw ImportFailure()
      var fed = false
      if (!eos) {
        val index = codec.dequeueInputBuffer(if (decoded == queued) 2_000 else 0)
        if (index >= 0) {
          fed = true
          val buffer = requireNotNull(codec.getInputBuffer(index))
          val size = input.readSampleData(buffer, 0)
          if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            eos = true
          } else {
            if (size == 0 || input.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) throw ImportFailure()
            codec.queueInputBuffer(index, 0, size, input.sampleTime, 0)
            queued++
            input.advance()
          }
          idleSince = System.nanoTime()
        }
      }
      val out = codec.dequeueOutputBuffer(info, if (eos) 5_000 else if (!fed) 500 else 0)
      if (out < 0) continue
      try {
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
          decoded++
          val time = info.presentationTimeUs
          if (time < previous) throw ReorderedOutput(codec.canonicalName)
          if (firstUs == Long.MIN_VALUE) firstUs = time
          access.recording(time - firstUs)
          if (time > previous && wanted(time, duration - (time - firstUs))) {
            val format = codec.getOutputFormat(out)
            requireNotNull(codec.getOutputImage(out)).use { image ->
              prepare(image, format, rotation)
              try {
                frame(sample(time), ((time - firstUs).toFloat() / duration).coerceIn(0f, 1f))
              } finally {
                source = null
                lumaSlice = null
                uSlice = null
                vSlice = null
              }
            }
          }
          if (previous != Long.MIN_VALUE && time > previous) frameInterval = time - previous
          previous = time
        }
      } finally {
        codec.releaseOutputBuffer(out, false)
      }
      if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
      idleSince = System.nanoTime()
    }
    if (decoded < 2 || previous - firstUs < duration - frameInterval.coerceIn(500_000L, 2_000_000L)) throw ImportFailure()
  }

  private fun validateSize(w: Int, h: Int) {
    if (w !in 96..8192 || h !in 96..8192 || w.toLong() * h > 10_000_000L) throw ImportFailure()
  }

  private class Plane {
    private var bytes = ByteArray(0)
    private var row = 0
    private var stride = 0

    fun copy(plane: Image.Plane) {
      row = plane.rowStride
      stride = plane.pixelStride
      val src = plane.buffer.duplicate()
      val size = src.remaining()
      if (size !in 1..24_000_000 || stride !in 1..2 || row <= 0) throw ImportFailure()
      if (size > bytes.size) bytes = ByteArray(size)
      src.get(bytes, 0, size)
    }

    operator fun get(x: Int, y: Int): Int = bytes[y * row + x * stride].toInt() and 255

    fun sample(values: ByteArray, width: Int, height: Int, x0: Int, y0: Int, dx: Int, dy: Int) {
      val offsets = IntArray(RECORDING_COLUMNS) {
        ((2 * it + 1) * width / (2 * RECORDING_COLUMNS)) * (dx * stride + dy * row)
      }
      val step = dx * row - dy * stride
      var base = y0 * row + x0 * stride
      var index = 0
      val data = bytes
      repeat(height) {
        for (offset in offsets) values[index++] = data[base + offset]
        base += step
      }
    }
  }

  private var source: Image? = null
  private class Slice(plane: Image.Plane) {
    val data: ByteBuffer = plane.buffer.slice()
    val row = plane.rowStride
    val step = plane.pixelStride
  }
  private var lumaSlice: Slice? = null
  private var uSlice: Slice? = null
  private var vSlice: Slice? = null

  private var width = 0
  private var height = 0
  private var x0 = 0
  private var y0 = 0
  private var dx = 0
  private var dy = 0
  private var full = false
  private var hd = false

  private fun prepare(image: Image, format: MediaFormat, rotation: Int) {
    if (image.format != ImageFormat.YUV_420_888) throw ImportFailure()
    val crop = image.cropRect
    val w = if (rotation % 180 == 0) crop.width() else crop.height()
    val h = if (rotation % 180 == 0) crop.height() else crop.width()
    validateSize(w, h)
    if (width != 0 && (width != w || height != h)) throw ImportFailure()
    width = w
    height = h
    // Map oriented display coordinates back to the coded planes, including
    // decoder padding, non-zero crop origins and chroma pixel strides.
    dx = when (rotation) { 0 -> 1; 180 -> -1; else -> 0 }
    dy = when (rotation) { 90 -> -1; 270 -> 1; else -> 0 }
    x0 = if (dx < 0 || dy > 0) crop.right - 1 else crop.left
    y0 = if (dy < 0 || dx < 0) crop.bottom - 1 else crop.top
    full = format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL
    hd = format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0) == MediaFormat.COLOR_STANDARD_BT709
    source = image
    val luma = image.planes[0]
    if (dx == 1 && luma.pixelStride == 1 && luma.buffer.isDirect) lumaSlice = Slice(luma)
    else planes[0].copy(luma)
  }

  private fun sample(time: Long): RecordingSample {
    val values = ByteArray(height * RECORDING_COLUMNS)
    val y = lumaSlice
    if (y == null) planes[0].sample(values, width, height, x0, y0, dx, dy)
    else if (!FramePixels.sample(y.data, y.row, x0, y0, width, height, values)) throw ImportFailure()
    return RecordingSample(time, width, height, values)
  }

  fun loadColor() {
    val data = requireNotNull(source).planes
    if (lumaSlice != null) {
      if (data[1].buffer.isDirect && data[2].buffer.isDirect) {
        uSlice = Slice(data[1])
        vSlice = Slice(data[2])
        return
      }
      lumaSlice = null
      planes[0].copy(data[0])
    }
    planes[1].copy(data[1])
    planes[2].copy(data[2])
  }

  fun pixels(left: Int, top: Int, w: Int, h: Int, output: IntArray, offset: Int = 0) {
    if (w == 0 || h == 0) return
    val lumaPlane = lumaSlice
    if (lumaPlane != null) {
      val u = checkNotNull(uSlice)
      val v = checkNotNull(vSlice)
      for (row in 0 until h step STRIP_ROWS) {
        checkActive()
        if (!FramePixels.convert(lumaPlane.data, lumaPlane.row, u.data, u.row, u.step, v.data, v.row, v.step,
            x0 + left, y0 + top + row, w, minOf(STRIP_ROWS, h - row), full, hd, output, offset + row * w)) {
          throw ImportFailure()
        }
      }
      return
    }
    var i = offset
    val yScale = if (full) 256 else 298
    val yOffset = if (full) 0 else 16
    val rv = if (hd) (if (full) 403 else 459) else (if (full) 359 else 409)
    val gu = if (hd) (if (full) 48 else 55) else (if (full) 88 else 100)
    val gv = if (hd) (if (full) 120 else 136) else (if (full) 183 else 208)
    val bu = if (hd) (if (full) 475 else 541) else (if (full) 454 else 516)
    for (y in top until top + h) {
      var sx = x0 + left * dx - y * dy
      var sy = y0 + left * dy + y * dx
      for (x in 0 until w) {
        val luma = (planes[0][sx, sy] - yOffset) * yScale + 128
        val u = planes[1][sx / 2, sy / 2] - 128
        val v = planes[2][sx / 2, sy / 2] - 128
        val r = ((luma + rv * v) shr 8).coerceIn(0, 255)
        val g = ((luma - gu * u - gv * v) shr 8).coerceIn(0, 255)
        val b = ((luma + bu * u) shr 8).coerceIn(0, 255)
        output[i++] = -0x1000000 or (r shl 16) or (g shl 8) or b
        sx += dx
        sy += dy
      }
    }
  }
}
