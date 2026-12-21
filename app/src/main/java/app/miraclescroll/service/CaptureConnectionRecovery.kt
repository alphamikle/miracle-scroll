package app.miraclescroll.service

/** One outstanding user request, owned by one live capture session on the main thread. */
internal class CaptureConnectionRecovery {
  enum class Step { FIRST, NEXT }

  var active = false
    private set
  var afterSettings = false
    private set
  private var pending: Step? = null

  fun park(step: Step?, targetKnown: Boolean, enabled: Boolean) {
    active = true
    pending = step.takeIf { targetKnown && enabled && !afterSettings }
  }

  fun takeOnBind(): Step? = pending.also { pending = null }

  fun requireRetry() {
    active = true
    pending = null
  }

  fun openingSettings() {
    requireRetry()
    afterSettings = true
  }

  fun completed() {
    active = false
    afterSettings = false
    pending = null
  }
}
