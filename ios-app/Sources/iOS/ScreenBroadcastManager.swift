#if os(iOS)
import Foundation
import ReplayKit
import SwiftUI

/// Bridges frames written by the ReplayKit Broadcast Upload Extension (via App Group)
/// into the live OmniLive call, plus provides the native Apple RPSystemBroadcastPickerView.
public final class ScreenBroadcastManager: ObservableObject {
    public static let appGroupId = "group.com.omnilive.app"
    public static let latestFrameFilename = "latest_screen_frame.jpg"

    @Published public private(set) var isSharing = false
    private var timer: Timer?
    private var lastModified: Date?
    public var onScreenJpegFrame: ((Data) -> Void)?

    public func startListening() {
        stopListening()
        timer = Timer.scheduledTimer(withTimeInterval: 0.85, repeats: true) { [weak self] _ in
            self?.pollFrame()
        }
    }

    public func stopListening() {
        timer?.invalidate()
        timer = nil
        isSharing = false
    }

    private func pollFrame() {
        guard let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: Self.appGroupId) else { return }
        let fileUrl = container.appendingPathComponent(Self.latestFrameFilename)
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: fileUrl.path),
              let mod = attrs[.modificationDate] as? Date else {
            if isSharing { DispatchQueue.main.async { self.isSharing = false } }
            return
        }
        let age = Date().timeIntervalSince(mod)
        if age > 4.0 {
            if isSharing { DispatchQueue.main.async { self.isSharing = false } }
            return
        }
        if !isSharing {
            DispatchQueue.main.async { self.isSharing = true }
        }
        if lastModified != mod, let data = try? Data(contentsOf: fileUrl), !data.isEmpty {
            lastModified = mod
            onScreenJpegFrame?(data)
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
