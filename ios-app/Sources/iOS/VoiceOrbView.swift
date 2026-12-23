#if os(iOS)
import AVKit
import SwiftUI

/// Lumina Optical Silk-Glass Engine 3.1 (v4.1.0):
/// 1:1 visual sibling to OmniLive's 3D optical crystal-ribbon app icon & Android VoiceOrbView:
/// - ZERO hard stroked stripes, ZERO lumpy polygons, ZERO cartoon outlines, ZERO cramped live text
/// - Stretched elliptical Gaussian volumetric silk waves blended with .screen optical mixing
/// - Inward-feathered dual-hemisphere optical Fresnel glass shell
/// - Pure unobscured living crystal sphere during live calls
public struct VoiceOrbView: View {
    public let state: String
    public let accentColor: Color
    public let inputLevel: Float
    public let outputLevel: Float
    public var visionActive: Bool = false

    private var currentEnergy: Double {
        switch state {
        case "speaking": return Double(max(0.42, outputLevel * 1.45))
        case "listening": return Double(max(0.32, inputLevel * 1.45))
        case "thinking": return 0.46
        case "connecting": return 0.34
        case "ready": return visionActive ? 0.24 : 0.14
        default: return 0.08
        }
    }

    private var palette: (Color, Color, Color, Color) {
        if visionActive && (state == "idle" || state == "ready") {
            return (Color(hex: 0x1CE6CE), Color(hex: 0x3B82F6), Color(hex: 0x0E4D64), Color(hex: 0xF5D88B))
        }
        switch state {
        case "listening":
            return (Color(hex: 0x0EECC4), Color(hex: 0x2898FF), Color(hex: 0x0A5C6B), Color(hex: 0xA7F3D0))
        case "thinking":
            return (Color(hex: 0x9E5BFF), Color(hex: 0xE858B8), Color(hex: 0x3B2296), Color(hex: 0xF5D284))
        case "speaking":
            return (Color(hex: 0x18E2D8), Color(hex: 0x4688FF), Color(hex: 0x7B46F5), Color(hex: 0xF5DFA0))
        case "connecting":
            return (Color(hex: 0xF5D284), Color(hex: 0x38BDF8), Color(hex: 0x3B2296), Color.white)
        default:
            return (Color(hex: 0x14D8CC), Color(hex: 0x8848E8), Color(hex: 0x1D48B8), Color(hex: 0xD8E8FF))
        }
    }

    private func drawSilkWave(
        ctx: inout GraphicsContext,
        cx: Double, cy: Double, sphereR: Double,
        ox: Double, oy: Double, rx: Double, ry: Double,
        angleDeg: Double, color: Color, opacity: Double
    ) {
        ctx.drawLayer { layer in
            layer.translateBy(x: cx + ox * sphereR, y: cy + oy * sphereR)
            layer.rotate(by: .degrees(angleDeg))
            layer.scaleBy(x: rx, y: ry)
            let rect = CGRect(x: -sphereR, y: -sphereR, width: sphereR * 2, height: sphereR * 2)
            let grad = Gradient(stops: [
                .init(color: color.opacity(opacity), location: 0.0),
                .init(color: color.opacity(opacity * 0.45), location: 0.36),
                .init(color: color.opacity(opacity * 0.10), location: 0.72),
                .init(color: .clear, location: 1.0)
            ])
            layer.fill(
                Path(ellipseIn: rect),
                with: .radialGradient(grad, center: .zero, startRadius: 0, endRadius: sphereR)
            )
        }
    }

