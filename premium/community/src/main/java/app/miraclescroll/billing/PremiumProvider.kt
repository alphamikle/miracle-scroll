package app.miraclescroll.billing

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object PremiumProvider {
  const val defaultWatermarkEnabled = false
  val isPremium = MutableStateFlow(true).asStateFlow()

  fun initialize(app: Application) = Unit
}
