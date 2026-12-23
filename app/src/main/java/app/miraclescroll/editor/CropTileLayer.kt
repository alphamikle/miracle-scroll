package app.miraclescroll.editor

import android.graphics.Bitmap
import app.miraclescroll.gallery.GalleryPng
import app.miraclescroll.gallery.PngHeader
import java.io.FileInputStream
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import app.miraclescroll.util.CaptureWatermark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Owns one serial decoder, one in-flight region and only the tiles intersecting the viewport. */
internal class CropTileLayer(
  private val image: LongScreenshotCropView.Image,
  private val invalidate: () -> Unit,
  private val onStatus: (Status) -> Unit
) {
  private companion object {
    const val TILE_SIDE = 512
  }

  enum class Status { READY, LOADING, ERROR }

  private data class Tile(val bounds: Rect, val sample: Int)
  private data class Grid(val columns: IntRange, val rows: IntRange, val sample: Int)
  private data class Request(val tiles: Set<Tile>, val signatureRow: Int?, val attempt: Int = 0)

  private val scope = CoroutineScope(Dispatchers.Main.immediate)
  private val request = MutableStateFlow(Request(emptySet(), null))
  private val bitmaps = mutableMapOf<Tile, Bitmap>()
  // Adjacent tiles share the exact same fractional boundary. Antialiasing their outer
  // edges independently leaves a translucent seam, even with nearest-neighbor sampling.
  private val paint = Paint(0)
  private val destination = RectF()
  private var decoder: BitmapRegionDecoder? = null
  private var input: FileInputStream? = null
  private var streamed: GalleryPng? = null
  private var grid: Grid? = null
  private var colorRow = -1
  private var edgeColor = 0

  init {
    scope.launch {
      try {
        request.collectLatest { area ->
          try {
            val row = area.signatureRow
            if ((row != null && row != colorRow) || !bitmaps.keys.containsAll(area.tiles)) {
              onStatus(Status.LOADING)
            }
            if (row != null && row != colorRow) {
              edgeColor = withContext(Dispatchers.IO) { readEdgeColor(row) }
              colorRow = row
              invalidate()
            }
            for (tile in area.tiles) {
              if (tile in bitmaps) continue
              var unpublished: Bitmap? = null
              try {
                withContext(Dispatchers.IO) { unpublished = decode(tile.bounds, tile.sample) }
                ensureActive()
                if (tile in request.value.tiles) {
                  bitmaps[tile] = checkNotNull(unpublished)
                  unpublished = null
                  invalidate()
                }
              } finally {
                unpublished?.recycle()
              }
            }
            onStatus(Status.READY)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            failed(e)
          } catch (e: OutOfMemoryError) {
            failed(e)
          }
        }
      } finally {
        withContext(NonCancellable + Dispatchers.IO) {
          decoder?.recycle()
          streamed?.close()
          input?.close()
        }
      }
    }
  }

  fun update(visible: Rect, scale: Double, signatureRow: Int?) {
    val nextGrid = if (image.previewSample > 1 && scale * image.previewSample > 1.0 && !visible.isEmpty) {
      val sample = Integer.highestOneBit((1.0 / scale).toInt().coerceAtLeast(1))
      val side = TILE_SIDE * sample
      Grid(visible.left / side..(visible.right - 1) / side, visible.top / side..(visible.bottom - 1) / side, sample)
    } else null
    val previous = request.value
    if (nextGrid == grid) {
      if (signatureRow != previous.signatureRow) request.value = previous.copy(signatureRow = signatureRow)
      return
    }
    grid = nextGrid
    val tiles = if (nextGrid == null) emptySet() else visibleTiles(nextGrid, visible)
    // RenderThread can still reference an evicted bitmap in a previously recorded frame.
    bitmaps.keys.retainAll(tiles)
    request.value = Request(tiles, signatureRow, previous.attempt)
  }

  private fun visibleTiles(grid: Grid, visible: Rect): Set<Tile> {
    val side = TILE_SIDE * grid.sample
    val tiles = mutableListOf<Tile>()
    for (row in grid.rows) {
      for (column in grid.columns) {
        val x = column * side
        val y = row * side
        val right = x + minOf(side, image.width - x)
        val bottom = y + minOf(side, image.height - y)
        tiles += Tile(Rect(x, y, right, bottom), grid.sample)
      }
    }
    // Visit strips in file order to avoid restarting PNG inflation on every tile.
    if (image.streamed) return tiles.toSet()
    // Decode the join under inspection before tiles near the edges of the screen.
    return tiles.sortedBy {
      val dx = it.bounds.exactCenterX() - visible.exactCenterX()
      val dy = it.bounds.exactCenterY() - visible.exactCenterY()
      dx * dx + dy * dy
    }.toSet()
  }

  fun retry() {
    request.value = request.value.copy(attempt = request.value.attempt + 1)
  }

  fun signatureColor(row: Int): Int? = if (row == colorRow) edgeColor else null

  fun draw(canvas: Canvas, left: Double, top: Double, scale: Double) {
    paint.isFilterBitmap = scale < 1.0
    for ((tile, bitmap) in bitmaps) {
      val r = tile.bounds
      destination.set(
        (left + r.left * scale).toFloat(), (top + r.top * scale).toFloat(),
        (left + r.right * scale).toFloat(), (top + r.bottom * scale).toFloat()
      )
      canvas.drawBitmap(bitmap, null, destination, paint)
    }
  }

  fun close() {
    scope.cancel()
    bitmaps.clear()
  }

  private suspend fun readEdgeColor(row: Int): Int {
    if (image.previewSample == 1) return CaptureWatermark.edgeColor(image.preview, row)
    val strip = decode(Rect(0, row, image.width, row + 1), 1)
    return try {
      CaptureWatermark.edgeColor(strip)
    } finally {
      strip.recycle()
    }
  }

  @Suppress("DEPRECATION") // The two-argument factory supports API 30.
  private suspend fun decode(bounds: Rect, sample: Int): Bitmap {
    if (image.streamed) {
      val job = kotlinx.coroutines.currentCoroutineContext()
      val reader = streamed ?: run {
        val file = FileInputStream(image.path)
        try {
          GalleryPng(file, PngHeader.read(file)).also {
            input = file
            streamed = it
          }
        } catch (error: Throwable) {
          file.close()
          throw error
        }
      }
      return reader.decode(bounds, sample) { job.ensureActive() }
    }
    val reader = decoder ?: BitmapRegionDecoder.newInstance(image.path, false)?.also { decoder = it }
      ?: throw IOException("Could not open the crop source")
    val options = BitmapFactory.Options().apply {
      inSampleSize = sample
      inScaled = false
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return reader.decodeRegion(bounds, options) ?: throw IOException("Could not decode region $bounds")
  }

  private fun failed(cause: Throwable) {
    Log.w("CropTileLayer", "Could not read screenshot detail", cause)
    onStatus(Status.ERROR)
  }
}
