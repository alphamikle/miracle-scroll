package app.miraclescroll.importflow

import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_apply
import platform.darwin.dispatch_get_global_queue

internal actual fun compareInParallel(count: Int, work: (Int) -> Unit) {
  val lanes = minOf(count, 4)
  val queue = dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0uL)
  dispatch_apply(lanes.toULong(), queue) { lane ->
    for (index in lane.toInt() until count step lanes) work(index)
  }
}
