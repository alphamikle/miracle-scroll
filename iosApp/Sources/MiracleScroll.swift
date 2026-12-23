import SwiftUI
import PhotosUI
import ScrollCore
import UniformTypeIdentifiers

@main
struct MiracleScrollApp: App {
    @StateObject private var store: PremiumStore = {
        let store = PremiumStore()
        #if DEBUG
        store.useLocalAccess(in: .standard)
        #endif
        return store
    }()
    init() { LocalLibrary.cleanup() }
    var body: some Scene {
        WindowGroup {
            LibraryView()
                .environmentObject(store)
                .tint(Color(uiColor: UIColor { trait in
                    trait.userInterfaceStyle == .dark
                        ? UIColor(red: 0.25, green: 0.86, blue: 0.84, alpha: 1)
                        : UIColor(red: 0.0, green: 0.43, blue: 0.46, alpha: 1)
                }))
        }
    }
}

struct Batch: Identifiable {
    let id = UUID()
    let folder: URL?
    let video: Bool
    var liveCapture = false
}

private struct LibraryView: View {
    @EnvironmentObject var store: PremiumStore
    @Environment(\.scenePhase) private var phase
    @Environment(\.accessibilityReduceMotion) private var reduced
    @State private var captures: [Capture] = []
    @State private var path: [Capture] = []
    @State private var batch: Batch?
    @State private var inbox = InboxQueue()
    @State private var compactTitle = false
    @State private var showSettings = false
    @State private var showCapture = false
    @State private var error: String?
    @State private var pendingDelete: Capture?

    var body: some View {
        NavigationStack(path: $path) {
            ScrollView {
                LibraryHeader(animate: path.isEmpty && batch == nil && !showSettings && !showCapture, choose: { video in
                    batch = Batch(folder: nil, video: video)
                }, capture: { showCapture = true })
                .onGeometryChange(for: Bool.self) { geometry in
                    geometry.frame(in: .named("libraryScroll")).minY < -72
                } action: { compactTitle = $0 }
                VStack(alignment: .leading, spacing: 16) {
                    HStack(alignment: .firstTextBaseline) {
                        Text("Library").font(.title2.bold()).accessibilityAddTraits(.isHeader)
                        Spacer()
                        if !captures.isEmpty {
                            Text(captures.count.formatted()).monospacedDigit()
                                .foregroundStyle(.secondary).contentTransition(.numericText())
                        }
                    }
                    if !captures.isEmpty {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 148), spacing: 14)], spacing: 18) {
                            ForEach(captures) { item in
                                NavigationLink(value: item) {
                                    VStack(alignment: .leading, spacing: 7) {
                                        Thumbnail(file: item.url)
                                            .aspectRatio(0.84, contentMode: .fit)
                                            .clipShape(RoundedRectangle(cornerRadius: 21, style: .continuous))
                                            .overlay { RoundedRectangle(cornerRadius: 21).strokeBorder(.primary.opacity(0.09)) }
                                            .overlay(alignment: .bottomTrailing) {
                                                if item.isVideo {
                                                    Image(systemName: "play.fill").padding(10)
                                                        .scrollGlass(in: Circle()).padding(8)
                                                }
                                            }
                                        Text(item.date.formatted(date: .abbreviated, time: .shortened))
                                            .font(.caption).foregroundStyle(.secondary)
                                            .lineLimit(2).multilineTextAlignment(.leading)
                                    }
                                }
                                .buttonStyle(MiraclePress())
                                .accessibilityLabel("\(item.label), \(item.date.formatted())")
                                .contextMenu {
                                    ShareLink(item: item.url)
                                    Button("Delete", systemImage: "trash", role: .destructive) { pendingDelete = item }
                                }
                            }
                        }
                    } else {
                        EmptyLibrary()
                    }
                    Label("Stored on this iPhone", systemImage: "lock")
                        .font(.footnote).foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity)
                        .padding(.top, 6)
                }.padding(.horizontal, 20).padding(.vertical, 22)
            }
            .coordinateSpace(name: "libraryScroll")
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("Miracle Scroll")
            .toolbarBackground(compactTitle ? .visible : .hidden, for: .navigationBar)
            .toolbarColorScheme(compactTitle ? nil : .dark, for: .navigationBar)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .principal) {
                    Text("Miracle Scroll").font(.headline)
                        .opacity(compactTitle ? 1 : 0)
                        .accessibilityHidden(!compactTitle)
                        .animation(.easeOut(duration: 0.16), value: compactTitle)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Settings", systemImage: "gearshape") { showSettings = true }
                }
            }
            .navigationDestination(for: Capture.self) { item in
                CaptureDetail(item: item, created: created, deleted: {
                    path.removeLast()
                    reload()
                })
            }
            .sheet(isPresented: $showSettings, onDismiss: receive) { AppSettings() }
            .sheet(isPresented: $showCapture, onDismiss: receive) { ScrollCapture() }
            .sheet(item: $batch, onDismiss: {
                inbox.finish()
                receive()
            }) { input in
                ImportReview(input: input, created: created)
            }
            .confirmationDialog("Delete from your library?", isPresented: Binding(
                get: { pendingDelete != nil }, set: { if !$0 { pendingDelete = nil } }
            ), titleVisibility: .visible, presenting: pendingDelete) { item in
                Button("Delete", role: .destructive) {
                    do { try LocalLibrary.delete(item); reload() }
                    catch { self.error = error.localizedDescription }
                }
            }
            .alert("Library unavailable", isPresented: .exists($error)) { Button("OK") {} } message: { Text(error ?? "") }
            .task { reload(); receive() }
            .onChange(of: phase) { _, value in
                if value == .active {
                    Task { await store.refresh() }
                    receive()
                }
            }
            .onChange(of: path) { _, _ in receive() }
            .task(id: showCapture && phase == .active) {
                guard showCapture, phase == .active else { return }
                while showCapture && !Task.isCancelled {
                    receive()
                    try? await Task.sleep(for: .milliseconds(350))
                }
            }
        }
    }

    private func reload() {
        do {
            let items = try LocalLibrary.entries()
            withAnimation(reduced ? .easeOut(duration: 0.15) : .snappy(duration: 0.32)) { captures = items }
        } catch { self.error = error.localizedDescription }
    }

    private func created(_ item: Capture) {
        batch = nil
        reload()
        path = [item]
    }

    private func receive() {
        if showCapture {
            if Inbox.nextCapture() != nil { showCapture = false }
            return
        }
        guard batch == nil, !showSettings, path.isEmpty, let folder = inbox.claim(),
              let first = try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil).first else { return }
        let movie = UTType(filenameExtension: first.pathExtension)?.conforms(to: .movie) == true
        batch = Batch(folder: folder, video: movie, liveCapture: Inbox.isCapture(first))
    }
}