    private func drawOrb(ctx: inout GraphicsContext, size: CGSize, rawT: TimeInterval, energy: Double) {
        let speed: Double = {
            switch state {
            case "speaking": return 1.50 + energy * 1.4
            case "listening": return 1.22 + energy * 1.2
            case "thinking": return 1.75
            case "connecting": return 1.40
            default: return 0.62
            }
        }()
        let t = rawT * speed
        let (colA, colB, colC, colAccent) = palette

        let cx = Double(size.width) * 0.5
        let cy = Double(size.height) * 0.5
        let minSide = Double(min(size.width, size.height))
        let breath = 1.0 + sin(t * 1.40) * (0.015 + energy * 0.022) + energy * 0.048
        let sphereR = minSide * 0.355 * breath

        // 1. Soft atmospheric outer ambient bloom
        let offX = cos(t * 0.52) * sphereR * 0.16
        let offY = sin(t * 0.44) * sphereR * 0.16
        let haloR = sphereR * (1.48 + energy * 0.16)

        let halo1 = CGRect(x: cx - offX - haloR, y: cy - offY - haloR, width: haloR * 2, height: haloR * 2)
        ctx.fill(
            Path(ellipseIn: halo1),
            with: .radialGradient(
                Gradient(stops: [
                    .init(color: colA.opacity(min(0.45, 0.24 + energy * 0.16)), location: 0.35),
                    .init(color: colC.opacity(0.08), location: 0.72),
                    .init(color: .clear, location: 1.0)
                ]),
                center: CGPoint(x: cx - offX, y: cy - offY),
                startRadius: 0,
                endRadius: haloR
            )
        )
        let halo2 = CGRect(x: cx + offX - haloR * 0.92, y: cy + offY - haloR * 0.92, width: haloR * 1.84, height: haloR * 1.84)
        ctx.fill(
            Path(ellipseIn: halo2),
            with: .radialGradient(
                Gradient(stops: [
                    .init(color: colB.opacity(min(0.41, 0.21 + energy * 0.15)), location: 0.30),
                    .init(color: .clear, location: 1.0)
                ]),
                center: CGPoint(x: cx + offX, y: cy + offY),
                startRadius: 0,
                endRadius: haloR * 0.92
            )
        )

        // 2. Clipped 3D Optical Crystal Sphere Layer
        let sphereRect = CGRect(x: cx - sphereR, y: cy - sphereR, width: sphereR * 2, height: sphereR * 2)
        let spherePath = Path(ellipseIn: sphereRect)
        ctx.drawLayer { inner in
            inner.clip(to: spherePath)

            // Deep obsidian jewel core
            inner.fill(
                spherePath,
                with: .radialGradient(
                    Gradient(stops: [
                        .init(color: Color(hex: 0x0D142B), location: 0.0),
                        .init(color: Color(hex: 0x060916), location: 0.62),
                        .init(color: Color(hex: 0x02040A), location: 1.0)
                    ]),
                    center: CGPoint(x: cx - sphereR * 0.15, y: cy - sphereR * 0.18),
                    startRadius: 0,
                    endRadius: sphereR * 1.25
                )
            )

            // 5 Stretched Elliptical Gaussian Silk Plasma Waves (.screen optical blending!)
            inner.drawLayer { light in
                light.blendMode = .screen
                drawSilkWave(ctx: &light, cx: cx, cy: cy, sphereR: sphereR,
                             ox: sin(t * 0.42 - 1.1) * 0.34, oy: cos(t * 0.50 + 0.6) * 0.32 + 0.14,
                             rx: 1.08, ry: 0.74, angleDeg: -18 + sin(t * 0.30) * 18,
                             color: colC, opacity: min(0.84, 0.56 + energy * 0.25))
                drawSilkWave(ctx: &light, cx: cx, cy: cy, sphereR: sphereR,
                             ox: cos(t * 0.68 + 0.2) * 0.24, oy: sin(t * 0.58 + 1.0) * 0.24 + 0.08,
                             rx: 1.32, ry: 0.34 + energy * 0.09, angleDeg: -24 + sin(t * 0.45) * 16,
                             color: colA, opacity: min(0.90, 0.64 + energy * 0.24))
                drawSilkWave(ctx: &light, cx: cx, cy: cy, sphereR: sphereR,
                             ox: cos(-t * 0.56 + 2.3) * 0.22, oy: sin(t * 0.72 - 0.4) * 0.26 - 0.06,
                             rx: 1.24, ry: 0.38 + energy * 0.08, angleDeg: 64 + cos(t * 0.38) * 18,
                             color: colB, opacity: min(0.88, 0.60 + energy * 0.24))
                drawSilkWave(ctx: &light, cx: cx, cy: cy, sphereR: sphereR,
                             ox: cos(t * 0.92 + 0.5) * 0.16, oy: sin(t * 0.84 + 1.3) * 0.18,
                             rx: 0.92, ry: 0.20 + energy * 0.06, angleDeg: -22 + sin(t * 0.55) * 20,
                             color: colAccent, opacity: min(0.70, 0.33 + energy * 0.34))
                drawSilkWave(ctx: &light, cx: cx, cy: cy, sphereR: sphereR,
                             ox: -cos(t * 0.78) * 0.32, oy: sin(t * 0.64 + 2.2) * 0.28,
                             rx: 0.78, ry: 0.42, angleDeg: 118 + sin(t * 0.32) * 14,
                             color: colA, opacity: min(0.56, 0.26 + energy * 0.24))
            }

            // Thick-crystal interior edge absorption
            inner.fill(
                spherePath,
                with: .radialGradient(
                    Gradient(stops: [
                        .init(color: .clear, location: 0.56),
                        .init(color: Color(hex: 0x03050C).opacity(0.10), location: 0.80),
                        .init(color: Color(hex: 0x02040B).opacity(0.58), location: 0.965)
                    ]),
                    center: CGPoint(x: cx, y: cy),
                    startRadius: 0,
                    endRadius: sphereR
                )
            )

            // Inward-feathered dual-hemisphere optical Fresnel glass shell + soft upper-left sheen
            inner.drawLayer { shell in
                shell.blendMode = .screen
                let peakUL = visionActive ? 0.72 : 0.58
                shell.fill(
                    spherePath,
                    with: .radialGradient(
                        Gradient(stops: [
                            .init(color: .clear, location: 0.0),
                            .init(color: .clear, location: 0.76),
                            .init(color: colA.opacity(0.19), location: 0.89),
                            .init(color: Color(hex: 0xD8F8FF).opacity(peakUL), location: 0.978),
                            .init(color: colA.opacity(0.16), location: 1.0)
                        ]),
                        center: CGPoint(x: cx + sphereR * 0.065, y: cy + sphereR * 0.065),
                        startRadius: 0,
                        endRadius: sphereR
                    )
                )
                let peakLR = visionActive ? 0.65 : 0.55
                shell.fill(
                    spherePath,
                    with: .radialGradient(
                        Gradient(stops: [
                            .init(color: .clear, location: 0.0),
                            .init(color: .clear, location: 0.77),
                            .init(color: colB.opacity(0.20), location: 0.90),
                            .init(color: colB.opacity(peakLR), location: 0.98),
                            .init(color: colB.opacity(0.14), location: 1.0)
                        ]),
                        center: CGPoint(x: cx - sphereR * 0.07, y: cy - sphereR * 0.07),
                        startRadius: 0,
                        endRadius: sphereR
                    )
                )
                drawSilkWave(ctx: &shell, cx: cx, cy: cy, sphereR: sphereR,
                             ox: -0.32, oy: -0.44, rx: 0.42, ry: 0.14, angleDeg: -36,
                             color: .white, opacity: 0.42)
            }
        }
    }

