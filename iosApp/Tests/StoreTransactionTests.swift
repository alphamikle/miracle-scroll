import Combine
import StoreKit
import StoreKitTest
import XCTest
@testable import MiracleScroll

@MainActor
final class StoreTransactionTests: XCTestCase {
    func testLifetimePurchaseAndRestore() async throws {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "MiracleScroll", withExtension: "storekit"))
        let session = try SKTestSession(contentsOf: url)
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        defer {
            session.clearTransactions()
            session.resetToDefaultState()
        }

        guard session.disableDialogs else {
            XCTFail("StoreKit did not accept the local test configuration. Check the test host’s Debug simulator entitlements.")
            return
        }

        let id = "premium_lifetime"
        let products = try await Product.products(for: [id])
        let product = try XCTUnwrap(products.first { $0.id == id })
        XCTAssertEqual(product.type, .nonConsumable)
        XCTAssertEqual(product.price, 5)
        XCTAssertEqual(product.priceFormatStyle.currencyCode, "USD")

        let store = PremiumStore()
        await store.refresh()
        XCTAssertFalse(store.isPremium)
        XCTAssertTrue(session.allTransactions().isEmpty)

        // Prove that restore actually calls AppStore.sync(), independently of the launch scan.
        try await session.setSimulatedError(.generic(.unknown), forAPI: .appStoreSync)
        await store.restore()
        XCTAssertEqual(store.notice, .restoreFailed)
        XCTAssertFalse(store.isPremium)
        try await session.setSimulatedError(nil, forAPI: .appStoreSync)

        await store.loadPrice()
        XCTAssertEqual(store.displayPrice, product.displayPrice)
        await store.purchase()
        XCTAssertTrue(store.isPremium)
        XCTAssertTrue(store.access.canEditText)
        XCTAssertNil(store.notice)

        // The local purchase can finish before StoreKit publishes its transaction history.
        let deadline = ContinuousClock.now + .seconds(5)
        var latest = await Transaction.latest(for: id)
        while latest == nil && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(150))
            latest = await Transaction.latest(for: id)
        }
        let purchased = try XCTUnwrap(latest).payloadValue
        XCTAssertEqual(purchased.productID, id)
        XCTAssertEqual(purchased.environment, .xcode)
        XCTAssertEqual(purchased.productType, .nonConsumable)
        XCTAssertNil(purchased.revocationDate)
        XCTAssertEqual(session.allTransactions().map(\.productIdentifier), [id])

        // Start restore in the same main actor turn, before the new store's automatic scan.
        let restored = PremiumStore()
        XCTAssertFalse(restored.isPremium)
        var activities: [PremiumStore.Activity] = []
        let observation = restored.$activity.dropFirst().sink { activities.append($0) }
        await restored.restore()
        observation.cancel()
        XCTAssertEqual(activities, [.restoring, .idle])
        XCTAssertTrue(restored.isPremium)
        XCTAssertTrue(restored.access.canEditText)
        XCTAssertNil(restored.notice)

        let afterRestore = await Transaction.latest(for: id)
        XCTAssertEqual(try XCTUnwrap(afterRestore).payloadValue.originalID, purchased.originalID)
        XCTAssertEqual(session.allTransactions().map(\.productIdentifier), [id])
    }
}
