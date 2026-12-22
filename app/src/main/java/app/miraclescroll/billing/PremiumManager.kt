package app.miraclescroll.billing

import android.app.Activity
import android.app.Application
import android.content.Intent
import app.miraclescroll.licensing.AccessPolicy
import kotlinx.coroutines.flow.StateFlow

object PremiumManager {
  internal fun initialize(app: Application) = PremiumProvider.initialize(app)

  val isPremium: StateFlow<Boolean> get() = PremiumProvider.isPremium
  fun isPremiumSync(): Boolean = isPremium.value
  val access: AccessPolicy get() = AccessPolicy(isPremiumSync())
  internal val defaultWatermarkEnabled get() = PremiumProvider.defaultWatermarkEnabled

  fun open(activity: Activity) {
    activity.startActivity(Intent(activity, CommunityActivity::class.java))
  }
}
