package app.miraclescroll.model

import androidx.annotation.StringRes

data class PermissionItem(
  val id: String,
  val title: String,
  val description: String,
  val isGranted: Boolean,
  @StringRes val statusLabel: Int? = null,
  @StringRes val settingsLabel: Int? = null,
  val onRequest: () -> Unit
)

enum class AccessibilityServiceState {
  DISABLED,
  ENABLED_DISCONNECTED,
  CONNECTED
}

enum class PermissionType {
  NOTIFICATION,
  OVERLAY,
  MEDIA_PROJECTION,
  ACCESSIBILITY,
  STORAGE
}
