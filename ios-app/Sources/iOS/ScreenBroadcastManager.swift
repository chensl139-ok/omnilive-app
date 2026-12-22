#if os(iOS)
import Combine
import Foundation
import ReplayKit
import SwiftUI
import UIKit

/// Bridges frames written by the ReplayKit Broadcast Upload Extension (via App Group)
/// into the live OmniLive call:
/// - MOSS-Live 1.1: Real-time VideoToolbox H.264 stream (0x06) with automatic portrait/landscape adaptation
/// - Gemini Live / Qwen-Omni: Continuous JPEG visual frames
public final class ScreenBroadcastManager: ObservableObject {
    public static let appGroupId = "group.com.omnilive.app"
    public static let latestFrameFilename = "latest_screen_frame.jpg"

    @Published public private(set) var isSharing = false
    @Published public private(set) var liveFps = 0
    @Published public private(set) var modeLabel = "全屏共享"

    private var timer: Timer?
    private var lastModified: Date?
    private var enableH264 = false
    private var encoder: H264StreamEncoder?
    private var encodedLandscape: Bool?
    private var maxLongSide = 640
    private var bitrateKbps = 600
    private var fpsWindowStart: TimeInterval = 0
    private var fpsWindowCount = 0

    public var getCaptureSamples: (() -> UInt64)?
    public var onSharingStateChanged: ((Bool, Bool) -> Void)? // (isSharing, usesH264)
    public var onScreenEncodedFrame: ((UInt64, Bool, Data) -> Void)?
    public var onScreenJpegFrame: ((Data) -> Void)?

    public func startListening(enableH264Stream: Bool = true, maxLongSide: Int = 640, bitrateKbps: Int = 600) {
        stopListening()
        self.enableH264 = enableH264Stream
        self.maxLongSide = max(320, min(720, maxLongSide))
        self.bitrateKbps = max(250, min(1200, bitrateKbps))
        self.fpsWindowStart = Date().timeIntervalSince1970
        self.fpsWindowCount = 0
        timer = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in
            self?.pollFrame()
        }
    }

    public func stopListening() {
        timer?.invalidate()
        timer = nil
        encoder?.stop()
        encoder = nil
        encodedLandscape = nil
        if isSharing {
            DispatchQueue.main.async {
                self.isSharing = false
                self.liveFps = 0
                self.onSharingStateChanged?(false, self.enableH264)
            }
        }
    }

    private func pollFrame() {
        guard let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: Self.appGroupId) else { return }
        let fileUrl = container.appendingPathComponent(Self.latestFrameFilename)
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: fileUrl.path),
              let mod = attrs[.modificationDate] as? Date else {
            if isSharing { setSharing(false) }
            return
        }
        let age = Date().timeIntervalSince(mod)
        if age > 4.0 {
            if isSharing { setSharing(false) }
            return
        }
        if !isSharing {
            setSharing(true)
        }
        if lastModified != mod, let data = try? Data(contentsOf: fileUrl), !data.isEmpty {
            lastModified = mod
            if enableH264, let img = UIImage(data: data) {
                encodeScreenFrame(img)
            } else {
                onScreenJpegFrame?(data)
                bumpFps(label: "全屏共享 · JPEG")
            }
        }
    }

    private func setSharing(_ active: Bool) {
        if !active {
            encoder?.stop()
            encoder = nil
            encodedLandscape = nil
        }
        DispatchQueue.main.async {
            self.isSharing = active
            if !active { self.liveFps = 0 }
            self.onSharingStateChanged?(active, self.enableH264)
        }
    }

    private func encodeScreenFrame(_ img: UIImage) {
        let isLand = img.size.width > img.size.height
        if encoder == nil || encodedLandscape != isLand {
            encoder?.stop()
            let scale = min(1.0, CGFloat(maxLongSide) / max(1, max(img.size.width, img.size.height)))
            let w = max(256, (Int(img.size.width * scale) / 16) * 16)
            let h = max(256, (Int(img.size.height * scale) / 16) * 16)
            encodedLandscape = isLand
            let orientLabel = isLand ? "横屏" : "竖屏"
            let enc = H264StreamEncoder(width: w, height: h, fps: 4, bitrateKbps: bitrateKbps) { [weak self] isKey, bytes in
                guard let self = self else { return }
                let samples = self.getCaptureSamples?() ?? 0
                self.onScreenEncodedFrame?(samples, isKey, bytes)
                self.bumpFps(label: "全屏实时流 · H264 \(orientLabel)")
            }
            if enc.isReady { encoder = enc }
        }
        encoder?.encode(image: img)
    }

    private func bumpFps(label: String) {
        fpsWindowCount += 1
        let now = Date().timeIntervalSince1970
        if now - fpsWindowStart >= 1.5 {
            let calc = max(1, Int(round(Double(fpsWindowCount) / (now - fpsWindowStart))))
            fpsWindowCount = 0
            fpsWindowStart = now
            DispatchQueue.main.async {
                self.modeLabel = label
                self.liveFps = calc
            }
        }
    }
}

public struct BroadcastPickerButton: UIViewRepresentable {
    public var extensionBundleId: String = "com.omnilive.app.BroadcastExtension"

    public func makeUIView(context: Context) -> RPSystemBroadcastPickerView {
        let picker = RPSystemBroadcastPickerView(frame: CGRect(x: 0, y: 0, width: 44, height: 44))
        picker.preferredExtension = extensionBundleId
        picker.showsMicrophoneButton = false
        for sub in picker.subviews {
            if let btn = sub as? UIButton {
                btn.imageView?.tintColor = .systemCyan
            }
        }
        return picker
    }

    public func updateUIView(_ uiView: RPSystemBroadcastPickerView, context: Context) {}
}
#endif
