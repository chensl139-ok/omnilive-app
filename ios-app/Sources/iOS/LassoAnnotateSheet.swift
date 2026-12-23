#if os(iOS)
import PhotosUI
import SwiftUI
import UIKit

/// Mossdive-inspired iOS Circle-to-Ask (Lasso Annotation) Sheet:
/// - Accepts a live camera freeze frame OR lets the user pick any photo/screenshot from PhotosPicker
/// - User draws a glowing cyan lasso around any region of interest
/// - Composites the neon stroke + emerald bounding box + 2x zoomed corner inset on small regions,
///   then returns the annotated JPEG Data URL + normalized LassoBounds to LiveCallViewModel
public struct LassoAnnotateSheet: View {
    public let initialImage: UIImage?
    public let onSend: (_ dataUrl: String, _ bounds: LassoBounds, _ note: String) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var baseImage: UIImage?
    @State private var pickedItem: PhotosPickerItem?
    @State private var strokes: [[CGPoint]] = []
    @State private var currentStroke: [CGPoint] = []
    @State private var noteText: String = ""
    @State private var canvasSize: CGSize = .zero

    public init(initialImage: UIImage?, onSend: @escaping (String, LassoBounds, String) -> Void) {
        self.initialImage = initialImage
        self.onSend = onSend
        _baseImage = State(initialValue: initialImage)
    }

