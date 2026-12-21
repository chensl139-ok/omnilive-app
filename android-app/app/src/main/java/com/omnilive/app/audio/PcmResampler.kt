package com.omnilive.app.audio

import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object PcmResampler {
    fun resampleMonoPcm16(pcmBytes: ByteArray, srcRate: Int, dstRate: Int): ByteArray {
        if (pcmBytes.isEmpty() || srcRate == dstRate || srcRate <= 0 || dstRate <= 0) return pcmBytes
        val usable = pcmBytes.size - (pcmBytes.size % 2)
        if (usable <= 0) return ByteArray(0)
        val nSrc = usable / 2
        val src = ShortArray(nSrc)
        for (i in 0 until nSrc) {
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt() shl 8
            src[i] = (lo or hi).toShort()
        }
        val nDst = maxOf(1, (nSrc.toDouble() * dstRate / srcRate).roundToInt())
        val out = ByteArray(nDst * 2)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val lastIdx = nSrc - 1
        for (i in 0 until nDst) {
            val pos = i * ratio
            val idx = pos.toInt()
            val sample = if (idx >= lastIdx) {
                src[lastIdx].toInt()
            } else {
                val frac = pos - idx
                (src[idx] + (src[idx + 1] - src[idx]) * frac).roundToInt().coerceIn(-32768, 32767)
            }
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun computeRms(pcmBytes: ByteArray): Float {
        val usable = pcmBytes.size - (pcmBytes.size % 2)
        if (usable <= 0) return 0f
        val samples = usable / 2
        var sumSq = 0.0
        for (i in 0 until samples) {
            val lo = pcmBytes[i * 2].toInt() and 0xFF
            val hi = pcmBytes[i * 2 + 1].toInt() shl 8
            val s = ((lo or hi).toShort()).toDouble() / 32768.0
            sumSq += s * s
        }
        return min(1f, (sqrt(sumSq / samples) * 4.2).toFloat())
    }
}
