#if os(iOS)
import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation
import UIKit
import VideoToolbox

/// Hardware Apple VideoToolbox H.264 Annex-B real-time encoder for iOS (MOSS-Live 0x05 camera & 0x06 screen).
public final class H264StreamEncoder {
    private var session: VTCompressionSession?
    private let width: Int
    private let height: Int
    private let fps: Int
    private let bitrateKbps: Int
    private var frameIndex: Int64 = 0
    private var sentFirstKeyFrame = false
    private let onEncodedFrame: (Bool, Data) -> Void
    private let lock = NSLock()

    public init(
        width: Int,
        height: Int,
        fps: Int = 8,
        bitrateKbps: Int = 600,
        onEncodedFrame: @escaping (Bool, Data) -> Void
    ) {
        self.width = max(256, (width / 16) * 16)
        self.height = max(256, (height / 16) * 16)
        self.fps = max(2, min(12, fps))
        self.bitrateKbps = max(250, min(1200, bitrateKbps))
        self.onEncodedFrame = onEncodedFrame
        setupSession()
    }

    private func setupSession() {
        var sess: VTCompressionSession?
        let refcon = Unmanaged.passUnretained(self).toOpaque()
        let callback: VTCompressionOutputCallback = { outputCallbackRefCon, _, status, _, sampleBuffer in
            guard status == noErr,
                  let refcon = outputCallbackRefCon,
                  let sbuf = sampleBuffer,
                  CMSampleBufferDataIsReady(sbuf) else { return }
            let encoder = Unmanaged<H264StreamEncoder>.fromOpaque(refcon).takeUnretainedValue()
            encoder.handleEncodedSample(sbuf)
        }

        let err = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: Int32(width),
            height: Int32(height),
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: nil,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: callback,
            refcon: refcon,
            compressionSessionOut: &sess
        )
        guard err == noErr, let s = sess else { return }

        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_Baseline_AutoLevel)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: fps * 2))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: fps))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bitrateKbps * 1000))
        VTCompressionSessionPrepareToEncodeFrames(s)
        self.session = s
    }

    public var isReady: Bool { session != nil }

    public func encode(pixelBuffer: CVPixelBuffer, forceKeyFrame: Bool = false) {
        lock.lock()
        guard let sess = session else {
            lock.unlock()
            return
        }
        let pts = CMTime(value: frameIndex, timescale: CMTimeScale(fps))
        let dur = CMTime(value: 1, timescale: CMTimeScale(fps))
        let forceKey = forceKeyFrame || frameIndex == 0 || (frameIndex % Int64(fps * 2) == 0)
        frameIndex += 1
        lock.unlock()

        let frameProps: CFDictionary? = forceKey
            ? ([kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary)
            : nil
        VTCompressionSessionEncodeFrame(
            sess,
            imageBuffer: pixelBuffer,
            presentationTimeStamp: pts,
            duration: dur,
            frameProperties: frameProps,
            sourceFrameRefcon: nil,
            infoFlagsOut: nil
        )
    }

    public func encode(image: UIImage, forceKeyFrame: Bool = false) {
        guard let pb = makePixelBuffer(from: image, width: width, height: height) else { return }
        encode(pixelBuffer: pb, forceKeyFrame: forceKeyFrame)
    }

    private func handleEncodedSample(_ sbuf: CMSampleBuffer) {
        var isKey = true
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sbuf, createIfNecessary: false) as? [[CFString: Any]],
           let first = attachments.first,
           let notSync = first[kCMSampleAttachmentKey_NotSync] as? Bool {
            isKey = !notSync
        }

        if !sentFirstKeyFrame && !isKey { return }

        var annexB = Data()
        let startCode = Data([0x00, 0x00, 0x00, 0x01])

        // Prepend SPS + PPS NAL units before every IDR keyframe per Annex-B streaming spec
        if isKey, let desc = CMSampleBufferGetFormatDescription(sbuf) {
            var spsPtr: UnsafePointer<UInt8>?
            var spsSize: Int = 0
            if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(desc, parameterSetIndex: 0, parameterSetPointerOut: &spsPtr, parameterSetSizeOut: &spsSize, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr,
               let p = spsPtr, spsSize > 0 {
                annexB.append(startCode)
                annexB.append(p, count: spsSize)
            }
            var ppsPtr: UnsafePointer<UInt8>?
            var ppsSize: Int = 0
            if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(desc, parameterSetIndex: 1, parameterSetPointerOut: &ppsPtr, parameterSetSizeOut: &ppsSize, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr,
               let p = ppsPtr, ppsSize > 0 {
                annexB.append(startCode)
                annexB.append(p, count: ppsSize)
            }
        }

        guard let blockBuf = CMSampleBufferGetDataBuffer(sbuf) else { return }
        var totalLen: Int = 0
        var dataPtr: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(blockBuf, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &totalLen, dataPointerOut: &dataPtr) == noErr,
              let raw = dataPtr else { return }

        var offset = 0
        while offset + 4 <= totalLen {
            let b0 = UInt32(UInt8(bitPattern: raw[offset]))
            let b1 = UInt32(UInt8(bitPattern: raw[offset + 1]))
            let b2 = UInt32(UInt8(bitPattern: raw[offset + 2]))
            let b3 = UInt32(UInt8(bitPattern: raw[offset + 3]))
            let nalLen = Int((b0 << 24) | (b1 << 16) | (b2 << 8) | b3)
            offset += 4
            if nalLen <= 0 || offset + nalLen > totalLen { break }
            annexB.append(startCode)
            let u8Ptr = UnsafeRawPointer(raw.advanced(by: offset)).assumingMemoryBound(to: UInt8.self)
            annexB.append(u8Ptr, count: nalLen)
            offset += nalLen
        }

        if !annexB.isEmpty {
            sentFirstKeyFrame = true
            onEncodedFrame(isKey, annexB)
        }
    }

    private func makePixelBuffer(from image: UIImage, width: Int, height: Int) -> CVPixelBuffer? {
        var pbOut: CVPixelBuffer?
        let attrs: [CFString: Any] = [
            kCVPixelBufferCGImageCompatibilityKey: true,
            kCVPixelBufferCGBitmapContextCompatibilityKey: true
        ]
        guard CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_32BGRA, attrs as CFDictionary, &pbOut) == kCVReturnSuccess,
              let pb = pbOut else { return nil }

        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }
        guard let base = CVPixelBufferGetBaseAddress(pb),
              let cgImage = image.cgImage else { return nil }
        let bytesPerRow = CVPixelBufferGetBytesPerRow(pb)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
        guard let ctx = CGContext(
            data: base,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: bytesPerRow,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ) else { return nil }
        ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))
        return pb
    }

    public func stop() {
        lock.lock()
        let sess = session
        session = nil
        lock.unlock()
        if let s = sess {
            VTCompressionSessionInvalidate(s)
        }
    }

    deinit {
        stop()
    }
}
#endif
