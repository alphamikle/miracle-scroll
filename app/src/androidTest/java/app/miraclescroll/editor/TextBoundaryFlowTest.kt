package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import app.miraclescroll.PngFiles
import app.miraclescroll.R
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.editor.text.closestRegion
import app.miraclescroll.editor.text.labelArea
import app.miraclescroll.owned
import app.miraclescroll.testApp
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class TextBoundaryFlowTest {
  @Test fun paddingStopsAtAdjacentRowAndColumn() {
    val label = TextRegion("Cards", Rect(100, 60, 180, 90))
    val right = TextRegion("Cash", Rect(184, 60, 250, 90))
    val below = TextRegion("Balance", Rect(100, 93, 210, 124))
    val grid = listOf(below, right, label)
    assertSame(label, closestRegion(grid, 175, 76))
    assertSame(right, closestRegion(grid, 185, 76))
    assertSame(below, closestRegion(grid, 150, 94))
    val image = Rect(0, 0, 780, 400)
    val area = requireNotNull(labelArea(label, grid, image))
    assertTrue(area.contains(label.bounds))
    assertFalse(Rect.intersects(area, right.bounds))
    assertFalse(Rect.intersects(area, below.bounds))
    val block = label.copy(lines = listOf(label.bounds))
    val manual = requireNotNull(labelArea(block, grid, image, useFullArea = true))
    assertTrue(manual.contains(label.bounds))
    assertFalse(Rect.intersects(manual, right.bounds))
    assertFalse(Rect.intersects(manual, below.bounds))
  }

  @Test fun cancelledMoveAndResizeRestoreTheLastAcceptedRectangle() = withGrid { scenario, _ ->
    scenario.onActivity { it.crop.gesture(390, 240) }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { activity ->
      val crop = activity.crop
      val initial = requireNotNull(crop.textBoundary.boundary).box
      val cx = (initial.left + initial.right) / 2
      val cy = (initial.top + initial.bottom) / 2
      crop.gesture(cx, cy, 0, 60)
      val moved = requireNotNull(crop.textBoundary.boundary)
      assertEquals(initial.top + 60, moved.box.top)
      crop.gesture(cx, cy + 60, 65, 0, cancel = true)
      assertEquals(moved, crop.textBoundary.boundary)
      crop.gesture(moved.box.right, cy + 60, 50, 0, cancel = true)
      assertEquals(moved, crop.textBoundary.boundary)
      assertFalse(activity.editor.isShown)
    }
  }

  @Test fun addingASecondFingerImmediatelyCancelsTheDragBeforeGestureCancellation() = withGrid { scenario, _ ->
    scenario.onActivity { it.crop.gesture(390, 240) }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { activity ->
      val crop = activity.crop
      val start = requireNotNull(crop.textBoundary.boundary)
      val box = start.box
      crop.gesture((box.left + box.right) / 2, (box.top + box.bottom) / 2, 60, 0, secondFinger = true)
      assertEquals(start, crop.textBoundary.boundary)
      assertFalse(activity.editor.isShown)
    }
  }

  @Test fun movingToAnotherLabelReadsOnlyThatCropAndPreservesEveryOutsidePixel() = withGrid { scenario, source ->
    scenario.onActivity { activity ->
      val crop = activity.crop
      crop.gesture(390, 240)
      assertNull(activity.editor.template)
      assertNotNull(crop.textBoundary.boundary)
    }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    lateinit var confirmed: Rect
    scenario.onActivity { activity ->
      val crop = activity.crop
      assertFalse(activity.editor.isShown)
      assertFalse(crop.rootWindowInsets.isVisible(WindowInsets.Type.ime()))
      val proposal = requireNotNull(crop.textBoundary.boundary).box
      assertTrue(proposal.left > 260 && proposal.right < 520)
      assertTrue(proposal.top > 180 && proposal.bottom < 300)
      val cx = (proposal.left + proposal.right) / 2
      val cy = (proposal.top + proposal.bottom) / 2
      crop.gesture(proposal.right, cy, 42, 0)
      assertEquals(proposal.right + 42, requireNotNull(crop.textBoundary.boundary).box.right)
      activity.click(R.id.textToolReset)
      assertEquals(proposal, requireNotNull(crop.textBoundary.boundary).box)
      crop.gesture(cx, cy, 0, 120)
      val moved = requireNotNull(crop.textBoundary.boundary).box
      assertEquals(proposal.top + 120, moved.top)
      confirmed = Rect(moved.left, moved.top, moved.right, moved.bottom)
      assertTrue(confirmed.contains(390, 360))
      assertFalse(activity.editor.isShown)
      activity.click(R.id.textToolConfirm)
    }
    scenario.await { it.editor.isShown }
    scenario.onActivity { activity ->
      val editor = activity.editor
      assertEquals("67890", editor.text.toString().trim())
      assertTrue(confirmed.contains(requireNotNull(editor.template).bounds))
      editor.selectAll()
      editor.text.replace(0, editor.length(), "42")
      assertEquals("42", editor.text.toString())
      activity.click(R.id.textToolDone)
      assertFalse(editor.isShown)
      val session = ViewModelProvider(activity)[CropEditorSession::class.java]
      val document = session.document
      assertEquals("42", document.edits.single().text)
      val crop = requireNotNull(activity.crop.getCrop())
      val changed = crop.withBitmap({}, document.edits) { output ->
        val before = IntArray(source.width)
        val after = IntArray(source.width)
        var differences = 0
        for (y in 0 until source.height) {
          source.getPixels(before, 0, before.size, 0, y, before.size, 1)
          output.getPixels(after, 0, after.size, 0, y, after.size, 1)
          for (x in before.indices) if (before[x] != after[x]) {
            assertTrue("Changed pixel at ($x, $y) outside $confirmed", confirmed.contains(x, y))
            differences++
          }
        }
        differences
      }
      assertTrue(requireNotNull(changed) > 100)
      activity.click(R.id.textToolUndo)
      assertTrue(document.edits.isEmpty())
      activity.click(R.id.textToolRedo)
      assertEquals("42", document.edits.single().text)
      activity.crop.gesture(390, 360)
      assertFalse(editor.isShown)
    }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { it.click(R.id.textToolConfirm) }
    scenario.await { it.editor.isShown }
    scenario.onActivity { activity ->
      val document = ViewModelProvider(activity)[CropEditorSession::class.java].document
      assertEquals("42", activity.editor.text.toString())
      assertSame(document.edits.single().template, activity.editor.template)
      activity.click(R.id.textToolCancel)
      assertEquals("42", document.edits.single().text)
    }
  }

  @Test fun blankTapKeepsAdjustableBoxAndCancelledReadsCannotOpenTheKeyboard() = withGrid { scenario, _ ->
    scenario.onActivity { it.crop.gesture(390, 40) }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { activity ->
      val crop = activity.crop
      val original = requireNotNull(crop.textBoundary.boundary).box
      assertTrue(original.top <= 40 && original.bottom < 100)
      assertFalse(activity.editor.isShown)
      activity.click(R.id.textToolConfirm)
    }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { activity ->
      val crop = activity.crop
      val original = requireNotNull(crop.textBoundary.boundary).box
      assertFalse(activity.editor.isShown)
      crop.gesture(390, 40, 0, 80)
      assertEquals(original.top + 80, requireNotNull(crop.textBoundary.boundary).box.top)
      activity.click(R.id.textToolConfirm)
      activity.click(R.id.textToolCancel)
      assertNull(crop.textBoundary.boundary)
      crop.gesture(390, 240)
    }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { activity ->
      assertFalse(activity.editor.isShown)
      assertTrue(requireNotNull(activity.crop.textBoundary.boundary).box.top > 180)
      activity.click(R.id.textToolConfirm)
    }
    scenario.await { it.editor.isShown }
    scenario.onActivity { activity ->
      assertEquals("12345", activity.editor.text.toString().trim())
      activity.click(R.id.textToolCancel)
      assertFalse(activity.editor.isShown)
      assertFalse(activity.findViewById<View>(R.id.textToolUndo).isEnabled)
    }
  }

  private val EditorActivity.crop get() = findViewById<LongScreenshotCropView>(R.id.cropImageView)
  private val EditorActivity.editor get() = findViewById<InlineTextEditor>(R.id.inlineTextEditor)

  private fun EditorActivity.click(id: Int) {
    val button = findViewById<View>(id)
    assertTrue(resources.getResourceEntryName(id), button.isShown && button.isEnabled && button.performClick())
  }

  private fun ActivityScenario<EditorActivity>.await(condition: (EditorActivity) -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 30000
    var status = ""
    while (SystemClock.uptimeMillis() < deadline) {
      var ready = false
      onActivity {
        ready = condition(it)
        status = it.findViewById<TextView>(R.id.textToolStatus).text.toString()
      }
      if (ready) return
      SystemClock.sleep(50)
    }
    fail("Editor did not reach expected state. Last status: $status")
  }

  private fun LongScreenshotCropView.gesture(
    x: Int, y: Int, dx: Int = 0, dy: Int = 0, cancel: Boolean = false, secondFinger: Boolean = false
  ) {
    val state = requireNotNull(saveCropState())
    assertEquals(1.0, state.getDouble("scale"), 0.0)
    val left = kotlin.math.round(width / 2.0 - state.getDouble("x")).toFloat()
    val top = kotlin.math.round(height / 2.0 - state.getDouble("y")).toFloat()
    val time = SystemClock.uptimeMillis()
    fun send(action: Int, mx: Int, my: Int) {
      val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, left + mx, top + my, 0)
      try { assertTrue(dispatchTouchEvent(event)) } finally { event.recycle() }
    }
    val before = textBoundary.boundary
    send(MotionEvent.ACTION_DOWN, x, y)
    if (dx != 0 || dy != 0) send(MotionEvent.ACTION_MOVE, x + dx, y + dy)
    if (cancel || secondFinger) assertNotEquals(before, textBoundary.boundary)
    if (secondFinger) {
      val fingers = Array(2) { index ->
        MotionEvent.PointerProperties().apply {
          id = index
          toolType = MotionEvent.TOOL_TYPE_FINGER
        }
      }
      val positions = Array(2) { index ->
        MotionEvent.PointerCoords().also { point ->
          point.x = left + x + dx - index * 120
          point.y = top + y + dy
        }
      }
      fun sendBoth(action: Int) {
        val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, 2, fingers, positions,
          0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { assertTrue(dispatchTouchEvent(event)) } finally { event.recycle() }
      }
      sendBoth(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
      assertEquals(before, textBoundary.boundary)
      sendBoth(MotionEvent.ACTION_CANCEL)
    } else {
      send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x + dx, y + dy)
    }
  }

  private fun withGrid(test: (ActivityScenario<EditorActivity>, Bitmap) -> Unit) {
    val files = PngFiles()
    try {
      Bitmap.createBitmap(780, 480, Bitmap.Config.ARGB_8888).owned { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          textSize = 46f
          color = Color.BLACK
          textAlign = Paint.Align.CENTER
        }
        val labels = listOf("Inbox", "Files", "Photos", "Cards", "12345", "Notes", "Clock", "67890", "Maps")
        labels.forEachIndexed { index, value ->
          canvas.drawText(value, 130f + index % 3 * 260, 136f + index / 3 * 120, paint)
        }
        val file = File(requireNotNull(files.write(bitmap).path))
        val intent = EditorActivity.createIntent(testApp, file, false, 240, 390)
        ActivityScenario.launch<EditorActivity>(intent).use { scenario ->
          scenario.await { it.findViewById<View>(R.id.textTool).isEnabled && it.crop.isLaidOut }
          scenario.onActivity { it.click(R.id.textTool) }
          scenario.await { it.findViewById<View>(R.id.textToolActions).isShown && !it.crop.isLayoutRequested }
          test(scenario, bitmap)
        }
      }
    } finally {
      files.delete()
    }
  }
}
