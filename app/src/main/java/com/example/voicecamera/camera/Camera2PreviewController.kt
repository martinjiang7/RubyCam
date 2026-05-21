package com.example.voicecamera.camera

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.TextureView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Camera2 idle pipeline: **TEMPLATE_PREVIEW** on [TextureView] and JPEG [ImageReader] for still
 * capture. Person detection samples the [TextureView] in the activity ([PreviewFramePersonAnalyzer]).
 * Must [pauseForRecording] before [Camera2VideoRecorder] opens the same camera id.
 */
class Camera2PreviewController(
    private val activity: AppCompatActivity,
    private val textureView: TextureView,
) {
    data class Config(
        val cameraId: String,
        val previewSize: Size,
        val jpegSize: Size = DEFAULT_JPEG_SIZE,
    )

    interface StillCaptureCallback {
        fun onCaptured(jpegBytes: ByteArray)

        fun onError(message: String)
    }

    private val cameraThread = HandlerThread(TAG).also { it.start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val openCloseLock = Semaphore(1)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CaptureSession? = null
    private var previewSurface: Surface? = null
    private var activeConfig: Config? = null

    private var bufferSize: Size = Size(DEFAULT_PREVIEW_WIDTH, DEFAULT_PREVIEW_HEIGHT)
    private var sensorOrientation: Int = 0
    private var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    private var fitCenter: Boolean = true

    private var jpegReader: ImageReader? = null
    private var pendingStillCallback: StillCaptureCallback? = null

    private var torchOn: Boolean = false
    private var hasFlashUnit: Boolean = false

    /** Fired on the main thread after idle preview session is configured and transform applied. */
    var onPreviewStreaming: (() -> Unit)? = null

    private val pendingFrameCallbacks = mutableListOf<() -> Unit>()

    private val displayManager =
        activity.getSystemService(android.content.Context.DISPLAY_SERVICE) as DisplayManager
    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == activityDisplay().displayId) {
                    scheduleTransformApply()
                }
            }
        }

    init {
        textureView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surfaceTexture: SurfaceTexture,
                    w: Int,
                    h: Int,
                ) {
                    surfaceTexture.setDefaultBufferSize(bufferSize.width, bufferSize.height)
                    previewSurface = Surface(surfaceTexture)
                    openPreviewIfConfigured()
                }

                override fun onSurfaceTextureSizeChanged(
                    surfaceTexture: SurfaceTexture,
                    w: Int,
                    h: Int,
                ) {
                    scheduleTransformApply()
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                    pauseImmediately()
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                    if (pendingFrameCallbacks.isEmpty()) return
                    val callbacks = pendingFrameCallbacks.toList()
                    pendingFrameCallbacks.clear()
                    callbacks.forEach { it() }
                }
            }
        textureView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            scheduleTransformApply()
        }
        textureView.surfaceTexture?.let {
            it.setDefaultBufferSize(bufferSize.width, bufferSize.height)
            previewSurface = Surface(it)
        }
        displayManager.registerDisplayListener(displayListener, Handler(activity.mainLooper))
    }

    fun setFitCenter(fit: Boolean) {
        fitCenter = fit
        scheduleTransformApply()
    }

    /** Re-applies the TextureView matrix after layout size changes (e.g. aspect-mode toggle). */
    fun refreshTransform() {
        scheduleTransformApply()
    }

    /** Runs [action] on the main thread after the next composited preview frame. */
    fun runAfterNextPreviewFrame(action: () -> Unit) {
        activity.runOnUiThread { pendingFrameCallbacks.add(action) }
    }

    fun configure(config: Config) {
        activeConfig = config
        bufferSize = config.previewSize
        textureView.surfaceTexture?.setDefaultBufferSize(config.previewSize.width, config.previewSize.height)
        val ch = obtainCharacteristics(config.cameraId)
        if (ch != null) {
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing =
                ch.get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_BACK
            hasFlashUnit =
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        scheduleTransformApply()
        openPreviewIfConfigured()
    }

    fun captureStill(callback: StillCaptureCallback) {
        cameraHandler.post {
            if (pendingStillCallback != null) {
                activity.runOnUiThread {
                    callback.onError("Capture already in progress")
                }
                return@post
            }
            val session = captureSession?.session
            val device = cameraDevice
            val jpegSurface = jpegReader?.surface
            if (session == null || device == null || jpegSurface == null) {
                activity.runOnUiThread { callback.onError("Camera not ready") }
                return@post
            }
            pendingStillCallback = callback
            try {
                val req =
                    device
                        .createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                        .apply {
                            previewSurface?.let { addTarget(it) }
                            addTarget(jpegSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())
                            if (torchOn && hasFlashUnit) {
                                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                            }
                        }
                        .build()
                session.capture(
                    req,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: android.hardware.camera2.CaptureFailure,
                        ) {
                            deliverStillError("Capture failed")
                        }
                    },
                    cameraHandler,
                )
            } catch (e: Exception) {
                Log.e(TAG, "captureStill failed", e)
                deliverStillError(e.message ?: "Capture failed")
            }
        }
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        cameraHandler.post { applyTorchToPreview() }
    }

    fun hasFlash(): Boolean = hasFlashUnit

    /** Rotation degrees for [InputImage] / ML Kit when sampling [textureView]. */
    fun previewDetectionRotation(): Int =
        Camera2TextureViewTransform.previewRotationDegrees(
            sensorOrientation,
            Camera2TextureViewTransform.surfaceRotationToDegrees(activityDisplay().rotation),
            lensFacing,
        )

    /**
     * Returns a [Surface] backed by this [TextureView] at [size]. Caller must [Surface.release]
     * when the record session ends (before [configure] resumes idle preview).
     */
    fun createRecordingPreviewSurface(size: Size): Surface? {
        val st = textureView.surfaceTexture ?: return null
        st.setDefaultBufferSize(size.width, size.height)
        return Surface(st)
    }

    fun pauseForRecording(andThen: Runnable) {
        cameraHandler.post {
            pauseImmediately()
            activity.runOnUiThread(andThen)
        }
    }

    fun pauseImmediately() {
        try {
            captureSession?.session?.close()
        } catch (_: Throwable) {
        }
        captureSession = null
        releaseReadersQuietly()
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
        if (openCloseLock.availablePermits() == 0) {
            openCloseLock.release()
        }
    }

    fun shutdown() {
        displayManager.unregisterDisplayListener(displayListener)
        pauseImmediately()
        cameraThread.quitSafely()
    }

    private fun openPreviewIfConfigured() {
        val cfg = activeConfig ?: return
        val surf = previewSurface ?: return
        cameraHandler.post { openPreviewSession(cfg, surf) }
    }

    @SuppressLint("MissingPermission")
    private fun openPreviewSession(config: Config, surface: Surface) {
        pauseImmediately()
        val manager =
            activity.getSystemService(android.content.Context.CAMERA_SERVICE) as CameraManager
        val ch = manager.getCameraCharacteristics(config.cameraId)
        sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        lensFacing =
            ch.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        hasFlashUnit = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        setupJpegReader(config.jpegSize)

        try {
            if (!openCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "openPreviewSession lock timeout")
                return
            }
        } catch (_: InterruptedException) {
            return
        }

        try {
            manager.openCamera(
                config.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        createPreviewSession(camera, surface)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Preview disconnected")
                        pauseImmediately()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Preview camera error=$error")
                        pauseImmediately()
                    }
                },
                cameraHandler,
            )
        } catch (e: Exception) {
            Log.e(TAG, "openCamera preview failed", e)
            if (openCloseLock.availablePermits() == 0) {
                openCloseLock.release()
            }
        }
    }

    private fun createPreviewSession(device: CameraDevice, previewOut: Surface) {
        val outputs = mutableListOf<Surface>(previewOut)
        jpegReader?.surface?.let { outputs.add(it) }

        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = CaptureSession(session, outputs)
                    startPreviewRepeating(session)
                    notifyPreviewStreaming()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    Log.e(TAG, "Preview configure failed — retry preview-only (no JPEG)")
                    if (jpegReader != null) {
                        releaseJpegQuietly()
                        createPreviewSession(device, previewOut)
                    } else {
                        pauseImmediately()
                        notifyPreviewRebindFinished()
                    }
                }
            }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outConfigs = outputs.map { OutputConfiguration(it) }
                device.createCaptureSession(
                    SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        outConfigs,
                        { c -> cameraHandler.post(c) },
                        callback,
                    ),
                )
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(outputs, callback, cameraHandler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession preview", e)
            pauseImmediately()
        }
    }

    private fun startPreviewRepeating(session: CameraCaptureSession) {
        val device = cameraDevice ?: return
        try {
            val req =
                device
                    .createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    .apply {
                        captureSession?.surfaces?.forEach { addTarget(it) }
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        applyTorch(this)
                    }
                    .build()
            session.setRepeatingRequest(req, null, cameraHandler)
            Log.i(TAG, "Idle preview streaming cameraId=${device.id} buffer=${bufferSize.width}x${bufferSize.height}")
        } catch (e: Exception) {
            Log.e(TAG, "preview repeating request failed", e)
            pauseImmediately()
        }
    }

    private fun applyTorchToPreview() {
        val session = captureSession?.session ?: return
        val device = cameraDevice ?: return
        try {
            val req =
                device
                    .createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    .apply {
                        captureSession?.surfaces?.forEach { addTarget(it) }
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        applyTorch(this)
                    }
                    .build()
            session.setRepeatingRequest(req, null, cameraHandler)
        } catch (e: Exception) {
            Log.w(TAG, "applyTorchToPreview failed", e)
        }
    }

    private fun applyTorch(builder: CaptureRequest.Builder) {
        if (torchOn && hasFlashUnit) {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        } else {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }
    }

    private fun setupJpegReader(size: Size) {
        releaseJpegQuietly()
        val reader =
            ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        reader.setOnImageAvailableListener({ r ->
            val image =
                try {
                    r.acquireLatestImage()
                } catch (_: IllegalStateException) {
                    null
                }
            if (image == null) {
                deliverStillError("Empty JPEG")
                return@setOnImageAvailableListener
            }
            try {
                val bytes = imageToJpegBytes(image)
                val cb = pendingStillCallback
                pendingStillCallback = null
                if (cb != null) {
                    activity.runOnUiThread { cb.onCaptured(bytes) }
                }
            } catch (e: Exception) {
                deliverStillError(e.message ?: "JPEG read failed")
            } finally {
                try {
                    image.close()
                } catch (_: Throwable) {
                }
            }
        }, cameraHandler)
        jpegReader = reader
    }

    private fun deliverStillError(message: String) {
        val cb = pendingStillCallback
        pendingStillCallback = null
        if (cb != null) {
            activity.runOnUiThread { cb.onError(message) }
        }
    }

    private fun imageToJpegBytes(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    private fun computeJpegOrientation(): Int =
        Camera2TextureViewTransform.previewRotationDegrees(
            sensorOrientation,
            Camera2TextureViewTransform.surfaceRotationToDegrees(activityDisplay().rotation),
            lensFacing,
        )

    private fun releaseReadersQuietly() {
        releaseJpegQuietly()
    }

    private fun releaseJpegQuietly() {
        try {
            jpegReader?.close()
        } catch (_: Throwable) {
        }
        jpegReader = null
        pendingStillCallback = null
    }

    private fun scheduleTransformApply() {
        activity.runOnUiThread { applyTransformIfReady() }
    }

    private fun applyTransformIfReady(retryCount: Int = 0) {
        if (textureView.width <= 0 || textureView.height <= 0) {
            if (retryCount < 12) {
                textureView.post { applyTransformIfReady(retryCount + 1) }
            } else {
                Log.w(TAG, "transform skipped: view still 0x0 after retries")
            }
            return
        }
        Camera2TextureViewTransform.apply(
            textureView,
            bufferSize,
            sensorOrientation,
            lensFacing,
            activityDisplay(),
            fitCenter = fitCenter,
        )
    }

    private fun notifyPreviewStreaming() {
        activity.runOnUiThread {
            textureView.doOnLayout {
                applyTransformIfReady()
                onPreviewStreaming?.invoke()
            }
        }
    }

    /** Restores UI after a failed aspect/camera rebind (e.g. fade-out waiting for stream). */
    private fun notifyPreviewRebindFinished() {
        activity.runOnUiThread {
            onPreviewStreaming?.invoke()
        }
    }

    private fun activityDisplay(): Display =
        activity.display ?: @Suppress("DEPRECATION") activity.windowManager.defaultDisplay

    private fun obtainCharacteristics(cameraId: String): CameraCharacteristics? =
        try {
            val mgr =
                activity.getSystemService(android.content.Context.CAMERA_SERVICE) as CameraManager
            mgr.getCameraCharacteristics(cameraId)
        } catch (_: Throwable) {
            null
        }

    /** Pick a HAL [SurfaceTexture] size close to [target] with [aspectRatio] (width/height). */
    fun pickPreviewSize(
        cameraId: String,
        target: Size,
        aspectRatio: Float,
    ): Size {
        val mgr =
            activity.getSystemService(android.content.Context.CAMERA_SERVICE) as CameraManager
        val map =
            mgr.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes =
            try {
                map?.getOutputSizes(SurfaceTexture::class.java)?.toList()
            } catch (_: Throwable) {
                null
            } ?: return target
        if (sizes.isEmpty()) return target

        fun aspectClose(s: Size): Boolean {
            if (s.height <= 0) return true
            val r = s.width.toFloat() / s.height
            return abs(r - aspectRatio) <= 0.03f ||
                abs(r - 1f / aspectRatio) <= 0.03f
        }

        val maxPixels = target.width.toLong() * target.height
        val pool =
            sizes
                .filter { aspectClose(it) }
                .filter { it.width.toLong() * it.height <= maxPixels * 2 }
                .ifEmpty { sizes.filter { aspectClose(it) }.ifEmpty { sizes } }

        val exact = pool.firstOrNull { it.width == target.width && it.height == target.height }
        if (exact != null) return exact
        return pool.minByOrNull {
            abs(it.width - target.width) + abs(it.height - target.height)
        } ?: target
    }

    private data class CaptureSession(
        val session: CameraCaptureSession,
        val surfaces: List<Surface>,
    )

    companion object {
        private const val TAG = "Cam2IdlePreview"
        private val DEFAULT_JPEG_SIZE = Size(1920, 1080)
        private const val DEFAULT_PREVIEW_WIDTH = 1920
        private const val DEFAULT_PREVIEW_HEIGHT = 1080
    }
}
