import Foundation
import Compression

/// ByteDance Volcengine Doubao v3 binary framing encoder/decoder (pure Swift + Apple Compression/zlib).
public enum DoubaoFrameCodec {
    public static func encodeFrame(
        messageType: UInt8,
        eventId: UInt32,
        payload: Data,
        sessionId: String? = nil,
        serialization: UInt8 = 1
    ) -> Data {
        // Send uncompressed (compression=0) for zero-overhead universal compatibility
        var out = Data()
        out.append((1 << 4) | 1)
        out.append((messageType << 4) | 0x04)
        out.append((serialization << 4) | 0x00)
        out.append(0x00)
        out.appendBigEndian(eventId)
        if let sid = sessionId, let sidData = sid.data(using: .utf8) {
            out.appendBigEndian(UInt32(sidData.count))
            out.append(sidData)
        }
        out.appendBigEndian(UInt32(payload.count))
        out.append(payload)
        return out
    }

    public struct DecodedFrame {
        public let messageType: UInt8
        public let eventId: Int
        public let serialization: UInt8
        public let payload: Data
        public let errorCode: Int?
    }

    public static func decodeFrame(_ data: Data) -> DecodedFrame? {
        guard data.count >= 4 else { return nil }
        let headerBytes = Int(data[0] & 0x0F) * 4
        let msgType = (data[1] >> 4) & 0x0F
        let flags = data[1] & 0x0F
        let serial = (data[2] >> 4) & 0x0F
        let comp = data[2] & 0x0F

        var offset = headerBytes
        func readUInt32() -> UInt32? {
            guard offset + 4 <= data.count else { return nil }
            let v = (UInt32(data[offset]) << 24) |
                    (UInt32(data[offset + 1]) << 16) |
                    (UInt32(data[offset + 2]) << 8) |
                    UInt32(data[offset + 3])
            offset += 4
            return v
        }

        if msgType == 15 {
            let errCode = Int(readUInt32() ?? 0)
            let len = Int(readUInt32() ?? 0)
            let raw = offset + len <= data.count ? data.subdata(in: offset..<(offset + len)) : Data()
            let body = (comp == 1) ? (gunzip(raw) ?? raw) : raw
            return DecodedFrame(messageType: msgType, eventId: -1, serialization: serial, payload: body, errorCode: errCode)
        }

        var evId = -1
        if (flags & 0x04) != 0, let eid = readUInt32() {
            evId = Int(eid)
            if evId != 50 && evId != 51, let sidLen = readUInt32() {
                offset = min(data.count, offset + Int(sidLen))
            }
        }
        let pLen = Int(readUInt32() ?? 0)
        let raw = offset + pLen <= data.count ? data.subdata(in: offset..<(offset + pLen)) : Data()
        let body = (comp == 1) ? (gunzip(raw) ?? raw) : raw
        return DecodedFrame(messageType: msgType, eventId: evId, serialization: serial, payload: body, errorCode: nil)
    }

    /// Minimal RFC 1952 GZIP decompressor using Apple's native Compression framework (raw DEFLATE).
    private static func gunzip(_ gzipData: Data) -> Data? {
        guard gzipData.count > 18, gzipData[0] == 0x1F, gzipData[1] == 0x8B else { return nil }
        let flags = gzipData[3]
        var idx = 10
        if (flags & 0x04) != 0, idx + 2 <= gzipData.count {
            let xlen = Int(gzipData[idx]) | (Int(gzipData[idx + 1]) << 8)
            idx += 2 + xlen
        }
        if (flags & 0x08) != 0 {
            while idx < gzipData.count && gzipData[idx] != 0 { idx += 1 }
            idx += 1
        }
        if (flags & 0x10) != 0 {
            while idx < gzipData.count && gzipData[idx] != 0 { idx += 1 }
            idx += 1
        }
        if (flags & 0x02) != 0 { idx += 2 }
        guard idx < gzipData.count - 8 else { return nil }
        let deflateSlice = gzipData.subdata(in: idx..<(gzipData.count - 8))
        let dstCapacity = max(4096, deflateSlice.count * 8)
        var dst = Data(count: dstCapacity)
        let decodedSize = deflateSlice.withUnsafeBytes { srcPtr -> Int in
            dst.withUnsafeMutableBytes { dstPtr -> Int in
                guard let s = srcPtr.baseAddress?.assumingMemoryBound(to: UInt8.self),
                      let d = dstPtr.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return 0 }
                return compression_decode_buffer(d, dstCapacity, s, deflateSlice.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard decodedSize > 0 else { return nil }
        dst.count = decodedSize
        return dst
    }
}

private extension Data {
    mutating func appendBigEndian(_ value: UInt32) {
        var be = value.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }
}
