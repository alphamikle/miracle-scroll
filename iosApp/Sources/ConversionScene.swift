import SwiftUI
import AVFoundation

/// Snapshots contain no source URLs. A cancelled job can never advance its successor.
struct Conversion {
    let id = UUID()
    let video: Bool
    let count: Int
    private(set) var progress = 0.0
    var saving = false
    var result: Result?

    struct Result {
        let item: Capture
        let preview: CGImage?
        let width: Int
        let height: Int
        let published = Date()
    }

    var fraction: Double { result != nil ? 1 : saving ? 0.96 : progress * 0.91 }
    var title: String {
        if result != nil { return "Saved to Library" }
        if saving { return "Finishing touches" }
        if progress >= (video ? 0.62 : 0.60) { return "Joining the pieces" }
        if progress >= (video ? 0.58 : 0.45) { return "Matching edges" }
        return video ? "Following the scroll" : "Finding overlaps"
    }

    mutating func advance(_ value: Double, for attempt: UUID) {
        guard attempt == id, !saving, result == nil, value.isFinite else { return }
        progress = max(progress, min(value, 1))
    }
}

enum SourcePreviews {
    static func load(_ files: [URL], video: Bool) async -> [UIImage] {
        guard let first = files.first else { return [] }
        var panels: [UIImage] = []
        if video {
            let asset = AVURLAsset(url: first)
            guard let seconds = try? await asset.load(.duration).seconds,
                  seconds.isFinite, seconds > 0 else { return [] }
            let reader = AVAssetImageGenerator(asset: asset)
            reader.appliesPreferredTrackTransform = true
            reader.maximumSize = CGSize(width: 400, height: 720)
            reader.requestedTimeToleranceBefore = CMTime(seconds: 0.15, preferredTimescale: 600)
            reader.requestedTimeToleranceAfter = reader.requestedTimeToleranceBefore
            for position in [0.06, 0.50, 0.93] {
                if Task.isCancelled { return [] }
                let time = CMTime(seconds: position * seconds, preferredTimescale: 600)
                if let frame = try? await reader.image(at: time) {
                    panels.append(UIImage(cgImage: frame.image))
                }
            }
        } else {
            let indices = files.count <= 3 ? Array(files.indices) : [0, files.count / 2, files.count - 1]
            for index in indices {
                if Task.isCancelled { return [] }
                if let image = await LocalLibrary.thumbnail(files[index], size: 720) { panels.append(image) }
            }
        }
        return panels
    }
}

struct ConversionScene: View {
    let conversion: Conversion
    let panels: [UIImage]
    let cancel: () -> Void
    let open: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @Environment(\.scenePhase) private var phase
    @Environment(\.verticalSizeClass) private var vertical
    @State private var start = Date()
    @State private var didJoin = false
    @State private var settled = false

