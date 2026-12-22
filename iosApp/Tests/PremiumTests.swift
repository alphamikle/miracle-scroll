import StoreKit
import XCTest
@testable import MiracleScroll

@MainActor
final class PremiumTests: XCTestCase {
    private let billing = TestBilling()

    #if DEBUG
    func testTitleUnlocksOnlyOnTenthTapAndSurvivesRefreshAndRelaunch() async throws {
        let suite = "PremiumTests." + UUID().uuidString
        let preferences = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { preferences.removePersistentDomain(forName: suite) }
        let store = await start()
        store.useLocalAccess(in: preferences)
        var taps = PremiumTitleTaps()
        for _ in 1...9 {
            taps.register(in: store)
            XCTAssertFalse(store.isPremium)
        }
        taps.register(in: store)
        XCTAssertTrue(store.access.canEditText)
        XCTAssertNil(store.access.screenshotCount(count: 6))
        await store.refresh()
        XCTAssertTrue(store.isPremium)
        let relaunched = PremiumStore(billing: billing)
        relaunched.useLocalAccess(in: preferences)
        await relaunched.refresh()
        XCTAssertTrue(relaunched.access.canExportVideo)
        XCTAssertEqual(billing.purchaseCount, 0)
        XCTAssertEqual(billing.syncCount, 0)
    }

    func testPartialTapSequenceDoesNotCarryAcrossSheets() async {
        let store = await start()
        var first = PremiumTitleTaps()
        for _ in 1...9 { first.register(in: store) }
        var second = PremiumTitleTaps()
        second.register(in: store)
        XCTAssertFalse(store.isPremium)
    }
    #endif

    private func start() async -> PremiumStore {
        let store = PremiumStore(billing: billing)
        await fulfillment(of: [billing.firstScan], timeout: 2)
        return store
    }

    private func transaction(
        id: String = "premium_lifetime",
        type: Product.ProductType = .nonConsumable,
        verified: Bool = true,
        revoked: Bool = false,
        finish: @escaping @MainActor () async -> Void = {}
    ) -> PremiumTransaction {
        PremiumTransaction(productID: id, productType: type, verified: verified,
                           revoked: revoked, finish: finish)
    }

    func testLaunchUsesVerifiedLifetimeEntitlementWithoutRequestingSync() async {
        billing.current = [transaction(id: "other"), transaction()]
        let store = await start()
        XCTAssertTrue(store.isPremium)
        XCTAssertTrue(store.access.canEditText)
        XCTAssertEqual(billing.syncCount, 0)

        billing.current = []
        await store.refresh()
        XCTAssertFalse(store.isPremium)
        XCTAssertFalse(store.access.canEditText)
    }

    func testWrongProductTypeRevocationAndUnverifiedPurchasesCannotUnlock() async {
        billing.current = [
            transaction(id: "premium_monthly"), transaction(type: .consumable),
            transaction(type: .autoRenewable), transaction(revoked: true),
            transaction(verified: false)
        ]
        let store = await start()
        XCTAssertFalse(store.isPremium)
        XCTAssertEqual(store.notice, .verificationFailed)
    }

    func testCheckoutUsesLocalizedOfferAndDeliversBeforeFinishing() async {
        let store = await start()
        await store.loadPrice()
        XCTAssertEqual(store.displayPrice, "9,99 €")
        var finishCount = 0
        let purchase = transaction { [weak store] in
            XCTAssertEqual(store?.isPremium, true)
            finishCount += 1
        }
        billing.checkout = { .success(purchase) }
        await store.purchase()
        await store.purchase()
        XCTAssertTrue(store.isPremium)
        XCTAssertEqual(finishCount, 1)
        XCTAssertEqual(billing.purchaseCount, 1)
        XCTAssertEqual(store.activity, .idle)
        XCTAssertNil(store.notice)
    }

    func testNoCheckoutWithoutAnOfferAndPriceCanBeRetried() async {
        billing.available = false
        let store = await start()
        await store.loadPrice()
        await store.purchase()
        XCTAssertNil(store.displayPrice)
        XCTAssertFalse(store.isLoadingPrice)
        XCTAssertEqual(billing.purchaseCount, 0)
        billing.available = true
        await store.loadPrice()
        XCTAssertNotNil(store.displayPrice)
    }

    func testCancelledFailedAndUnverifiedCheckoutLeaveFreeAccess() async {
        let store = await start()
        await store.loadPrice()
        billing.checkout = { .cancelled }
        await store.purchase()
        XCTAssertNil(store.notice)
        billing.checkout = { throw StoreKitError.unknown }
        await store.purchase()
        XCTAssertEqual(store.notice, .purchaseFailed)
        let invalid = transaction(verified: false) { XCTFail("Finished an unverified transaction") }
        billing.checkout = { .success(invalid) }
        await store.purchase()
        XCTAssertEqual(store.notice, .verificationFailed)
        XCTAssertFalse(store.isPremium)
        XCTAssertEqual(store.activity, .idle)
    }

