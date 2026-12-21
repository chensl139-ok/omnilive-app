import Foundation

public enum PcmResampler {
    /// Linear-interpolation resampler for signed 16-bit little-endian mono PCM.
    public static func resampleMonoPcm16(_ data: Data, from srcRate: Int, to dstRate: Int) -> Data {
        if data.isEmpty || srcRate == dstRate || srcRate <= 0 || dstRate <= 0 {
            return data
        }
        let usable = data.count - (data.count % 2)
        if usable <= 0 { return Data() }
        let nSrc = usable / 2
        var src = [Int16](repeating: 0, count: nSrc)
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            let ptr = base.assumingMemoryBound(to: UInt8.self)
            for i in 0..<nSrc {
                let lo = Int16(ptr[i * 2])
                let hi = Int16(ptr[i * 2 + 1]) << 8
                src[i] = Int16(bitPattern: UInt16(bitPattern: lo) | UInt16(bitPattern: hi))
            }
        }
        let nDst = max(1, Int((Double(nSrc) * Double(dstRate) / Double(srcRate)).rounded()))
        var out = Data(count: nDst * 2)
        let ratio = Double(srcRate) / Double(dstRate)
        let lastIdx = nSrc - 1
        out.withUnsafeMutableBytes { rawOut in
            guard let base = rawOut.baseAddress else { return }
            let ptr = base.assumingMemoryBound(to: UInt8.self)
            for i in 0..<nDst {
                let pos = Double(i) * ratio
                let idx = Int(pos)
                let val: Int
                if idx >= lastIdx {
                    val = Int(src[lastIdx])
                } else {
                    let frac = pos - Double(idx)
                    let interpolated = Double(src[idx]) + Double(Int(src[idx + 1]) - Int(src[idx])) * frac
                    val = min(32767, max(-32768, Int(interpolated.rounded())))
                }
                let u = UInt16(bitPattern: Int16(val))
                ptr[i * 2] = UInt8(u & 0xFF)
                ptr[i * 2 + 1] = UInt8((u >> 8) & 0xFF)
            }
        }
        return out
    }

    public static func computeRms(_ data: Data) -> Float {
        let usable = data.count - (data.count % 2)
        if usable <= 0 { return 0 }
        let samples = usable / 2
        var sumSq: Double = 0
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            let ptr = base.assumingMemoryBound(to: UInt8.self)
            for i in 0..<samples {
                let u = UInt16(ptr[i * 2]) | (UInt16(ptr[i * 2 + 1]) << 8)
                let s = Double(Int16(bitPattern: u)) / 32768.0
                sumSq += s * s
            }
        }
        return min(1.0, Float(sqrt(sumSq / Double(samples)) * 4.2))
    }
}
