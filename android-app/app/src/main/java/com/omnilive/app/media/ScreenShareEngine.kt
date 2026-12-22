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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * System-wide Android Screen Sharing Engine via MediaProjection:
 * - Auto-rotates VirtualDisplay & MediaCodec between Portrait and Landscape (games / videos)
 * - Mode 1 (MOSS-Live): Hardware MediaCodec VP8/H.264 stream emitting raw frames (0x06) synced to 16kHz audio samples
 * - Mode 2 (Gemini/Qwen/Fallback): VirtualDisplay -> ImageReader -> 1fps scaled JPEG bytes
 */
class ScreenShareEngine(
    private val context: Context,
    private val getCaptureSamples: () -> Long,
    private val onEncodedFrame: (captureSamples: Long, keyFrame: Boolean, encoded: ByteArray) -> Unit,
    private val onJpegFrame: (ByteArray) -> Unit,
    private val onStopped: () -> Unit,
    private val onStatsChanged: (modeLabel: String, fps: Int) -> Unit = { _, _ -> }
) {
    private val projectionManager =
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var codecThread: Thread? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val active = AtomicBoolean(false)
    private val pipelineActive = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)

    @Volatile private var lastJpegMs = 0L
    @Volatile private var configuredCodec: String? = null
    @Volatile private var configuredMaxLongSide = 720
    @Volatile private var configuredBitrateKbps = 600
    @Volatile private var configuredFps = 8
    @Volatile private var currentLandscape = false
    @Volatile var currentModeLabel: String = "屏幕共享"
        private set
    @Volatile var liveFps: Int = 0
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !active.get()) return
            val (w, h, _) = readRealScreenMetrics()
            val isLand = w > h
            if (isLand != currentLandscape) {
                Log.i(TAG, "ScreenShare orientation changed -> ${if (isLand) "landscape" else "portrait"} (${w}x${h}), reconfiguring stream")
                mainHandler.postDelayed({
                    if (active.get()) reconfigurePipeline()
                }, 220L)
            }
        }
    }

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
        configuredCodec = videoCodec
        configuredMaxLongSide = maxLongSide.coerceIn(320, 960)
        configuredBitrateKbps = bitrateKbps.coerceIn(250, 1200)
        configuredFps = fps.coerceIn(2, 12)
        active.set(true)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (active.get()) {
                    stop()
                    onStopped()
                }
            }
        }, mainHandler)

        displayManager.registerDisplayListener(displayListener, mainHandler)
        return reconfigurePipeline()
    }

    private fun readRealScreenMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            return Triple(b.width().coerceAtLeast(360), b.height().coerceAtLeast(360), density)
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Triple(dm.widthPixels.coerceAtLeast(360), dm.heightPixels.coerceAtLeast(360), dm.densityDpi)
    }

    @Synchronized
    private fun reconfigurePipeline(): String {
        val mp = projection ?: return currentModeLabel
        stopPipelineOnly()

        val (rawW, rawH, density) = readRealScreenMetrics()
        currentLandscape = rawW > rawH
        val scale = minOf(1f, configuredMaxLongSide.toFloat() / maxOf(rawW, rawH).toFloat())
        val width = ((rawW * scale).toInt() / 16 * 16).coerceAtLeast(256)
        val height = ((rawH * scale).toInt() / 16 * 16).coerceAtLeast(256)
        pipelineActive.set(true)

        val vc = configuredCodec
        if (!vc.isNullOrBlank()) {
            val mime = when (vc.lowercase()) {
                "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
                "vp9" -> MediaFormat.MIMETYPE_VIDEO_VP9
                "h264", "avc" -> MediaFormat.MIMETYPE_VIDEO_AVC
                else -> null
            }
            if (mime != null && startMediaCodecStream(mp, mime, width, height, density, configuredBitrateKbps, configuredFps)) {
                val orient = if (currentLandscape) "横屏" else "竖屏"
                currentModeLabel = "全屏实时流 · ${vc.uppercase()} $orient"
                Log.i(TAG, "ScreenShare started: $currentModeLabel (${width}x${height} @${configuredFps}fps)")
                onStatsChanged(currentModeLabel, configuredFps)
                return currentModeLabel
            }
        }

        startJpegStream(mp, width, height, density)
        currentModeLabel = "全屏共享 · JPEG 1fps"
        onStatsChanged(currentModeLabel, 1)
        return currentModeLabel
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
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val mc = MediaCodec.createEncoderByType(mime)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = mc.createInputSurface()
            mc.start()
            codec = mc
            frameCounter.set(0)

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
                var fpsWindowStart = System.currentTimeMillis()
                var fpsWindowCount = 0
                while (active.get() && pipelineActive.get()) {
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
                                        val total = frameCounter.incrementAndGet()
                                        if (total == 1 || total % 50 == 0) {
                                            Log.i(TAG, "Screen video stream frame #$total key=$isKey bytes=${payload.size}")
                                        }
                                        onEncodedFrame(getCaptureSamples(), isKey, payload)
                                        fpsWindowCount++
                                        val now = System.currentTimeMillis()
                                        if (now - fpsWindowStart >= 1500) {
                                            val calcFps = ((fpsWindowCount * 1000f) / (now - fpsWindowStart)).toInt().coerceAtLeast(1)
                                            liveFps = calcFps
                                            fpsWindowCount = 0
                                            fpsWindowStart = now
                                            mainHandler.post { onStatsChanged(currentModeLabel, calcFps) }
                                        }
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
        } catch (e: Exception) {
            Log.w(TAG, "ScreenShare MediaCodec failed: ${e.message}")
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

    private fun stopPipelineOnly() {
        pipelineActive.set(false)
        codecThread?.interrupt(); codecThread = null
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching {
            codec?.stop()
            codec?.release()
        }; codec = null
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { bgThread?.quitSafely() }; bgThread = null
        bgHandler = null
        liveFps = 0
    }

    fun stop() {
        active.set(false)
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        stopPipelineOnly()
        runCatching { projection?.stop() }; projection = null
    }

    companion object {
        private const val TAG = "OmniLive"
    }
}
