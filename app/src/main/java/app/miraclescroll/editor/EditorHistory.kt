package app.miraclescroll.editor

internal enum class EditorChange { CROP, OBJECT, TEXT }

internal data class EditorCropSnapshot(
  val top: Int, val bottom: Int, val cutouts: List<Cutout>, val cutoutId: Int?, val edge: LongScreenshotCropView.Edge
) {
  fun samePixels(other: EditorCropSnapshot) = top == other.top && bottom == other.bottom && cutouts == other.cutouts
}

/** Keeps one action order while each editor layer owns its immutable pixel or geometry snapshots. */
internal class EditorHistory {
  private val past = ArrayDeque<EditorChange>()
  private val future = ArrayDeque<EditorChange>()
  val canUndo get() = past.isNotEmpty()
  val canRedo get() = future.isNotEmpty()

  fun record(change: EditorChange, retainedByLayer: Int = Int.MAX_VALUE) {
    past.addLast(change)
    future.clear()
    if (retainedByLayer != Int.MAX_VALUE) {
      val extra = past.count { it == change } - retainedByLayer
      repeat(extra.coerceAtLeast(0)) { past.removeAt(past.indexOf(change)) }
    }
  }

  fun forget(change: EditorChange) {
    past.removeAll { it == change }
    future.removeAll { it == change }
  }

  fun step(undo: Boolean, apply: (EditorChange) -> Boolean): Boolean {
    val from = if (undo) past else future
    val to = if (undo) future else past
    val change = from.lastOrNull() ?: return false
    if (!apply(change)) return false
    from.removeLast()
    to.addLast(change)
    return true
  }
}

internal class EditorCropHistory {
  private data class Entry(val before: EditorCropSnapshot, val after: EditorCropSnapshot)
  private val past = ArrayDeque<Entry>()
  private val future = ArrayDeque<Entry>()

  fun record(before: EditorCropSnapshot, after: EditorCropSnapshot) {
    past.addLast(Entry(before, after))
    future.clear()
  }

  fun step(undo: Boolean, apply: (EditorCropSnapshot) -> Boolean): Boolean {
    val from = if (undo) past else future
    val to = if (undo) future else past
    val entry = from.lastOrNull() ?: return false
    if (!apply(if (undo) entry.before else entry.after)) return false
    from.removeLast()
    to.addLast(entry)
    return true
  }

  fun clear() {
    past.clear()
    future.clear()
  }
}
