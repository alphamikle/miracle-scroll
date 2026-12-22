package app.miraclescroll.billing

import android.app.Application
import kotlinx.coroutines.flow.StateFlow

internal object PremiumProvider {
  const val defaultWatermarkEnabled = true
  lateinit var billing: PlayBilling
    private set
  val isPremium: StateFlow<Boolean> get() = billing.isPremium

  fun initialize(app: Application) {
    billing = PlayBilling(app)
    billing.start()
  }
}
