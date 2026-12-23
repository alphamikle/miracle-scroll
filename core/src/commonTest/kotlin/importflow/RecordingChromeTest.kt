package app.miraclescroll.importflow

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class RecordingChromeTest {
  private val width = 512
  private val height = 960
  private val columns = ImportPlanner.columns
  private val header = 96
  private val footer = height - 88
  private val approach = listOf(0, 126, 277, 391, 528, 683, 819, 946, 1085, 1216, 1353)
  private val bottom = 1480
  private val peak = bottom + 48
  private val mediaX = 10..53

  @Test fun stickyDateBelowOpaqueHeaderDoesNotRepeatTouchMarksOrScrollThumb() {
    checkStickyDate(plainMargins = false)
  }

  @Test fun centeredStickerOnWhiteMarginsCannotLeaveMovingScrollThumbs() {
    checkStickyDate(plainMargins = true)
  }

  private fun checkStickyDate(plainMargins: Boolean) {
    val tops = approach + bottom
    val random = Random(204)
    val paper = ByteArray((bottom + height) * columns) { i ->
      val x = i % columns
      val y = i / columns
      if (x in 3..58 && y % 29 < 14 && random.nextBoolean()) random.nextInt(40, 110).toByte()
      else 238.toByte()
    }
    // At each stop the sticker sits over a wide blank gap in the feed.
    // Only six sampled columns of underlying content vary in these rows.
    if (plainMargins) {
      for (top in tops) for (y in header..header + 72) {
        val start = (top + y) * columns
        paper.fill(249.toByte(), start, start + columns)
        for (x in 3..8) paper[start + x] = random.nextInt(30, 222).toByte()
      }
    }
    val label = if (plainMargins) 20..43 else 25..38
    fun badge(x: Int, y: Int) = x in label && y in header + 8..header + 36
    fun marker(index: Int, x: Int, y: Int): String? {
      if (index == 0 || index == tops.lastIndex) return null
      val dx = (x - 46 - index % 3) * width / columns
      val dy = y - (540 - (index % 4) * 42)
      if (dx * dx + dy * dy <= 19 * 19) return "touch"
      val thumb = 220 + 32 * index
      return if (x == columns - 1 && y in thumb until thumb + 84) "thumb" else null
    }
    val samples = tops.mapIndexed { index, top ->
      val pixels = ByteArray(height * columns) { i ->
        val x = i % columns
        val y = i / columns
        val original = paper[top * columns + i].toInt() and 255
        when {
          y < header -> if (x in 4..20 && y in 32..47) 231 else 42
          badge(x, y) -> when {
            x in 28..35 && y in 113..121 -> 218
            plainMargins -> 51
            else -> 81
          }
          y >= footer -> 36
          marker(index, x, y) == "touch" -> (3 * original + 64) / 4
          marker(index, x, y) == "thumb" -> 124
          else -> original
        }.toByte()
      }
      RecordingSample(index * 33_333L, width, height, pixels)
    }
    val plan = ImportPlanner.recording(samples)
    assertEquals(bottom + height, plan.height)
    val leaks = mutableMapOf<String, Int>()
    fun inspect(index: Int, start: Int, end: Int, left: Int, right: Int) {
      for (row in start until end) for (x in 0 until columns) {
        val pixel = (2 * x + 1) * width / (2 * columns)
        if (pixel !in left until right) continue
        val y = row - tops[index]
        if (y < header && index != 0) fail("repeated header at $row")
        if (badge(x, y) && index != 0) fail("repeated badge at $row")
        val kind = marker(index, x, y) ?: continue
        if (tops.indices.any { other ->
            val local = row - tops[other]
            local in header until footer && !badge(x, local) && marker(other, x, local) == null
          }) leaks[kind] = (leaks[kind] ?: 0) + 1
      }
    }
    for (page in plan.pages) {
      assertEquals(tops[page.sourceIndex], page.position)
      for (p in page.patches) inspect(page.sourceIndex, p.destinationY, p.destinationY + p.height, p.x, p.x + p.width)
    }
    for (fade in plan.fades) {
      inspect(fade.beforeSourceIndex, fade.startY, fade.endY, 0, width)
      inspect(fade.afterSourceIndex, fade.startY, fade.endY, 0, width)
    }
    assertTrue(leaks.isEmpty(), "avoidable marker samples in output: $leaks")
  }

  @Test fun translucentControlsAppearOnlyAtTheOuterEdges() {
    checkRecording(approach + List(6) { bottom }, bottom, glass = true)
  }

  @Test fun scrollingPastPlayingMediaKeepsOneInstantAndBothControlsAtTheEdges() {
    checkRecording(approach + List(6) { bottom }, bottom, glass = true, mediaY = 754..967)
  }

  @Test fun playingMediaAndTranslucentControlsSurviveAnElasticReturn() {
    // The player stays visible and continues moving throughout the bounce and hold.
    checkRecording(turn(4), bottom, glass = true, mediaY = 1734..1947)
  }

  @Test fun threeFramesAtTheElasticPeakReturnToTheHeldBottom() {
    checkRecording(turn(3), bottom, intervalUs = 50_000L)
  }

  @Test fun fourFramesAtTheElasticPeakReturnToTheHeldBottom() {
    checkRecording(turn(4), bottom, intervalUs = 33_333L)
  }

  @Test fun briefReversalKeepsContentOnlyVisibleAtThePeak() {
    checkRecording(turn(4), peak, intervalUs = 33_333L, contentEnd = peak)
  }

  @Test fun twoLastFramesCanConfirmABounceButCannotDiscardANewLine() {
    val positions = approach + listOf(peak, bottom, bottom)
    checkRecording(positions, bottom, intervalUs = 16_667L)
    checkRecording(positions, peak, intervalUs = 16_667L, contentEnd = peak)
  }

  @Test fun aSingleReturnFrameAfterAFlickRequiresAnEmptyPeak() {
    val positions = approach.dropLast(2) + listOf(peak, bottom)
    checkRecording(positions, bottom, intervalUs = 33_333L)
    checkRecording(positions, peak, intervalUs = 33_333L, contentEnd = peak)
  }

  @Test fun sustainedVisitKeepsTheExtremeEvenWithBlankBottomPadding() {
    // Same frame count as the short plateau, but held for 600 ms.
    checkRecording(turn(4), peak, intervalUs = 200_000L)
  }

  @Test fun faintScreenPatternCannotHideNewDocumentStrokesOrPreventAnEmptyRebound() {
    // At the peak, a thin vertical decoration becomes visible on the blank
    // background. Earlier passes show the same edge at the same screen x.
    fun frame(index: Int, ink: Boolean = false): RecordingView {
      val pixels = ByteArray(height * columns) { i ->
        val y = i / columns
        val x = i % columns
        when {
          y >= footer -> 60
          ink && y in footer - 30 until footer - 21 && x in 12..24 -> 76
          index % 2 == 0 && x == 38 -> 210
          else -> 236
        }.toByte()
      }
      val sample = RecordingSample(index * 40_000L, width, height, pixels)
      return RecordingView(sample, index * 48)
    }
    val views = (0..10).map { frame(it) }
    val held = frame(9)
    assertTrue(RecordingBands.emptyTail(views, views.last(), held))
    val actualLine = frame(10, ink = true)
    assertFalse(RecordingBands.emptyTail(views.dropLast(1) + actualLine, actualLine, held))
  }

  private fun turn(frames: Int) =
    approach + List(frames) { peak } + listOf(bottom + 23, bottom + 8) + List(7) { bottom }

  private fun checkRecording(
    offsets: List<Int>,
    expectedEnd: Int,
    intervalUs: Long = 33_333L,
    contentEnd: Int = bottom,
    glass: Boolean = false,
    mediaY: IntRange = IntRange.EMPTY
  ) {
    val random = Random(491)
    // Leave a small blank margin below the final texture. Overscroll exposes only paper.
    val paper = IntArray((contentEnd + footer - 12) * columns) { random.nextInt(32, 225) }
    val samples = offsets.mapIndexed { frame, top ->
      val pixels = ByteArray(height * columns) { i ->
        val x = i % columns
        val y = i / columns
        val row = top + y
        val col = if (row in mediaY && x in mediaX) (x + 3 * frame) % columns else x
        val background = paper.getOrElse(row * columns + col) { 236 }
        // Sharp icons and dividers over tinted glass. The page shows through both bars.
        val value = when {
          y == header - 1 || y == footer -> 16
          y in 32..55 && x in 5..13 -> 250
          y in footer + 24..footer + 47 && x in 44..51 -> 250
          // Heavier tint isolates endpoint timing from failures to stitch through glass.
          !glass && (y < header || y >= footer) -> (background + 9 * 120) / 10
          y < header -> (background + 80) / 2
          y >= footer -> (background + 192) / 2
          else -> background
        }
        value.toByte()
      }
      RecordingSample(frame * intervalUs, width, height, pixels)
    }
    val plan = ImportPlanner.recording(samples)
    assertEquals(width, plan.width)
    assertEquals(height + expectedEnd, plan.height)
    val covered = BooleanArray(width * plan.height)
    val mediaSources = mutableSetOf<Int>()

    fun checkSource(index: Int, start: Int, end: Int, left: Int, right: Int) {
      val top = offsets[index]
      assertTrue(start >= top && end <= top + height && start < end)
      if (top != 0 && start - top < header) fail("Repeated header at row $start from frame $index")
      if (top != expectedEnd && end > minOf(top, expectedEnd) + footer) {
        fail("Misplaced footer before row $end from frame $index")
      }
      if (!mediaY.isEmpty() && start <= mediaY.last && end > mediaY.first &&
          left < (mediaX.last + 1) * width / columns && right > mediaX.first * width / columns) {
        mediaSources += index
      }
    }

    for (page in plan.pages) {
      val index = page.sourceIndex
      assertEquals(samples[index].timeUs, page.timeUs)
      assertEquals(offsets[index], page.position)
      for (patch in page.patches) {
        val start = patch.destinationY
        val end = start + patch.height
        val right = patch.x + patch.width
        assertEquals(start, offsets[index] + patch.sourceY)
        assertTrue(patch.x >= 0 && patch.width > 0 && right <= width)
        assertTrue(start >= 0 && end <= plan.height)
        checkSource(index, start, end, patch.x, right)
        for (y in start until end) for (x in patch.x until right) {
          val i = y * width + x
          if (covered[i]) fail("Overlapping patches at ($x, $y)")
          covered[i] = true
        }
      }
    }
    assertTrue(covered.all { it }, "Missing output pixels")
    for (fade in plan.fades) {
      checkSource(fade.beforeSourceIndex, fade.startY, fade.endY, 0, width)
      checkSource(fade.afterSourceIndex, fade.startY, fade.endY, 0, width)
    }
    if (!mediaY.isEmpty()) assertEquals(1, mediaSources.size, "Media split across frames $mediaSources")
  }
}
