#if os(iOS)
import AVKit
import SwiftUI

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
        case "idle": return "轻点开始"
        case "speaking": return "轻点打断"
        case "ready", "listening": return visionActive ? "实时视觉中" : "直接说话"
        case "thinking": return "AI 处理中"
        default: return ""
        }
    }

    private var currentEnergy: Double {
        switch state {
        case "speaking": return Double(max(0.30, outputLevel * 1.22))
        case "listening": return Double(max(0.22, inputLevel * 1.22))
        case "connecting", "thinking": return 0.24
        case "ready": return visionActive ? 0.16 : 0.10
        default: return 0.06
        }
    }

    private var primaryColor: Color {
        switch state {
        case "speaking": return Color(red: 0.22, green: 0.74, blue: 0.97)
        case "listening": return Color(red: 0.20, green: 0.83, blue: 0.60)
        case "thinking": return Color(red: 0.65, green: 0.55, blue: 0.98)
        case "connecting": return .orange
        default: return visionActive ? Color(red: 0.06, green: 0.73, blue: 0.51) : accentColor
        }
    }

    private func drawOrb(ctx: inout GraphicsContext, size: CGSize, t: TimeInterval, energy: Double, primary: Color) {
        let cx = Double(size.width) * 0.5
        let cy = Double(size.height) * 0.5
        let minSide = Double(min(size.width, size.height))
        let baseR = minSide * (0.275 + energy * 0.06)

        // 1. Outer ambient aura
        let auraRadius = baseR * 1.62
        let auraRect = CGRect(x: cx - auraRadius, y: cy - auraRadius, width: auraRadius * 2.0, height: auraRadius * 2.0)
        let auraGradient = Gradient(colors: [primary.opacity(0.42), Color.indigo.opacity(0.16), .clear])
        ctx.fill(
            Path(ellipseIn: auraRect),
            with: .radialGradient(auraGradient, center: CGPoint(x: cx, y: cy), startRadius: baseR * 0.15, endRadius: auraRadius)
        )

        // 2. Acoustic pulse ripples
        if state == "speaking" || state == "listening" || state == "thinking" || visionActive {
            for k in 0..<2 {
                let rawP = (t * 0.45 + Double(k) * 0.5).truncatingRemainder(dividingBy: 1.0)
                let p = rawP < 0 ? rawP + 1.0 : rawP
                let rr = baseR * (1.02 + p * 0.50)
                let rRect = CGRect(x: cx - rr, y: cy - rr, width: rr * 2.0, height: rr * 2.0)
                ctx.stroke(Path(ellipseIn: rRect), with: .color(primary.opacity((1.0 - p) * 0.55)), lineWidth: max(1.0, 2.8 - p * 1.8))
            }
        }

        // 3. Rotating emerald/cyan Live Vision Halo ring
        if visionActive {
            let haloR = baseR * 1.18
            let hRect = CGRect(x: cx - haloR, y: cy - haloR, width: haloR * 2.0, height: haloR * 2.0)
            let ang = t * 1.4
            let sx = cx + cos(ang) * haloR
            let sy = cy + sin(ang) * haloR
            let ex = cx - cos(ang) * haloR
            let ey = cy - sin(ang) * haloR
            let haloGrad = Gradient(colors: [Color(red: 0.06, green: 0.73, blue: 0.51), Color(red: 0.22, green: 0.74, blue: 0.97), Color.indigo.opacity(0.4)])
            ctx.stroke(Path(ellipseIn: hRect), with: .linearGradient(haloGrad, startPoint: CGPoint(x: sx, y: sy), endPoint: CGPoint(x: ex, y: ey)), lineWidth: 3.0)
        }

        // 4. Organic fluid wave layers
        let phase = t * (1.8 + energy * 3.4)
        let amp1 = 3.5 + energy * 12.0
        let amp2 = 2.2 + energy * 7.0
        let steps = 64

        for layer in 0..<3 {
            var path = Path()
            let layerD = Double(layer)
            let freq1 = 3.0 + layerD
            let phase1 = phase * (1.0 + layerD * 0.3)
            let phase2 = phase * 0.8
            let radiusOffset = layerD * 6.8

            for i in 0...steps {
                let angle = (Double(i) / Double(steps)) * Double.pi * 2.0
                let w1 = sin(angle * freq1 + phase1) * amp1
                let w2 = cos(angle * 2.0 - phase2) * amp2
                let r = baseR - radiusOffset + w1 + w2
                let pt = CGPoint(x: cx + cos(angle) * r, y: cy + sin(angle) * r)
                if i == 0 { path.move(to: pt) } else { path.addLine(to: pt) }
            }
            path.closeSubpath()

            let opacity: Double = layer == 0 ? 0.84 : (layer == 1 ? 0.44 : 0.26)
            let ringGradient = Gradient(colors: [primary.opacity(opacity), Color.indigo.opacity(opacity * 0.85)])
            ctx.fill(
                path,
                with: .linearGradient(
                    ringGradient,
                    startPoint: CGPoint(x: cx - baseR, y: cy - baseR),
                    endPoint: CGPoint(x: cx + baseR, y: cy + baseR)
                )
            )
        }

        // 5. Orbiting luminous particles when full-size
        if minSide >= 130.0 {
            for i in 0..<5 {
                let a = t * (0.7 + Double(i) * 0.12) + Double(i) * 1.256
                let dist = baseR * (1.24 + 0.12 * sin(t * 1.5 + Double(i)))
                let px = cx + cos(a) * dist
                let py = cy + sin(a) * dist
                let pr = 2.0 + Double(i % 3) * 0.8
                ctx.fill(Path(ellipseIn: CGRect(x: px - pr, y: py - pr, width: pr * 2.0, height: pr * 2.0)), with: .color(primary.opacity(0.75)))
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
                            .font(.system(size: compact ? 11.5 : 14, weight: .bold))
                            .tracking(1.6)
                            .foregroundColor(.white)
                            .shadow(color: .black.opacity(0.5), radius: 6)

                        if !compact && !subLabel.isEmpty {
                            Text(subLabel)
                                .font(.system(size: 10.5, weight: .medium))
                                .foregroundColor(Color(hex: 0xBAE6FD).opacity(0.85))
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
