package app.miraclescroll.billing

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

internal enum class PaywallAction {
  IDLE, BUYING, RESTORING, RESTORED, NO_PURCHASE, RESTORE_FAILED, PURCHASE_FAILED, PRICE_CHANGED;

  val isBusy: Boolean get() = this == BUYING || this == RESTORING
}

internal class PlayBilling(private val appContext: Application) :
  PurchasesUpdatedListener, Application.ActivityLifecycleCallbacks {

  private companion object {
    const val TAG = "PlayBilling"
    const val PRODUCT_ID = "premium_lifetime"
    const val ACK_ATTEMPTS = 5
  }

  // Keep purchase callbacks, entitlement updates and acknowledgement jobs ordered on the main thread.
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val prefs = appContext.getSharedPreferences("play_billing_entitlement", Context.MODE_PRIVATE)
  private val _isPremium = MutableStateFlow(prefs.getBoolean(PRODUCT_ID, false))
  val isPremium: StateFlow<Boolean> = _isPremium
  private val _price = MutableStateFlow<String?>(null)
  val price: StateFlow<String?> = _price
  private val _isLoadingOffers = MutableStateFlow(false)
  val isLoadingOffers: StateFlow<Boolean> = _isLoadingOffers
  private val _hasPendingPurchase = MutableStateFlow(false)
  val hasPendingPurchase: StateFlow<Boolean> = _hasPendingPurchase
  private val _paywallAction = MutableStateFlow(PaywallAction.IDLE)
  val paywallAction: StateFlow<PaywallAction> = _paywallAction

  private val billingClient = BillingClient.newBuilder(appContext)
    .setListener(this)
    .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
    .enableAutoServiceReconnection()
    .build()

  private val connectionLock = Mutex()
  private val ownershipLock = Mutex()
  private val productLock = Mutex()
  private var connectedOnce = false
  private var ownershipRefresh: Job? = null
  private var purchaseRevision = 0L
  private val acknowledgementJobs = mutableMapOf<String, Job>()
  private val acknowledgedTokens = mutableSetOf<String>()

  fun start() {
    appContext.registerActivityLifecycleCallbacks(this)
    refreshOwnership()
  }

  fun refreshPrice() {
    scope.launch {
      if (!productLock.isLocked) productLock.withLock { loadOffer() }
    }
  }

  private var checkoutOpen = false
  private var checkoutId = 0L

  override fun onActivityResumed(activity: Activity) {
    // A stopped Play checkout can return without a purchases callback.
    // Reconcile ownership before making the actions available again.
    if (activity is CommunityActivity && checkoutOpen) {
      checkoutOpen = false
      val returning = checkoutId
      scope.launch {
        val checked = queryOwnership()
        if (returning == checkoutId && _paywallAction.value == PaywallAction.BUYING) {
          _paywallAction.value = if (checked) PaywallAction.IDLE else PaywallAction.PURCHASE_FAILED
        }
      }
    } else refreshOwnership()
  }
  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
  override fun onActivityStarted(activity: Activity) = Unit
  override fun onActivityPaused(activity: Activity) = Unit
  override fun onActivityStopped(activity: Activity) = Unit
  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
  override fun onActivityDestroyed(activity: Activity) = Unit

  fun restorePurchases() {
    scope.launch {
      if (_paywallAction.value.isBusy) return@launch
      _paywallAction.value = PaywallAction.RESTORING
      val checked = queryOwnership()
      _paywallAction.value = when {
        !checked -> PaywallAction.RESTORE_FAILED
        prefs.getBoolean(PRODUCT_ID, false) -> PaywallAction.RESTORED
        _hasPendingPurchase.value -> PaywallAction.IDLE
        else -> PaywallAction.NO_PURCHASE
      }
    }
  }

  private fun refreshOwnership() {
    scope.launch {
      if (ownershipRefresh?.isActive == true) return@launch
      ownershipRefresh = scope.launch { queryOwnership() }
    }
  }

  private suspend fun connect(): Boolean = connectionLock.withLock {
    // After initial setup, the Billing 8 client handles reconnection on API calls.
    if (connectedOnce) return@withLock true
    val result = suspendCancellableCoroutine<BillingResult> { continuation ->
      billingClient.startConnection(object : BillingClientStateListener {
        override fun onBillingSetupFinished(result: BillingResult) {
          if (continuation.isActive) continuation.resume(result)
        }
        override fun onBillingServiceDisconnected() = Unit
      })
    }
    connectedOnce = result.responseCode == BillingResponseCode.OK
    if (!connectedOnce) Log.w(TAG, "Billing setup failed: ${result.responseCode}")
    connectedOnce
  }

  private suspend fun queryOwnership(): Boolean = ownershipLock.withLock {
    if (!connect()) return@withLock false

    val revision = purchaseRevision
    val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()
    val result = billingClient.queryPurchasesAsync(params)
    if (result.billingResult.responseCode != BillingResponseCode.OK) {
      Log.w(TAG, "Ownership query failed: ${result.billingResult.responseCode}")
      return@withLock false
    }
    // A newer Play callback may have arrived after this snapshot was requested.
    if (revision == purchaseRevision) {
      val purchases = result.purchasesList.filter(::isLifetimePurchase)
      val completed = purchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
      val ownedTokens = completed.mapTo(mutableSetOf()) { it.purchaseToken }
      acknowledgedTokens.retainAll(ownedTokens)
      acknowledgementJobs.forEach { (token, job) -> if (token !in ownedTokens) job.cancel() }

      setEntitlement(completed.isNotEmpty())
      _hasPendingPurchase.value = completed.isEmpty() &&
        purchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }
      completed.forEach(::scheduleAcknowledgement)
    }
    true
  }

  private fun isLifetimePurchase(purchase: Purchase): Boolean =
    purchase.packageName == appContext.packageName && PRODUCT_ID in purchase.products &&
      purchase.purchaseToken.isNotBlank()

  private fun setEntitlement(owned: Boolean) {
    if (prefs.getBoolean(PRODUCT_ID, false) != owned) {
      prefs.edit().putBoolean(PRODUCT_ID, owned).apply()
    }
    _isPremium.value = owned
  }

  private data class CheckoutOffer(
    val details: ProductDetails,
    val price: ProductDetails.OneTimePurchaseOfferDetails
  )

  private suspend fun loadOffer(): CheckoutOffer? {
    _isLoadingOffers.value = true
    try {
      val offer = queryOffer()
      _price.value = offer?.price?.formattedPrice
      return offer
    } finally {
      _isLoadingOffers.value = false
    }
  }

  private suspend fun queryOffer(): CheckoutOffer? {
    if (!connect()) return null
    val product = QueryProductDetailsParams.Product.newBuilder()
      .setProductId(PRODUCT_ID).setProductType(BillingClient.ProductType.INAPP).build()
    val result = billingClient.queryProductDetails(
      QueryProductDetailsParams.newBuilder().setProductList(listOf(product)).build()
    )
    if (result.billingResult.responseCode != BillingResponseCode.OK) {
      Log.w(TAG, "Product query failed: ${result.billingResult.responseCode}")
      return null
    }
    val details = result.productDetailsList.orEmpty().singleOrNull {
      it.productId == PRODUCT_ID && it.productType == BillingClient.ProductType.INAPP
    } ?: return null
    val options = details.oneTimePurchaseOfferDetailsList ?: listOfNotNull(details.oneTimePurchaseOfferDetails)
    val price = options.singleOrNull {
      it.offerId.isNullOrEmpty() && it.rentalDetails == null && it.preorderDetails == null &&
        it.formattedPrice.isNotBlank()
    } ?: return null
    return CheckoutOffer(details, price)
  }

  fun launchPurchase(activity: Activity, displayedPrice: String) {
    scope.launch {
      if (_paywallAction.value.isBusy ||
        _isPremium.value || _hasPendingPurchase.value
      ) return@launch
      val attempt = ++checkoutId
      _paywallAction.value = PaywallAction.BUYING

      val current = queryOwnership()
      if (attempt != checkoutId) return@launch
      if (!current) {
        _paywallAction.value = PaywallAction.PURCHASE_FAILED
        return@launch
      }
      if (_isPremium.value || _hasPendingPurchase.value) {
        _paywallAction.value = PaywallAction.IDLE
        return@launch
      }

      // Re-fetch the Play quote before checkout and let the user review any price change.
      val offer = productLock.withLock { loadOffer() }
      if (attempt != checkoutId) return@launch
      if (offer == null) {
        _paywallAction.value = PaywallAction.PURCHASE_FAILED
        return@launch
      }
      if (offer.price.formattedPrice != displayedPrice) {
        _paywallAction.value = PaywallAction.PRICE_CHANGED
        return@launch
      }
      if (activity.isFinishing || activity.isDestroyed || _isPremium.value || _hasPendingPurchase.value ||
        (activity is LifecycleOwner && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
      ) {
        _paywallAction.value = PaywallAction.IDLE
        return@launch
      }
      val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
        .setProductDetails(offer.details)
        .apply { offer.price.offerToken?.takeIf { it.isNotBlank() }?.let { setOfferToken(it) } }
        .build()
      val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams)).build()
      val result = billingClient.launchBillingFlow(activity, params)
      if (result.responseCode == BillingResponseCode.OK) checkoutOpen = true else handlePurchaseResponse(result)
    }
  }

  override fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
    scope.launch {
      // A previous Play flow may report cancellation after the next price
      // check starts. No new checkout exists until launchBillingFlow succeeds.
      // Still process affirmative ownership updates at any time.
      if (!checkoutOpen && _paywallAction.value == PaywallAction.BUYING &&
        billingResult.responseCode != BillingResponseCode.OK) return@launch
      checkoutOpen = false
      checkoutId++
      if (billingResult.responseCode != BillingResponseCode.OK) {
        handlePurchaseResponse(billingResult)
        return@launch
      }

      val lifetimePurchases = purchases.orEmpty().filter(::isLifetimePurchase)
      val completed = lifetimePurchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
      val pending = lifetimePurchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }
      if (completed.isNotEmpty() || pending) {
        purchaseRevision++
        if (completed.isNotEmpty()) setEntitlement(true)
        _hasPendingPurchase.value = !_isPremium.value && pending
        completed.forEach(::scheduleAcknowledgement)
      } else {
        queryOwnership()
      }
      if (_paywallAction.value != PaywallAction.RESTORING) _paywallAction.value = PaywallAction.IDLE
    }
  }

  private suspend fun handlePurchaseResponse(result: BillingResult) {
    val action = when (result.responseCode) {
      BillingResponseCode.USER_CANCELED -> PaywallAction.IDLE
      BillingResponseCode.ITEM_ALREADY_OWNED -> {
        if (queryOwnership() && (_isPremium.value || _hasPendingPurchase.value)) {
          PaywallAction.IDLE
        } else {
          PaywallAction.PURCHASE_FAILED
        }
      }
      else -> {
        Log.w(TAG, "Checkout failed: ${result.responseCode}")
        PaywallAction.PURCHASE_FAILED
      }
    }
    if (_paywallAction.value != PaywallAction.RESTORING) _paywallAction.value = action
  }

  private fun scheduleAcknowledgement(purchase: Purchase) {
    val token = purchase.purchaseToken
    if (purchase.isAcknowledged) {
      acknowledgedTokens.add(token)
      acknowledgementJobs[token]?.cancel()
    }
    if (token in acknowledgedTokens || token in acknowledgementJobs) return

    acknowledgementJobs[token] = scope.launch {
      try {
        acknowledgeWithRetry(token)
      } finally {
        acknowledgementJobs.remove(token)
      }
    }
  }

  private suspend fun acknowledgeWithRetry(token: String) {
    val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
    repeat(ACK_ATTEMPTS) { attempt ->
      if (attempt > 0) delay(1_000L shl (attempt - 1))
      val result = billingClient.acknowledgePurchase(params)
      when (result.responseCode) {
        BillingResponseCode.OK -> {
          acknowledgedTokens.add(token)
          return
        }
        BillingResponseCode.ITEM_NOT_OWNED -> queryOwnership()
        BillingResponseCode.SERVICE_DISCONNECTED,
        BillingResponseCode.SERVICE_UNAVAILABLE,
        BillingResponseCode.NETWORK_ERROR,
        BillingResponseCode.ERROR -> Unit
        else -> {
          Log.w(TAG, "Acknowledgement failed: ${result.responseCode}")
          return
        }
      }
    }
    Log.w(TAG, "Acknowledgement retry limit reached")
  }
}
