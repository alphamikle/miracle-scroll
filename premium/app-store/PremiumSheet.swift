import SwiftUI

#if DEBUG
struct PremiumTitleTaps {
    private var count = 0

    @MainActor mutating func register(in store: PremiumStore) {
        guard !store.isPremium, store.activity == .idle else { return }
        count += 1
        if count == 10 { store.activateLocalPremium() }
    }
}
#endif

struct PremiumSheet: View {
    #if DEBUG
    @State private var titleTaps = PremiumTitleTaps()
    #endif
    @EnvironmentObject var store: PremiumStore
    @Environment(\.dismiss) private var dismiss
    @State private var preparing = true

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 24) {
                    VStack(spacing: 6) {
                        Image(systemName: store.isPremium ? "checkmark.seal.fill" : "infinity")
                            .font(.system(.largeTitle, design: .rounded, weight: .bold))
                            .foregroundStyle(.tint)
                            .accessibilityHidden(true)
                        Text("Lifetime access")
                            .font(.largeTitle.bold())
                            .accessibilityAddTraits(.isHeader)
                        Text(store.isPremium ? "Your Premium access is active." : "One purchase. No subscription.")
                            .foregroundStyle(.secondary)
                    }
                    .multilineTextAlignment(.center)

                    VStack(alignment: .leading, spacing: 18) {
                        Label("Remove free import limits", systemImage: "rectangle.stack")
                        Label("Edit text in screenshots", systemImage: "textformat")
                        Label("Cut out unwanted sections", systemImage: "scissors")
                        Label("Customize the watermark", systemImage: "signature")
                        Label("Export scrolling videos", systemImage: "film")
                    }
                    .font(.headline)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(20)
                    .background(.background, in: RoundedRectangle(cornerRadius: 18))

                    if !store.isPremium {
                        checkout

                        VStack(spacing: 6) {
                            Text("Free import limits")
                                .font(.subheadline.bold())
                            Text("Up to 5 screenshots or 5 seconds of video per import. Maximum screenshot height is 1.5× the longer side of your display.")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                        .multilineTextAlignment(.center)
                    }
                }
                .padding()
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("Miracle Scroll Premium")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                #if DEBUG
                ToolbarItem(placement: .principal) {
                    Text("Miracle Scroll Premium")
                        .font(.headline)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                        .onTapGesture { titleTaps.register(in: store) }
                        .accessibilityAddTraits(.isHeader)
                }
                #endif
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
            .task {
                await store.refresh()
                preparing = false
            }
            .task(id: store.isPremium) {
                if !store.isPremium { await store.loadPrice() }
            }
            .onChange(of: store.isPremium) { _, unlocked in
                if unlocked { dismiss() }
            }
        }
    }

    private var checkout: some View {
        VStack(spacing: 12) {
            if let notice = store.notice {
                Text(notice.message)
                    .font(.callout)
            }
            if store.activity != .idle {
                ProgressView(store.activity == .restoring ? "Restoring purchases…" : "Completing purchase…")
            } else if store.notice == .pending {
                Button("Close") { dismiss() }
                    .buttonStyle(.bordered)
            } else if preparing || store.isLoadingPrice {
                ProgressView("Loading price…")
            } else if let price = store.displayPrice {
                Button {
                    Task { await store.purchase() }
                } label: {
                    Text("Unlock Premium for \(price)")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            } else {
                Text("The App Store price is unavailable.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                Button("Retry") { Task { await store.loadPrice() } }
                    .buttonStyle(.bordered)
            }
            Button("Restore Purchases") { Task { await store.restore() } }
                .disabled(store.activity != .idle)
        }
        .multilineTextAlignment(.center)
    }
}

private extension PremiumStore.Notice {
    var message: String {
        switch self {
        case .pending:
            return "Your purchase is waiting for approval. Premium will unlock automatically when it’s approved."
        case .verificationFailed:
            return "We couldn’t verify your purchase. Try restoring purchases."
        case .purchaseFailed:
            return "The purchase couldn’t be completed. Please try again."
        case .restoreFailed:
            return "We couldn’t restore purchases. Check your connection and try again."
        case .noPurchase:
            return "No lifetime purchase was found for this Apple Account."
        case .revoked:
            return "Your lifetime purchase is no longer active."
        }
    }
}
