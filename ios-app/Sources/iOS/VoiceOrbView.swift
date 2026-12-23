#if os(iOS)
import AVKit
import SwiftUI

/// Obsidian Titanium · Liquid Aurora Plasma Glass Orb 2.0 (v3.1.0).
public struct VoiceOrbView: View {
    public let state: String
    public let accentColor: Color
    public let inputLevel: Float
    public let outputLevel: Float
    public var visionActive: Bool = false

    private var label: String {
        switch state {
        case "connecting": return "连接中"
        case "ready": return visionActive ? "视觉在线" : "在线"
        case "listening": return "聆听中"
        case "thinking": return "思考中"
        case "speaking": return "回复中"
        case "closing": return "挂断中"
        default: return "LIVE"
        }
    }

    private var subLabel: String {
        switch state {
        case "idle": return "轻点通话"
        case "speaking": return "轻点打断"
        case "ready", "listening": return visionActive ? "实时视觉" : "直接开口"
        case "thinking": return "深度推理"
        default: return ""
        }
    }

    private var currentEnergy: Double {
        switch state {
        case "speaking": return Double(max(0.28, outputLevel * 1.25))
        case "listening": return Double(max(0.22, inputLevel * 1.25))
        case "connecting", "thinking": return 0.24
        case "ready": return visionActive ? 0.16 : 0.10
        default: return 0.055
        }
    }

    private var primaryColor: Color {
        switch state {
        case "speaking": return OmniTheme.sapphire
        case "listening": return OmniTheme.emerald
        case "thinking": return OmniTheme.violet
        case "connecting": return OmniTheme.goldChampagne
        default: return visionActive ? OmniTheme.auroraTeal : accentColor
        }
    }

