package app.miraclescroll

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

internal val testApp get() = InstrumentationRegistry.getInstrumentation().targetContext

internal inline fun <T> Bitmap.owned(block: (Bitmap) -> T): T =
    try { block(this) } finally { recycle() }

internal fun texture(x: Int, y: Int): Int {
    val seed = (y * 65537 + x) * 0x45d9f3b
    val mixed = (seed xor (seed ushr 16)) * 0x45d9f3b
    return mixed or 0xff000000.toInt()
}

internal fun raster(width: Int, height: Int, pixel: (Int, Int) -> Int): Bitmap {
    val pixels = IntArray(width * height) { pixel(it % width, it / width) }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

internal class PngFiles {
    private val files = mutableListOf<File>()

    fun write(image: Bitmap): Uri {
        val file = File.createTempFile("raster-", ".png", testApp.cacheDir)
        files.add(file)
        file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return Uri.fromFile(file)
    }

    fun delete() = files.forEach { it.delete() }
}

// Row-major, big-endian ARGB bytes, independent of PNG encoding and bitmap stride.
internal fun assertRaster(label: String, image: Bitmap, width: Int, height: Int, pixel: (Int, Int) -> Int) {
    assertEquals(width, image.width)
    assertEquals(height, image.height)
    val digest = MessageDigest.getInstance("SHA-256")
    val row = IntArray(width)
    val expected = IntArray(width)
    val bytes = ByteBuffer.allocate(width * 4)
    for (y in 0 until height) {
        image.getPixels(row, 0, width, 0, y, width, 1)
        for (x in row.indices) expected[x] = pixel(x, y)
        assertArrayEquals("$label row $y", expected, row)
        bytes.asIntBuffer().put(row)
        digest.update(bytes.array())
    }
    val hex = digest.digest().joinToString("") { "%02x".format(it) }
    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
        putString("stream", "\n$label ${width}x$height sha256=$hex\n")
    })
}
