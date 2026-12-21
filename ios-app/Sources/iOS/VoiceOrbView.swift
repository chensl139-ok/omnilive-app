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

    public var body: some View {
        TimelineView(.animation) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            let energy = Double(
                state == "speaking" ? max(0.28, outputLevel * 1.15) :
                state == "listening" ? max(0.20, inputLevel * 1.15) :
                (state == "connecting" || state == "thinking") ? 0.22 : 0.06
            )
            let primary: Color =
                state == "speaking" ? Color(red: 0.22, green: 0.74, blue: 0.97) :
                state == "listening" ? Color(red: 0.20, green: 0.83, blue: 0.60) :
                state == "connecting" ? Color.orange : accentColor

            ZStack {
                Canvas { ctx, size in
                    let cx = size.width / 2
                    let cy = size.height / 2
                    let baseR = min(size.width, size.height) * (0.29 + energy * 0.055)

                    // Outer aura
                    let auraRect = CGRect(x: cx - baseR * 1.5, y: cy - baseR * 1.5, width: baseR * 3.0, height: baseR * 3.0)
                    ctx.fill(
                        Path(ellipseIn: auraRect),
                        with: .radialGradient(
                            Gradient(colors: [primary.opacity(0.38), Color.indigo.opacity(0.14), .clear]),
                            center: CGPoint(x: cx, y: cy),
                            startRadius: baseR * 0.2,
                            endRadius: baseR * 1.5
                        )
                    )

                    // Organic wave rings
                    for layer in 0..<3 {
                        var path = Path()
                        let steps = 64
                        for i in 0...steps {
                            let angle = Double(i) / Double(steps) * .pi * 2
                            let phase = t * (1.8 + energy * 3.2)
                            let wobble = sin(angle * Double(3 + layer) + phase * (1.0 + Double(layer) * 0.3)) * (4.0 + energy * 12.0)
                                       + cos(angle * 2.0 - phase * 0.8) * (2.5 + energy * 7.0)
                            let r = baseR - Double(layer) * 7.5 + wobble
                            let pt = CGPoint(x: cx + cos(angle) * r, y: cy + sin(angle) * r)
                            if i == 0 { path.move(to: pt) } else { path.addLine(to: pt) }
                        }
                        path.closeSubpath()
                        let opacity = layer == 0 ? 0.82 : (layer == 1 ? 0.42 : 0.26)
                        ctx.fill(
                            path,
                            with: .linearGradient(
                                Gradient(colors: [primary.opacity(opacity), Color.indigo.opacity(opacity * 0.85)]),
                                startPoint: CGPoint(x: cx - baseR, y: cy - baseR),
                                endPoint: CGPoint(x: cx + baseR, y: cy + baseR)
                            )
                        )
                    }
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
