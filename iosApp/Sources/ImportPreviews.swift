import AVKit
import SwiftUI

/// Keep the source order and the page under inspection independent. Moving a
/// page changes its position in the document without losing the user's place.
struct ScreenshotReel: View {
    let files: [URL]
    let manual: Bool
    let sortRevision: Int
    let sort: () -> Void
    let move: (Int, Int) -> Void
    let reorder: (IndexSet, Int) -> Void
    let remove: (Int) -> Void
    let inspect: (URL) -> Void

    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.verticalSizeClass) private var vertical
    @State private var focus: URL?
    @Binding var arranging: Bool

    private var current: Int { focus.flatMap { files.firstIndex(of: $0) } ?? 0 }

    var body: some View {
        let still = reduced
        VStack(spacing: 6) {
            HStack {
                Text(manual ? "Manual order" : "Suggested order").font(.headline)
                Spacer()
                if files.count > 1 {
                    Button { arranging = true } label: {
                        Image(systemName: "list.number").frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }.accessibilityLabel("Reorder screenshots")
                    Button(action: sort) {
                        Text("Auto-sort").font(.subheadline.weight(.medium))
                            .frame(minHeight: 44).contentShape(Rectangle())
                    }
                }
            }
            .padding(.horizontal, 22)

            GeometryReader { geometry in
                let width = min(geometry.size.width * 0.57, geometry.size.height * 0.62)
                ScrollView(.horizontal) {
                    LazyHStack(spacing: 15) {
                        ForEach(Array(files.enumerated()), id: \.element) { index, file in
                            Button { inspect(file) } label: {
                                Thumbnail(file: file)
                                    .frame(width: width, height: geometry.size.height - 22)
                                    .clipShape(RoundedRectangle(cornerRadius: 17))
                                    .contentShape(Rectangle())
                                    .overlay {
                                        RoundedRectangle(cornerRadius: 17)
                                            .strokeBorder(.primary.opacity(0.09))
                                    }
                                    .overlay(alignment: .bottomTrailing) {
                                        Image(systemName: "plus.magnifyingglass")
                                            .font(.subheadline.weight(.semibold))
                                            .frame(width: 34, height: 34)
                                            .background(.regularMaterial, in: Circle()).padding(10)
                                    }
                                    .shadow(color: Night.sky.opacity(0.14), radius: 7, y: 4)
                            }
                            .id(file)
                            .buttonStyle(MiraclePress())
                            .accessibilityLabel("Preview screenshot \(index + 1)")
                            .scrollTransition(.interactive, axis: .horizontal) { view, phase in
                                view.scaleEffect(still || phase.isIdentity ? 1 : 0.91)
                                    .opacity(phase.isIdentity ? 1 : 0.66)
                            }
                        }
                    }
                    .scrollTargetLayout()
                }
                .scrollIndicators(.hidden)
                .safeAreaPadding(.horizontal, max(0, (geometry.size.width - width) / 2))
                .scrollTargetBehavior(.viewAligned)
                .scrollPosition(id: $focus, anchor: .center)
            }
            .frame(height: vertical == .compact ? 210 : 334)
            if !files.isEmpty {
                HStack(spacing: 10) {
                    Button("Move earlier", systemImage: "arrow.left") { move(current, -1) }
                        .disabled(current == 0)
                    Text("\(current + 1) of \(files.count)")
                        .monospacedDigit().font(.subheadline.weight(.semibold))
                        .contentTransition(.numericText())
                        .padding(.horizontal, 6)
                    Button("Move later", systemImage: "arrow.right") { move(current, 1) }
                        .disabled(current + 1 == files.count)
                    Divider().frame(height: 22).padding(.horizontal, 4)
                    Button("Remove screenshot", systemImage: "trash", role: .destructive) {
                        guard !files.isEmpty else { return }
                        let index = current
                        focus = index + 1 < files.count ? files[index + 1] : files.dropLast().last
                        remove(index)
                    }.tint(.red)
                }
                .buttonStyle(.bordered).buttonBorderShape(.circle).labelStyle(.iconOnly)
                .controlSize(.large)
                .sensoryFeedback(.selection, trigger: focus)
                Text("Swipe to review. Use the arrows to move a page.")
                    .font(.footnote).foregroundStyle(.secondary)
                    .multilineTextAlignment(.center).padding(.horizontal, 24).padding(.top, 6)
            }
        }
        .sheet(isPresented: $arranging) {
            NavigationStack {
                List {
                    ForEach(Array(files.enumerated()), id: \.element) { index, file in
                        HStack(spacing: 16) {
                            Text("\(index + 1)").monospacedDigit()
                            Thumbnail(file: file).frame(width: 68, height: 92)
                                .clipShape(RoundedRectangle(cornerRadius: 9))
                        }.accessibilityLabel("Screenshot \(index + 1)")
                    }.onMove(perform: reorder)
                }
                .environment(\.editMode, .constant(.active))
                .navigationTitle("Reorder Screenshots")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("Done") { arranging = false } }
            }
        }
        .onChange(of: files, initial: true) { _, new in
            if !new.contains(where: { $0 == focus }) { focus = new.first }
        }
        .onChange(of: sortRevision) { _, _ in
            withAnimation(reduced ? nil : .snappy) { focus = files.first }
        }
    }
}

struct RecordingPreview: View {
    let player: AVPlayer
    let poster: UIImage?
    let seconds: Double?
    @Environment(\.verticalSizeClass) private var vertical

    var body: some View {
        VStack(spacing: 12) {
            GeometryReader { proxy in
                let ratio = poster.map { $0.size.width / max(1, $0.size.height) } ?? 0.48
                let width = min(proxy.size.width - 30, (proxy.size.height - 32) * ratio)
                ZStack {
                    if let poster {
                        Image(uiImage: poster).resizable().scaledToFill()
                            .frame(width: proxy.size.width, height: proxy.size.height)
                            .clipped().blur(radius: 25).opacity(0.45)
                    }
                    VideoPlayer(player: player)
                        .frame(width: width, height: width / ratio)
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                        .shadow(color: .black.opacity(0.3), radius: 10, y: 6)
                }
                .frame(width: proxy.size.width, height: proxy.size.height)
                .background(Night.sky)
                .clipShape(RoundedRectangle(cornerRadius: 22))
            }
            .frame(height: vertical == .compact ? 220 : 362)
            if let seconds {
                Label(Duration.seconds(seconds).formatted(.time(pattern: .minuteSecond)), systemImage: "film")
                    .monospacedDigit().font(.subheadline).foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal, 18)
    }
}