extension Binding where Value == Bool {
    static func exists<T>(_ value: Binding<T?>) -> Binding<Bool> {
        .init(get: { value.wrappedValue != nil }, set: { if !$0 { value.wrappedValue = nil } })
    }
}

private struct AppSettings: View {
    @EnvironmentObject var store: PremiumStore
    @Environment(\.dismiss) private var dismiss
    @State private var premium = false
    @State private var saved: SaveConfirmation?
    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button { premium = true } label: {
                        Label(store.isPremium ? "Lifetime Premium" : "Unlock Premium", systemImage: "sparkles")
                    }
                    if store.access.canCustomizeWatermark {
                        NavigationLink {
                            WatermarkSettings { saved = SaveConfirmation("Watermark saved") }
                        } label: { Label("Watermark", systemImage: "signature") }
                    } else {
                        Button { premium = true } label: {
                            HStack { Label("Watermark", systemImage: "signature"); Spacer(); Image(systemName: "lock") }
                        }
                    }
                } footer: {
                    if !store.isPremium {
                        Text("Free imports include up to five screenshots or five seconds of video. Each screenshot can be up to \(store.access.maximumHeight(displayWidth: Int32(UIScreen.main.nativeBounds.width), displayHeight: Int32(UIScreen.main.nativeBounds.height))) pixels tall on this iPhone.")
                    }
                }
                Section("Capture tips") {
                    Label("Keep some of the same content visible in each screenshot.", systemImage: "rectangle.on.rectangle")
                    Label("Keep the same page visible throughout the recording.", systemImage: "hand.draw")
                }
                Section("Privacy") {
                    Text("Images, video and text are processed on your iPhone. You decide which files to save to Photos or share.")
                }
            }
            .saveFeedback($saved)
            .navigationTitle("Settings").navigationBarTitleDisplayMode(.large)
            .toolbar { Button("Done") { dismiss() }.scrollAction(prominent: true) }
            .sheet(isPresented: $premium) { PremiumSheet() }
        }
    }
}
