package com.omnilive.app.media

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.view.Surface
import android.view.TextureView
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Camera2 engine providing front/rear live preview, periodic JPEG visual frames
 * (for Gemini Live / Qwen-Omni), and 1-tap snapshot capture (for MOSS-Live / OpenAI / all).
 */
class CameraCaptureEngine(
    private val context: Context,
    private val textureView: TextureView,
    private val onJpegFrame: (ByteArray) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private val active = AtomicBoolean(false)
    @Volatile private var streamJpegEnabled = false
    @Volatile private var lastSentMs = 0L

    val isActive: Boolean get() = active.get()

    fun start(enableContinuousJpeg: Boolean) {
        stop()
        streamJpegEnabled = enableContinuousJpeg
        active.set(true)
        bgThread = HandlerThread("OmniCamera2").apply { start() }
        bgHandler = Handler(bgThread!!.looper)

        if (textureView.isAvailable) {
            openCamera()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (active.get()) openCamera()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    fun switchLens() {
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        if (active.get()) {
            val stream = streamJpegEnabled
            start(stream)
        }
    }

    fun captureSnapshotDataUrl(quality: Int = 78): String? {
        val bmp = textureView.bitmap ?: return null
        val scaled = scaleBitmap(bmp, 768)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== bmp) scaled.recycle()
        bmp.recycle()
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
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
        imageReader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (streamJpegEnabled && now - lastSentMs >= 950) {
                        lastSentMs = now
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

    private fun createPreviewSession(camera: CameraDevice) {
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(640, 480)
        val previewSurface = Surface(st)
        val targets = mutableListOf(previewSurface)
        imageReader?.surface?.let { targets.add(it) }

        runCatching {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!active.get()) return
                    captureSession = session
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                        imageReader?.surface?.let { if (streamJpegEnabled) addTarget(it) }
                    }
                    runCatching { session.setRepeatingRequest(req.build(), null, bgHandler) }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            }, bgHandler)
        }
    }

    fun stop() {
        active.set(false)
        runCatching { captureSession?.close() }; captureSession = null
        runCatching { cameraDevice?.close() }; cameraDevice = null
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { bgThread?.quitSafely() }; bgThread = null
        bgHandler = null
    }
}
