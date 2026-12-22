package com.omnilive.app.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * System-wide Android Screen Sharing Engine via MediaProjection:
 * - Reads TRUE physical display rotation via DisplayManager (works even when MainActivity is portrait-locked!)
 * - Auto-rotates VirtualDisplay & MediaCodec between Portrait and Landscape (games / videos)
 * - Mode 1 (MOSS-Live): Hardware MediaCodec VP8/H.264 paced cleanly at target FPS (never floods 120fps!)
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
    private val appCtx = context.applicationContext
    private val projectionManager =
        appCtx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val displayManager =
        appCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var codecInputSurface: Surface? = null
    private var codecThread: Thread? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val active = AtomicBoolean(false)
    private val pipelineActive = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)

    @Volatile private var lastFramePushedMs = 0L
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

    private val rotationPoller = object : Runnable {
        override fun run() {
            if (!active.get()) return
            checkOrientationChange()
            mainHandler.postDelayed(this, 1200L)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !active.get()) return
            checkOrientationChange()
        }
    }

    private val pendingReconfigure = Runnable {
        if (active.get()) reconfigurePipeline()
    }

    private fun checkOrientationChange() {
        val (w, h, _) = readRealScreenMetrics()
        val isLand = w > h
        if (isLand != currentLandscape) {
            currentLandscape = isLand
            Log.i(TAG, "ScreenShare orientation changed -> ${if (isLand) "landscape" else "portrait"} (${w}x${h}), resizing VirtualDisplay")
            mainHandler.removeCallbacks(pendingReconfigure)
            mainHandler.postDelayed(pendingReconfigure, 220L)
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
        mainHandler.postDelayed(rotationPoller, 1200L)
        return reconfigurePipeline()
    }

    /**
     * Reads true physical display orientation directly from DisplayManager's DEFAULT_DISPLAY,
     * completely bypassing MainActivity's screenOrientation="portrait" lock!
     */
    private fun readRealScreenMetrics(): Triple<Int, Int, Int> {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val dm = DisplayMetrics()
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            val rot = display.rotation
            val isRotLandscape = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
            val shortSide = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(360)
            val longSide = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(360)
            val w = if (isRotLandscape) longSide else shortSide
            val h = if (isRotLandscape) shortSide else longSide
            return Triple(w, h, dm.densityDpi.coerceAtLeast(160))
        }
        val resDm = appCtx.resources.displayMetrics
        return Triple(
            resDm.widthPixels.coerceAtLeast(360),
            resDm.heightPixels.coerceAtLeast(360),
            resDm.densityDpi.coerceAtLeast(160)
        )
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

        if (startJpegStream(mp, width, height, density)) {
            currentModeLabel = "全屏共享 · JPEG 1fps"
            onStatsChanged(currentModeLabel, 1)
        }
        return currentModeLabel
    }

    /**
     * Android 14/15/16 strictly forbids calling MediaProjection#createVirtualDisplay more than once
     * per projection token. Reuse the single VirtualDisplay via resize() + surface swap on rotation!
     */
    private fun attachOrCreateVirtualDisplay(
        mp: MediaProjection,
        name: String,
        width: Int,
        height: Int,
        density: Int,
        surface: Surface,
        handler: Handler?
    ) {
        val existing = virtualDisplay
        if (existing != null) {
            existing.resize(width, height, density)
            existing.surface = surface
        } else {
            virtualDisplay = mp.createVirtualDisplay(
                name,
                width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, handler
            )
        }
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
                setFloat("max-fps-to-encoder", fps.toFloat())
                // Gentle 1s repeat heartbeat when screen is static; avoids doubling active 8fps frames!
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L)
            }
            val mc = MediaCodec.createEncoderByType(mime)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = mc.createInputSurface()
            mc.start()
            codec = mc
            codecInputSurface = inputSurface
            frameCounter.set(0)
            lastFramePushedMs = 0L

            // Pace VirtualDisplay frames cleanly at target FPS via ImageReader -> inputSurface.lockCanvas()
            // Prevents 120Hz displays from flooding 120fps into the WebSocket & starving ping/tool messages!
            val minIntervalMs = (1000L / fps.coerceAtLeast(1)).coerceAtLeast(115L)
            bgThread = HandlerThread("OmniScreenPacer").apply { start() }
            bgHandler = Handler(bgThread!!.looper)
            val dstRect = Rect(0, 0, width, height)
            val srcRect = Rect(0, 0, width, height)
            var reusableBmp: Bitmap? = null

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (!active.get() || !pipelineActive.get()) return@setOnImageAvailableListener
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastFramePushedMs < minIntervalMs) return@setOnImageAvailableListener
                        lastFramePushedMs = now

                        val plane = img.planes[0]
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val paddedWidth = width + (rowStride - pixelStride * width) / pixelStride
                        val bmp = reusableBmp?.takeIf { it.width == paddedWidth && it.height == height && !it.isRecycled }
                            ?: Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888).also {
                                reusableBmp?.recycle()
                                reusableBmp = it
                            }
                        plane.buffer.rewind()
                        bmp.copyPixelsFromBuffer(plane.buffer)

                        val surf = codecInputSurface ?: return@setOnImageAvailableListener
                        if (!surf.isValid) return@setOnImageAvailableListener
                        val canvas = runCatching { surf.lockCanvas(null) }.getOrNull() ?: return@setOnImageAvailableListener
                        try {
                            canvas.drawBitmap(bmp, srcRect, dstRect, null)
                        } finally {
                            runCatching { surf.unlockCanvasAndPost(canvas) }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "ScreenShare pacer frame error: ${e.message}")
                    } finally {
                        img.close()
                    }
                }, bgHandler)
            }

            attachOrCreateVirtualDisplay(
                mp, "OmniLiveScreen", width, height, density, imageReader!!.surface, bgHandler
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
                                        if (total == 1 || total % 40 == 0) {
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
                runCatching { reusableBmp?.recycle() }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "ScreenShare MediaCodec failed: ${e.message}")
            stopPipelineOnly()
            false
        }
    }

    private fun startJpegStream(mp: MediaProjection, width: Int, height: Int, density: Int): Boolean {
        return try {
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
            attachOrCreateVirtualDisplay(
                mp, "OmniLiveScreenJpeg", width, height, density, imageReader!!.surface, bgHandler
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "ScreenShare JPEG fallback failed: ${e.message}")
            stopPipelineOnly()
            false
        }
    }

    private fun stopPipelineOnly() {
        pipelineActive.set(false)
        codecThread?.interrupt(); codecThread = null
        // Detach surface WITHOUT releasing VirtualDisplay so Android 14/15/16 allows resize() on rotation!
        runCatching { virtualDisplay?.surface = null }
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { codecInputSurface?.release() }; codecInputSurface = null
        runCatching {
            codec?.stop()
            codec?.release()
        }; codec = null
        runCatching { bgThread?.quitSafely() }; bgThread = null
        bgHandler = null
        liveFps = 0
    }

    fun stop() {
        active.set(false)
        mainHandler.removeCallbacks(rotationPoller)
        mainHandler.removeCallbacks(pendingReconfigure)
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        stopPipelineOnly()
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching { projection?.stop() }; projection = null
    }

    companion object {
        private const val TAG = "OmniLive"
    }
}
