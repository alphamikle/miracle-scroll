package app.miraclescroll.service

import app.miraclescroll.licensing.AccessPolicy

internal enum class FrameDecision { ACCEPTED, END_REACHED, RETRY }

internal class CaptureProgress {
  var acceptedFragments = 0
    private set
  var pendingDistance: Int? = null
    private set
  var endReached = false
    private set
  private var interrupted = false

  fun acceptFirstFrame() {
    check(acceptedFragments == 0)
    acceptedFragments = 1
  }

  fun retryUnmovedPage() {
    check(pendingDistance != null)
    pendingDistance = null
    interrupted = false
  }

  fun confirmBottom() {
    check(acceptedFragments > 0 && pendingDistance == null)
    endReached = true
  }

  suspend fun prepare(plannedDistance: Int, gesture: suspend () -> GestureOutcome): GestureOutcome {
    check(acceptedFragments > 0 && !endReached && pendingDistance == null)
    val result = gesture()
    if (result != GestureOutcome.REJECTED) {
      // An interrupted gesture can already have moved the content.
      pendingDistance = plannedDistance
      interrupted = result == GestureOutcome.INTERRUPTED
    }
    return result
  }

  suspend fun capture(capture: suspend (Int) -> FrameDecision): FrameDecision {
    val decision = capture(checkNotNull(pendingDistance))
    when (decision) {
      FrameDecision.ACCEPTED -> {
        acceptedFragments += 1
        pendingDistance = null
        interrupted = false
      }
      FrameDecision.END_REACHED -> {
        endReached = !interrupted
        pendingDistance = null
        interrupted = false
      }
      FrameDecision.RETRY -> Unit
    }
    return decision
  }
}

internal fun fragmentLimit(isPremium: Boolean): Int? =
  AccessPolicy(isPremium).captureLimit
