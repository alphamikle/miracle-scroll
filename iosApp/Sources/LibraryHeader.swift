import SwiftUI

struct LibraryHeader: View {
    let animate: Bool
    let choose: (Bool) -> Void
    let capture: () -> Void
    @Environment(\.dynamicTypeSize) private var type
    @Environment(\.verticalSizeClass) private var vertical
    @Environment(\.accessibilityReduceMotion) private var reduced
    @ScaledMetric(relativeTo: .largeTitle) private var titleSize: CGFloat = 43
    @State private var appeared = false
    private var compact: Bool { vertical == .compact }

    var body: some View {
        VStack(spacing: 0) {
            HStack(alignment: .firstTextBaseline, spacing: 7) {
                Text("Miracle Scroll")
                    .font(.system(size: min(titleSize, 56), weight: .bold, design: .rounded))
                    .tracking(-1.1)
                    .foregroundStyle(.white)
                    .shadow(color: .black.opacity(0.3), radius: 8, y: 3)
                    .minimumScaleFactor(0.72)
                    .lineLimit(2)
                    .accessibilityAddTraits(.isHeader)
                Glint()
                    .fill(Night.mint)
                    .frame(width: 23, height: 26)
                    .shadow(color: Night.mint.opacity(0.65), radius: 7)
                    .rotationEffect(.degrees(appeared || reduced ? 0 : -60))
                    .scaleEffect(appeared || reduced ? 1 : 0.15)
                    .animation(.spring(duration: 0.62, bounce: 0.32).delay(0.15), value: appeared)
                    .alignmentGuide(.firstTextBaseline) { $0.height + 10 }
                    .accessibilityHidden(true)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 22)
            .padding(.bottom, compact ? 28 : 102)
            .padding(.top, compact ? 0 : 8)
            .zIndex(1)

            let layout = type.isAccessibilitySize ? AnyLayout(VStackLayout(spacing: 12)) : AnyLayout(HStackLayout(spacing: 14))
            layout {
                source(video: false)
                source(video: true)
            }
            .padding(.horizontal, 18)
            .padding(.bottom, 20)
            .environment(\.colorScheme, .dark)
            .background {
                GeometryReader { box in
                    let height = box.size.height + 310
                    ZStack {
                        Night.sky
                        Image("Alpine")
                            .resizable().scaledToFill()
                            .frame(width: box.size.width, height: height, alignment: .trailing)
                            .clipped()
                        LinearGradient(stops: [
                            .init(color: Night.sky.opacity(0.86), location: 0),
                            .init(color: Night.sky.opacity(0.35), location: 0.38),
                            .init(color: Night.sky.opacity(0.05), location: 0.58),
                            .init(color: Night.sky.opacity(0.55), location: 1)
                        ], startPoint: .top, endPoint: .bottom)
                        Starfield(animate: animate).padding(.bottom, height * 0.52)
                    }
                    .frame(width: box.size.width, height: height)
                    .clipShape(UnevenRoundedRectangle(bottomLeadingRadius: 32, bottomTrailingRadius: 32))
                    .offset(y: -310)
                }.allowsHitTesting(false)
            }
            Button(action: capture) {
                HStack(spacing: 10) {
                    Label("Capture Scroll", systemImage: "record.circle")
                        .font(.headline)
                    Spacer()
                    Image(systemName: "chevron.right")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .accessibilityHidden(true)
                }
                .foregroundStyle(.primary)
                .padding(16)
                .frame(minHeight: 48)
                .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 22))
            }
            .buttonStyle(MiraclePress())
            .padding(.horizontal, 18)
            .padding(.top, 12)
        }
        .onAppear { appeared = true }
    }

    private func source(video: Bool) -> some View {
        Button { choose(video) } label: {
            VStack(alignment: .leading, spacing: 11) {
                HStack(alignment: .top) {
                    SourceGlyph(video: video, spread: appeared || reduced)
                        .padding(.leading, 6)
                    Spacer(minLength: 2)
                    Image(systemName: "arrow.up.right")
                        .font(.subheadline.bold()).foregroundStyle(.white.opacity(0.8))
                }
                VStack(alignment: .leading, spacing: 3) {
                    Text(video ? "Recording" : "Screenshots")
                        .font(.headline).minimumScaleFactor(0.78)
                    Text(video ? "Import video" : "Join images")
                        .font(.subheadline).foregroundStyle(.white.opacity(0.85))
                }
                .fixedSize(horizontal: false, vertical: true)
            }
            .padding(16)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .foregroundStyle(.white)
            .scrollGlass(in: RoundedRectangle(cornerRadius: 26, style: .continuous), interactive: true)
            .contentShape(RoundedRectangle(cornerRadius: 26))
        }
        .buttonStyle(MiraclePress())
        .accessibilityLabel(video ? "Use a Recording" : "Join Screenshots")
    }
}

private struct SourceGlyph: View {
    let video: Bool
    let spread: Bool
    @Environment(\.accessibilityReduceMotion) private var reduced

    var body: some View {
        ZStack {
            ForEach(0..<3, id: \.self) { i in
                let depth = CGFloat(2 - i)
                let gradient = video
                    ? LinearGradient(colors: [Color(red: 0.59, green: 0.48, blue: 1), .indigo], startPoint: .topLeading, endPoint: .bottomTrailing)
                    : LinearGradient(colors: [Color(red: 0.02, green: 0.78, blue: 0.78), Color(red: 0.0, green: 0.44, blue: 0.56)], startPoint: .topLeading, endPoint: .bottomTrailing)
                RoundedRectangle(cornerRadius: 8)
                    .fill(gradient)
                    .overlay {
                        if i == 2 {
                            if video {
                                Image(systemName: "play.fill").font(.subheadline).foregroundStyle(.white)
                            } else {
                                VStack(spacing: 3) {
                                    ForEach(0..<3, id: \.self) { _ in Capsule().fill(.white).frame(width: 17, height: 2.5) }
                                }
                            }
                        }
                    }
                    .overlay { RoundedRectangle(cornerRadius: 8).strokeBorder(.white.opacity(0.65), lineWidth: 1) }
                    .frame(width: 32, height: 42)
                    .opacity(1 - depth * 0.28)
                    .rotationEffect(.degrees(spread ? 9 - 13 * depth : 0), anchor: .bottom)
                    .offset(x: spread ? 4 - depth * 4 : 0, y: spread ? depth * -1.2 : 0)
            }
        }.frame(width: 48, height: 52)
        .animation(reduced ? nil : .spring(duration: 0.55, bounce: 0.22).delay(video ? 0.13 : 0.04), value: spread)
        .accessibilityHidden(true)
    }
}

struct EmptyLibrary: View {
    var body: some View {
        VStack(spacing: 10) {
            ZStack {
                Image(systemName: "photo.stack").font(.system(size: 40, weight: .light))
                    .foregroundStyle(.secondary)
                Glint().fill(.tint).frame(width: 16, height: 19).offset(x: 32, y: -17)
                Glint().fill(.tint).frame(width: 8, height: 9).offset(x: -32, y: 12)
            }
            .frame(height: 68).accessibilityHidden(true)
            Text("No screenshots yet").font(.headline)
            Text("Join overlapping screenshots or import a screen recording to get started.")
                .font(.subheadline).foregroundStyle(.secondary)
                .frame(maxWidth: 284)
        }.multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(.vertical, 22)
    }
}
