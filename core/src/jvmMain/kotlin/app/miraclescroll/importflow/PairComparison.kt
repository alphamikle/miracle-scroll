package app.miraclescroll.importflow

import java.util.concurrent.ForkJoinPool

internal actual fun compareInParallel(count: Int, work: (Int) -> Unit) {
  val pool = ForkJoinPool.commonPool()
  val lanes = minOf(count, pool.parallelism + 1, 4)
  fun lane(i: Int) {
    for (index in i until count step lanes) work(index)
  }
  val pending = (1 until lanes).map { i -> pool.submit { lane(i) } }
  try {
    lane(0)
  } finally {
    pending.forEach { it.join() }
  }
}
