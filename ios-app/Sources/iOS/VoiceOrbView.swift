#if os(iOS)
import AVKit
import SwiftUI

public struct VoiceOrbView: View {
    public let state: String
    public let accentColor: Color
    public let inputLevel: Float
    public let outputLevel: Float

    private var label: String {
        switch state {
        case "connecting": return "连接中"
        case "ready": return "在线"
        case "listening": return "聆听中"
        case "thinking": return "思考中"
        case "speaking": return "回复中"
        case "closing": return "挂断中"
        default: return "LIVE"
        }
    }

    private var currentEnergy: Double {
        switch state {
        case "speaking": return Double(max(0.28, outputLevel * 1.15))
        case "listening": return Double(max(0.20, inputLevel * 1.15))
        case "connecting", "thinking": return 0.22
        default: return 0.06
        }
    }

    private var primaryColor: Color {
        switch state {
        case "speaking": return Color(red: 0.22, green: 0.74, blue: 0.97)
        case "listening": return Color(red: 0.20, green: 0.83, blue: 0.60)
        case "connecting": return .orange
        default: return accentColor
        }
    }

    private func drawOrb(ctx: inout GraphicsContext, size: CGSize, t: TimeInterval, energy: Double, primary: Color) {
        let cx = Double(size.width) * 0.5
        let cy = Double(size.height) * 0.5
        let minSide = Double(min(size.width, size.height))
        let baseR = minSide * (0.29 + energy * 0.055)

        let auraRadius = baseR * 1.5
        let auraRect = CGRect(x: cx - auraRadius, y: cy - auraRadius, width: auraRadius * 2.0, height: auraRadius * 2.0)
        let auraGradient = Gradient(colors: [primary.opacity(0.38), Color.indigo.opacity(0.14), .clear])
        ctx.fill(
            Path(ellipseIn: auraRect),
            with: .radialGradient(
                auraGradient,
                center: CGPoint(x: cx, y: cy),
                startRadius: baseR * 0.2,
                endRadius: auraRadius
            )
        )

        let phase = t * (1.8 + energy * 3.2)
        let amp1 = 4.0 + energy * 12.0
        let amp2 = 2.5 + energy * 7.0
        let steps = 64

        for layer in 0..<3 {
            var path = Path()
            let layerD = Double(layer)
            let freq1 = 3.0 + layerD
            let phase1 = phase * (1.0 + layerD * 0.3)
            let phase2 = phase * 0.8
            let radiusOffset = layerD * 7.5

            for i in 0...steps {
                let angle = (Double(i) / Double(steps)) * Double.pi * 2.0
                let w1 = sin(angle * freq1 + phase1) * amp1
                let w2 = cos(angle * 2.0 - phase2) * amp2
                let r = baseR - radiusOffset + w1 + w2
                let pt = CGPoint(x: cx + cos(angle) * r, y: cy + sin(angle) * r)
                if i == 0 {
                    path.move(to: pt)
                } else {
                    path.addLine(to: pt)
                }
            }
            path.closeSubpath()

            let opacity: Double = layer == 0 ? 0.82 : (layer == 1 ? 0.42 : 0.26)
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
    }

    public var body: some View {
        let energy = currentEnergy
        let primary = primaryColor
        return TimelineView(.animation) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            ZStack {
                Canvas { ctx, size in
                    var mutableCtx = ctx
                    drawOrb(ctx: &mutableCtx, size: size, t: t, energy: energy, primary: primary)
                }

                Text(label)
                    .font(.system(size: 13, weight: .bold))
                    .tracking(2)
                    .foregroundColor(.white)
                    .shadow(color: .black.opacity(0.5), radius: 6)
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