    private var finished: Bool { conversion.result != nil }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Image(systemName: conversion.video ? "film" : "photo.stack")
                    .foregroundStyle(Night.mint)
                Text(conversion.video ? "Screen Recording" : "\(conversion.count) Screenshots")
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Button(finished ? "Open" : "Cancel", action: finished ? open : cancel)
                    .scrollAction().buttonBorderShape(.capsule).environment(\.colorScheme, .dark)
                    .tint(.white).frame(minHeight: 44)
            }.padding(.horizontal, 22).padding(.top, 14)
            if vertical == .compact {
                HStack(spacing: 0) { stage; caption }.padding(.bottom, 18)
            } else {
                stage
                caption.padding(.bottom, 40)
            }
        }
        .foregroundStyle(.white)
        .background {
            ZStack {
                Night.sky
                Image("Alpine").resizable().scaledToFill()
                    .frame(maxHeight: .infinity, alignment: .bottomTrailing)
                    .opacity(0.46)
                LinearGradient(colors: [Night.sky.opacity(0.65), .clear, Night.sky.opacity(0.96)],
                               startPoint: .top, endPoint: .bottom)
                Starfield(animate: !finished)
            }.ignoresSafeArea()
        }
        .environment(\.colorScheme, .dark)
        .contentShape(Rectangle())
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
        .accessibilityAction(.escape) { if finished { open() } else { cancel() } }
        .onTapGesture { if finished { open() } }
        .sensoryFeedback(.success, trigger: didJoin) { _, new in new }
        .task(id: conversion.result?.item.id) {
            guard let result = conversion.result else { return }
            let reveal = max(result.published, start.addingTimeInterval(0.38))
            do {
                if !reduced {
                    try await Task.sleep(for: .seconds(max(0, reveal.timeIntervalSinceNow + 0.58)))
                }
                try Task.checkCancellation()
                didJoin = true
                try await Task.sleep(for: .milliseconds(reduced ? 720 : 900))
                try Task.checkCancellation()
                settled = true
                if !voiceOver && phase == .active { open() }
            } catch { /* The result was opened manually. */ }
        }
    }

    private var stage: some View {
        GeometryReader { proxy in
            let size = proxy.size
            let still = reduced || phase != .active
            TimelineView(.animation(minimumInterval: 1/30, paused: still || settled)) { tick in
                let elapsed = max(0, tick.date.timeIntervalSince(start))
                let age = conversion.result.map {
                    max(0, tick.date.timeIntervalSince(max($0.published, start.addingTimeInterval(0.38))))
                }
                let join = reduced || settled ? 1.0 : min(1, (age ?? 0) / 0.58)
                let ease = join * join * (3 - 2 * join)
                let wave = still ? 0.0 : sin(elapsed * 2.4)
                ZStack {
                    RadialGradient(colors: [Night.mint.opacity(0.25), .blue.opacity(0.16), .clear],
                                   center: .center, startRadius: 0, endRadius: size.width * 0.55)
                    if conversion.result?.preview == nil || join < 1 {
                        sources(size, wave: wave, join: ease, elapsed: elapsed)
                            .opacity(conversion.result?.preview == nil ? 1 : max(0, 1 - ease * 2.4))
                    }
                    if let result = conversion.result, let image = result.preview {
                        joined(image, size: size, ease: ease, age: age ?? 0)
                            .opacity(reduced ? 1 : min(1, ease * 3))
                    }
                    if !settled && !still {
                        JoinLights(elapsed: elapsed, age: age, progress: conversion.fraction)
                    }
                }
                .frame(width: size.width, height: size.height)
            }
        }
        .clipped()
        .accessibilityHidden(true)
    }

    private func sources(_ size: CGSize, wave: Double, join: Double, elapsed: Double) -> some View {
        let w = min(size.width * 0.48, size.height * 0.48)
        let h = min(w * 1.40, size.height * 0.56)
        let fan = reduced ? 0 : (1 - min(1, elapsed * 1.5) * conversion.fraction * 0.55) * (1 - join)
        let entrance = reduced ? 1 : 1 - pow(max(0, 1 - elapsed / 0.42), 3)
        let count = max(2, min(conversion.video ? 3 : conversion.count, 3))
        return ZStack {
            ForEach(0..<count, id: \.self) { i in
                let index = Double(i) - Double(count - 1) * 0.5
                let tilt = reduced ? 0 : index * (10 + 1.2 * wave) * fan
                Group {
                    if !panels.isEmpty {
                        Image(uiImage: panels[min(i, panels.count - 1)]).resizable().scaledToFill()
                    } else {
                        RoundedRectangle(cornerRadius: 14)
                            .fill(.linearGradient(colors: [.indigo, Night.sky], startPoint: .top, endPoint: .bottom))
                            .overlay {
                                Image(systemName: conversion.video ? "film" : "photo.stack")
                                    .font(.largeTitle).foregroundStyle(Night.mint)
                            }
                    }
                }
                .frame(width: w, height: h, alignment: .top)
                .overlay {
                    if !reduced && i == (count - 1) / 2 && !finished {
                        let position = (1 - cos(elapsed * 2.5)) / 2
                        LightSeam(width: w, phase: position, direction: 1)
                            .offset(y: (position - 0.5) * h * 0.96)
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 14))
                .overlay { RoundedRectangle(cornerRadius: 14).strokeBorder(.white.opacity(0.8), lineWidth: 1.5) }
                .shadow(color: Night.sky.opacity(0.5), radius: 12, y: 6)
                .rotationEffect(.degrees(tilt))
                .offset(x: index * w * 0.35 * fan,
                        y: index * h * (0.32 + join * 0.17) * entrance + wave * 4)
                .scaleEffect(0.84 + 0.16 * entrance)
                .zIndex(-abs(index))
            }
        }
    }

    private func joined(_ image: CGImage, size: CGSize, ease: Double, age: Double) -> some View {
        let fit = min(size.width * 0.7 / CGFloat(image.width), size.height * 0.83 / CGFloat(image.height))
        let w = CGFloat(image.width) * fit
        let h = CGFloat(image.height) * fit
        return ZStack {
            ForEach(0..<3, id: \.self) { i in
                let index = CGFloat(i - 1)
                Image(decorative: image, scale: 1)
                    .resizable()
                    .frame(width: w, height: h)
                    .clipShape(RoundedRectangle(cornerRadius: min(10, w * 0.08)))
                    .mask { Rectangle().frame(height: h / 3 + 1).offset(y: index * h / 3) }
                    .offset(x: index * (1 - ease) * w * 0.45, y: index * (1 - ease) * h * 0.12)
            }
        }
        .shadow(color: Night.mint.opacity(0.38), radius: 14)
        .overlay {
            if !reduced && age > 0.34 && age < 0.95 {
                let light = (age - 0.34) / 0.61
                ForEach([-1.0, 1.0], id: \.self) { direction in
                    LightSeam(width: w, phase: light, direction: direction)
                        .opacity(sin(.pi * light))
                        .offset(y: direction * h / 6)
                }
            }
        }
        .scaleEffect(0.94 + 0.06 * ease)
    }

    private var caption: some View {
        VStack(spacing: 12) {
            if let result = conversion.result {
                Label("Saved to Library", systemImage: "checkmark.circle.fill")
                    .font(.title2.bold()).foregroundStyle(Night.mint)
                Text(verbatim: "\(result.width) × \(result.height) px")
                    .font(.headline.monospacedDigit())
            } else {
                Text(conversion.title)
                    .font(.title2.bold())
                    .id(conversion.title)
                    .transition(.opacity)
                HStack(spacing: 14) {
                    ProgressView(value: conversion.fraction).tint(Night.mint)
                        .animation(.easeOut(duration: 0.19), value: conversion.fraction)
                    Text(conversion.fraction, format: .percent.precision(.fractionLength(0)))
                        .font(.headline.monospacedDigit())
                        .contentTransition(.numericText())
                        .accessibilityHidden(true)
                }.frame(maxWidth: 295)
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityValue(finished ? "" : conversion.fraction.formatted(.percent.precision(.fractionLength(0))))
        .multilineTextAlignment(.center)
        .padding(.horizontal, 20)
        .frame(maxWidth: .infinity, minHeight: 83)
        .animation(.easeInOut(duration: 0.22), value: conversion.title)
    }
}

/// Two trails travel around the stack. Their tips meet at the final join.
private struct JoinLights: View {
    let elapsed: Double
    let age: Double?
    let progress: Double
    var body: some View {
        Canvas { context, size in
            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            let radius = min(size.width * 0.43, size.height * 0.425)
            let time = elapsed
            let settle = min(1, (age ?? 0) / 0.57)
            let intensity = sin(settle * .pi)
            let turn = time * 2.65 + progress * 1.4
            func shine(_ point: CGPoint, _ r: Double, _ color: Color, _ amount: Double) {
                let outer = CGRect(x: point.x - r * 3, y: point.y - r * 3, width: r * 6, height: r * 6)
                let star = CGRect(x: point.x - r, y: point.y - r, width: 2 * r, height: 2 * r)
                context.fill(Path(ellipseIn: outer), with: .radialGradient(
                    Gradient(colors: [color.opacity(0.65 * amount), color.opacity(0)]),
                    center: point, startRadius: 0, endRadius: r * 3))
                context.fill(Glint().path(in: star), with: .color(.white.opacity(amount)))
            }

            if settle < 1 {
                for index in 0..<2 {
                    let angle = turn + Double(index) * .pi
                    let color = index == 0 ? Night.mint : Night.lilac
                    let direction = index == 0 ? 1.0 : -1.0
                    func point(_ angle: Double) -> CGPoint {
                        let x = cos(angle) * radius
                        let y = (0.30 * sin(angle) - 0.21 * cos(angle)) * radius
                        let drift = 0.37 * sin(time * 1.65) * direction
                        return CGPoint(x: center.x + x * (1 - settle) + direction * settle * radius * 0.37,
                                       y: center.y + y * (1 - settle) + drift * radius * (1 - settle))
                    }
                    // Keep the distant half of each orbit behind the paper.
                    var previous = point(angle - 2.35)
                    for j in 1...56 {
                        let t = Double(j) / 56
                        let a = angle - 2.35 * (1 - t)
                        let next = point(a)
                        let alpha = (0.1 + 0.9 * max(0, sin(a))) * t
                        var path = Path()
                        path.move(to: previous)
                        path.addLine(to: next)
                        context.stroke(path, with: .color(color.opacity(alpha * 0.24)), style: StrokeStyle(lineWidth: 6 * t, lineCap: .round))
                        context.stroke(path, with: .color(color.opacity(alpha)), style: StrokeStyle(lineWidth: 1.8 * t, lineCap: .round))
                        if j.isMultiple(of: 6) {
                            let dust = CGPoint(x: next.x + sin(3 * a) * 10, y: next.y + cos(7 * a) * 12)
                            shine(dust, 2.3 * t, color, alpha)
                        }
                        previous = next
                    }
                    shine(point(angle), 8 + intensity * 4, color, 1)
                }
            }

            if let age {
                let burst = min(1, max(0, (age - 0.36) / 0.95))
                if burst > 0 && burst < 1 {
                    let travel = 1 - pow(1 - burst, 3)
                    for i in 0..<46 {
                        let angle = Double(i) * 2.39996
                        let range = 0.55 + 0.55 * (Double(i) * 0.32472).truncatingRemainder(dividingBy: 1)
                        let x = center.x + cos(angle) * radius * (0.26 + range * travel)
                        let y = center.y + sin(angle) * radius * (0.44 + range * travel)
                        let color = [Night.mint, Night.ice, Night.lilac][i % 3]
                        let pulse = sin(.pi * pow(burst, 0.72))
                        shine(CGPoint(x: x, y: y), (i % 4 == 0 ? 8 : 3) * pulse, color, pulse)
                    }
                }
            }
        }
        .allowsHitTesting(false)
    }
}

private struct LightSeam: View {
    let width: CGFloat
    let phase: Double
    let direction: Double
    var body: some View {
        ZStack {
            Rectangle()
                .fill(LinearGradient(colors: [.clear, Night.mint, .white, Night.mint, .clear],
                                     startPoint: .leading, endPoint: .trailing))
                .frame(width: width * 1.45, height: 2)
                .shadow(color: .cyan, radius: 4)
                .shadow(color: .mint, radius: 8)
            Glint().fill(.white).frame(width: 22, height: 29)
                .shadow(color: .cyan, radius: 3)
                .shadow(color: Night.mint, radius: 7)
                .offset(x: (phase - 0.5) * width * direction)
        }
    }
}
