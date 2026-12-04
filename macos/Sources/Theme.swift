// Controls with visible edges. The system's are nearly invisible on the app's near-black background.
import SwiftUI

struct ThemeButton: ButtonStyle {
    var primary = false
    func makeBody(configuration: Configuration) -> some View { Face(c: configuration, primary: primary) }

    private struct Face: View {
        let c: ButtonStyleConfiguration
        let primary: Bool
        @Environment(\.isEnabled) private var enabled
        @State private var hover = false
        var body: some View {
            let shape = RoundedRectangle(cornerRadius: 7)
            c.label
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(primary ? Color.black : c.role == .destructive ? Palette.danger : Palette.strong)
                .padding(.horizontal, 14).padding(.vertical, 6)
                .background(primary ? Palette.primary : Palette.control, in: shape)
                .overlay(shape.fill(Color.white.opacity(c.isPressed ? 0.16 : hover && enabled ? 0.08 : 0)))
                .overlay(shape.strokeBorder(primary ? Color.clear : Palette.border))
                .contentShape(shape)
                .opacity(enabled ? 1 : 0.45)
                .onHover { hover = $0 }
        }
    }
}

/// A labelled text box that is outlined, and focuses from a click anywhere inside it.
struct ThemeField: View {
    let label: String
    var prompt = ""
    @Binding var text: String
    var secure = false
    var submit: () -> Void = {}
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            if !label.isEmpty { Text(label).font(.system(size: 12, weight: .medium)).foregroundStyle(Palette.foreground) }
            Group {
                if secure { SecureField("", text: $text) }
                else { TextField("", text: $text) }
            }
            .textFieldStyle(.plain).labelsHidden().accessibilityLabel(label.isEmpty ? prompt : label)
            .focused($focused).onSubmit(submit)
            // Drawn here: the system's placeholder looks like typed text on this background.
            .overlay(alignment: .leading) { if text.isEmpty { Text(prompt).foregroundStyle(Palette.hint).allowsHitTesting(false).accessibilityHidden(true) } }
            .font(.system(size: 14)).foregroundStyle(Palette.strong)
            .padding(.horizontal, 10).padding(.vertical, 8)
            .background(Palette.field, in: RoundedRectangle(cornerRadius: 7))
            .overlay(RoundedRectangle(cornerRadius: 7).strokeBorder(focused ? Palette.primary : Palette.border, lineWidth: focused ? 2 : 1))
            .contentShape(Rectangle())
            .onTapGesture { focused = true }
        }
    }
}

struct Panel<Content: View>: View {
    let title: String
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(title).font(.system(size: 15, weight: .bold)).foregroundStyle(Palette.strong)
            content
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(18)
        .background(Palette.panel, in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Color.white.opacity(0.08)))
    }
}
