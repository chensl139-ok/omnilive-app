#if os(iOS)
import SwiftUI

/// Obsidian Titanium & Liquid Aurora Design System for OmniLive iOS v3.1.0.
public enum OmniTheme {
    // Core Obsidian Surfaces
    public static let bgObsidian = Color(hex: 0x04060C)
    public static let surfaceSheet = Color(hex: 0x080C16)
    public static let surfaceGlass = Color(hex: 0x0D1322)
    public static let surfaceElevated = Color(hex: 0x131B2E)

    // Flagship Accents
    public static let goldChampagne = Color(hex: 0xE5C98B)
    public static let goldDeep = Color(hex: 0xC8A660)
    public static let sapphire = Color(hex: 0x60A5FA)
    public static let auroraTeal = Color(hex: 0x2DD4BF)
    public static let emerald = Color(hex: 0x34D399)
    public static let violet = Color(hex: 0xA78BFA)
    public static let amber = Color(hex: 0xFBBF24)
    public static let crimson = Color(hex: 0xFB7185)

    // Typography
    public static let textPlatinum = Color(hex: 0xF8FAFC)
    public static let textSilver = Color(hex: 0xCBD5E1)
    public static let textMuted = Color(hex: 0x8C9BB5)
    public static let textDim = Color(hex: 0x64748B)

    // Hairline Borders
    public static let borderHairline = Color.white.opacity(0.14)
    public static let borderGold = Color(hex: 0xE5C98B).opacity(0.42)

    public static var goldGradient: LinearGradient {
        LinearGradient(
            colors: [Color(hex: 0xF1DAB0), Color(hex: 0xCDA964)],
            startPoint: .topLeading,
            endPoint: .bottomTrailing
        )
    }

    public static var obsidianCardGradient: LinearGradient {
        LinearGradient(
            colors: [Color(hex: 0x121B2E).opacity(0.92), Color(hex: 0x080D18).opacity(0.95)],
            startPoint: .topLeading,
            endPoint: .bottomTrailing
        )
    }

    public struct PresetVisualSpec {
        public let symbol: String
        public let accent: Color
        public let tag: String
    }

    public static func visualSpec(for preset: QuickPreset) -> PresetVisualSpec {
        switch true {
        case preset.actionType == "camera" || preset.id == "preset_camera":
            return PresetVisualSpec(symbol: "video.fill", accent: auroraTeal, tag: "VISION")
        case preset.actionType == "screen" || preset.id == "preset_screen":
            return PresetVisualSpec(symbol: "rectangle.inset.filled.and.person.filled", accent: sapphire, tag: "SCREEN")
        case preset.actionType == "lasso" || preset.id == "preset_lasso":
            return PresetVisualSpec(symbol: "pencil.tip.crop.circle", accent: goldChampagne, tag: "LASSO")
        case preset.id == "preset_board_demo" || preset.title.contains("白板"):
            return PresetVisualSpec(symbol: "rectangle.on.rectangle.angled", accent: violet, tag: "BOARD")
        case preset.id == "preset_hok" || preset.title.contains("游戏"):
            return PresetVisualSpec(symbol: "gamecontroller.fill", accent: emerald, tag: "AGENT")
        case preset.id == "ios_english" || preset.title.contains("口语"):
            return PresetVisualSpec(symbol: "waveform.and.mic", accent: emerald, tag: "COACH")
        case preset.actionType == "phone_sheet" || preset.title.contains("操控") || preset.title.contains("设置"):
            return PresetVisualSpec(symbol: "iphone.radiowaves.left.and.right", accent: amber, tag: "SYSTEM")
        default:
            return PresetVisualSpec(symbol: "sparkles", accent: goldChampagne, tag: "CUSTOM")
        }
    }
}

public struct OmniIconSquircle: View {
    public let symbol: String
    public let accent: Color
    public var size: CGFloat = 30

    public var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(accent.opacity(0.15))
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .stroke(accent.opacity(0.32), lineWidth: 1)
                )
            Image(systemName: symbol)
                .font(.system(size: size * 0.48, weight: .semibold))
                .foregroundColor(accent)
        }
        .frame(width: size, height: size)
    }
}

public struct OmniPillStyle: ButtonStyle {
    public var accent: Color = OmniTheme.textPlatinum
    public var highlighted: Bool = false

    public init(accent: Color = OmniTheme.textPlatinum, highlighted: Bool = false) {
        self.accent = accent
        self.highlighted = highlighted
    }

    public func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 11.5, weight: .semibold))
            .foregroundColor(accent)
            .padding(.horizontal, 12)
            .padding(.vertical, 6.5)
            .background(
                Capsule()
                    .fill(highlighted ? accent.opacity(0.18) : OmniTheme.surfaceGlass.opacity(0.92))
            )
            .overlay(
                Capsule()
                    .stroke(highlighted ? accent.opacity(0.55) : OmniTheme.borderHairline, lineWidth: 1)
            )
            .scaleEffect(configuration.isPressed ? 0.96 : 1)
    }
}
#endif
