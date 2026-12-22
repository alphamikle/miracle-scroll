import Combine
import Foundation
import ScrollCore
import StoreKit

struct PremiumOffer {
    let displayPrice: String
    let purchase: @MainActor () async throws -> Result

    enum Result {
        case success(PremiumTransaction)
        case pending
        case cancelled
    }
}

struct PremiumTransaction {
    static let productID = "premium_lifetime"

    let productID: String
    let productType: Product.ProductType
    let verified: Bool
    let revoked: Bool
    let finish: @MainActor () async -> Void

    var isLifetime: Bool {
        productID == Self.productID && productType == .nonConsumable
    }

    var grantsAccess: Bool { isLifetime && verified && !revoked }
}

@MainActor
protocol PremiumBilling {
    func offer() async throws -> PremiumOffer?
    func entitlements() async -> [PremiumTransaction]
    func sync() async throws
    func listen(_ receive: @MainActor (PremiumTransaction) async -> Void) async
}

private struct AppStoreBilling: PremiumBilling {
    func offer() async throws -> PremiumOffer? {
        let id = PremiumTransaction.productID
        let products = try await Product.products(for: [id])
        guard let product = products.first(where: { $0.id == id && $0.type == .nonConsumable }) else {
            return nil
        }
        return PremiumOffer(displayPrice: product.displayPrice) {
            switch try await product.purchase() {
            case .success(let result): return .success(Self.transaction(result))
            case .pending: return .pending
            case .userCancelled: return .cancelled
            @unknown default: throw StoreKitError.unknown
            }
        }
    }

    func entitlements() async -> [PremiumTransaction] {
        var transactions: [PremiumTransaction] = []
        for await result in StoreKit.Transaction.currentEntitlements {
            transactions.append(Self.transaction(result))
        }
        return transactions
    }

    func sync() async throws {
        try await AppStore.sync()
    }

    func listen(_ receive: @MainActor (PremiumTransaction) async -> Void) async {
        for await result in StoreKit.Transaction.updates {
            guard !Task.isCancelled else { return }
            await receive(Self.transaction(result))
        }
    }

    private static func transaction(_ result: VerificationResult<StoreKit.Transaction>) -> PremiumTransaction {
        switch result {
        case .verified(let transaction):
            return PremiumTransaction(
                productID: transaction.productID, productType: transaction.productType,
                verified: true, revoked: transaction.revocationDate != nil,
                finish: { await transaction.finish() }
            )
        case .unverified(let transaction, _):
            return PremiumTransaction(
                productID: transaction.productID, productType: transaction.productType,
                verified: false, revoked: false, finish: {}
            )
        }
    }
}

@MainActor
final class PremiumStore: ObservableObject {
    enum Activity {
        case idle, purchasing, restoring
    }

    enum Notice {
        case pending, verificationFailed, purchaseFailed, restoreFailed, noPurchase, revoked
    }

    @Published private var purchased = false
    #if DEBUG
    private static let localKey = "debug.localPremium"
    @Published private var localPremium = false
    private var localPreferences: UserDefaults?

    func useLocalAccess(in preferences: UserDefaults) {
        localPreferences = preferences
        localPremium = preferences.bool(forKey: Self.localKey)
    }

    func activateLocalPremium() {
        guard !isPremium, activity == .idle else { return }
        localPreferences?.set(true, forKey: Self.localKey)
        localPremium = true
        notice = nil
    }
    #endif

    var isPremium: Bool {
        #if DEBUG
        if localPremium { return true }
        #endif
        return purchased
    }

    @Published private(set) var activity: Activity = .idle
    @Published private(set) var notice: Notice?
    @Published private(set) var isLoadingPrice = false
    @Published private var offer: PremiumOffer?

    var access: AccessPolicy { AccessPolicy(premium: isPremium) }
    var displayPrice: String? { offer?.displayPrice }

    private let billing: PremiumBilling
    private var listener: Task<Void, Never>?
    private var revision = 0

    convenience init() {
        self.init(billing: AppStoreBilling())
    }

    init(billing: PremiumBilling) {
        self.billing = billing
        listener = Task { [weak self] in
            await billing.listen { [weak self] transaction in
                await self?.receive(transaction)
            }
        }
        Task { [weak self] in await self?.refresh() }
    }

    deinit {
        listener?.cancel()
    }

    func refresh() async {
        // A transaction or a newer scan can supersede this snapshot while suspended.
        revision += 1
        let scan = revision
        let transactions = await billing.entitlements()
        guard scan == revision, !Task.isCancelled else { return }
        purchased = transactions.contains(where: \.grantsAccess)
        if isPremium {
            notice = nil
        } else if transactions.contains(where: { $0.isLifetime && !$0.verified }) {
            notice = .verificationFailed
        }
    }

    func loadPrice() async {
        guard !isLoadingPrice, activity == .idle, !isPremium else { return }
        isLoadingPrice = true
        defer { isLoadingPrice = false }
        offer = try? await billing.offer()
    }

    func purchase() async {
        guard let offer, !isLoadingPrice, activity == .idle, !isPremium, notice != .pending else { return }
        let checkoutRevision = revision
        activity = .purchasing
        notice = nil
        defer { activity = .idle }
        do {
            switch try await offer.purchase() {
            case .success(let transaction):
                guard transaction.isLifetime else {
                    notice = .verificationFailed
                    return
                }
                if checkoutRevision != revision && transaction.grantsAccess {
                    // A newer entitlement change may have revoked this purchase during checkout.
                    await refresh()
                    if isPremium {
                        await transaction.finish()
                    } else if notice == nil {
                        notice = .verificationFailed
                    }
                } else {
                    await receive(transaction)
                }
            case .pending:
                if !isPremium && notice == nil { notice = .pending }
            case .cancelled:
                break
            }
        } catch StoreKitError.userCancelled {
            return
        } catch {
            if !isPremium { notice = .purchaseFailed }
        }
    }

    func restore() async {
        guard activity == .idle, !isPremium else { return }
        activity = .restoring
        notice = nil
        defer { activity = .idle }
        do {
            try await billing.sync()
            await refresh()
            if !isPremium && notice == nil { notice = .noPurchase }
        } catch StoreKitError.userCancelled {
            return
        } catch {
            if !isPremium { notice = .restoreFailed }
        }
    }

    private func receive(_ transaction: PremiumTransaction) async {
        guard transaction.isLifetime else { return }
        guard transaction.verified else {
            await refresh()
            if !isPremium { notice = .verificationFailed }
            return
        }
        revision += 1
        purchased = transaction.grantsAccess
        notice = transaction.revoked ? .revoked : nil
        await transaction.finish()
    }
}