    public var body: some View {
        let energy = currentEnergy
        return TimelineView(.animation) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            GeometryReader { geo in
                let showIdleMark = (state == "idle") && min(geo.size.width, geo.size.height) >= 135
                ZStack {
                    Canvas { ctx, size in
                        var mutableCtx = ctx
                        drawOrb(ctx: &mutableCtx, size: size, rawT: t, energy: energy)
                    }

                    if showIdleMark {
                        Text("LIVE")
                            .font(.system(size: 13.5, weight: .light, design: .default))
                            .tracking(4.5)
                            .foregroundColor(OmniTheme.textPlatinum.opacity(0.90))
                            .shadow(color: Color.black.opacity(0.75), radius: 8, y: 1)
                            .transition(.opacity)
                    }
                }
            }
        }
    }
}

/// Native iOS AirPods / Bluetooth / Speaker audio route picker button.
public struct AudioRoutePickerView: UIViewRepresentable {
    public func makeUIView(context: Context) -> AVRoutePickerView {
        let v = AVRoutePickerView()
        v.activeTintColor = UIColor(red: 0.20, green: 0.83, blue: 0.60, alpha: 1)
        v.tintColor = UIColor.white
        v.prioritizesVideoDevices = false
        return v
    }
    public func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
}

public extension Color {
    init(hex: UInt32) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b)
    }
}
#endif
