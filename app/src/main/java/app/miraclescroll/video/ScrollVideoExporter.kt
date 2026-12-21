package app.miraclescroll.video

import android.content.Context
import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException

internal data class VideoEncoder(
  val name: String, val size: FrameSize, val bitrate: Int, val useYuv: Boolean = false
)

internal object ScrollVideoExporter {
  private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

  /** Prefer a hardware encoder, lowering resolution if necessary without stretching the image. */
  fun encoderFor(ratio: FrameSize): VideoEncoder {
    val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
      .filter { it.isEncoder && !it.isAlias && MIME in it.supportedTypes }
      .sortedByDescending { it.isHardwareAccelerated }
    for (width in listOf(1080, 960, 864, 720, 576, 480, 360)) {
      val size = ratio.atWidth(width)
      for (codec in encoders) {
        val caps = codec.getCapabilitiesForType(MIME)
        val useYuv = codec.isSoftwareOnly || !codec.isHardwareAccelerated
        val input = if (useYuv) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
          else MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        if (input !in caps.colorFormats) continue
        val video = caps.videoCapabilities ?: continue
        if (!video.areSizeAndRateSupported(width, size.height, ScrollPlan.FPS.toDouble())) continue
        return VideoEncoder(codec.name, size, video.bitrateRange.clamp(width * size.height * 5), useYuv)
      }
    }
    throw IOException("No AVC encoder for the selected aspect ratio")
  }

  /** Start the gallery clock at publication, even if encoding took several minutes. */
  fun export(
    context: Context, source: VideoSource, encoder: VideoEncoder, secondsPerScreen: Int,
    job: Job, premium: StateFlow<Boolean>, onProgress: (Float) -> Unit
  ): Uri {
    val file = temporary(context, source, encoder, secondsPerScreen, job, premium) { onProgress(it * .95f) }
    try {
      return publish(context.contentResolver, file, job, premium, onProgress)
    } finally {
      file.delete()
    }
  }

  /** Transfer ownership of the closed MP4 only when every frame has been encoded. */
  fun temporary(
    context: Context, source: VideoSource, encoder: VideoEncoder, secondsPerScreen: Int,
    job: Job, premium: StateFlow<Boolean>, onProgress: (Float) -> Unit
  ): File {
    fun checkActive() {
      job.ensureActive()
      check(premium.value) { "Premium required" }
    }
    checkActive()
    val plan = ScrollPlan(source.size, encoder.size, secondsPerScreen)
    val estimate = encoder.bitrate.toLong() * plan.durationMs / 8000L
    if (context.cacheDir.usableSpace < estimate + 1_048_576L) throw IOException("Not enough space for video")
    val file = VideoActions.temporaryFile(context)
    var completed = false
    try {
      val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      try {
        checkActive()
        encode(context.contentResolver, source, encoder, plan, muxer, ::checkActive, onProgress)
        muxer.stop()
      } finally {
        muxer.release()
      }
      checkActive()
      check(file.length() > 0L)
      completed = true
      return file
    } finally {
      if (!completed) file.delete()
    }
  }

  private fun publish(
    resolver: ContentResolver, file: File, job: Job, premium: StateFlow<Boolean>, onProgress: (Float) -> Unit
  ): Uri {
    job.ensureActive()
    check(premium.value)
    val values = ContentValues().apply {
      put(MediaStore.Video.Media.DISPLAY_NAME, "Scroll_${System.currentTimeMillis()}.mp4")
      put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
      put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Miracle Scroll")
      put(MediaStore.Video.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
      ?: throw IOException("Cannot create gallery entry")
    var published = false
    try {
      val size = file.length()
      checkNotNull(resolver.openOutputStream(uri)).use { output ->
        file.inputStream().use { input ->
          val buffer = ByteArray(256 * 1024)
          var copied = 0L
          while (true) {
            job.ensureActive()
            check(premium.value)
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            copied += count
            onProgress(.95f + .05f * copied / size)
          }
          check(copied == size)
        }
      }
      job.ensureActive()
      check(premium.value)
      values.clear()
      values.put(MediaStore.Video.Media.IS_PENDING, 0)
      values.put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
      val updated = try {
        resolver.update(uri, values, null, null)
      } catch (_: IllegalArgumentException) {
        // Some providers treat the capture timestamp as scanner-owned.
        job.ensureActive()
        check(premium.value)
        values.remove(MediaStore.Video.Media.DATE_TAKEN)
        resolver.update(uri, values, null, null)
      }
      check(updated == 1)
      published = true
      return uri
    } finally {
      if (!published) runCatching { resolver.delete(uri, null, null) }
    }
  }

  private fun encode(
    resolver: ContentResolver, source: VideoSource, encoder: VideoEncoder, plan: ScrollPlan,
    muxer: MediaMuxer, checkActive: () -> Unit, onProgress: (Float) -> Unit
  ) {
    val format = MediaFormat.createVideoFormat(MIME, plan.frame.width, plan.frame.height).apply {
      if (encoder.useYuv) {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
      } else {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
      }
      setInteger(MediaFormat.KEY_BIT_RATE, encoder.bitrate)
      setInteger(MediaFormat.KEY_FRAME_RATE, ScrollPlan.FPS)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
      setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
    }
    val codec = MediaCodec.createByCodecName(encoder.name)
    try {
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      val input = if (encoder.useYuv) null else codec.createInputSurface()
      try {
        codec.start()
        val info = MediaCodec.BufferInfo()
        var track = -1
        var written = 0
        fun drain(finishing: Boolean) {
          var idle = 0
          while (true) {
            checkActive()
            val index = codec.dequeueOutputBuffer(info, if (finishing) 10_000L else 0L)
            when {
              index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                if (!finishing) return
                check(++idle < 1000) { "Encoder timed out" }
              }
              index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
              }
              index >= 0 -> {
                idle = 0
                try {
                  if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    check(track >= 0)
                    muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(index)), info)
                    written++
                  }
                } finally {
                  codec.releaseOutputBuffer(index, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
              }
            }
          }
        }

        val decoder = source.decoder(resolver)
        try {
          check(decoder.width == source.size.width && decoder.height == source.size.height)
          if (input == null) {
            SoftwareVideoRenderer(plan).use { renderer ->
              for (index in 0..plan.frameCount) {
                var attempts = 0
                var slot: Int
                do {
                  drain(false)
                  slot = codec.dequeueInputBuffer(10_000L)
                  check(++attempts <= 1000) { "Encoder input timed out" }
                } while (slot < 0)
                val timestamp = plan.timestampNs(index) / 1000L
                if (index == plan.frameCount) {
                  codec.queueInputBuffer(slot, 0, 0, timestamp, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                  renderer.draw(decoder, index, checkNotNull(codec.getInputImage(slot)), checkActive)
                  codec.queueInputBuffer(slot, 0, plan.frame.width * plan.frame.height * 3 / 2, timestamp, 0)
                  if (index % 3 == 0) onProgress(index.toFloat() / plan.frameCount)
                }
              }
            }
          } else VideoRenderer(plan).use { renderer ->
            renderer.start(input)
            for (index in 0 until plan.frameCount) {
              drain(false)
              renderer.draw(decoder, index)
              if (index % 3 == 0) onProgress(index.toFloat() / plan.frameCount)
            }
            codec.signalEndOfInputStream()
          }
          drain(true)
          check(written == plan.frameCount) { "Incomplete video" }
        } finally {
          decoder.recycle()
        }
      } finally {
        input?.release()
      }
    } finally {
      codec.release()
    }
  }
}
