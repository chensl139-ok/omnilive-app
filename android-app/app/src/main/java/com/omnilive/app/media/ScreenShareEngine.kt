package com.omnilive.app.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * System-wide Android Screen Sharing Engine via MediaProjection:
 * - Mode 1 (MOSS-Live): Hardware MediaCodec VP8/H.264 stream emitting raw frames (0x06) synced to 16kHz audio samples
 * - Mode 2 (Gemini/Qwen/Fallback): VirtualDisplay -> ImageReader -> 1fps scaled JPEG bytes
 */
class ScreenShareEngine(
    private val context: Context,
    private val getCaptureSamples: () -> Long,
    private val onEncodedFrame: (captureSamples: Long, keyFrame: Boolean, encoded: ByteArray) -> Unit,
    private val onJpegFrame: (ByteArray) -> Unit,
    private val onStopped: () -> Unit
) {
    private val projectionManager =
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var codecThread: Thread? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val active = AtomicBoolean(false)
    @Volatile private var lastJpegMs = 0L

    val isActive: Boolean get() = active.get()

    fun createConsentIntent(): Intent = projectionManager.createScreenCaptureIntent()

    fun start(
        resultCode: Int,
        data: Intent,
        videoCodec: String?, // "vp8" | "h264" | null (jpeg mode)
        maxLongSide: Int = 720,
        bitrateKbps: Int = 600,
        fps: Int = 8
    ): String {
        stop()
        val mp = projectionManager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("未获取到屏幕共享授权")
        projection = mp
        active.set(true)

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val scale = minOf(1f, maxLongSide.toFloat() / maxOf(dm.widthPixels, dm.heightPixels).toFloat())
        val width = ((dm.widthPixels * scale).toInt() / 16 * 16).coerceAtLeast(256)
        val height = ((dm.heightPixels * scale).toInt() / 16 * 16).coerceAtLeast(256)
        val density = dm.densityDpi

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (active.get()) {
                    stop()
                    onStopped()
                }
            }
        }, null)

        // Try hardware MediaCodec VP8 / H.264 first when provider negotiated a codec (MOSS-Live 1.1)
        if (!videoCodec.isNullOrBlank()) {
            val mime = when (videoCodec.lowercase()) {
                "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
                "vp9" -> MediaFormat.MIMETYPE_VIDEO_VP9
                "h264", "avc" -> MediaFormat.MIMETYPE_VIDEO_AVC
                else -> null
            }
            if (mime != null && startMediaCodecStream(mp, mime, width, height, density, bitrateKbps, fps)) {
                return "全屏实时流 · ${videoCodec.uppercase()} (${width}×${height})"
            }
        }

        // Fallback / Gemini / Qwen 1fps JPEG mode
        startJpegStream(mp, width, height, density)
        return "全屏共享 · JPEG 1fps (${width}×${height})"
    }

    private fun startMediaCodecStream(
        mp: MediaProjection,
        mime: String,
        width: Int,
        height: Int,
        density: Int,
        bitrateKbps: Int,
        fps: Int
    ): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps.coerceIn(200, 1200) * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(2, 12))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
            }
            val mc = MediaCodec.createEncoderByType(mime)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = mc.createInputSurface()
            mc.start()
            codec = mc

            virtualDisplay = mp.createVirtualDisplay(
                "OmniLiveScreen",
                width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, null
            )

            codecThread = thread(name = "OmniScreenCodec") {
                val info = MediaCodec.BufferInfo()
                var csdPrefix: ByteArray? = null
                var sentFirst = false
                while (active.get()) {
                    val idx = try {
                        mc.dequeueOutputBuffer(info, 25_000)
                    } catch (_: Exception) {
                        break
                    }
                    if (idx >= 0) {
                        try {
                            val outBuf: ByteBuffer? = mc.getOutputBuffer(idx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)

                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (isConfig) {
                                    csdPrefix = bytes
                                } else {
                                    val payload = if (isKey && csdPrefix != null && mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                                        csdPrefix!! + bytes
                                    } else {
                                        bytes
                                    }
                                    if (!sentFirst && !isKey) {
                                        // Wait for initial keyframe per MOSS-Live spec
                                    } else {
                                        sentFirst = true
                                        onEncodedFrame(getCaptureSamples(), isKey, payload)
                                    }
                                }
                            }
                        } finally {
                            runCatching { mc.releaseOutputBuffer(idx, false) }
                        }
                    }
                }
            }
            true
        } catch (_: Exception) {
            runCatching { codec?.release() }
            codec = null
            false
        }
    }

    private fun startJpegStream(mp: MediaProjection, width: Int, height: Int, density: Int) {
        bgThread = HandlerThread("OmniScreenJpeg").apply { start() }
        bgHandler = Handler(bgThread!!.looper)
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastJpegMs < 950) return@setOnImageAvailableListener
                    lastJpegMs = now
                    val plane = img.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val bmp = Bitmap.createBitmap(
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888
                    )
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                    bmp.recycle()
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 72, out)
                    cropped.recycle()
                    onJpegFrame(out.toByteArray())
                } finally {
                    img.close()
                }
            }, bgHandler)
        }
        virtualDisplay = mp.createVirtualDisplay(
            "OmniLiveScreenJpeg",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, bgHandler
        )
    }

    fun stop() {
        active.set(false)
        codecThread?.interrupt(); codecThread = null
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching {
            codec?.stop()
            codec?.release()
        }; codec = null
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { projection?.stop() }; projection = null
        runCatching { bgThread?.quitSafely() }; bgThread = null
        bgHandler = null
    }
}
