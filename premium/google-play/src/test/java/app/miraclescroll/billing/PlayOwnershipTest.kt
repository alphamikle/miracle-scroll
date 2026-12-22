package app.miraclescroll.billing

import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase.PurchaseState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlayOwnershipTest {
  private val pending = LifetimePurchase("pending", PurchaseState.PENDING, false)
  private val paid = LifetimePurchase("paid", PurchaseState.PURCHASED, false)
  private val key = acknowledgementKey(paid.token)
  private var snapshot: List<LifetimePurchase>? = null
  private val states = mutableListOf<Pair<Boolean, Boolean>>()
  private val scheduled = mutableListOf<String>()
  private fun ownership(query: suspend () -> List<LifetimePurchase>? = { snapshot }) =
    PlayOwnership(query, { owned, pending -> states.add(owned to pending) }, scheduled::add)

  @Test fun pendingPurchasedFailedAndEmptySnapshots() = runBlocking {
    val play = ownership()
    snapshot = listOf(pending)
    assertTrue(play.refresh())
    assertTrue(scheduled.isEmpty())
    snapshot = listOf(pending, paid, paid)
    assertTrue(play.refresh())
    assertEquals(listOf(key), scheduled)
    snapshot = null
    assertFalse(play.refresh())
    assertEquals(true to false, states.last())
    snapshot = emptyList()
    assertTrue(play.refresh())
    assertEquals(listOf(false to true, true to false, false to false), states)
  }

  @Test fun callbackInvalidatesSuspendedQueryBeforeItCanPublishOrSchedule() = runBlocking {
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    var queries = 0
    val play = ownership {
      if (++queries == 1) {
        started.complete(Unit)
        finish.await()
        listOf(paid)
      } else listOf(pending)
    }
    val request = launch { assertTrue(play.refresh()) }
    started.await()
    play.purchasesUpdated(listOf(pending))
    finish.complete(Unit)
    request.join()
    assertEquals(2, queries)
    assertEquals(listOf(false to true), states)
    assertTrue(scheduled.isEmpty())
  }

  @Test fun staleEmptySnapshotCannotRevokeNewPurchase() = runBlocking {
    lateinit var play: PlayOwnership
    var queries = 0
    play = ownership {
      if (++queries == 1) {
        play.purchasesUpdated(listOf(paid))
        emptyList()
      } else listOf(paid)
    }
    assertTrue(play.refresh())
    assertEquals(listOf(true to false), states)
    assertEquals(setOf(key), scheduled.toSet())
  }

  @Test fun lateCallbackAfterRefundCannotRestoreOrAcknowledgeMissingToken() = runBlocking {
    val play = ownership()
    snapshot = emptyList()
    assertTrue(play.refresh())
    play.purchasesUpdated(listOf(paid))
    assertEquals(listOf(key), scheduled)
    snapshot = null
    assertFalse(play.refresh())
    assertEquals(Acknowledgement.RETRY, play.acknowledge(key) { error("Failed query") })
    snapshot = emptyList()
    assertEquals(Acknowledgement.DONE, play.acknowledge(key) { error("Refunded") })
    assertEquals(listOf(false to false, false to false), states)
  }

  @Test fun retriesAcrossRestartAndStopsAfterSuccess() = runBlocking {
    snapshot = listOf(paid)
    val first = ownership()
    first.refresh()
    val persisted = scheduled.single()
    assertNotEquals(paid.token, persisted)
    assertEquals(Acknowledgement.RETRY, first.acknowledge(persisted) { BillingResponseCode.NETWORK_ERROR })
    val restarted = ownership()
    assertEquals(Acknowledgement.DONE, restarted.acknowledge(persisted) {
      assertEquals(paid.token, it)
      BillingResponseCode.OK
    })
    assertEquals(Acknowledgement.DONE, restarted.acknowledge(persisted) { error("Already sent") })
    assertEquals(listOf(key), scheduled)
  }

  @Test fun acknowledgedPendingAndReplacedTokensAreNeverSent() = runBlocking {
    val play = ownership()
    snapshot = listOf(pending, paid.copy(acknowledged = true))
    assertEquals(Acknowledgement.DONE, play.acknowledge(key) { error("Already acknowledged") })
    assertEquals(Acknowledgement.DONE, play.acknowledge(acknowledgementKey(pending.token)) { error("Pending") })
    assertTrue(scheduled.isEmpty())
    snapshot = listOf(paid.copy(token = "new"))
    assertEquals(Acknowledgement.DONE, play.acknowledge(key) { error("Replaced") })
    assertEquals(listOf(acknowledgementKey("new")), scheduled)
  }

  @Test fun notOwnedReconcilesBeforeStoppingAndDeveloperErrorsAreTerminal() = runBlocking {
    val play = ownership()
    snapshot = listOf(paid)
    assertEquals(Acknowledgement.FAILED, play.acknowledge(key) { BillingResponseCode.DEVELOPER_ERROR })
    assertEquals(Acknowledgement.RETRY, play.acknowledge(key) { BillingResponseCode.ITEM_NOT_OWNED })
    assertEquals(Acknowledgement.DONE, play.acknowledge(key) {
      snapshot = emptyList()
      BillingResponseCode.ITEM_NOT_OWNED
    })
    assertEquals(false to false, states.last())
  }

  @Test fun checkoutNeedsFreshMatchingPriceAndUninterruptedOwnership() {
    val play = ownership()
    val revision = play.revision
    assertEquals(PaywallAction.PURCHASE_FAILED, play.checkoutAction(revision, "€5", null))
    assertEquals(PaywallAction.PRICE_CHANGED, play.checkoutAction(revision, "€5", "€6"))
    assertEquals(PaywallAction.BUYING, play.checkoutAction(revision, "€6", "€6"))
    play.purchasesUpdated(listOf(pending))
    assertEquals(PaywallAction.IDLE, play.checkoutAction(revision, "€6", "€6"))
  }
}
