import ScrollCore
import SwiftUI

struct VideoStudio: View {
    private let image: CGImage
    private let onSave: (URL) -> Void
    private let onCancel: () -> Void

    @State private var options = MovieOptions()
    @State private var exportTask: Task<Void, Never>?
    @State private var progress = 0.0
    @State private var movie: ShareMovie?
    @State private var errorMessage: String?

    init(image: CGImage, onSave: @escaping (URL) -> Void, onCancel: @escaping () -> Void) {
        self.image = image
        self.onSave = onSave
        self.onCancel = onCancel
    }

    var body: some View {
        let bounds = UIScreen.main.nativeBounds
        let phone = FrameSize(width: Int32(bounds.width), height: Int32(bounds.height))
        let plan = options.plan(for: image, phone: phone)
        NavigationStack {
            Form {
                Section {
                    MoviePreview(image: image, plan: plan, exporting: exportTask != nil)
                        .id(options)
                        .listRowBackground(Color.clear)
                        .listRowInsets(EdgeInsets())
                }
                Section {
                    Picker("Aspect ratio", selection: $options.ratio) {
                        ForEach(MovieOptions.Ratio.allCases, id: \.self) { ratio in
                            Text(ratio.rawValue).tag(ratio)
                        }
                    }
                    Picker("Resolution", selection: $options.width) {
                        ForEach([Int32(540), 720, 1080], id: \.self) { width in
                            let size = options.ratio.dimensions(phone: phone).atWidth(pixels: width)
                            Text(verbatim: "\(size.width) × \(size.height)").tag(width)
                        }
                    }
                    if plan.distance > 0 {
                        VStack(alignment: .leading) {
                            LabeledContent("Speed", value: "\(options.secondsPerScreen) s per screen")
                            Slider(value: Binding(
                                get: { 11 - Double(options.secondsPerScreen) },
                                set: { options.secondsPerScreen = 11 - Int32($0) }
                            ), in: 1...10, step: 1) {
                                Text("Scroll speed")
                            } minimumValueLabel: {
                                Image(systemName: "tortoise.fill")
                            } maximumValueLabel: {
                                Image(systemName: "hare.fill")
                            }
                            .accessibilityValue("\(options.secondsPerScreen) seconds per screen")
                        }
                    }
                } footer: {
                    if plan.distance == 0 {
                        Text("The image fits in one frame. The video will hold it for 3 seconds.")
                    }
                }
            }
            .disabled(exportTask != nil)
            .navigationTitle("Scrolling Video")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        exportTask?.cancel()
                        onCancel()
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                actions(plan)
                    .padding(.horizontal, 18).padding(.vertical, 8)
            }
            .sheet(item: $movie) { item in
                MovieShareSheet(movie: item)
            }
            .alert("Couldn’t Create Video", isPresented: Binding(
                get: { errorMessage != nil }, set: { if !$0 { errorMessage = nil } }
            )) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(errorMessage ?? "")
            }
            .onDisappear { exportTask?.cancel() }
        }
    }

    @ViewBuilder
    private func actions(_ plan: ScrollPlan) -> some View {
        if exportTask != nil {
            HStack {
                ProgressView(value: progress) {
                    Text("Creating video…")
                } currentValueLabel: {
                    Text(progress, format: .percent.precision(.fractionLength(0)))
                }
                Button("Stop", role: .cancel) { exportTask?.cancel() }
            }.padding().scrollGlass(in: RoundedRectangle(cornerRadius: 24))
        } else {
            HStack {
                Button {
                    export(plan, sharing: false)
                } label: {
                    Label("Save Video", systemImage: "square.and.arrow.down")
                        .frame(maxWidth: .infinity)
                }
                .scrollAction(prominent: true)

                Button {
                    export(plan, sharing: true)
                } label: {
                    Label("Share Video", systemImage: "square.and.arrow.up")
                        .labelStyle(.iconOnly)
                }
                .scrollAction()
            }
            .controlSize(.large)
        }
    }

    private func export(_ plan: ScrollPlan, sharing: Bool) {
        guard exportTask == nil else { return }
        progress = 0
        exportTask = Task {
            defer { exportTask = nil }
            do {
                let url = try await ScrollMovie.export(image: image, plan: plan) { value in
                    await MainActor.run { progress = value }
                }
                guard !Task.isCancelled else {
                    try? FileManager.default.removeItem(at: url)
                    return
                }
                if sharing {
                    movie = ShareMovie(url: url)
                } else {
                    onSave(url)
                }
            } catch {
                if !Task.isCancelled { errorMessage = error.localizedDescription }
            }
        }
    }
}

