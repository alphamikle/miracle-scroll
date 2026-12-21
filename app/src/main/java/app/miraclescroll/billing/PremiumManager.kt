package app.miraclescroll.billing

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Every installation has every feature, including offline and on first launch. */
object PremiumManager {
  const val ALL_FEATURES = true
  val isPremium = MutableStateFlow(ALL_FEATURES).asStateFlow()
  fun isPremiumSync() = ALL_FEATURES
}
