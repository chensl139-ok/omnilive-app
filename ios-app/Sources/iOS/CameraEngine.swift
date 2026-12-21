#if os(iOS)
import AVFoundation
import SwiftUI
import UIKit

/// Native iOS Camera2/AVCaptureSession preview + 1fps JPEG stream + 1-tap snapshot capture.
public final class CameraEngine: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    @Published public private(set) var isActive = false
    @Published public private(set) var usingFrontCamera = false

    public let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "com.omnilive.camera")
    private let ciContext = CIContext()
    private var latestImage: UIImage?
    private var lastFrameSentAt: TimeInterval = 0
    private var streamJpegEnabled = false
    public var onJpegFrame: ((Data) -> Void)?

    public func start(streamJpeg: Bool) {
        streamJpegEnabled = streamJpeg
        queue.async { [weak self] in
            self?.configureSession(front: self?.usingFrontCamera ?? false)
            self?.session.startRunning()
            DispatchQueue.main.async { self?.isActive = true }
        }
    }

    public func switchCamera() {
        let next = !usingFrontCamera
        DispatchQueue.main.async { self.usingFrontCamera = next }
        queue.async { [weak self] in
            self?.configureSession(front: next)
        }
    }

    public func captureSnapshotDataUrl() -> String? {
        guard let img = latestImage, let jpeg = resizedJpeg(img, maxSide: 768, quality: 0.78) else { return nil }
        return "data:image/jpeg;base64,\(jpeg.base64EncodedString())"
    }

    public func stop() {
        queue.async { [weak self] in
            if self?.session.isRunning == true {
                self?.session.stopRunning()
            }
            DispatchQueue.main.async { self?.isActive = false }
        }
    }

    private func configureSession(front: Bool) {
        session.beginConfiguration()
        session.sessionPreset = .vga640x480
        session.inputs.forEach { session.removeInput($0) }
        session.outputs.forEach { session.removeOutput($0) }

        let pos: AVCaptureDevice.Position = front ? .front : .back
        if let dev = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: pos),
           let input = try? AVCaptureDeviceInput(device: dev),
           session.canAddInput(input) {
            session.addInput(input)
        }

        let out = AVCaptureVideoDataOutput()
        out.alwaysDiscardsLateVideoFrames = true
        out.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        out.setSampleBufferDelegate(self, queue: queue)
        if session.canAddOutput(out) { session.addOutput(out) }
        if let conn = out.connection(with: .video), conn.isVideoOrientationSupported {
            conn.videoOrientation = .portrait
        }
        session.commitConfiguration()
    }

    public func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let ci = CIImage(cvPixelBuffer: pb)
        guard let cg = ciContext.createCGImage(ci, from: ci.extent) else { return }
        let img = UIImage(cgImage: cg)
        latestImage = img

        if streamJpegEnabled {
            let now = Date().timeIntervalSince1970
            if now - lastFrameSentAt >= 0.95 {
                lastFrameSentAt = now
                if let jpeg = resizedJpeg(img, maxSide: 640, quality: 0.72) {
                    onJpegFrame?(jpeg)
                }
            }
        }
    }

    private func resizedJpeg(_ img: UIImage, maxSide: CGFloat, quality: CGFloat) -> Data? {
        let longest = max(img.size.width, img.size.height)
        let scale = min(1.0, maxSide / max(1, longest))
        let target = CGSize(width: img.size.width * scale, height: img.size.height * scale)
        let renderer = UIGraphicsImageRenderer(size: target)
        let scaled = renderer.image { _ in img.draw(in: CGRect(origin: .zero, size: target)) }
        return scaled.jpegData(compressionQuality: quality)
    }
}

public struct CameraPreviewView: UIViewRepresentable {
    public let session: AVCaptureSession

    public func makeUIView(context: Context) -> PreviewUIView {
        let v = PreviewUIView()
        v.videoPreviewLayer.session = session
        v.videoPreviewLayer.videoGravity = .resizeAspectFill
        return v
    }

    public func updateUIView(_ uiView: PreviewUIView, context: Context) {}

    public final class PreviewUIView: UIView {
        public override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        public var videoPreviewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    }
}
#endif