    func testPendingApprovalArrivesThroughListenerAndCanBeRevoked() async {
        let store = await start()
        await store.loadPrice()
        billing.checkout = { .pending }
        await store.purchase()
        XCTAssertFalse(store.isPremium)
        XCTAssertEqual(store.notice, .pending)
        await store.refresh()
        XCTAssertEqual(store.notice, .pending)
        await store.purchase()
        XCTAssertEqual(billing.purchaseCount, 1)

        billing.updates.yield(transaction(id: "unrelated") { XCTFail("Finished another product") })
        let approved = expectation(description: "Approved purchase delivered")
        billing.updates.yield(transaction { approved.fulfill() })
        await fulfillment(of: [approved], timeout: 2)
        XCTAssertTrue(store.isPremium)
        XCTAssertNil(store.notice)

        let revoked = expectation(description: "Revocation handled")
        billing.updates.yield(transaction(revoked: true) { revoked.fulfill() })
        await fulfillment(of: [revoked], timeout: 2)
        XCTAssertFalse(store.isPremium)
        XCTAssertEqual(store.notice, .revoked)
    }

    func testRestoreChecksEntitlementsAfterSyncEvenWithoutPrice() async {
        let store = await start()
        billing.syncError = StoreKitError.unknown
        await store.restore()
        XCTAssertEqual(store.notice, .restoreFailed)
        XCTAssertFalse(store.isPremium)
        billing.syncError = nil
        await store.restore()
        XCTAssertEqual(store.notice, .noPurchase)
        XCTAssertFalse(store.isPremium)
        billing.afterSync = [transaction()]
        await store.restore()
        XCTAssertEqual(billing.syncCount, 3)
        XCTAssertTrue(store.isPremium)
        XCTAssertNil(store.notice)
        XCTAssertEqual(store.activity, .idle)
    }

    func testCheckoutExcludesAnotherPurchaseAndRestore() async {
        let store = await start()
        await store.loadPrice()
        billing.checkout = { [weak store, weak billing] in
            XCTAssertEqual(store?.activity, .purchasing)
            if billing?.purchaseCount == 1 {
                await store?.purchase()
                await store?.restore()
            }
            return .cancelled
        }
        await store.purchase()
        XCTAssertEqual(billing.purchaseCount, 1)
        XCTAssertEqual(billing.syncCount, 0)
    }

    func testDelayedPurchaseCannotUndoRevocation() async {
        let store = await start()
        await store.loadPrice()
        let revoked = expectation(description: "Revocation processed before checkout returns")
        let update = transaction(revoked: true) { revoked.fulfill() }
        let purchase = transaction()
        billing.checkout = { [unowned self] in
            self.billing.updates.yield(update)
            await self.fulfillment(of: [revoked], timeout: 2)
            return .success(purchase)
        }
        await store.purchase()
        XCTAssertFalse(store.isPremium)
        XCTAssertEqual(store.notice, .revoked)
    }

    func testUnverifiedUpdateRechecksExistingAccessWithoutFinishing() async {
        billing.current = [transaction()]
        let store = await start()
        XCTAssertTrue(store.isPremium)
        billing.current = []
        let checked = expectation(description: "Rechecked current entitlements")
        billing.beforeReturningScan = { checked.fulfill() }
        billing.updates.yield(transaction(verified: false) { XCTFail("Finished an unverified update") })
        await fulfillment(of: [checked], timeout: 2)
        XCTAssertFalse(store.isPremium)
        XCTAssertEqual(store.notice, .verificationFailed)
    }

    func testSlowRefreshCannotUndoRevocation() async {
        billing.current = [transaction()]
        let store = await start()
        let scanning = expectation(description: "Refresh suspended")
        var resume: CheckedContinuation<Void, Never>?
        billing.beforeReturningScan = {
            await withCheckedContinuation { continuation in
                resume = continuation
                scanning.fulfill()
            }
        }
        let refresh = Task { await store.refresh() }
        await fulfillment(of: [scanning], timeout: 2)
        let revoked = expectation(description: "Access revoked during scan")
        billing.updates.yield(transaction(revoked: true) { revoked.fulfill() })
        await fulfillment(of: [revoked], timeout: 2)
        resume?.resume()
        await refresh.value
        XCTAssertFalse(store.isPremium)
    }
}

@MainActor
private final class TestBilling: PremiumBilling {
    let firstScan = XCTestExpectation(description: "Initial entitlement scan")
    private let events = AsyncStream<PremiumTransaction>.makeStream()
    var updates: AsyncStream<PremiumTransaction>.Continuation { events.continuation }
    var current: [PremiumTransaction] = []
    var beforeReturningScan: (() async -> Void)?
    var afterSync: [PremiumTransaction] = []
    var syncError: Error?
    var syncCount = 0
    var purchaseCount = 0
    var available = true
    var checkout: () async throws -> PremiumOffer.Result = { .cancelled }
    private var didScan = false

    func offer() async throws -> PremiumOffer? {
        guard available else { return nil }
        return PremiumOffer(displayPrice: "9,99 €") {
            self.purchaseCount += 1
            return try await self.checkout()
        }
    }

    func entitlements() async -> [PremiumTransaction] {
        let snapshot = current
        await beforeReturningScan?()
        if !didScan {
            didScan = true
            firstScan.fulfill()
        }
        return snapshot
    }

    func sync() async throws {
        syncCount += 1
        if let syncError { throw syncError }
        current = afterSync
    }

    func listen(_ receive: @MainActor (PremiumTransaction) async -> Void) async {
        for await event in events.stream {
            await receive(event)
        }
    }
}