    private var allPoints: [(Double, Double)] {
        (strokes + [currentStroke]).flatMap { $0 }.map { (Double($0.x), Double($0.y)) }
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                if let img = baseImage {
                    GeometryReader { geo in
                        let fitted = aspectFitRect(imageSize: img.size, container: geo.size)
                        ZStack(alignment: .topLeading) {
                            Color.black
                            Image(uiImage: img)
                                .resizable()
                                .aspectRatio(contentMode: .fit)
                                .frame(width: fitted.width, height: fitted.height)
                                .position(x: fitted.midX, y: fitted.midY)

                            Canvas { ctx, _ in
                                for seg in strokes + [currentStroke] where seg.count >= 2 {
                                    var path = Path()
                                    path.move(to: seg[0])
                                    for pt in seg.dropFirst() { path.addLine(to: pt) }
                                    ctx.stroke(path, with: .color(.cyan.opacity(0.4)), style: StrokeStyle(lineWidth: 11, lineCap: .round, lineJoin: .round))
                                    ctx.stroke(path, with: .color(.cyan), style: StrokeStyle(lineWidth: 3.5, lineCap: .round, lineJoin: .round))
                                }
                                if let b = currentBounds(in: fitted) {
                                    let rect = CGRect(
                                        x: fitted.minX + b.left * fitted.width,
                                        y: fitted.minY + b.top * fitted.height,
                                        width: b.width * fitted.width,
                                        height: b.height * fitted.height
                                    )
                                    ctx.fill(Path(roundedRect: rect, cornerRadius: 10), with: .color(.mint.opacity(0.14)))
                                    ctx.stroke(Path(roundedRect: rect, cornerRadius: 10), with: .color(.mint), lineWidth: 2.2)
                                }
                            }
                            .gesture(
                                DragGesture(minimumDistance: 0)
                                    .onChanged { val in
                                        let clamped = CGPoint(
                                            x: min(max(val.location.x, fitted.minX), fitted.maxX),
                                            y: min(max(val.location.y, fitted.minY), fitted.maxY)
                                        )
                                        currentStroke.append(clamped)
                                    }
                                    .onEnded { _ in
                                        if !currentStroke.isEmpty {
                                            strokes.append(currentStroke)
                                            currentStroke = []
                                        }
                                    }
                            )
                        }
                        .onAppear { canvasSize = geo.size }
                        .onChange(of: geo.size) { canvasSize = $0 }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 16))
                    .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color.cyan.opacity(0.35), lineWidth: 1))
                    .padding(.horizontal, 14)

                    TextField("可选补充问题（不填也可直接开口问）...", text: $noteText)
                        .textFieldStyle(.plain)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(Color(red: 0.08, green: 0.12, blue: 0.21), in: RoundedRectangle(cornerRadius: 12))
                        .foregroundColor(.white)
                        .padding(.horizontal, 14)

                    HStack(spacing: 10) {
                        Button("重画") {
                            strokes.removeAll()
                            currentStroke.removeAll()
                        }
                        .font(.subheadline.bold())
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                        .background(Color.white.opacity(0.1), in: RoundedRectangle(cornerRadius: 14))
                        .foregroundColor(.white)

                        PhotosPicker(selection: $pickedItem, matching: .images) {
                            Text("换图")
                                .font(.subheadline.bold())
                                .padding(.horizontal, 16)
                                .padding(.vertical, 12)
                                .background(Color.white.opacity(0.1), in: RoundedRectangle(cornerRadius: 14))
                                .foregroundColor(.cyan)
                        }

                        Button {
                            let fitted = aspectFitRect(imageSize: img.size, container: canvasSize)
                            guard let bounds = currentBounds(in: fitted) else { return }
                            let url = renderAnnotatedJpegDataUrl(image: img, fitted: fitted, bounds: bounds)
                            dismiss()
                            onSend(url, bounds, noteText)
                        } label: {
                            Text("✨ 发给 AI 提问")
                                .font(.subheadline.bold())
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                                .background(allPoints.isEmpty ? Color.cyan.opacity(0.35) : Color.cyan, in: RoundedRectangle(cornerRadius: 14))
                                .foregroundColor(.black)
                        }
                        .disabled(allPoints.isEmpty)
                    }
                    .padding(.horizontal, 14)
                    .padding(.bottom, 12)
                } else {
                    Spacer()
                    VStack(spacing: 14) {
                        Image(systemName: "pencil.and.outline")
                            .font(.system(size: 44))
                            .foregroundColor(.cyan)
                        Text("选择相册截图或开启镜头后直接圈画提问")
                            .font(.subheadline)
                            .foregroundColor(.white.opacity(0.8))
                        PhotosPicker(selection: $pickedItem, matching: .images) {
                            Text("🖼️ 从相册选择图片 / 截屏")
                                .font(.headline)
                                .foregroundColor(.black)
                                .padding(.horizontal, 22)
                                .padding(.vertical, 13)
                                .background(Color.cyan, in: Capsule())
                        }
                    }
                    Spacer()
                }
            }
            .background(Color(red: 0.035, green: 0.05, blue: 0.1).ignoresSafeArea())
            .navigationTitle("✏️ 圈画提问 (Circle-to-Ask)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { dismiss() }
                }
            }
            .onChange(of: pickedItem) { item in
                guard let item else { return }
                Task {
                    if let data = try? await item.loadTransferable(type: Data.self),
                       let ui = UIImage(data: data) {
                        await MainActor.run {
                            baseImage = ui
                            strokes.removeAll()
                            currentStroke.removeAll()
                        }
                    }
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private func aspectFitRect(imageSize: CGSize, container: CGSize) -> CGRect {
        guard imageSize.width > 0, imageSize.height > 0, container.width > 0, container.height > 0 else {
            return CGRect(origin: .zero, size: container)
        }
        let scale = min(container.width / imageSize.width, container.height / imageSize.height)
        let w = imageSize.width * scale
        let h = imageSize.height * scale
        return CGRect(x: (container.width - w) / 2, y: (container.height - h) / 2, width: w, height: h)
    }

    private func currentBounds(in fitted: CGRect) -> LassoBounds? {
        guard fitted.width > 1, fitted.height > 1 else { return nil }
        let local = allPoints.map { ($0.0 - Double(fitted.minX), $0.1 - Double(fitted.minY)) }
        return LassoBounds.fromPoints(local, width: Double(fitted.width), height: Double(fitted.height))
    }

    private func renderAnnotatedJpegDataUrl(image: UIImage, fitted: CGRect, bounds: LassoBounds) -> String {
        let maxSide: CGFloat = 1080
        let scale = min(1.0, maxSide / max(image.size.width, image.size.height))
        let outSize = CGSize(width: max(1, image.size.width * scale), height: max(1, image.size.height * scale))
        let renderer = UIGraphicsImageRenderer(size: outSize)
        let rendered = renderer.image { ctx in
            image.draw(in: CGRect(origin: .zero, size: outSize))
            let cg = ctx.cgContext

            // Draw user strokes
            let sx = outSize.width / max(1, fitted.width)
            let sy = outSize.height / max(1, fitted.height)
            cg.setLineCap(.round)
            cg.setLineJoin(.round)
            for seg in strokes where seg.count >= 2 {
                cg.setStrokeColor(UIColor.systemCyan.cgColor)
                cg.setLineWidth(max(3, outSize.width * 0.005))
                cg.beginPath()
                cg.move(to: CGPoint(x: (seg[0].x - fitted.minX) * sx, y: (seg[0].y - fitted.minY) * sy))
                for pt in seg.dropFirst() {
                    cg.addLine(to: CGPoint(x: (pt.x - fitted.minX) * sx, y: (pt.y - fitted.minY) * sy))
                }
                cg.strokePath()
            }

            // Draw emerald highlight bounding box
            let box = CGRect(
                x: bounds.left * outSize.width,
                y: bounds.top * outSize.height,
                width: bounds.width * outSize.width,
                height: bounds.height * outSize.height
            )
            cg.setStrokeColor(UIColor.systemMint.cgColor)
            cg.setLineWidth(max(3, outSize.width * 0.0045))
            cg.stroke(box)
        }
        let jpeg = rendered.jpegData(compressionQuality: 0.85) ?? Data()
        return "data:image/jpeg;base64,\(jpeg.base64EncodedString())"
    }
}
#endif
