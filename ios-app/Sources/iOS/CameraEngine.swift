#if os(iOS)
import AVFoundation
import Combine
import SwiftUI
import UIKit

/// Native iOS Camera Engine with:
/// - Full-bleed front/rear AVCaptureSession preview + rear Torch flashlight toggle
/// - Hardware VideoToolbox H.264 real-time video stream (0x05) for MOSS-Live 1.1
/// - 1fps JPEG stream fallback (Gemini Live / Qwen-Omni) & high-res snapshot capture
public final class CameraEngine: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    @Published public private(set) var isActive = false
    @Published public private(set) var usingFrontCamera = false
    @Published public private(set) var isTorchOn = false
    @Published public private(set) var isStreamingVideo = false
    @Published public private(set) var modeLabel = "摄像头预览"
    @Published public private(set) var liveFps = 0

    public let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "com.omnilive.camera")
    private let ciContext = CIContext()
    private var latestImage: UIImage?
    private var encoder: H264StreamEncoder?
    private var targetFps = 8
    private var lastEncodedAt: TimeInterval = 0
    private var lastJpegSentAt: TimeInterval = 0
    private var streamJpegEnabled = false
    private var fpsWindowStart: TimeInterval = 0
    private var fpsWindowCount = 0

    public var getCaptureSamples: (() -> UInt64)?
    public var onEncodedFrame: ((UInt64, Bool, Data) -> Void)?
    public var onJpegFrame: ((Data) -> Void)?

    public func start(
        enableH264Stream: Bool,
        maxLongSide: Int = 640,
        bitrateKbps: Int = 600,
        fps: Int = 8,
        streamJpeg: Bool = false
    ) {
        stop()
        targetFps = max(2, min(12, fps))
        streamJpegEnabled = streamJpeg
        lastEncodedAt = 0
        lastJpegSentAt = 0
        fpsWindowStart = Date().timeIntervalSince1970
        fpsWindowCount = 0

        var h264Ready = false
        if enableH264Stream {
            let encH = max(320, min(640, (maxLongSide / 16) * 16))
            let encW = max(256, ((encH * 9 / 16) / 16) * 16)
            let enc = H264StreamEncoder(width: encW, height: encH, fps: targetFps, bitrateKbps: bitrateKbps) { [weak self] isKey, data in
                guard let self = self else { return }
                let samples = self.getCaptureSamples?() ?? 0
                self.onEncodedFrame?(samples, isKey, data)
                self.recordEncodedFrame()
            }
            if enc.isReady {
                encoder = enc
                h264Ready = true
            }
        }

        let label: String
        if h264Ready {
            label = "实时视觉流 · H264"
        } else if streamJpeg {
            label = "实时视觉流 · JPEG 1fps"
        } else {
            label = "摄像头预览 · 点「高清特写」"
        }
        DispatchQueue.main.async {
            self.isStreamingVideo = h264Ready
            self.modeLabel = label
            self.liveFps = h264Ready ? self.targetFps : (streamJpeg ? 1 : 0)
        }

        queue.async { [weak self] in
            guard let self = self else { return }
            self.configureSession(front: self.usingFrontCamera)
            self.session.startRunning()
            DispatchQueue.main.async { self.isActive = true }
        }
    }

    private func recordEncodedFrame() {
        fpsWindowCount += 1
        let now = Date().timeIntervalSince1970
        if now - fpsWindowStart >= 1.5 {
            let calc = max(1, Int(round(Double(fpsWindowCount) / (now - fpsWindowStart))))
            fpsWindowCount = 0
            fpsWindowStart = now
            DispatchQueue.main.async { self.liveFps = calc }
        }
    }

    public func switchCamera() {
        let next = !usingFrontCamera
        DispatchQueue.main.async {
            self.usingFrontCamera = next
            if next { self.isTorchOn = false }
        }
        queue.async { [weak self] in
            self?.configureSession(front: next)
        }
    }

    public func toggleTorch() {
        guard !usingFrontCamera else { return }
        let next = !isTorchOn
        queue.async { [weak self] in
            guard let dev = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
                  dev.hasTorch else { return }
            do {
                try dev.lockForConfiguration()
                dev.torchMode = next ? .on : .off
                dev.unlockForConfiguration()
                DispatchQueue.main.async { self?.isTorchOn = next }
            } catch {}
        }
    }

    public func captureLatestUIImage() -> UIImage? {
        latestImage
    }

    public func captureSnapshotDataUrl() -> String? {
        guard let img = latestImage, let jpeg = resizedJpeg(img, maxSide: 960, quality: 0.82) else { return nil }
        return "data:image/jpeg;base64,\(jpeg.base64EncodedString())"
    }

    public func stop() {
        encoder?.stop()
        encoder = nil
        queue.async { [weak self] in
            if let dev = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
               dev.hasTorch, dev.torchMode == .on {
                try? dev.lockForConfiguration()
                dev.torchMode = .off
                dev.unlockForConfiguration()
            }
            if self?.session.isRunning == true {
                self?.session.stopRunning()
            }
            DispatchQueue.main.async {
                self?.isActive = false
                self?.isTorchOn = false
                self?.isStreamingVideo = false
                self?.liveFps = 0
            }
        }
    }

    private func configureSession(front: Bool) {
        session.beginConfiguration()
        session.sessionPreset = .hd1280x720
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
        if let conn = out.connection(with: .video) {
            if conn.isVideoOrientationSupported {
                conn.videoOrientation = .portrait
            }
            if conn.isVideoMirroringSupported {
                conn.isVideoMirrored = front
            }
        }
        session.commitConfiguration()
    }

    public func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let now = Date().timeIntervalSince1970

        // 1. Hardware VideoToolbox H.264 real-time stream (MOSS-Live 0x05)
        if let enc = encoder {
            let interval = 1.0 / Double(targetFps)
            if now - lastEncodedAt >= interval * 0.92 {
                lastEncodedAt = now
                enc.encode(pixelBuffer: pb)
            }
        }

        // 2. Keep latest upright UIImage for snapshots or 1fps JPEG mode (Gemini/Qwen)
        if streamJpegEnabled || latestImage == nil || (now - lastJpegSentAt >= 0.95) {
            let ci = CIImage(cvPixelBuffer: pb)
            if let cg = ciContext.createCGImage(ci, from: ci.extent) {
                let img = UIImage(cgImage: cg)
                latestImage = img
                if streamJpegEnabled && encoder == nil && (now - lastJpegSentAt >= 0.95) {
                    lastJpegSentAt = now
                    if let jpeg = resizedJpeg(img, maxSide: 640, quality: 0.72) {
                        onJpegFrame?(jpeg)
                    }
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
