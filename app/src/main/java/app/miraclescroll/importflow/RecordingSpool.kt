package app.miraclescroll.importflow

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A private, seekable scratch file. Unlink while open so even process death
 * releases the contents, and cache eviction cannot remove a later pass's input. */
private fun Context.scratch(): RandomAccessFile {
  val path = File.createTempFile("recording-", ".tmp", cacheDir)
  val file = try {
    RandomAccessFile(path, "rw")
  } catch (error: Throwable) {
    path.delete()
    throw error
  }
  if (path.delete()) return file
  file.close()
  throw ImportFailure()
}

internal object RecordingSpool {
  fun save(
    context: Context, decoder: RecordingDecoder, owner: Job, beginCommit: () -> Unit,
    checkActive: () -> Unit, progress: (Float) -> Unit
  ): Uri = context.scratch().use { raster ->
    val stream = context.scratch().use { journal ->
      val stream = RecordingStream()
      val cancelled = { !owner.isActive }
      fun append(window: RecordingWindow?) {
        if (window == null) return
        val bytes = window.encode()
        owner.ensureActive()
        journal.writeInt(bytes.size)
        journal.write(bytes)
      }

      decoder.analyze { sample, fraction ->
        append(stream.observe(sample, cancelled))
        progress(.48f * fraction)
      }
      append(stream.finish(cancelled))
      checkActive()
      val length = journal.filePointer
      if (length == 0L || stream.width <= 0 || stream.height <= 0) throw ImportFailure()
      journal.seek(0)
      progress(.5f)

      context.scratch().use { staging ->
        val check = { owner.ensureActive() }
        val writer = RecordingWindowWriter(stream.width, stream.height, stream.top, staging, raster, check)
        val replay = RecordingReplay {
          check()
          if (journal.filePointer == length) null else {
            val size = journal.readInt()
            if (size <= 0 || size > length - journal.filePointer) throw ImportFailure()
            WindowCodec.decode(ByteArray(size).also { journal.readFully(it) })
          }
        }
        val readPixels = { x: Int, y: Int, w: Int, h: Int, pixels: IntArray ->
          decoder.pixels(x, y, w, h, pixels)
        }
        decoder.read({ pts, _ -> replay.wants(pts) }) { sample, fraction ->
          decoder.loadColor()
          replay.accept(sample, { window, page -> writer.draw(window, page, sample.height, readPixels) }, writer::commit)
          progress(.5f + .32f * fraction)
        }
        replay.finish()
      }
      stream
    }
    checkActive()
    RecordingPng.publish(context, raster, stream.width, stream.height, beginCommit, checkActive) {
      progress(.82f + .17f * it)
    }
  }
}

/** Only the current window is resident. Document order can be opposite to PTS order. */
internal class RecordingReplay(private val next: () -> RecordingWindow?) {
  private var window: RecordingWindow? = null
  private var pages: List<ImportPage> = emptyList()
  private var index = 0

  init {
    advance()
  }

  private fun advance() {
    window = null
    pages = emptyList()
    index = 0
    val incoming = next() ?: return
    window = incoming
    pages = incoming.plan.pages.sortedBy { it.timeUs }
    if (pages.isEmpty()) throw ImportFailure()
  }

  fun wants(pts: Long): Boolean {
    if (window == null) return false
    val required = pages[index].timeUs
    if (pts > required) throw ImportFailure()
    return pts == required
  }

  fun accept(
    sample: RecordingSample, draw: (RecordingWindow, ImportPage) -> Unit, commit: (RecordingWindow) -> Unit
  ) {
    do {
      val current = window ?: throw ImportFailure()
      val page = pages[index]
      if (page.timeUs != sample.timeUs || !current.matches(sample)) throw ImportFailure()
      draw(current, page)
      if (++index < pages.size) return
      commit(current)
      advance()
      // The next window can own part of this same decoded frame. Its Image
      // remains valid only until we return to RecordingDecoder.
    } while (wants(sample.timeUs))
  }

  fun finish() {
    if (window != null) throw ImportFailure()
  }
}

internal const val STRIP_ROWS = 64

/**
 * Store patches sequentially in decode order. Index only this window's pieces
 * by strip, then assemble one strip at a time into the sparse document. This
 * avoids a 120 MiB window bitmap and a separate seek for every partial row.
 */
