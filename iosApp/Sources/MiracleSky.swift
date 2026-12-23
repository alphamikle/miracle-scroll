import SwiftUI

/// The four-point glint from the ribbon mark.
struct Glint: Shape {
    func path(in rect: CGRect) -> Path {
        let w = rect.width, h = rect.height
        var path = Path()
        path.move(to: CGPoint(x: 0.5, y: 0))
        path.addQuadCurve(to: CGPoint(x: 1, y: 0.5), control: CGPoint(x: 0.55, y: 0.45))
        path.addQuadCurve(to: CGPoint(x: 0.5, y: 1), control: CGPoint(x: 0.55, y: 0.55))
        path.addQuadCurve(to: CGPoint(x: 0, y: 0.5), control: CGPoint(x: 0.45, y: 0.55))
        path.addQuadCurve(to: CGPoint(x: 0.5, y: 0), control: CGPoint(x: 0.45, y: 0.45))
        return path.applying(.init(a: w, b: 0, c: 0, d: h, tx: rect.minX, ty: rect.minY))
    }
}

enum Night {
    static let sky = Color(red: 0.015, green: 0.035, blue: 0.13)
    static let mint = Color(red: 0.48, green: 1, blue: 0.94)
    static let ice = Color(red: 0.65, green: 0.83, blue: 1)
    static let lilac = Color(red: 0.78, green: 0.68, blue: 1)
}

/// Stable coordinates keep each star in place when the view updates.
struct Starfield: View {
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.scenePhase) private var phase
    var animate = true
    var body: some View {
        let still = reduced || phase != .active || !animate
        TimelineView(.animation(minimumInterval: 1/24, paused: still)) { tick in
            Canvas { context, size in
                let time = still ? 0 : tick.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 120)
                for i in 1...62 {
                    let x = size.width * (Double(i) * 0.618034).truncatingRemainder(dividingBy: 1)
                    let y = size.height * (Double(i * i) * 0.414214).truncatingRemainder(dividingBy: 1)
                    let pulse = (1 + sin(time * .pi / 3 + Double(i * 4))) / 2
                    let major = i.isMultiple(of: 9)
                    let r = major ? 2.2 + 3 * pulse : 0.45 + 0.55 * pulse
                    let box = CGRect(x: x - r, y: y - r, width: r * 2, height: r * 2)
                    let path = major ? Glint().path(in: box) : Path(ellipseIn: box)
                    context.fill(path, with: .color(.white.opacity(0.2 + pulse * 0.68)))
                }
            }
        }.allowsHitTesting(false).accessibilityHidden(true)
    }
}

struct MiraclePress: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduced
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduced ? 0.965 : 1)
            .opacity(configuration.isPressed ? 0.8 : 1)
            .animation(.snappy(duration: 0.18), value: configuration.isPressed)
    }
}