    private func drawOrb(ctx: inout GraphicsContext, size: CGSize, t: TimeInterval, energy: Double, primary: Color) {
        let cx = Double(size.width) * 0.5
        let cy = Double(size.height) * 0.5
        let minSide = Double(min(size.width, size.height))
        let baseR = minSide * (0.285 + energy * 0.052)

        // 1. Atmospheric obsidian nebula bloom
        let auraR = baseR * 1.66
        let auraRect = CGRect(x: cx - auraR, y: cy - auraR, width: auraR * 2, height: auraR * 2)
        let auraGrad = Gradient(colors: [primary.opacity(0.36), OmniTheme.goldChampagne.opacity(0.12), Color.indigo.opacity(0.10), .clear])
        ctx.fill(
            Path(ellipseIn: auraRect),
            with: .radialGradient(auraGrad, center: CGPoint(x: cx, y: cy), startRadius: baseR * 0.12, endRadius: auraR)
        )

        // 2. Machined titanium hairline orbital bezel + 24 precision micro-ticks
        let bezelR = baseR * 1.24
        let bezelRect = CGRect(x: cx - bezelR, y: cy - bezelR, width: bezelR * 2, height: bezelR * 2)
        ctx.stroke(Path(ellipseIn: bezelRect), with: .color(OmniTheme.goldChampagne.opacity(state == "idle" ? 0.22 : 0.34)), lineWidth: 1.0)
        if minSide >= 120 {
            let tickCount = 24
            let baseA = t * 0.16
            for i in 0..<tickCount {
                let a = baseA + (Double(i) / Double(tickCount)) * Double.pi * 2.0
                let major = (i % 6 == 0)
                let r0 = bezelR - (major ? minSide * 0.016 : minSide * 0.008)
                let r1 = bezelR + (major ? minSide * 0.016 : minSide * 0.008)
                var tickPath = Path()
                tickPath.move(to: CGPoint(x: cx + cos(a) * r0, y: cy + sin(a) * r0))
                tickPath.addLine(to: CGPoint(x: cx + cos(a) * r1, y: cy + sin(a) * r1))
                ctx.stroke(tickPath, with: .color(major ? OmniTheme.goldChampagne.opacity(0.55) : Color.white.opacity(0.18)), lineWidth: 1.0)
            }
        }

        // 3. Acoustic shockwave ripples
        if state == "speaking" || state == "listening" || state == "thinking" || visionActive {
            for k in 0..<2 {
                let rawP = (t * 0.42 + Double(k) * 0.5).truncatingRemainder(dividingBy: 1.0)
                let p = rawP < 0 ? rawP + 1.0 : rawP
                let rr = baseR * (1.03 + p * 0.46)
                let rRect = CGRect(x: cx - rr, y: cy - rr, width: rr * 2, height: rr * 2)
                ctx.stroke(Path(ellipseIn: rRect), with: .color(primary.opacity((1.0 - p) * 0.52)), lineWidth: max(1.0, 2.6 - p * 1.6))
            }
        }

        // 4. Rotating Live Vision Bezel
        if visionActive {
            let haloR = baseR * 1.18
            let hRect = CGRect(x: cx - haloR, y: cy - haloR, width: haloR * 2, height: haloR * 2)
            let ang = t * 1.3
            let haloGrad = Gradient(colors: [OmniTheme.auroraTeal, OmniTheme.sapphire, OmniTheme.goldChampagne.opacity(0.75)])
            ctx.stroke(
                Path(ellipseIn: hRect),
                with: .linearGradient(
                    haloGrad,
                    startPoint: CGPoint(x: cx + cos(ang) * haloR, y: cy + sin(ang) * haloR),
                    endPoint: CGPoint(x: cx - cos(ang) * haloR, y: cy - sin(ang) * haloR)
                ),
                lineWidth: 2.8
            )
        }

        // 5. Triple counter-rotating harmonic Liquid Aurora plasma membranes
        let phase = t * (1.6 + energy * 3.2)
        let amp1 = 2.6 + energy * 11.5
        let amp2 = 1.8 + energy * 6.5
        let steps = 64

        for layer in 0..<3 {
            var path = Path()
            let layerD = Double(layer)
            let dir = (layer % 2 == 0) ? 1.0 : -1.0
            let freq1 = 3.0 + layerD
            let phase1 = dir * phase * (1.0 + layerD * 0.28)
            let phase2 = dir * phase * 0.78
            let radiusOffset = layerD * (minSide * 0.022)

            for i in 0...steps {
                let angle = (Double(i) / Double(steps)) * Double.pi * 2.0
                let w1 = sin(angle * freq1 + phase1) * amp1
                let w2 = cos(angle * 2.0 - phase2) * amp2
                let r = baseR - radiusOffset + w1 + w2
                let pt = CGPoint(x: cx + cos(angle) * r, y: cy + sin(angle) * r)
                if i == 0 { path.move(to: pt) } else { path.addLine(to: pt) }
            }
            path.closeSubpath()

            let grad: Gradient = {
                switch layer {
                case 0: return Gradient(colors: [primary.opacity(0.80), Color.indigo.opacity(0.72)])
                case 1: return Gradient(colors: [(visionActive ? OmniTheme.auroraTeal : OmniTheme.sapphire).opacity(0.45), primary.opacity(0.42)])
                default: return Gradient(colors: [OmniTheme.goldChampagne.opacity(0.30), OmniTheme.sapphire.opacity(0.30)])
                }
            }()
            ctx.fill(
                path,
                with: .linearGradient(
                    grad,
                    startPoint: CGPoint(x: cx - baseR, y: cy - baseR),
                    endPoint: CGPoint(x: cx + baseR, y: cy + baseR)
                )
            )
        }

        // 6. Refractive obsidian glass core + inner rim + curved top-left specular crescent
        let coreR = baseR * 0.78
        let coreRect = CGRect(x: cx - coreR, y: cy - coreR, width: coreR * 2, height: coreR * 2)
        let coreGrad = Gradient(colors: [Color.white.opacity(0.24), primary.opacity(0.22), Color(hex: 0x060A14).opacity(0.92)])
        ctx.fill(
            Path(ellipseIn: coreRect),
            with: .radialGradient(coreGrad, center: CGPoint(x: cx - coreR * 0.28, y: cy - coreR * 0.30), startRadius: 1, endRadius: coreR * 1.15)
        )
        let rimGrad = Gradient(colors: [Color.white.opacity(0.42), OmniTheme.goldChampagne.opacity(0.22), primary.opacity(0.26)])
        ctx.stroke(
            Path(ellipseIn: coreRect),
            with: .linearGradient(rimGrad, startPoint: CGPoint(x: cx - coreR, y: cy - coreR), endPoint: CGPoint(x: cx + coreR, y: cy + coreR)),
            lineWidth: 1.4
        )

        var crescent = Path()
        crescent.addArc(
            center: CGPoint(x: cx, y: cy),
            radius: coreR * 0.84,
            startAngle: .degrees(205),
            endAngle: .degrees(272),
            clockwise: false
        )
        ctx.stroke(crescent, with: .color(Color.white.opacity(0.48)), style: StrokeStyle(lineWidth: max(1.6, minSide * 0.013), lineCap: .round))

        // 7. Orbiting champagne-gold & aurora glints
        if minSide >= 125 {
            for i in 0..<4 {
                let a = t * (0.45 + Double(i) * 0.1) + Double(i) * 1.57
                let dist = bezelR + minSide * 0.024 * sin(t * 1.4 + Double(i))
                let px = cx + cos(a) * dist
                let py = cy + sin(a) * dist
                let pr = 1.8 + Double(i % 2) * 0.8
                let c = (i % 2 == 0) ? OmniTheme.goldChampagne : primary
                ctx.fill(Path(ellipseIn: CGRect(x: px - pr, y: py - pr, width: pr * 2, height: pr * 2)), with: .color(c.opacity(0.78)))
            }
        }
    }

    public var body: some View {
        let energy = currentEnergy
        let primary = primaryColor
        return TimelineView(.animation) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            GeometryReader { geo in
                let compact = min(geo.size.width, geo.size.height) < 120
                ZStack {
                    Canvas { ctx, size in
                        var mutableCtx = ctx
                        drawOrb(ctx: &mutableCtx, size: size, t: t, energy: energy, primary: primary)
                    }

                    VStack(spacing: 3) {
                        Text(label)
                            .font(.system(size: compact ? 11.5 : 14.5, weight: .bold))
                            .tracking(2.2)
                            .foregroundColor(OmniTheme.textPlatinum)
                            .shadow(color: .black.opacity(0.6), radius: 6)

                        if !compact && !subLabel.isEmpty {
                            Text(subLabel)
                                .font(.system(size: 10.5, weight: .medium))
                                .tracking(0.8)
                                .foregroundColor(state == "idle" ? OmniTheme.goldChampagne : OmniTheme.textSilver)
                        }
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
