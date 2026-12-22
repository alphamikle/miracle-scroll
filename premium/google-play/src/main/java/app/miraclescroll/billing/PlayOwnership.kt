package app.miraclescroll.billing

import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase.PurchaseState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.Base64

internal data class LifetimePurchase(val token: String, val state: Int, val acknowledged: Boolean) {
  val purchased get() = state == PurchaseState.PURCHASED
}

// Work names and input data must not expose purchase tokens.
internal fun acknowledgementKey(token: String): String =
  Base64.getUrlEncoder().withoutPadding().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
  )

internal enum class Acknowledgement { DONE, RETRY, FAILED }

// Main-thread confined. Only a successful, current full snapshot can grant or revoke access.
internal class PlayOwnership(
  private val query: suspend () -> List<LifetimePurchase>?,
  private val publish: (owned: Boolean, pending: Boolean) -> Unit,
  private val schedule: (String) -> Unit
) {
  private val lock = Mutex()
  var revision = 0L
    private set
  private val acknowledged = mutableSetOf<String>()

  fun purchasesUpdated(purchases: List<LifetimePurchase>) {
    revision++
    // A delayed callback can refer to a refunded purchase. Queue verification even if
    // the immediate query fails, but never use a callback as proof of ownership.
    purchases.filter { it.purchased && !it.acknowledged }.forEach { schedule(acknowledgementKey(it.token)) }
  }

  suspend fun refresh(): Boolean = currentPurchases() != null

  private suspend fun currentPurchases(workerKey: String? = null): List<LifetimePurchase>? = lock.withLock {
    var requested: Long
    var purchases: List<LifetimePurchase>?
    do {
      requested = revision
      purchases = query()
    } while (requested != revision)
    val snapshot = purchases ?: return@withLock null
    val owned = snapshot.filter { it.purchased }
    acknowledged.retainAll(owned.map { it.token }.toSet())
    owned.filter { it.acknowledged }.forEach { acknowledged.add(it.token) }
    publish(owned.isNotEmpty(), owned.isEmpty() && snapshot.any { it.state == PurchaseState.PENDING })
    val outstanding = owned.filterNot { it.token in acknowledged }.distinctBy { it.token }
    for (purchase in outstanding) {
      val key = acknowledgementKey(purchase.token)
      if (key != workerKey) schedule(key)
    }
    outstanding
  }

  suspend fun acknowledge(key: String, send: suspend (String) -> Int): Acknowledgement {
    val purchases = currentPurchases(key) ?: return Acknowledgement.RETRY
    val purchase = purchases.firstOrNull { acknowledgementKey(it.token) == key } ?: return Acknowledgement.DONE
    return when (send(purchase.token)) {
      BillingResponseCode.OK -> {
        acknowledged.add(purchase.token)
        Acknowledgement.DONE
      }
      BillingResponseCode.ITEM_NOT_OWNED -> {
        val remaining = currentPurchases(key) ?: return Acknowledgement.RETRY
        if (remaining.any { it.token == purchase.token }) Acknowledgement.RETRY else Acknowledgement.DONE
      }
      BillingResponseCode.DEVELOPER_ERROR, BillingResponseCode.FEATURE_NOT_SUPPORTED -> Acknowledgement.FAILED
      else -> Acknowledgement.RETRY
    }
  }

  fun checkoutAction(checkedRevision: Long, displayedPrice: String, currentPrice: String?): PaywallAction = when {
    checkedRevision != revision -> PaywallAction.IDLE
    currentPrice.isNullOrBlank() -> PaywallAction.PURCHASE_FAILED
    currentPrice != displayedPrice -> PaywallAction.PRICE_CHANGED
    else -> PaywallAction.BUYING
  }
}
