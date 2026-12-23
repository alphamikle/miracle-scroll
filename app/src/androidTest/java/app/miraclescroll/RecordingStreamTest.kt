package app.miraclescroll

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.PngRows
import app.miraclescroll.importflow.ImportAccess
import app.miraclescroll.importflow.ImportEngine
import app.miraclescroll.importflow.ImportFailure
import app.miraclescroll.importflow.RECORDING_COLUMNS
import app.miraclescroll.importflow.RecordingReplay
import app.miraclescroll.importflow.RecordingSample
import app.miraclescroll.importflow.RecordingStream
import app.miraclescroll.importflow.WindowCodec
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.WatermarkStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import kotlin.random.Random

class RecordingStreamTest {
    // 4.8 seconds at 30 fps, 45% overlap. The raw 512 x 101952 raster exceeds 192 MiB.
    private val width = 512
    private val height = 1280
    private val travel = 704
    private val frames = 144
    private val rows = height + (frames - 1) * travel

    @Test fun replayRejectsSkippedAndMissingFinalPresentationTimes() {
        val stream = RecordingStream()
        val document = Random(401).nextBytes((height + travel) * RECORDING_COLUMNS)
        fun sample(top: Int, time: Long) = RecordingSample(time, width, height,
            document.copyOfRange(top * RECORDING_COLUMNS, (top + height) * RECORDING_COLUMNS))
        val first = sample(travel, 0L)
        val last = sample(0, 33_333L)
        stream.observe(first) { false }
        stream.observe(last) { false }
        val record = checkNotNull(stream.finish { false }).encode()
        fun replay(): RecordingReplay {
            var pending = true
            return RecordingReplay {
                if (pending) WindowCodec.decode(record).also { pending = false } else null
            }
        }
        // Reverse motion puts the first chronological frame last in spatial order.
        assertThrows(ImportFailure::class.java) { replay().wants(last.timeUs) }
        val truncated = replay()
        truncated.accept(first, { _, page -> assertEquals(first.timeUs, page.timeUs) },
            { fail("Committed an incomplete window") })
        assertThrows(ImportFailure::class.java) { truncated.finish() }
    }

    @Test fun freeLengthRecordingPublishesAllBandsBeyondTheBitmapLimit() =
        verifyRecording(reverse = false)

    @Test fun minuteLongReverseRecordingPublishesInDocumentOrder() =
        verifyRecording(reverse = true)

    private fun verifyRecording(reverse: Boolean) {
        val directory = File(testApp.cacheDir, "shared").apply { mkdirs() }
        val video = File.createTempFile("recording-stream-", ".mp4", directory)
        // Keep the recent capture and watermark preferences local to this test.
        val prefs = video.nameWithoutExtension
        val context = object : ContextWrapper(testApp) {
            override fun getSharedPreferences(name: String?, mode: Int) =
                baseContext.getSharedPreferences(prefs, Context.MODE_PRIVATE)
        }
        try {
            encode(video, reverse)
            val source = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", video)
            val access = ImportAccess(0, { null }, { null }, { reverse })
            var commits = 0
            val output = runBlocking(Dispatchers.IO) {
                ImportEngine.create(context, listOf(source), recording = true, access = access,
                    beginCommit = { commits++ }) {}
            }
            try {
                assertEquals(1, commits)
                verifyPublishedPng(context, output)
            } finally {
                assertEquals(1, context.contentResolver.delete(output, null, null))
            }
        } finally {
            video.delete()
            testApp.deleteSharedPreferences(prefs)
        }
    }

    // Each 8x8 block is one bit. Read every body row at block centers to tolerate
    // AVC edge ringing while detecting even a one-row shift at a band boundary.
    private fun pattern(y: Int) = Random(y / 8).nextLong()

    private fun verifyPublishedPng(context: Context, output: Uri) {
        val watermark = CaptureWatermark.plan(width, WatermarkStore.current(context))
        val descriptor = checkNotNull(context.contentResolver.openFileDescriptor(output, "r"))
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { file ->
            val header = PngHeader.read(file)
            assertEquals(width, header.width)
            assertEquals(rows + watermark.extra, header.height)
            val pixels = IntArray(width / 8)
            PngRows(file, header, 64 * 1024).use { png ->
                for (y in 0 until rows) {
                    png.read(watermark.above + y, 4, 8, pixels) {}
                    val bits = pattern(y)
                    for (x in pixels.indices) {
                        val pixel = pixels[x]
                        val light = bits and (1L shl x) != 0L
                        val low = if (light) 144 else 0
                        val high = if (light) 255 else 111
                        if (Color.alpha(pixel) != 255 || Color.red(pixel) !in low..high ||
                            Color.green(pixel) !in low..high || Color.blue(pixel) !in low..high) {
                            fail("Body pixel (${x * 8 + 4}, $y): expected light=$light, got ${pixel.toUInt().toString(16)}")
                        }
                    }
                }
                // Also require the last scanline of the published file to decode.
                png.read(header.height - 1, 4, 8, pixels) {}
            }
        }
    }

    private val line = ByteArray(width)
    private val neutral = ByteArray(width) { 128.toByte() }

    private fun draw(image: Image, top: Int) {
        for ((channel, plane) in image.planes.withIndex()) {
            val buffer = plane.buffer
            val base = buffer.position()
            val columns = if (channel == 0) width else width / 2
            val count = (columns - 1) * plane.pixelStride + 1
            for (y in 0 until if (channel == 0) height else height / 2) {
                if (channel == 0 && y % 8 == 0) {
                    check(plane.pixelStride == 1)
                    val bits = pattern(top + y)
                    for (x in 0 until width / 8) {
                        val level = if (bits and (1L shl x) == 0L) 44 else 210
                        line.fill(level.toByte(), x * 8, x * 8 + 8)
                    }
                }
                buffer.position(base + y * plane.rowStride)
                // Interleaved U and V share the same neutral value.
                buffer.put(if (channel == 0) line else neutral, 0, count)
            }
        }
    }

    // Generate directly into flexible YUV input buffers. No source image, GPU
    // surface, real media or full-size document is needed at any point.
    private fun encode(file: File, reverse: Boolean) {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            // All-intra AVC keeps temporal prediction artifacts out of the pixel oracle.
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val codec = MediaCodec.createByCodecName(checkNotNull(codecs.findEncoderForFormat(format)))
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val info = MediaCodec.BufferInfo()
                var track = -1
                var next = 0
                var written = 0
                var idle = 0
                while (true) {
                    check(++idle < 1000) { "AVC encoder stalled at frame $next" }
                    if (next <= frames) {
                        val slot = codec.dequeueInputBuffer(2_000)
                        if (slot >= 0) {
                            val eos = next == frames
                            if (!eos) draw(checkNotNull(codec.getInputImage(slot)),
                                (if (reverse) frames - 1 - next else next) * travel)
                            codec.queueInputBuffer(slot, 0, if (eos) 0 else width * height * 3 / 2,
                                next * 1_000_000L / (if (reverse) 2 else 30), if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                            next++
                            idle = 0
                        }
                    }
                    val out = codec.dequeueOutputBuffer(info, 10_000)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    } else if (out >= 0) {
                        idle = 0
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(out)), info)
                                written++
                            }
                        } finally {
                            codec.releaseOutputBuffer(out, false)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
                muxer.stop()
                assertEquals(frames, written)
            } finally {
                muxer.release()
            }
        } finally {
            codec.release()
        }
    }
}
