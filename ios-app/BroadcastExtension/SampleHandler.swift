import CoreImage
import CoreMedia
import ReplayKit
import UIKit

/// System-wide iPhone ReplayKit Broadcast Upload Extension.
/// Captures scaled JPEG screen frames across ALL apps and hands them to the main OmniLive app via App Group.
class SampleHandler: RPBroadcastSampleHandler {
    private let ciContext = CIContext()
    private let appGroupId = "group.com.omnilive.app"
    private let filename = "latest_screen_frame.jpg"
    private var lastWriteTime: TimeInterval = 0

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        lastWriteTime = 0
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video else { return }
        let now = Date().timeIntervalSince1970
        guard now - lastWriteTime >= 0.9 else { return }
        lastWriteTime = now

        guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let ci = CIImage(cvPixelBuffer: pb)
        guard let cg = ciContext.createCGImage(ci, from: ci.extent) else { return }
        let img = UIImage(cgImage: cg)

        let longest = max(img.size.width, img.size.height)
        let scale = min(1.0, 640.0 / max(1, longest))
        let target = CGSize(width: img.size.width * scale, height: img.size.height * scale)
        let renderer = UIGraphicsImageRenderer(size: target)
        let scaled = renderer.image { _ in img.draw(in: CGRect(origin: .zero, size: target)) }
        guard let jpeg = scaled.jpegData(compressionQuality: 0.72),
              let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupId) else { return }

        let url = container.appendingPathComponent(filename)
        try? jpeg.write(to: url, options: .atomic)
    }

    override func broadcastFinished() {
        if let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupId) {
            try? FileManager.default.removeItem(at: container.appendingPathComponent(filename))
        }
    }
}
