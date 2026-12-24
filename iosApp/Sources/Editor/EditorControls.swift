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
                    tool("Trim", icon: "crop", active: frame.tool == .crop)
                }
                cutouts
                Button {
                    if access.canEditText { session.select(.text) } else { onPremium() }
                } label: {
                    tool("Edit text", icon: "text.cursor", active: frame.tool == .text, locked: !access.canEditText)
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
                .disabled(frame.top == 0 && Int(frame.bottom) == frame.height && frame.cuts.isEmpty)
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

struct CanvasPrivacyOptions {
    var level = 1
    var pixelSize = 24
    var padding = 4
    var opaque = false
}

enum CanvasColorTarget: String, CaseIterable, Identifiable {
    case ink = "Color", fill = "Fill", background = "Background", outline = "Outline", shadow = "Shadow"
    var id: Self { self }

    func value(in style: CanvasStyle) -> UInt32? {
        switch self {
        case .ink: style.color
        case .fill: style.fill
        case .background: style.background
        case .outline: style.outline
        case .shadow: style.shadow
        }
    }

    func set(_ color: UInt32?, in style: inout CanvasStyle) {
        switch self {
        case .ink: if let color { style.color = color }
        case .fill: style.fill = color
        case .background: style.background = color
        case .outline: style.outline = color
        case .shadow: style.shadow = color
        }
    }
}

extension EditorSession {
    func applyColor(_ color: UInt32, to target: CanvasColorTarget) {
        let opaque = (selectedObject?.tool ?? objectTool) == .cover
        let value = opaque ? color | 0xff000000 : color
        rememberColor(value)
        updateStyle { target.set(value, in: &$0) }
    }
}

struct CanvasControls: View {
    @Bindable var session: EditorSession
    let scanProgress: Double?
    let scanMessage: String?
    let scan: (CanvasPrivacyOptions) -> Void
    let cancelScan: () -> Void
    @Environment(\.dynamicTypeSize) private var typeSize
    @FocusState private var keyboard: Bool
    @State private var options = CanvasPrivacyOptions()
    @State private var privacy = false
    @State private var color: CanvasColorTarget?
    @State private var hexEntry = false
    @State private var hex = ""
    @State private var text = ""
    @State private var error: String?
    @State private var setting: NumericSetting?
    @State private var amount: Double = 0

    private struct NumericSetting {
        let label: String
        let range: ClosedRange<Double>
        let unit: String
        let apply: (Double) -> Void
    }

    private var selected: CanvasObject? { session.selectedObject }
    private var tool: CanvasTool { selected?.tool ?? session.objectTool }
    private var look: CanvasStyle { selected?.style ?? session.look(tool) }

    var body: some View {
        VStack(spacing: 3) {
            if session.objectText != nil {
                textInput
            } else if hexEntry {
                hexInput
            } else {
                if !session.eyedropper, session.category != .crop {
                    if privacy || scanProgress != nil { privacyControls }
                    else { toolRow }
                    if let color { colorRow(color) }
                    else if let setting { numeric(setting) }
                    else if !privacy || selected != nil { actions }
                } else if let scanProgress {
                    HStack {
                        ProgressView("Scanning on device", value: scanProgress)
                        Button("Cancel scan", action: cancelScan)
                            .frame(minHeight: 44)
                    }
                }
                if session.eyedropper {
                    HStack {
                        Text("Tap the image to sample a color").font(.caption)
                        Spacer()
                        Button("Cancel") { session.eyedropper = false }.frame(minHeight: 44)
                    }
                }
                if let note = session.previewNote {
                    Text(note).font(.caption).foregroundStyle(.secondary)
                }
                categories
            }
        }
        .padding(.horizontal, 8).padding(.vertical, 5)
        .scrollGlass(in: RoundedRectangle(cornerRadius: 25, style: .continuous))
        .padding(.horizontal, 8).padding(.bottom, 5)
        .onChange(of: session.objectText) { _, next in
            error = nil
            if let item = session.frame.objects.first(where: { $0.id == next }) {
                text = item.tool == .badge ? String(item.number) : item.text
                keyboard = true
            }
        }
        .onChange(of: session.selectedID) { _, _ in
            color = nil
            setting = nil
        }
    }

    private var categories: some View {
        HStack(spacing: 0) {
            ForEach(CanvasCategory.allCases) { category in
                Button {
                    clearInspector()
                    privacy = false
                    session.choose(category)
                } label: {
                    VStack(spacing: 3) {
                        Image(systemName: category.icon).font(.body.weight(.medium))
                        if !typeSize.isAccessibilitySize {
                            Text(category.rawValue).font(.caption2.weight(.medium))
                                .lineLimit(1).minimumScaleFactor(0.65)
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: 46)
                    .contentShape(Rectangle())
                    .background(session.category == category ? Color.accentColor.opacity(0.15) : .clear, in: Capsule())
                    .foregroundStyle(session.category == category ? Color.accentColor : .primary)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(category.rawValue)
                .accessibilityAddTraits(session.category == category ? .isSelected : [])
            }
        }
    }

    private var toolRow: some View {
        rail {
            if session.category == .redact {
                action("Miracle Privacy", icon: "shield.lefthalf.filled") {
                    clearInspector()
                    privacy = true
                }
            }
            ForEach(session.category.tools) { tool in
                action(tool.rawValue, selected: session.objectTool == tool) {
                    clearInspector()
                    session.choose(session.category, tool: tool)
                }
            }
            action(session.overview ? "Fit width" : "Overview",
                   icon: session.overview ? "arrow.left.and.right" : "viewfinder") {
                session.navigate(session.overview ? .width : .overview)
            }
        }
    }

    private var actions: some View {
        rail {
            if tool != .select && tool != .pan {
                Menu {
                    styleCommands
                } label: { commandLabel("Style", icon: "slider.horizontal.3") }
                if let selected {
                    if tool.hasText {
                        action("Edit text", icon: "text.cursor") { session.objectText = selected.id }
                    }
                    Menu {
                        transformCommands(selected)
                        Button("Duplicate", systemImage: "plus.square.on.square", action: session.duplicateObject)
                        Button("Move forward", systemImage: "square.2.layers.3d.top.filled") { session.reorderObject(true) }
                        Button("Move backward", systemImage: "square.2.layers.3d.bottom.filled") { session.reorderObject(false) }
                        Button("Delete", systemImage: "trash", role: .destructive, action: session.deleteObject)
                    } label: { commandLabel("Object actions", icon: "ellipsis.circle") }
                }
            }
            if session.category == .select, !privacy {
                action("Previous object", icon: "chevron.up") { session.reviewObject(-1, regions: false) }
                action("Next object", icon: "chevron.down") { session.reviewObject(1, regions: false) }
            }
        }
        .animation(nil, value: selected?.id)
    }

    @ViewBuilder private var styleCommands: some View {
        if tool != .eraser && tool != .blur && tool != .pixelate { colorCommand(.ink) }
        if !tool.isRegion, tool != .eraser {
            Button("Opacity") {
                tune("Opacity", current: look.opacity * 100, range: 1...100, unit: "%") { value in
                    session.updateStyle { $0.opacity = value / 100 }
                }
            }
        }
        if !tool.isRegion, !tool.hasText || tool == .frame {
            Button(tool == .eraser ? "Eraser width" : "Stroke width") {
                tune("Stroke width", current: look.width, range: 1...96) { value in session.updateStyle { $0.width = value } }
            }
        }
        if [.rectangle, .rounded, .circle, .ellipse, .polygon, .frame].contains(tool) { colorCommand(.fill) }
        if tool == .polygon {
            Button("Sides") {
                tune("Polygon sides", current: Double(look.sides), range: 3...12, unit: "") { value in
                    session.updateStyle { $0.sides = Int(value) }
                }
            }
        }
        if tool == .blur || tool == .pixelate {
            Button(tool == .blur ? "Blur intensity" : "Pixel size") {
                let blur = tool == .blur
                tune(blur ? "Blur intensity" : "Pixel size", current: Double(look.intensity),
                     range: blur ? 1...12 : 2...64) { value in session.updateStyle { $0.intensity = Int(value) } }
            }
        }
        if let selected, selected.tool.isRegion {
            Menu("Privacy effect") {
                ForEach(CanvasCategory.redact.tools) { effect in
                    Button(effect.rawValue) {
                        var item = selected
                        item.tool = effect
                        item.style = session.look(effect)
                        session.updateObject(item)
                    }
                }
            }
            if selected.detected != nil {
                Button("Region padding") {
                    tune("Region padding", current: Double(selected.padding), range: 0...32) { value in
                        guard var item = session.selectedObject, let detected = item.detected else { return }
                        item.padding = Int(value)
                        item.frame = detected.insetBy(dx: -value, dy: -value).intersection(session.frame.bounds)
                        session.updateObject(item)
                    }
                }
            }
        }
        if tool.hasText {
            Menu("Font") {
                ForEach(CanvasFont.allCases, id: \.self) { font in
                    Button(font.rawValue) { session.updateStyle { $0.font = font } }
                }
            }
            Button("Font size") {
                tune("Font size", current: look.size, range: 8...180) { value in session.updateStyle { $0.size = value } }
            }
            Button(look.bold ? "Remove bold" : "Bold") { session.updateStyle { $0.bold.toggle() } }
            Button(look.italic ? "Remove italic" : "Italic") { session.updateStyle { $0.italic.toggle() } }
            Button(look.underline ? "Remove underline" : "Underline") { session.updateStyle { $0.underline.toggle() } }
            Button(look.strikethrough ? "Remove strikethrough" : "Strikethrough") { session.updateStyle { $0.strikethrough.toggle() } }
            Menu("Alignment") {
                ForEach(CanvasAlignment.allCases, id: \.self) { alignment in
                    Button(alignment.rawValue) { session.updateStyle { $0.alignment = alignment } }
                }
            }
            Button("Line spacing") {
                tune("Line spacing", current: look.lineSpacing * 100, range: 70...220, unit: "%") { value in
                    session.updateStyle { $0.lineSpacing = value / 100 }
                }
            }
            colorCommand(.background)
            colorCommand(.outline)
            colorCommand(.shadow)
        }
    }

    private func colorCommand(_ target: CanvasColorTarget) -> some View {
        Button(target.rawValue, systemImage: "paintpalette") {
            setting = nil
            color = target
        }
    }

    @ViewBuilder private func transformCommands(_ item: CanvasObject) -> some View {
        Button("Rotate") {
            tune("Rotation", current: item.angle * 180 / .pi, range: -360...360, unit: "°") { value in
                transform { $0.angle = value * .pi / 180 }
            }
        }
        Button("Move X") {
            tune("Source X", current: item.frame.minX, range: 0...Double(max(1, session.frame.width - 1))) { value in
                transform { $0.frame.origin.x = value }
            }
        }
        Button("Move Y") {
            tune("Source Y", current: item.frame.minY, range: 0...Double(max(1, session.frame.height - 1))) { value in
                transform { $0.frame.origin.y = value }
            }
        }
        Button(item.tool.solidSquare ? "Size" : "Width") {
            let maximum = item.tool.solidSquare ? min(session.frame.width, session.frame.height) : session.frame.width
            tune("Object width", current: item.frame.width, range: 1...Double(maximum)) { value in
                transform {
                    $0.frame.size.width = value
                    if item.tool.solidSquare { $0.frame.size.height = value }
                }
            }
        }
        if !item.tool.solidSquare {
            Button("Height") {
                tune("Object height", current: item.frame.height, range: 1...Double(session.frame.height)) { value in
                    transform { $0.frame.size.height = value }
                }
            }
        }
    }

    private func transform(_ apply: (inout CanvasObject) -> Void) {
        guard var item = selected else { return }
        apply(&item)
        item.frame = session.confined(item.frame)
        item.detected = nil
        session.updateObject(item)
        session.navigate(.point(item.frame.editorCenter))
    }

    private var privacyControls: some View {
        VStack(alignment: .leading, spacing: 1) {
            if let scanProgress {
                HStack {
                    ProgressView("Scanning on device", value: scanProgress)
                    Button("Cancel scan", action: cancelScan)
                        .frame(minHeight: 44)
                }
            } else {
                rail {
                    Menu {
                        Button("Next region", systemImage: "chevron.down") { session.reviewObject(1, regions: true) }
                            .disabled(!session.frame.objects.contains(where: { $0.tool.isRegion }))
                        Button("Previous region", systemImage: "chevron.up") { session.reviewObject(-1, regions: true) }
                            .disabled(!session.frame.objects.contains(where: { $0.tool.isRegion }))
                        Button("Add missed region", systemImage: "plus", action: addMissedRegion)
                    } label: { commandLabel("Review", icon: "checklist") }
                    action("Scan on device", icon: "text.viewfinder") { scan(options) }
                    Menu {
                        Picker("Level", selection: $options.level) {
                            Text("Secrets").tag(1)
                            Text("Personal Data").tag(2)
                            Text("All Text").tag(3)
                        }
                        Toggle("Opaque mode", isOn: $options.opaque)
                        Button("Padding: \(options.padding) px") {
                            tune("Privacy padding", current: Double(options.padding), range: 0...32) { options.padding = Int($0) }
                        }
                        if !options.opaque {
                            Button("Pixel size: \(options.pixelSize) px") {
                                tune("Pixel size", current: Double(options.pixelSize), range: 2...64) { options.pixelSize = Int($0) }
                            }
                        }
                    } label: { commandLabel(privacyLevel, icon: "slider.horizontal.3") }
                    action("Close privacy controls", icon: "xmark") { privacy = false }
                }
                Text(scanMessage ?? "English text only. Automatic detection can miss details.")
                    .font(.caption).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 6)
                    .accessibilityAddTraits(.updatesFrequently)
            }
        }
    }

    private func addMissedRegion() {
        let tool: CanvasTool = options.opaque ? .cover : .pixelate
        var look = session.look(tool)
        look.intensity = options.pixelSize
        session.appearance[tool] = look
        session.choose(.redact, tool: tool)
        clearInspector()
        privacy = false
    }

    private var privacyLevel: String {
        switch options.level {
        case 1: "Secrets"
        case 2: "Personal Data"
        default: "All Text"
        }
    }

    private func colorRow(_ target: CanvasColorTarget) -> some View {
        let standard: [UInt32] = [0xff000000, 0xffffffff, 0xff007f86, 0xff1688f0, 0xfff24b57,
                                   0xffff941f, 0xffffdf21, 0xff31bb78, 0xff875af2]
        let values = session.recentColors + standard.filter { !session.recentColors.contains($0) }
        return rail {
            action("Close", icon: "xmark") { color = nil }
            if target != .ink { action("None") { session.updateStyle { target.set(nil, in: &$0) } } }
            action("HEX", icon: "number") {
                hex = Self.hexString(target.value(in: look) ?? 0xff000000)
                hexEntry = true
                keyboard = true
            }
            action("Eyedropper", icon: "eyedropper") {
                session.colorTarget = target
                session.eyedropper = true
            }
            ForEach(values, id: \.self) { value in
                Button { session.applyColor(value, to: target) } label: {
                    Circle().fill(Color(uiColor: UIColor(canvasColor: value)))
                        .overlay {
                            Circle().strokeBorder(target.value(in: look) == value ? Color.accentColor : .secondary,
                                                  lineWidth: target.value(in: look) == value ? 3 : 1)
                        }
                        .frame(width: 29, height: 29)
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("\(session.recentColors.contains(value) ? "Recent color" : "Color") \(Self.hexString(value))")
            }
        }
    }

    private var hexInput: some View {
        VStack(alignment: .leading) {
            HStack {
                TextField("HEX color", text: $hex)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .focused($keyboard)
                    .accessibilityLabel("HEX color")
                    .onSubmit(applyHex)
                Button("Cancel") { hexEntry = false; error = nil }.frame(minHeight: 44)
                Button("Apply", action: applyHex).frame(minHeight: 44)
            }
            if let error { Text(error).font(.caption).foregroundStyle(.red) }
        }
        .padding(.horizontal, 7)
    }

    private var textInput: some View {
        VStack(alignment: .leading) {
            HStack {
                if selected?.tool == .badge {
                    TextField("Badge number", text: $text)
                        .keyboardType(.numberPad)
                        .focused($keyboard)
                } else {
                    TextField("Annotation text", text: $text, axis: .vertical)
                        .lineLimit(1...3)
                        .focused($keyboard)
                }
                Button("Cancel") { session.objectText = nil }.frame(minHeight: 44)
                Button("Apply", action: applyText).frame(minHeight: 44)
            }
            if let error { Text(error).font(.caption).foregroundStyle(.red) }
        }
        .padding(.horizontal, 7)
    }

    private func applyText() {
        guard let id = session.objectText, var item = session.frame.objects.first(where: { $0.id == id }) else { return }
        if item.tool == .badge {
            guard let number = Int(text.trimmingCharacters(in: .whitespaces)), (0...999_999).contains(number) else {
                error = "Enter a number between 0 and 999999."
                return
            }
            item.number = number
        } else { item.text = String(text.prefix(2048)) }
        session.updateObject(item)
        keyboard = false
        session.objectText = nil
    }

    private func applyHex() {
        let input = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        let digits = input.hasPrefix("#") ? String(input.dropFirst()) : input
        guard let target = color, [6, 8].contains(digits.count), let value = UInt32(digits, radix: 16) else {
            error = "Enter RRGGBB or AARRGGBB."
            return
        }
        session.applyColor(digits.count == 6 ? value | 0xff000000 : value, to: target)
        keyboard = false
        error = nil
        hexEntry = false
    }

    private func clearInspector() {
        setting = nil
        color = nil
        hexEntry = false
        error = nil
    }

    private static func hexString(_ value: UInt32) -> String {
        value >> 24 == 255 ? String(format: "#%06X", value & 0xffffff) : String(format: "#%08X", value)
    }

    private func tune(_ label: String, current: Double, range: ClosedRange<Double>, unit: String = " px",
                      apply: @escaping (Double) -> Void) {
        color = nil
        amount = min(max(range.lowerBound, current), range.upperBound)
        setting = NumericSetting(label: label, range: range, unit: unit, apply: apply)
    }

    private func numeric(_ setting: NumericSetting) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("\(setting.label) · \(Int(amount.rounded()))\(setting.unit)")
                .font(.caption).foregroundStyle(.secondary)
            HStack {
                if setting.range.lowerBound < setting.range.upperBound {
                    Slider(value: $amount, in: setting.range, step: 1)
                        .accessibilityLabel(setting.label)
                        .accessibilityValue("\(Int(amount.rounded()))\(setting.unit)")
                }
                Button("Cancel") { self.setting = nil }.frame(minHeight: 44)
                Button("Apply") {
                    setting.apply(amount.rounded())
                    self.setting = nil
                }
                .frame(minHeight: 44)
            }
        }
        .padding(.horizontal, 7)
    }

    private func rail<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        ScrollView(.horizontal) {
            HStack(spacing: 5, content: content).padding(.horizontal, 2)
        }
        .scrollIndicators(.hidden)
    }

    private func action(_ title: String, icon: String? = nil, selected: Bool = false,
                        perform: @escaping () -> Void) -> some View {
        Button(action: perform) { commandLabel(title, icon: icon, selected: selected) }
            .buttonStyle(.plain)
            .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func commandLabel(_ title: String, icon: String?, selected: Bool = false) -> some View {
        HStack(spacing: 5) {
            if let icon { Image(systemName: icon) }
            Text(title)
        }
        .font(.subheadline.weight(.medium))
        .fixedSize(horizontal: true, vertical: false)
        .padding(.horizontal, 9)
        .frame(minHeight: 34)
        .background(selected ? Color.accentColor.opacity(0.15) : Color.primary.opacity(0.055), in: Capsule())
        .frame(minWidth: 44, minHeight: 44)
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
    }
}
