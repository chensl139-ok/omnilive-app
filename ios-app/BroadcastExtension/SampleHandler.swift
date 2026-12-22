import CoreImage
import CoreMedia
import ReplayKit
import UIKit

/// System-wide iPhone ReplayKit Broadcast Upload Extension.
/// Captures memory-safe scaled screen frames (~3.5fps) across ALL apps/games and hands them to
/// the main OmniLive app via App Group for real-time H.264 / JPEG visual understanding.
class SampleHandler: RPBroadcastSampleHandler {
    private let ciContext = CIContext(options: [.useSoftwareRenderer: false])
    private let appGroupId = "group.com.omnilive.app"
    private let filename = "latest_screen_frame.jpg"
    private var lastWriteTime: TimeInterval = 0

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        lastWriteTime = 0
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video else { return }
        let now = Date().timeIntervalSince1970
        guard now - lastWriteTime >= 0.28 else { return }
        lastWriteTime = now

        autoreleasepool {
            guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
            let ci = CIImage(cvPixelBuffer: pb)
            let extent = ci.extent
            let longest = max(extent.width, extent.height)
            let scale = min(1.0, 640.0 / max(1, longest))
            let scaledCi = scale < 1.0 ? ci.transformed(by: CGAffineTransform(scaleX: scale, y: scale)) : ci
            guard let cg = ciContext.createCGImage(scaledCi, from: scaledCi.extent) else { return }
            let img = UIImage(cgImage: cg)
            guard let jpeg = img.jpegData(compressionQuality: 0.68),
                  let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupId) else { return }

            let url = container.appendingPathComponent(filename)
            try? jpeg.write(to: url, options: .atomic)
        }
    }

    override func broadcastFinished() {
        if let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupId) {
            try? FileManager.default.removeItem(at: container.appendingPathComponent(filename))
        }
    }
}