private struct MoviePreview: View {
    let image: CGImage
    let plan: ScrollPlan
    let exporting: Bool
    @State private var index: Int32 = 0
    @State private var playing = false
    @Environment(\.scenePhase) private var phase
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let width = CGFloat(plan.frame.width)
        let height = CGFloat(plan.frame.height)
        VStack(spacing: 12) {
            Canvas { context, size in
                context.scaleBy(x: size.width / width, y: size.height / height)
                if let frame = ScrollMovie.Frame(image: image, plan: plan, index: index) {
                    context.draw(Image(decorative: frame.strip, scale: 1), in: frame.rect)
                }
            }
            .aspectRatio(width / height, contentMode: .fit)
            .background(.black)
            .clipped()
            .frame(maxWidth: 340 * width / height, maxHeight: 340)
            .accessibilityLabel("Video preview")

            let controls = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout()) : AnyLayout(HStackLayout())
            controls {
                Button {
                    if index == plan.frameCount - 1 { index = 0 }
                    playing.toggle()
                } label: {
                    Label(playing ? "Pause" : "Play", systemImage: playing ? "pause.fill" : "play.fill")
                        .labelStyle(.iconOnly)
                        .frame(width: 44, height: 44)
                }
                .buttonStyle(.borderless)
                Slider(value: Binding(
                    get: { Double(index) },
                    set: { playing = false; index = Int32($0.rounded()) }
                ), in: 0...Double(plan.frameCount - 1)) {
                    Text("Video position")
                }
                .accessibilityValue(elapsed)
                Text("\(elapsed) / \(clock(plan.durationMs))")
                    .font(.caption.monospacedDigit())
                    .fixedSize()
            }
        }
        .onChange(of: exporting) { if exporting { playing = false } }
        .onChange(of: phase) { if phase != .active { playing = false } }
        .task(id: playing) {
            guard playing else { return }
            let first = index
            let start = ProcessInfo.processInfo.systemUptime
            let fps = Double(ScrollPlan.companion.FPS)
            while !Task.isCancelled && index < plan.frameCount - 1 {
                do { try await Task.sleep(for: .milliseconds(16)) } catch { return }
                guard playing, !Task.isCancelled else { return }
                let seconds = ProcessInfo.processInfo.systemUptime - start
                index = Int32(min(Double(plan.frameCount - 1), Double(first) + floor(seconds * fps)))
            }
            playing = false
        }
    }

    private var elapsed: String {
        clock(index == plan.frameCount - 1 ? plan.durationMs : plan.timestampNs(index: index) / 1_000_000)
    }

    private func clock(_ milliseconds: Int64) -> String {
        String(format: "%lld:%02lld", milliseconds / 60_000, milliseconds / 1_000 % 60)
    }
}

// The activity controller may still be reading after presentation starts dismissing.
private final class ShareMovie: Identifiable {
    let url: URL
    init(url: URL) { self.url = url }
    func removeFile() { try? FileManager.default.removeItem(at: url) }
    deinit { removeFile() }
}

private struct MovieShareSheet: UIViewControllerRepresentable {
    let movie: ShareMovie

    func makeUIViewController(context: Context) -> UIActivityViewController {
        let controller = UIActivityViewController(activityItems: [movie.url], applicationActivities: nil)
        controller.completionWithItemsHandler = { [movie] _, _, _, _ in
            movie.removeFile()
        }
        return controller
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
