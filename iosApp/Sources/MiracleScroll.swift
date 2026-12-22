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
}

private struct LibraryView: View {
    @EnvironmentObject var store: PremiumStore
    @Environment(\.scenePhase) private var phase
    @State private var captures: [Capture] = []
    @State private var path: [Capture] = []
    @State private var batch: Batch?
    @State private var inbox = InboxQueue()
    @State private var showSettings = false
    @State private var error: String?
    @State private var pendingDelete: Capture?

    var body: some View {
        NavigationStack(path: $path) {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    if captures.isEmpty { introduction }
                    VStack(spacing: 0) {
                        choice("Join Screenshots", "Select overlapping images", "photo.stack", video: false)
                        Divider().padding(.leading, 65)
                        choice("Use a Recording", "Turn a scroll into one image", "record.circle", video: true)
                    }
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 22))
                    if !captures.isEmpty {
                        Text("Library").font(.title2.bold()).padding(.top, 4)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 148), spacing: 14)], spacing: 18) {
                            ForEach(captures) { item in
                                NavigationLink(value: item) {
                                    VStack(alignment: .leading, spacing: 7) {
                                        Thumbnail(file: item.url)
                                            .aspectRatio(0.84, contentMode: .fit)
                                            .clipShape(RoundedRectangle(cornerRadius: 14))
                                            .overlay(alignment: .bottomTrailing) {
                                                if item.isVideo {
                                                    Image(systemName: "play.fill").padding(10)
                                                        .background(.regularMaterial, in: Circle()).padding(8)
                                                }
                                            }
                                        Text(item.date.formatted(date: .abbreviated, time: .shortened))
                                            .font(.caption).foregroundStyle(.secondary)
                                            .lineLimit(2).multilineTextAlignment(.leading)
                                    }
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel("\(item.label), \(item.date.formatted())")
                                .contextMenu {
                                    ShareLink(item: item.url)
                                    Button("Delete", systemImage: "trash", role: .destructive) { pendingDelete = item }
                                }
                            }
                        }
                    } else {
                        Label("Your creations stay on this iPhone.", systemImage: "lock")
                            .font(.footnote).foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity)
                    }
                }.padding(.horizontal, 20).padding(.vertical, 12)
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("Miracle Scroll")
            .toolbar {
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
        }
    }

    private var introduction: some View {
        Color.indigo
            .aspectRatio(1.65, contentMode: .fit)
            .overlay { Image("Alpine").resizable().scaledToFill() }
            .overlay(LinearGradient(colors: [.clear, .black.opacity(0.75)], startPoint: .top, endPoint: .bottom))
            .overlay(alignment: .bottomLeading) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("One long screenshot").font(.title2.weight(.bold)).minimumScaleFactor(0.8)
                    Text("Start with screenshots or a video.").font(.subheadline)
                }.foregroundStyle(.white).padding(18)
            }
            .clipShape(RoundedRectangle(cornerRadius: 24))
            .accessibilityHidden(true)
    }

    private func choice(_ title: String, _ detail: String, _ icon: String, video: Bool) -> some View {
        Button {
            batch = Batch(folder: nil, video: video)
        } label: {
            HStack(spacing: 14) {
                Image(systemName: icon).font(.title2.weight(.medium))
                    .frame(width: 42, height: 46).foregroundStyle(.tint)
                VStack(alignment: .leading, spacing: 4) {
                    Text(title).font(.headline).foregroundStyle(.primary)
                    Text(detail).font(.subheadline).foregroundStyle(.secondary)
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right").font(.footnote.bold()).foregroundStyle(.tertiary)
            }.contentShape(Rectangle()).padding(16)
        }.buttonStyle(.plain)
    }

    private func reload() {
        do { captures = try LocalLibrary.entries() } catch { self.error = error.localizedDescription }
    }

    private func created(_ item: Capture) {
        batch = nil
        reload()
        path = [item]
    }

    private func receive() {
        guard batch == nil, !showSettings, path.isEmpty, let folder = inbox.claim(),
              let first = try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil).first else { return }
        let movie = UTType(filenameExtension: first.pathExtension)?.conforms(to: .movie) == true
        batch = Batch(folder: folder, video: movie)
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
    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button { premium = true } label: {
                        Label(store.isPremium ? "Lifetime Premium" : "Unlock Premium", systemImage: "sparkles")
                    }
                    if store.access.canCustomizeWatermark {
                        NavigationLink { WatermarkSettings() } label: { Label("Watermark", systemImage: "signature") }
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
                    Label("For recordings, scroll steadily and pause at both ends.", systemImage: "hand.draw")
                }
                Section("Privacy") {
                    Text("Images, video and text are processed on your iPhone. You decide which files to save to Photos or share.")
                }
            }
            .navigationTitle("Settings").navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
            .sheet(isPresented: $premium) { PremiumSheet() }
        }
    }
}