internal class RecordingWindowWriter(
  private val width: Int, private val height: Int, private val top: Long,
  private val staging: RandomAccessFile, private val raster: RandomAccessFile,
  private val check: () -> Unit
) {
  private class Piece(
    val offset: Long, val x: Int, val y: Int, val width: Int, val rows: Int, val fade: ImportFade?
  )
  // Whole-width, non-blended windows can be placed directly in the raster.
  // Only windows with split ownership need the random-access staging file.
  private var direct: Boolean? = null
  private fun startOf(window: RecordingWindow): Long {
    val start = Math.addExact(Math.subtractExact(window.origin, top), window.start.toLong())
    if (start < 0 || start > height.toLong() - (window.end - window.start)) throw ImportFailure()
    return start
  }

  private val blender = RecordingFadeBlender(width)
  private val pieces = mutableListOf<Piece>()
  private val pixels = IntArray(width * STRIP_ROWS)
  private val bytes = ByteArray(pixels.size * 4)
  private val packed = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer()
  private val strip = IntArray(pixels.size)

  fun draw(
    window: RecordingWindow, page: ImportPage, frameHeight: Int,
    readPixels: (x: Int, y: Int, width: Int, rows: Int, output: IntArray) -> Unit
  ) {
    if (window.plan.width != width) throw ImportFailure()
    val straight = direct ?: (window.plan.fades.isEmpty() &&
      window.plan.pages.all { owner -> owner.patches.all { it.x == 0 && it.width == width } }).also { direct = it }
    val start = startOf(window)
    fun stage(x: Int, w: Int, from: Int, until: Int, sourceY: Int, fade: ImportFade? = null) {
      val end = minOf(window.end, until)
      var y = maxOf(window.start, from)
      while (y < end) {
        check()
        val local = y - window.start
        val rows = minOf(if (straight) STRIP_ROWS else STRIP_ROWS - local % STRIP_ROWS, end - y)
        val source = sourceY + (y - from)
        if (source < 0 || source > frameHeight - rows) throw ImportFailure()
        readPixels(x, source, w, rows, pixels)
        val count = rows * w
        packed.rewind()
        packed.put(pixels, 0, count)
        if (straight) {
          raster.seek((start + local) * width * 4)
          raster.write(bytes, 0, count * 4)
        } else {
          pieces += Piece(staging.filePointer, x, local, w, rows, fade)
          staging.write(bytes, 0, count * 4)
        }
        y += rows
      }
    }
    var cursor = 0
    while (cursor < page.patches.size) {
      val patch = page.patches[cursor++]
      var end = patch.destinationY + patch.height
      while (cursor < page.patches.size) {
        val next = page.patches[cursor]
        if (next.x != patch.x || next.width != patch.width || next.destinationY != end ||
          next.sourceY - patch.sourceY != end - patch.destinationY) break
        end += next.height
        cursor++
      }
      stage(patch.x, patch.width, patch.destinationY, end, patch.sourceY)
    }
    // The patches already supply the owning half. Stage only the opposite
    // rows while this frame is live, regardless of its place in decode order.
    for (fade in window.plan.fades) {
      val middle = (fade.startY + fade.endY) / 2
      when (page.sourceIndex) {
        fade.afterSourceIndex -> stage(0, width, fade.startY, middle, fade.startY - page.position, fade)
        fade.beforeSourceIndex -> stage(0, width, middle, fade.endY, middle - page.position, fade)
      }
    }
  }

  fun commit(window: RecordingWindow) {
    val straight = direct
    direct = null
    if (straight == true) return
    val start = startOf(window)
    val length = window.end - window.start
    raster.seek(start * width * 4)
    // Finish all owning patches in a strip before blending any alternate rows.
    pieces.sortBy { (it.y / STRIP_ROWS) * 2 + if (it.fade == null) 0 else 1 }
    var index = 0
    for (y in 0 until length step STRIP_ROWS) {
      check()
      val rows = minOf(STRIP_ROWS, length - y)
      val count = rows * width
      strip.fill(0, 0, count)
      while (index < pieces.size && pieces[index].y < y + rows) {
        val piece = pieces[index++]
        staging.seek(piece.offset)
        staging.readFully(bytes, 0, piece.width * piece.rows * 4)
        packed.rewind()
        var offset = (piece.y - y) * width + piece.x
        val fade = piece.fade
        if (fade == null) {
          repeat(piece.rows) {
            packed.get(strip, offset, piece.width)
            offset += width
          }
        } else {
          packed.get(pixels, 0, width * piece.rows)
          val first = window.start + piece.y - fade.startY
          repeat(piece.rows) { row ->
            check()
            blender.blend(strip, offset, pixels, row * width, first + row, fade.endY - fade.startY)
            offset += width
          }
        }
      }
      packed.rewind()
      packed.put(strip, 0, count)
      raster.write(bytes, 0, count * 4)
    }
    pieces.clear()
    staging.seek(0)
  }
}
