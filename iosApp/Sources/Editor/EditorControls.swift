import SwiftUI
import ScrollCore

struct EditorControls: View {
    @Bindable var session: EditorSession
    let access: AccessPolicy
    let onPremium: () -> Void
    @Environment(\.dynamicTypeSize) private var typeSize

    private var frame: EditorFrame { session.frame }

    var body: some View {
        VStack(spacing: 4) {
            if session.overview {
                Text("Tap to jump to a row.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(minHeight: 44)
            } else if frame.tool == .text {
                Text("Tap text to select an area.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(minHeight: 44)
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack {
                        edges
                        Spacer(minLength: 4)
                        fineAdjustment
                    }
                    VStack {
                        edges
                        fineAdjustment
                    }
                }
            }
            Divider()
            HStack(spacing: 0) {
                Button {
                    session.select(.crop)
                } label: {
                    tool("Crop", icon: "crop", active: frame.tool == .crop)
                }
                cutouts
                Button {
                    if access.canEditText { session.select(.text) } else { onPremium() }
                } label: {
                    tool("Text", icon: "text.cursor", active: frame.tool == .text, locked: !access.canEditText)
                }
                Button {
                    session.navigate(session.overview ? .width : .overview)
                } label: {
                    tool(session.overview ? "Fit width" : "Overview",
                         icon: session.overview ? "arrow.left.and.right" : "arrow.down.right.and.arrow.up.left",
                         active: session.overview)
                }
            }
        }
        .buttonStyle(.plain)
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .scrollGlass(in: RoundedRectangle(cornerRadius: 30, style: .continuous))
        .padding(.horizontal, 8).padding(.vertical, 6)
    }

    private var edges: some View {
        HStack(spacing: 0) {
            ForEach([EditorGrip.top, .bottom], id: \.self) { grip in
                let name = grip == .top ? "Top" : "Bottom"
                Button {
                    session.reveal(grip)
                } label: {
                    Text(name)
                        .font(.subheadline.weight(.medium))
                        .fixedSize()
                        .padding(.horizontal, 10)
                        .frame(minHeight: 34)
                        .background(session.edge == grip ? Color.accentColor.opacity(0.18) : Color.clear, in: Capsule())
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityLabel("Jump to \(name.lowercased()) edge")
                .accessibilityAddTraits(session.edge == grip ? .isSelected : [])
            }
        }
    }

    private var fineAdjustment: some View {
        HStack(spacing: 0) {
            nudge(-1)
            Text(verbatim: "\(frame.row(session.edge))")
                .font(.subheadline.monospacedDigit())
                .fixedSize()
                .accessibilityLabel("Row \(frame.row(session.edge))")
            nudge(1)
            Menu {
                Toggle("Snap to edges", systemImage: "scope", isOn: $session.snapping)
                Button("Fit width", systemImage: "arrow.left.and.right") { session.navigate(.width) }
                if let cut = frame.selected {
                    Button("Remove cutout \(cut.id + 1)", systemImage: "trash", role: .destructive) {
                        session.removeCut()
                    }
                }
                Button("Reset crop and cutouts", systemImage: "arrow.counterclockwise", role: .destructive) {
                    session.resetCrop()
                }
                .disabled(frame.top == 0 && frame.bottom == frame.image.height && frame.cuts.isEmpty)
            } label: {
                Image(systemName: "ellipsis.circle").frame(width: 44, height: 44)
            }
            .accessibilityLabel("Crop options")
        }
    }

    private func nudge(_ amount: Int32) -> some View {
        Button {
            session.nudge(amount)
        } label: {
            Image(systemName: amount < 0 ? "chevron.up" : "chevron.down")
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonRepeatBehavior(.enabled)
        .disabled(!frame.limits(session.edge).contains(frame.row(session.edge) + amount))
        .accessibilityLabel(amount < 0 ? "Move edge up one pixel" : "Move edge down one pixel")
    }

    @ViewBuilder private var cutouts: some View {
        if !access.canCut || frame.cuts.isEmpty {
            Button {
                if access.canCut { session.addCut() } else { onPremium() }
            } label: {
                tool("Cutout", icon: "scissors", locked: !access.canCut)
            }
        } else {
            Menu {
                Button("Add cutout", systemImage: "plus", action: session.addCut).disabled(!session.canAdd)
                Section("Jump to cutout") {
                    ForEach(frame.cuts.sorted { $0.id < $1.id }, id: \.id) { cut in
                        Button {
                            session.select(.cut(cut.id))
                        } label: {
                            let title = "Cutout \(cut.id + 1) · \(cut.top)–\(cut.bottom)"
                            if frame.selected?.id == cut.id { Label(title, systemImage: "checkmark") }
                            else { Text(title) }
                        }
                    }
                }
                if let cut = frame.selected {
                    Button("Remove cutout \(cut.id + 1)", systemImage: "trash", role: .destructive) {
                        session.removeCut()
                    }
                }
            } label: {
                tool(frame.selected.map { "Cut \($0.id + 1)" } ?? "Cutouts",
                     icon: "scissors", active: frame.selected != nil)
            }
        }
    }

    private func tool(_ name: String, icon: String, active: Bool = false, locked: Bool = false) -> some View {
        VStack(spacing: 4) {
            Image(systemName: icon)
                .font(.title3)
                .overlay(alignment: .topTrailing) {
                    if locked {
                        Image(systemName: "lock.fill")
                            .font(.caption2)
                            .offset(x: 12, y: -3)
                    }
                }
            if !typeSize.isAccessibilitySize {
                Text(name).font(.caption.weight(.medium)).lineLimit(1).minimumScaleFactor(0.8)
            }
        }
        .foregroundStyle(active ? Color.accentColor : .primary)
        .frame(maxWidth: .infinity, minHeight: 50)
        .background(active ? AnyShapeStyle(.tint.opacity(0.14)) : AnyShapeStyle(.clear), in: Capsule())
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(locked ? "\(name), Premium" : name)
        .accessibilityAddTraits(active ? .isSelected : [])
    }
}
