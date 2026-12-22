package app.miraclescroll

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import app.miraclescroll.importflow.ImportFailure
import app.miraclescroll.importflow.RecordingStitcher
import app.miraclescroll.video.FrameSize
import app.miraclescroll.video.ScrollVideoExporter
import app.miraclescroll.video.VideoSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.abs

class RecordingVideoTest {
    private val width = 320
    private val height = 480

    // Macroblock-aligned motion with a unique, high-contrast pattern on every screen.
    private fun marker(x: Int, y: Int): Int =
        if (texture(x / 8, y / 8) and 0x8000 == 0) Color.rgb(32, 32, 32) else Color.rgb(224, 224, 224)

    private fun withSource(rows: Int, test: (VideoSource) -> Unit) {
        val files = PngFiles()
        try {
            val uri = raster(width, rows, ::marker).owned(files::write)
            val source = VideoSource.read(testApp.contentResolver, uri)
            source.preview.owned { test(source) }
        } finally {
            files.delete()
        }
    }

    private fun encode(source: VideoSource, job: Job = Job(), progress: (Float) -> Unit = {}): File {
        val size = FrameSize(width, height)
        val encoder = ScrollVideoExporter.encoderFor(size).copy(size = size, bitrate = 2_000_000)
        return ScrollVideoExporter.temporary(testApp, source, encoder, 1, job, MutableStateFlow(true), progress)
    }

    private fun verifyTimeline(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            assertEquals(1, extractor.trackCount)
            assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(0)
            for (i in 0..60) {
                assertTrue("timestamp $i: ${extractor.sampleTime}", abs(extractor.sampleTime - i * 1_000_000L / 30) <= 2)
                extractor.advance()
            }
            assertEquals(-1L, extractor.sampleTime)
        } finally {
            extractor.release()
        }
    }

    // AVC is lossy. Recover the two levels from the decoded pixels before comparing hashes.
    private fun verifyPixels(label: String, image: Bitmap, rows: Int, offset: Int) {
        assertEquals(width, image.width)
        assertEquals(rows, image.height)
        val pixels = IntArray(width * rows)
        image.getPixels(pixels, 0, width, 0, 0, width, rows)
        for (i in pixels.indices) {
            val rgb = pixels[i]
            val level = if (Color.green(rgb) < 128) 32 else 224
            if (abs(Color.red(rgb) - level) > 40 || abs(Color.green(rgb) - level) > 40 ||
                abs(Color.blue(rgb) - level) > 40) fail("$label: unexpected color at pixel $i")
            pixels[i] = Color.rgb(level, level, level)
        }
        Bitmap.createBitmap(pixels, width, rows, Bitmap.Config.ARGB_8888).owned {
            assertRaster(label, it, width, rows) { x, y -> marker(x, y + offset) }
        }
    }

    @Test fun temporaryVideoAndReimportCoverTheEntireDocument() = withSource(3 * height) { source ->
        val file = encode(source)
        try {
            verifyTimeline(file)
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(file.absolutePath)
                for (i in listOf(0, 30, 32, 33, 60)) {
                    requireNotNull(reader.getFrameAtIndex(i)).owned { verifyPixels("video-$i", it, height, i * 16) }
                }
            } finally {
                reader.release()
            }
            val progress = mutableListOf<Float>()
            runBlocking { RecordingStitcher.stitch(testApp, Uri.fromFile(file)) { progress.add(it) } }.owned {
                verifyPixels("recording", it, height * 3, 0)
            }
            assertEquals(1f, progress.last(), 0f)
            assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
        } finally {
            file.delete()
        }
    }

    @Test fun stationaryVideoCannotProduceAScroll() = withSource(height) { source ->
        val file = encode(source)
        try {
            runBlocking { RecordingStitcher.stitch(testApp, Uri.fromFile(file)) {} }.recycle()
            fail("Stationary recording was accepted")
        } catch (failure: ImportFailure) {
            assertNull(failure.pair)
        } finally {
            file.delete()
        }
    }

    @Test fun cancelledEncodeRemovesPartialVideo() = withSource(3 * height) { source ->
        val folder = File(testApp.cacheDir, "shared")
        fun videos() = folder.listFiles().orEmpty().filter { it.extension == "mp4" }.toSet()
        val initial = videos()
        val job = Job()
        try {
            encode(source, job) { if (it > 0f) job.cancel() }.delete()
            fail("Cancelled export returned a file")
        } catch (cancelled: CancellationException) {
            assertTrue(job.isCancelled)
            assertEquals(initial, videos())
        }
    }
}
