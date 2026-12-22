package com.omnilive.app.media

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Real-time Native Camera2 Vision Engine:
 * - Aspect-ratio-preserving full-bleed front/rear preview + rear flashlight torch
 * - Hardware MediaCodec VP8 / H.264 continuous real-time stream (0x05) for MOSS-Live 1.1
 *   (draws upright, mirror-correct TextureView frames onto MediaCodec Surface at negotiated fps)
 * - Automatic 1fps JPEG visual stream fallback (Gemini Live / Qwen-Omni)
 * - 1-tap high-resolution snapshot capture for fine text / close-up inspection
 */
class CameraCaptureEngine(
    private val context: Context,
    private val textureView: TextureView,
    private val getCaptureSamples: () -> Long,
    private val onEncodedFrame: (captureSamples: Long, keyFrame: Boolean, encoded: ByteArray) -> Unit,
    private val onJpegFrame: (ByteArray) -> Unit,
    private val onStatsChanged: (modeLabel: String, fps: Int) -> Unit = { _, _ -> }
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSize: Size = Size(1280, 720)

    // Real-time MediaCodec encoder state
    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var feedThread: Thread? = null
    private var drainThread: Thread? = null

    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var torchEnabled = false
    private val active = AtomicBoolean(false)
    private val encoderRunning = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)

    @Volatile private var streamJpegEnabled = false
    @Volatile private var activeCodecName: String? = null
    @Volatile private var targetMaxLongSide = 640
    @Volatile private var targetBitrateKbps = 600
    @Volatile private var targetFps = 8
    @Volatile private var lastJpegSentMs = 0L
    @Volatile var currentModeLabel: String = "摄像头预览"
        private set
    @Volatile var liveFps: Int = 0
        private set

    val isActive: Boolean get() = active.get()
    val isFrontCamera: Boolean get() = lensFacing == CameraCharacteristics.LENS_FACING_FRONT
    val isTorchOn: Boolean get() = torchEnabled && !isFrontCamera
    val isStreamingVideo: Boolean get() = encoderRunning.get()

    fun start(
        videoCodec: String? = null,
        maxLongSide: Int = 640,
        bitrateKbps: Int = 600,
        fps: Int = 8,
        enableContinuousJpeg: Boolean = false
    ): String {
        stop()
        activeCodecName = videoCodec
        targetMaxLongSide = maxLongSide.coerceIn(320, 960)
        targetBitrateKbps = bitrateKbps.coerceIn(250, 1200)
        targetFps = fps.coerceIn(2, 12)
        streamJpegEnabled = enableContinuousJpeg
        torchEnabled = false
        active.set(true)

        bgThread = HandlerThread("OmniCamera2").apply { start() }
        bgHandler = Handler(bgThread!!.looper)

        // Start real-time hardware VP8/H.264 encoder when provider negotiated video stream (MOSS-Live 1.1)
        val startedStream = if (!videoCodec.isNullOrBlank()) {
            startMediaCodecStreamer(videoCodec, targetMaxLongSide, targetBitrateKbps, targetFps)
        } else {
            false
        }

        currentModeLabel = when {
            startedStream -> "实时视觉流 · ${videoCodec!!.uppercase()}"
            enableContinuousJpeg -> "实时视觉流 · JPEG 1fps"
            else -> "摄像头预览 · 点「高清特写」"
        }
        onStatsChanged(currentModeLabel, if (startedStream) targetFps else if (enableContinuousJpeg) 1 else 0)

        if (textureView.isAvailable) {
            openCamera()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (active.get()) openCamera()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    configureTransform(width, height)
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
        return currentModeLabel
    }

    fun switchLens() {
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            torchEnabled = false
        }
        if (active.get()) {
            // Reopen Camera2 seamlessly WITHOUT tearing down MediaCodec stream!
            closeCameraOnly()
            openCamera()
        }
    }

    fun toggleTorch(): Boolean {
        if (!active.get() || lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            torchEnabled = false
            return false
        }
        torchEnabled = !torchEnabled
        applyPreviewRequest()
        return torchEnabled
    }

    fun captureSnapshotDataUrl(quality: Int = 82): String? {
        val bmp = textureView.bitmap ?: return null
        val scaled = scaleBitmap(bmp, 960)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== bmp) scaled.recycle()
        bmp.recycle()
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }

    private fun startMediaCodecStreamer(
        requestedCodec: String,
        maxLongSide: Int,
        bitrateKbps: Int,
        fps: Int
    ): Boolean {
        val candidates = when (requestedCodec.lowercase()) {
            "vp8" -> listOf(MediaFormat.MIMETYPE_VIDEO_VP8, MediaFormat.MIMETYPE_VIDEO_AVC)
            "h264", "avc" -> listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_VP8)
            "vp9" -> listOf(MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_VIDEO_VP8)
            else -> listOf(MediaFormat.MIMETYPE_VIDEO_VP8)
        }

        // Upright portrait 9:16 video dimensions aligned to 16px (e.g., 368x640)
        val encH = (maxLongSide / 16 * 16).coerceIn(320, 720)
        val encW = ((encH * 9 / 16) / 16 * 16).coerceAtLeast(256)

        for (mime in candidates) {
            val ok = tryStartCodec(mime, encW, encH, bitrateKbps, fps)
            if (ok) {
                Log.i(TAG, "Camera real-time stream started: mime=$mime ${encW}x${encH} @${fps}fps ${bitrateKbps}kbps")
                return true
            }
        }
        Log.w(TAG, "Camera MediaCodec unavailable, falling back to preview/JPEG")
        return false
    }

    private fun tryStartCodec(mime: String, width: Int, height: Int, bitrateKbps: Int, fps: Int): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val mc = MediaCodec.createEncoderByType(mime)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = mc.createInputSurface()
            mc.start()
            codec = mc
            encoderSurface = surface
            encoderRunning.set(true)
            frameCounter.set(0)

            // Drain thread emits encoded VP8/H.264 frames synced to 16kHz audio samples
            drainThread = thread(name = "OmniCamDrain") {
                val info = MediaCodec.BufferInfo()
                var csdPrefix: ByteArray? = null
                var sentFirst = false
                var fpsWindowStart = System.currentTimeMillis()
                var fpsWindowCount = 0
                while (active.get() && encoderRunning.get()) {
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
                                        // Wait for first keyframe per MOSS-Live spec
                                    } else {
                                        sentFirst = true
                                        val total = frameCounter.incrementAndGet()
                                        if (total == 1 || total % 40 == 0) {
                                            Log.i(TAG, "Camera video stream frame #$total key=$isKey bytes=${payload.size}")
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

            // Feed thread captures upright TextureView frames at negotiated fps onto MediaCodec Surface
            val intervalMs = (1000L / fps.coerceIn(2, 12)).coerceAtLeast(80L)
            feedThread = thread(name = "OmniCamFeed") {
                val dstRect = Rect(0, 0, width, height)
                while (active.get() && encoderRunning.get()) {
                    val t0 = System.currentTimeMillis()
                    if (textureView.isAvailable) {
                        val bmp = runCatching { textureView.getBitmap(width, height) }.getOrNull()
                        if (bmp != null) {
                            runCatching {
                                val canvas: Canvas = surface.lockCanvas(null)
                                try {
                                    canvas.drawColor(Color.BLACK)
                                    canvas.drawBitmap(bmp, null, dstRect, null)
                                } finally {
                                    surface.unlockCanvasAndPost(canvas)
                                }
                            }
                            bmp.recycle()
                        }
                    }
                    val elapsed = System.currentTimeMillis() - t0
                    val sleepMs = (intervalMs - elapsed).coerceAtLeast(12L)
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "tryStartCodec($mime) failed: ${e.message}")
            stopEncoderOnly()
            false
        }
    }

    private fun scaleBitmap(src: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxSide) return src
        val ratio = maxSide.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (src.width * ratio).toInt().coerceAtLeast(64),
            (src.height * ratio).toInt().coerceAtLeast(64),
            true
        )
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val camId = selectCameraId() ?: return
        previewSize = pickBestPreviewSize(camId)
        mainHandler.post { configureTransform(textureView.width, textureView.height) }

        if (streamJpegEnabled && !encoderRunning.get()) {
            imageReader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (streamJpegEnabled && now - lastJpegSentMs >= 950) {
                            lastJpegSentMs = now
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            onJpegFrame(bytes)
                        }
                    } finally {
                        img.close()
                    }
                }, bgHandler)
            }
        }

        runCatching {
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!active.get()) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    createPreviewSession(camera)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "Camera2 error=$error")
                    camera.close()
                }
            }, bgHandler)
        }
    }

    private fun selectCameraId(): String? {
        val ids = runCatching { cameraManager.cameraIdList }.getOrNull() ?: return null
        for (id in ids) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == lensFacing) return id
        }
        return ids.firstOrNull()
    }

    private fun pickBestPreviewSize(camId: String): Size {
        val map = runCatching {
            cameraManager.getCameraCharacteristics(camId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        }.getOrNull() ?: return Size(1280, 720)
        val choices = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 720)
        // Prefer crisp ~1280x720 (16:9) so center-crop into 20:9 phone display looks crisp with minimal cropping
        return choices
            .filter { it.width in 640..1920 && it.height in 480..1080 }
            .minByOrNull { abs(it.width - 1280) + abs(it.height - 720) }
            ?: Size(1280, 720)
    }

    /** Center-crop aspect-ratio transform so Camera2 preview is never stretched on tall phone screens. */
    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val bufW = previewSize.height.toFloat() // sensor is rotated 90 deg in portrait
        val bufH = previewSize.width.toFloat()
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
        val bufRatio = bufW / bufH

        val scaleX: Float
        val scaleY: Float
        if (bufRatio > viewRatio) {
            scaleX = bufRatio / viewRatio
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewRatio / bufRatio
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
        textureView.setTransform(matrix)
    }

    private fun createPreviewSession(camera: CameraDevice) {
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(st)
        val targets = mutableListOf(previewSurface)
        imageReader?.surface?.let { targets.add(it) }

        runCatching {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!active.get()) return
                    captureSession = session
                    applyPreviewRequest(previewSurface)
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Camera preview session configure failed")
                }
            }, bgHandler)
        }
    }

    private fun applyPreviewRequest(existingSurface: Surface? = null) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = existingSurface ?: textureView.surfaceTexture?.let { Surface(it) } ?: return
        runCatching {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                imageReader?.surface?.let { if (streamJpegEnabled && !encoderRunning.get()) addTarget(it) }
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (torchEnabled && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                } else {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }
            session.setRepeatingRequest(req.build(), null, bgHandler)
        }
    }

    private fun closeCameraOnly() {
        runCatching { captureSession?.close() }; captureSession = null
        runCatching { cameraDevice?.close() }; cameraDevice = null
        runCatching { imageReader?.close() }; imageReader = null
    }

    private fun stopEncoderOnly() {
        encoderRunning.set(false)
        feedThread?.interrupt(); feedThread = null
        drainThread?.interrupt(); drainThread = null
        runCatching {
            codec?.stop()
            codec?.release()
        }; codec = null
        runCatching { encoderSurface?.release() }; encoderSurface = null
        liveFps = 0
    }

    fun stop() {
        active.set(false)
        torchEnabled = false
        stopEncoderOnly()
        closeCameraOnly()
        runCatching { bgThread?.quitSafely() }; bgThread = null
        bgHandler = null
    }

    companion object {
        private const val TAG = "OmniLive"
    }
}
