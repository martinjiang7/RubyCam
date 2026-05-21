package com.example.voicecamera.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.Image
import android.media.ImageReader
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Camera2 + MediaRecorder video-only path (no MediaRecorder audio — muxed via [com.example.voicecamera.VideoPcmAacMuxer]).
 * Targets max HAL size: CamcorderProfile 2160p when available, else explicit 3840×2160 or best 16:9.
 *
 * **v4.4 dual-stream:** when an [AnalysisFrameListener] is supplied to [startRecording] a second
 * low-res YUV [ImageReader] is added to the [android.hardware.camera2.params.SessionConfiguration]
 * and the capture request targets both surfaces. Used by back PERSON_AUTO so we keep UHD recording
 * while running ML Kit pose on a 640×480 stream — CameraX ImageAnalysis can't stay bound here
 * because the merged session would cap video at HD.
 *
 * **v4.6 embedded preview:** optional [Surface] (TextureView) at a HAL-picked low size so users
 * see a live preview during Camera2 record while [MediaRecorder] targets UHD/FHD independently.
 */
class Camera2VideoRecorder(context: Context) {

    private val appContext = context.applicationContext

    interface Callback {
        fun onRecordingStarted(config: VideoConfig)
        fun onRecordingStopped(path: String, success: Boolean, error: String?)
        fun onError(message: String)
    }

    /**
     * Receives YUV_420_888 frames from the secondary analysis stream while the main video stream
     * keeps encoding UHD. Called on a dedicated analyzer thread. Implementation MUST close the
     * [Image] when it is done with it (typically after ML Kit detector resolves).
     */
    fun interface AnalysisFrameListener {
        fun onFrame(image: Image, rotationDegrees: Int)
    }

    data class VideoConfig(
        val cameraId: String,
        val videoSize: Size,
        val profile: CamcorderProfile?,
        val useProfileOnly: Boolean,
        val bitrate: Int,
        val frameRate: Int,
        val orientationHint: Int,
        /** [CameraCharacteristics.SENSOR_ORIENTATION]; used when embedding PreviewView TextureView preview. */
        val sensorOrientation: Int,
        val sourceLabel: String,
        /** Non-null → add a concurrent low-res YUV stream for ML Kit analysis. */
        val analysisSize: Size? = null,
        /** HAL size for optional TextureView preview surface (decoupled from [videoSize]). */
        val previewSize: Size? = null,
    ) {
        override fun toString(): String {
            val analysisTag =
                analysisSize?.let { " +analysis ${it.width}x${it.height}" } ?: ""
            val previewTag =
                previewSize?.let { " +preview ${it.width}x${it.height}" } ?: ""
            return "${videoSize.width}x${videoSize.height} @$frameRate via $sourceLabel$analysisTag$previewTag"
        }
    }

    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var callback: Callback? = null
    private var outputFile: File? = null
    private var activeConfig: VideoConfig? = null
    private var isRecording = false

    /**
     * Single-shot fallback used if [createRecordSession] reports `onConfigureFailed` for the
     * primary [activeConfig]. v4.5 sets this for back PERSON_AUTO (primary = UHD + 640×480 YUV,
     * fallback = UHD record-only) so a HAL that refuses the dual-stream combination still
     * produces a UHD recording instead of silently aborting; auto-stop falls back to the
     * caller-side max-duration cap.
     */
    private var fallbackConfig: VideoConfig? = null

    /**
     * Optional [Surface] from the activity [android.view.TextureView]; not
     * released by this class. When a session refuses preview+record+analysis, we retry without it.
     */
    private var previewSurfaceExternal: Surface? = null

    /** Whether the next [createRecordSession] attaches [previewSurfaceExternal]. */
    private var includeEmbeddedPreviewSurface: Boolean = false

    private var analysisReader: ImageReader? = null
    private var analysisListener: AnalysisFrameListener? = null
    private var analysisOrientation: Int = 0
    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null

    private val cameraThread = HandlerThread("VoiceCamera-Camera2").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraOpenCloseLock = Semaphore(1)

    /**
     * [computeOrientationHint] normally reads [android.view.WindowManager.getDefaultDisplay] from
     * [appContext] (often the app's **global** default display during background resolve). Recording
     * is started from [com.example.voicecamera.MainActivity], whose window may disagree by 90° —
     * call [notifyDisplayRotationForNextResolve] on the UI thread immediately before [resolveVideoConfig].
     */
    private val orientationHintSeedLock = Any()
    private var displayRotationDegreesForNextResolve: Int? = null

    fun notifyDisplayRotationForNextResolve(surfaceRotationConstant: Int) {
        val deg = Camera2TextureViewTransform.surfaceRotationToDegrees(surfaceRotationConstant)
        synchronized(orientationHintSeedLock) {
            displayRotationDegreesForNextResolve = deg
        }
        Log.i(TAG, "[OrientationHintSeed] Surface.rotation=$surfaceRotationConstant -> queued degrees=$deg")
    }

    private fun takeDisplayRotationSeedOrNull(): Int? =
        synchronized(orientationHintSeedLock) {
            val x = displayRotationDegreesForNextResolve
            displayRotationDegreesForNextResolve = null
            x
        }

    fun setLensFacing(facing: Int) {
        lensFacing = facing
    }

    fun isRecording(): Boolean = isRecording

    private fun getCameraManager(): CameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun findCameraId(manager: CameraManager = getCameraManager()): String? {
        val want =
            if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
        for (id in manager.cameraIdList) {
            val facing =
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == want) return id
        }
        return null
    }

    fun resolveVideoConfig(
        manager: CameraManager = getCameraManager(),
        analysisRequest: Size? = null,
        aspectRatio: Float = 16f / 9f,
        tier: CaptureResolutionTier = CaptureResolutionTier.HIGHEST,
    ): VideoConfig? {
        val cameraId = findCameraId(manager) ?: return null
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map =
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val recSizes = map?.getOutputSizes(MediaRecorder::class.java) ?: emptyArray()
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        return resolveVideoConfig(
            cameraId,
            characteristics,
            recSizes,
            yuvSizes,
            analysisRequest,
            aspectRatio,
            tier,
        )
    }

    private fun resolveVideoConfig(
        cameraId: String,
        characteristics: CameraCharacteristics,
        recSizes: Array<Size>,
        yuvSizes: Array<Size> = emptyArray(),
        analysisRequest: Size? = null,
        aspectRatio: Float = 16f / 9f,
        tier: CaptureResolutionTier = CaptureResolutionTier.HIGHEST,
    ): VideoConfig? {
        val displayRotationSeed = takeDisplayRotationSeedOrNull()
        Log.i(
            TAG,
            "[OrientationHintSeed] consumed for resolve: " +
                (displayRotationSeed?.let { "degrees=$it" } ?: "null (will use app WM defaultDisplay)"),
        )
        Log.i(TAG, "Camera2: resolveVideoConfig aspectRatio=$aspectRatio tier=$tier cameraId=$cameraId")
        val targetUhd = Size(TARGET_UHD_WIDTH, TARGET_UHD_HEIGHT)
        var profile: CamcorderProfile? = null
        val useProfileOnly = false
        var sourceLabel = "StreamConfigurationMap"
        var videoSize: Size
        var bitrate = DEFAULT_BITRATE
        var frameRate = DEFAULT_FRAME_RATE

        val mode16x9 = aspectMatches(aspectRatio, 16f / 9f)

        if (tier != CaptureResolutionTier.HIGHEST) {
            val resolved =
                CaptureResolutionResolver.resolveVideoSize(
                    recSizes,
                    aspectRatio,
                    tier,
                    cameraId,
                    lensFacing,
                ) ?: run {
                    Log.e(TAG, "Camera2: no video size for tier=$tier cameraId=$cameraId")
                    return null
                }
            videoSize = resolved.size
            sourceLabel = resolved.sourceLabel
            profile = findCamcorderProfileForSize(cameraId, videoSize)
            if (profile != null) {
                bitrate = profile.videoBitRate.coerceAtLeast(DEFAULT_BITRATE / 2)
                frameRate = profile.videoFrameRate.coerceAtLeast(DEFAULT_FRAME_RATE)
                sourceLabel += " (CamcorderProfile hint)"
            } else {
                val qualityHint = CaptureResolutionResolver.profileQualityForSize(videoSize)
                if (qualityHint != null && hasCamcorderProfile(cameraId, qualityHint)) {
                    profile = getCamcorderProfile(cameraId, qualityHint)
                    bitrate = profile.videoBitRate.coerceAtLeast(DEFAULT_BITRATE / 2)
                    frameRate = profile.videoFrameRate.coerceAtLeast(DEFAULT_FRAME_RATE)
                }
            }
        } else if (mode16x9) {
            when {
                hasCamcorderProfile(cameraId, CamcorderProfile.QUALITY_2160P) -> {
                    profile = getCamcorderProfile(cameraId, CamcorderProfile.QUALITY_2160P)
                    videoSize = Size(profile.videoFrameWidth, profile.videoFrameHeight)
                    bitrate = profile.videoBitRate
                    frameRate = profile.videoFrameRate
                    sourceLabel = "CamcorderProfile.QUALITY_2160P"
                }
                recSizes.any { it == targetUhd } -> {
                    videoSize = targetUhd
                    sourceLabel = "setVideoSize 3840x2160 (HAL lists size, no 2160p profile)"
                }
                hasCamcorderProfile(cameraId, CamcorderProfile.QUALITY_HIGH) -> {
                    profile = getCamcorderProfile(cameraId, CamcorderProfile.QUALITY_HIGH)
                    videoSize = targetUhd
                    bitrate = maxOf(profile.videoBitRate, DEFAULT_BITRATE)
                    frameRate = profile.videoFrameRate.coerceAtLeast(DEFAULT_FRAME_RATE)
                    sourceLabel = "QUALITY_HIGH + setVideoSize 3840x2160"
                }
                else -> {
                    val picked = pickMaxAspect(recSizes, 16f / 9f) ?: pickLargest(recSizes)
                    if (picked == null) {
                        Log.e(TAG, "Camera2: no MediaRecorder output sizes cameraId=$cameraId")
                        return null
                    }
                    videoSize = picked
                    sourceLabel = "max 16:9 MediaRecorder size"
                }
            }
        } else {
            val picked = pickMaxAspect(recSizes, 4f / 3f)
            if (picked == null) {
                Log.e(
                    TAG,
                    "Camera2: no 4:3 MediaRecorder output sizes cameraId=$cameraId",
                )
                return null
            }
            videoSize = picked
            sourceLabel = "max 4:3 MediaRecorder size"
            profile = findCamcorderProfileForSize(cameraId, videoSize)
            if (profile != null) {
                bitrate = profile.videoBitRate.coerceAtLeast(DEFAULT_BITRATE / 2)
                frameRate = profile.videoFrameRate.coerceAtLeast(DEFAULT_FRAME_RATE)
                sourceLabel += " (CamcorderProfile hint)"
            }
        }

        if (!recSizes.any { it.width == videoSize.width && it.height == videoSize.height }) {
            val nearest =
                recSizes.minByOrNull {
                    abs(it.width - videoSize.width) + abs(it.height - videoSize.height)
                }
            if (nearest != null) {
                Log.w(
                    TAG,
                    "Camera2: ${videoSize.width}x${videoSize.height} not in HAL list; " +
                        "using nearest ${nearest.width}x${nearest.height}",
                )
                videoSize = nearest
                profile = null
                sourceLabel += " (nearest HAL)"
            } else if (recSizes.isEmpty()) {
                return null
            }
        }

        if (profile != null && !useProfileOnly) {
            bitrate = profile.videoBitRate.coerceAtLeast(DEFAULT_BITRATE / 2)
            frameRate = profile.videoFrameRate.coerceAtLeast(DEFAULT_FRAME_RATE)
        }

        if (CaptureResolutionResolver.FRONT_VIDEO_CAP_ENABLED &&
            lensFacing == CameraCharacteristics.LENS_FACING_FRONT
        ) {
            val capped = capFrontVideoSize(videoSize, profile, recSizes, sourceLabel, aspectRatio)
            videoSize = capped.first
            profile = capped.second
            sourceLabel = capped.third
        }

        val orientationHint = computeOrientationHint(characteristics, displayRotationSeed)
        val sensorOrient = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val analysisSize =
            if (analysisRequest != null) {
                pickAnalysisSize(yuvSizes, analysisRequest).also { picked ->
                    if (picked == null) {
                        Log.w(
                            TAG,
                            "Camera2: no YUV_420_888 output sizes; analysis stream skipped " +
                                "cameraId=$cameraId",
                        )
                    } else {
                        Log.i(
                            TAG,
                            "Camera2: analysis YUV target ${picked.width}x${picked.height} " +
                                "(requested ${analysisRequest.width}x${analysisRequest.height})",
                        )
                    }
                }
            } else {
                null
            }
        val scalerMap =
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val embeddedPreview = pickEmbeddedPreviewSize(scalerMap, videoSize)
        if (embeddedPreview != null) {
            Log.i(
                TAG,
                "Camera2: embedded preview size ${embeddedPreview.width}x${embeddedPreview.height} " +
                    "(recording ${videoSize.width}x${videoSize.height})",
            )
        }
        return VideoConfig(
            cameraId = cameraId,
            videoSize = videoSize,
            profile = profile,
            useProfileOnly = useProfileOnly,
            bitrate = bitrate,
            frameRate = frameRate,
            orientationHint = orientationHint,
            sensorOrientation = sensorOrient,
            sourceLabel = sourceLabel,
            analysisSize = analysisSize,
            previewSize = embeddedPreview,
        )
    }

    /**
     * Picks a [SurfaceTexture] size at or below [EMBEDDED_PREVIEW_MAX_PIXELS] whose **aspect ratio**
     * matches **encoded** [recording] pixels (handles swapped width/height for sensor vs stream).
     * Falls back to the largest budget size if HAL offers no usable match — logging a warning —
     * so session creation still succeeds.
     */
    private fun pickEmbeddedPreviewSize(map: StreamConfigurationMap?, recording: Size): Size? {
        if (map == null) return null
        val sizes =
            try {
                map.getOutputSizes(SurfaceTexture::class.java)
            } catch (_: Throwable) {
                null
            } ?: return null
        if (sizes.isEmpty()) return null
        val maxArea = EMBEDDED_PREVIEW_MAX_PIXELS.toLong()
        val under =
            sizes.filter { it.width.toLong() * it.height <= maxArea }
        val pool = if (under.isNotEmpty()) under else sizes.toList()

        fun aspectClose(s: Size): Boolean {
            val tol = 0.02f
            if (recording.height <= 0 || s.height <= 0) return false
            val gr = recording.width.toFloat() / recording.height
            val invR = recording.height.toFloat() / recording.width
            val gs = s.width.toFloat() / s.height
            return kotlin.math.abs(gs - gr) <= tol || kotlin.math.abs(gs - invR) <= tol
        }

        val matching = pool.filter(::aspectClose)
        if (matching.isEmpty()) {
            Log.w(
                TAG,
                "Camera2: no embedded preview HAL size matches recording aspect " +
                    "${recording.width}x${recording.height}; using largest TextureView fallback",
            )
        }
        val chosenPool = if (matching.isNotEmpty()) matching else pool
        return chosenPool.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun pickAnalysisSize(yuvSizes: Array<Size>, requested: Size): Size? {
        if (yuvSizes.isEmpty()) return null
        val maxPixels = requested.width.toLong() * requested.height
        val withinBudget =
            yuvSizes.filter { it.width.toLong() * it.height <= maxPixels }
        val exact =
            yuvSizes.firstOrNull { it.width == requested.width && it.height == requested.height }
        if (exact != null) return exact
        val pool = if (withinBudget.isNotEmpty()) withinBudget else yuvSizes.toList()
        return pool.maxByOrNull { it.width.toLong() * it.height }
    }

    /**
     * Starts a recording with [config]. If non-null, [fallback] is attempted **once** when
     * [CameraCaptureSession.StateCallback.onConfigureFailed] fires for the primary config — used
     * by callers that want a HAL-friendly downgrade (e.g. dual-stream → single-stream) without
     * losing the recording. The retry reuses the already-open [CameraDevice]; no second
     * `openCamera` round-trip is required.
     */
    fun startRecording(
        file: File,
        config: VideoConfig,
        cb: Callback,
        analyzer: AnalysisFrameListener? = null,
        fallback: VideoConfig? = null,
        previewSurface: Surface? = null,
    ) {
        if (isRecording) {
            cb.onError("Already recording")
            return
        }
        callback = cb
        outputFile = file
        activeConfig = config
        fallbackConfig = fallback
        previewSurfaceExternal = previewSurface
        includeEmbeddedPreviewSurface = previewSurface != null && config.previewSize != null
        analysisListener = if (config.analysisSize != null) analyzer else null
        analysisOrientation = config.orientationHint
        Log.i(
            TAG,
            "Camera2 startRecording config=$config" +
                (fallback?.let { " fallback=$it" } ?: " fallback=none") +
                " embeddedPreview=${includeEmbeddedPreviewSurface}",
        )
        cameraHandler.post {
            try {
                if (!cameraOpenCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                    postError("Camera open timeout")
                    return@post
                }
                setupMediaRecorder(file, config)
                if (config.analysisSize != null && analyzer != null) {
                    setupAnalysisReader(config.analysisSize)
                }
                openCameraAndSession(config)
            } catch (e: Exception) {
                Log.e(TAG, "Camera2 startRecording failed", e)
                cameraOpenCloseLock.release()
                releaseRecorderQuietly()
                releaseAnalysisQuietly()
                postError(e.message ?: "start failed")
            }
        }
    }

    fun stopRecording() {
        cameraHandler.post { stopRecordingInternal() }
    }

    fun release() {
        cameraHandler.post {
            if (isRecording) stopRecordingInternal()
            closeCamera()
            releaseRecorderQuietly()
            releaseAnalysisQuietly()
        }
        cameraThread.quitSafely()
    }

    private fun setupAnalysisReader(size: Size) {
        val thread = HandlerThread("VoiceCamera-Camera2Analyzer").apply { start() }
        val handler = Handler(thread.looper)
        val reader =
            ImageReader.newInstance(
                size.width,
                size.height,
                ImageFormat.YUV_420_888,
                ANALYSIS_MAX_IMAGES,
            )
        reader.setOnImageAvailableListener({ r ->
            val img: Image? =
                try {
                    r.acquireLatestImage()
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "analysis acquireLatestImage threw (queue full?)", e)
                    null
                }
            if (img == null) return@setOnImageAvailableListener
            val listener = analysisListener
            if (listener == null) {
                try { img.close() } catch (_: Throwable) {}
                return@setOnImageAvailableListener
            }
            try {
                listener.onFrame(img, analysisOrientation)
            } catch (e: Throwable) {
                Log.w(TAG, "analysis listener threw", e)
                try { img.close() } catch (_: Throwable) {}
            }
        }, handler)
        analysisReader = reader
        analysisThread = thread
        analysisHandler = handler
    }

    private fun setupMediaRecorder(file: File, config: VideoConfig) {
        val recorder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(appContext)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        mediaRecorder = recorder
        recorder.apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(config.videoSize.width, config.videoSize.height)
            setVideoFrameRate(config.frameRate)
            setVideoEncodingBitRate(config.bitrate)
            setOrientationHint(config.orientationHint)
            setOutputFile(file.absolutePath)
            prepare()
        }
        Log.i(
            TAG,
            "Camera2 MediaRecorder prepared ${config.videoSize.width}x${config.videoSize.height} " +
                "orient=${config.orientationHint} ${config.sourceLabel}",
        )
    }

    private fun openCameraAndSession(config: VideoConfig) {
        Log.i(TAG, "Camera2 openCamera cameraId=${config.cameraId}")
        try {
            getCameraManager().openCamera(
                config.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        Log.i(TAG, "Camera2 onOpened cameraId=${config.cameraId}")
                        cameraDevice = camera
                        createRecordSession(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera2 onDisconnected cameraId=${config.cameraId}")
                        abortOpen(error = "Camera disconnected")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        val name = openCameraErrorName(error)
                        Log.e(TAG, "Camera2 openCamera $name cameraId=${config.cameraId}")
                        abortOpen(error = "openCamera $name")
                    }
                },
                cameraHandler,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Camera2 openCamera threw cameraId=${config.cameraId}", e)
            abortOpen(error = "openCamera threw: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun openCameraErrorName(error: Int): String =
        when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE($error)"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ->
                "ERROR_MAX_CAMERAS_IN_USE($error)"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED($error)"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE($error)"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE($error)"
            else -> "error=$error"
        }

    private fun createRecordSession(camera: CameraDevice) {
        val recorder = mediaRecorder ?: run {
            stopRecordingInternal(success = false, error = "MediaRecorder missing")
            return
        }
        val surface = recorder.surface
        val analysisSurface = analysisReader?.surface
        val previewOut =
            if (includeEmbeddedPreviewSurface && previewSurfaceExternal != null) {
                previewSurfaceExternal
            } else {
                null
            }
        val sessionCallback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        val request =
                            camera
                                .createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                .apply {
                                    addTarget(surface)
                                    if (analysisSurface != null) {
                                        addTarget(analysisSurface)
                                    }
                                    if (previewOut != null) {
                                        addTarget(previewOut)
                                    }
                                    set(
                                        CaptureRequest.CONTROL_MODE,
                                        CaptureRequest.CONTROL_MODE_AUTO,
                                    )
                                }
                                .build()
                        session.setRepeatingRequest(request, null, cameraHandler)
                        recorder.start()
                        isRecording = true
                        // Successful start clears any pending fallback so a later runtime stop
                        // (no-person watchdog, voice/tap, etc.) is reported as a normal stop
                        // rather than a fallback re-attempt.
                        fallbackConfig = null
                        val cfg = activeConfig
                        Log.i(
                            TAG,
                            "Camera2 record started config=$cfg " +
                                "outputs=record${if (analysisSurface != null) "+analysis" else ""}" +
                                "${if (previewOut != null) "+preview" else ""}",
                        )
                        mainExecutor { cfg?.let { callback?.onRecordingStarted(it) } }
                    } catch (e: Exception) {
                        Log.e(TAG, "Camera2 session start failed", e)
                        stopRecordingInternal(
                            success = false,
                            error = e.message ?: "session start failed",
                        )
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    val cfg = activeConfig
                    val fb = fallbackConfig
                    if (includeEmbeddedPreviewSurface && previewSurfaceExternal != null) {
                        Log.e(
                            TAG,
                            "Camera2 onConfigureFailed → retry without embedded preview " +
                                "(keep analysis if any) config=$cfg",
                        )
                        try {
                            session.close()
                        } catch (_: Throwable) {
                        }
                        captureSession = null
                        includeEmbeddedPreviewSurface = false
                        createRecordSession(camera)
                        return
                    }
                    Log.e(
                        TAG,
                        "Camera2 onConfigureFailed (surface combination unsupported) config=$cfg" +
                            (fb?.let { " → retry with fallback=$it" } ?: " (no fallback)"),
                    )
                    if (fb != null) {
                        fallbackConfig = null
                        retryWithFallback(session, fb)
                    } else {
                        stopRecordingInternal(
                            success = false,
                            error = "CaptureSession configure failed (config=$cfg)",
                        )
                    }
                }
            }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs =
                    buildList {
                        add(android.hardware.camera2.params.OutputConfiguration(surface))
                        if (analysisSurface != null) {
                            add(android.hardware.camera2.params.OutputConfiguration(analysisSurface))
                        }
                        if (previewOut != null) {
                            add(android.hardware.camera2.params.OutputConfiguration(previewOut))
                        }
                    }
                val sessionConfig =
                    android.hardware.camera2.params.SessionConfiguration(
                        android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                        outputs,
                        { command -> cameraHandler.post(command) },
                        sessionCallback,
                    )
                camera.createCaptureSession(sessionConfig)
            } else {
                val surfaces =
                    buildList {
                        add(surface)
                        if (analysisSurface != null) add(analysisSurface)
                        if (previewOut != null) add(previewOut)
                    }
                @Suppress("DEPRECATION")
                camera.createCaptureSession(surfaces, sessionCallback, cameraHandler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed", e)
            stopRecordingInternal(
                success = false,
                error = e.message ?: "createCaptureSession failed",
            )
        }
    }

    /**
     * Closes the failed [failedSession] and the analysis reader (the fallback drops the analysis
     * stream by design) and reconfigures a fresh session on the same [cameraDevice] with
     * [newConfig]. Posts a clean error if anything in the retry path fails.
     */
    private fun retryWithFallback(failedSession: CameraCaptureSession, newConfig: VideoConfig) {
        val device = cameraDevice
        val file = outputFile
        if (device == null || file == null) {
            stopRecordingInternal(
                success = false,
                error = "Fallback retry aborted (device/file missing)",
            )
            return
        }
        try {
            try { failedSession.close() } catch (_: Throwable) {}
            captureSession = null
            releaseRecorderQuietly()
            releaseAnalysisQuietly()
            activeConfig = newConfig
            analysisListener = null
            setupMediaRecorder(file, newConfig)
            // newConfig is required to have analysisSize == null (caller responsibility); the
            // fallback exists precisely because the dual-stream combo failed.
            includeEmbeddedPreviewSurface = previewSurfaceExternal != null && newConfig.previewSize != null
            createRecordSession(device)
        } catch (e: Exception) {
            Log.e(TAG, "Camera2 fallback retry failed", e)
            stopRecordingInternal(
                success = false,
                error = "Fallback retry failed: ${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    /**
     * Tears down recorder + camera2 resources. When called via a normal stop ([stopRecording],
     * watchdog, voice/tap) [success] is true. Error paths (configure-fail, capture-start
     * exception, retry failure) call this with `success = false` and a descriptive [error] so
     * the bug where v4.4 silently posted `success = true` for surface-combination failures is
     * gone — MainActivity now reliably sees the failure and surfaces it to the user.
     */
    private fun stopRecordingInternal(success: Boolean = true, error: String? = null) {
        val encoderWasRunning = isRecording
        if (!encoderWasRunning && mediaRecorder == null) {
            if (cameraOpenCloseLock.availablePermits() == 0) {
                cameraOpenCloseLock.release()
            }
            releaseAnalysisQuietly()
            fallbackConfig = null
            previewSurfaceExternal = null
            includeEmbeddedPreviewSurface = false
            if (!success || error != null) {
                postStopped(success = success, error = error)
            }
            return
        }
        var recorderStopFailed = false
        try {
            if (encoderWasRunning) {
                try {
                    mediaRecorder?.stop()
                } catch (e: Exception) {
                    recorderStopFailed = true
                    Log.w(TAG, "MediaRecorder.stop after record: ${e.message}")
                }
            }
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
        } catch (e: Exception) {
            Log.w(TAG, "stop session", e)
        }
        isRecording = false
        val recordedFile = outputFile
        val path = recordedFile?.absolutePath
        closeCamera()
        releaseRecorderQuietly()
        releaseAnalysisQuietly()
        fallbackConfig = null
        previewSurfaceExternal = null
        includeEmbeddedPreviewSurface = false
        if (cameraOpenCloseLock.availablePermits() == 0) {
            cameraOpenCloseLock.release()
        }
        var effectiveSuccess = success
        var effectiveError = error
        if (encoderWasRunning && success) {
            if (recorderStopFailed || !isValidRecordingOutput(recordedFile)) {
                effectiveSuccess = false
                effectiveError = "Recording too short or stop failed"
                Log.w(
                    TAG,
                    "invalid recording output path=$path len=${recordedFile?.length() ?: 0L} " +
                        "stopFailed=$recorderStopFailed",
                )
            }
        }
        if (path != null || !effectiveSuccess || effectiveError != null) {
            postStopped(success = effectiveSuccess, error = effectiveError)
        }
    }

    /** Rejects empty/corrupt MP4 before MainActivity attempts mux/publish. */
    private fun isValidRecordingOutput(file: File?): Boolean {
        if (file == null || !file.exists() || file.length() < MIN_RECORDING_BYTES) {
            return false
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val ms =
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
            ms != null && ms > 0L
        } catch (e: Exception) {
            Log.w(TAG, "recording output probe failed", e)
            false
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseAnalysisQuietly() {
        analysisListener = null
        val reader = analysisReader
        analysisReader = null
        try { reader?.close() } catch (_: Throwable) {}
        val thread = analysisThread
        analysisThread = null
        analysisHandler = null
        try { thread?.quitSafely() } catch (_: Throwable) {}
    }

    private fun closeCamera() {
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
    }

    private fun releaseRecorderQuietly() {
        try {
            mediaRecorder?.release()
        } catch (_: Throwable) {
        }
        mediaRecorder = null
    }

    private fun postStopped(success: Boolean, error: String?) {
        val path = outputFile?.absolutePath ?: ""
        previewSurfaceExternal = null
        includeEmbeddedPreviewSurface = false
        // Posted runnable runs later; capture [callback] before clearing it on this thread.
        val cb = callback
        callback = null
        outputFile = null
        activeConfig = null
        mainExecutor { cb?.onRecordingStopped(path, success, error) }
    }

    private fun postError(message: String) {
        previewSurfaceExternal = null
        includeEmbeddedPreviewSurface = false
        val cb = callback
        callback = null
        mainExecutor { cb?.onError(message) }
    }

    private fun abortOpen(error: String) {
        closeCamera()
        releaseRecorderQuietly()
        releaseAnalysisQuietly()
        fallbackConfig = null
        previewSurfaceExternal = null
        includeEmbeddedPreviewSurface = false
        if (cameraOpenCloseLock.availablePermits() == 0) {
            cameraOpenCloseLock.release()
        }
        isRecording = false
        // Use [postError] (not [postStopped]) so MainActivity's [Callback.onError] handles the
        // open-time failure consistently — the recording never started, there is nothing to
        // "stop". Pre-v4.5 this used postStopped and the callback ended up null'd before the
        // error reached MainActivity.
        postError(error)
    }

    private fun mainExecutor(block: () -> Unit) {
        Handler(appContext.mainLooper).post(block)
    }

    /**
     * Selfie sensors often hang when asked for 4K via CamcorderProfile; cap to the best ≤1080p
     * size the HAL lists for MediaRecorder.
     */
    private fun capFrontVideoSize(
        requested: Size,
        profile: CamcorderProfile?,
        recSizes: Array<Size>,
        sourceLabel: String,
        aspectRatio: Float,
    ): Triple<Size, CamcorderProfile?, String> {
        val maxLong = maxOf(FRONT_MAX_WIDTH, FRONT_MAX_HEIGHT)
        val maxShort = minOf(FRONT_MAX_WIDTH, FRONT_MAX_HEIGHT)
        val maxPixels = FRONT_MAX_WIDTH.toLong() * FRONT_MAX_HEIGHT
        if (requested.width.toLong() * requested.height <= maxPixels) {
            return Triple(requested, profile, sourceLabel)
        }
        val within =
            recSizes
                .filter { aspectClose(it, aspectRatio) }
                .filter { s ->
                    val longE = maxOf(s.width, s.height)
                    val shortE = minOf(s.width, s.height)
                    longE <= maxLong &&
                        shortE <= maxShort &&
                        s.width.toLong() * s.height <= maxPixels
                }
                .maxByOrNull { it.width.toLong() * it.height }
        val picked =
            within
                ?: pickMaxAspect(recSizes, aspectRatio)
                ?: pickLargest(recSizes)
                ?: requested
        val label =
            "$sourceLabel; front cap ${picked.width}x${picked.height} " +
                "(was ${requested.width}x${requested.height})"
        Log.i(TAG, "Camera2: $label")
        return Triple(picked, null, label)
    }

    private fun findCamcorderProfileForSize(cameraId: String, size: Size): CamcorderProfile? {
        val qualities =
            intArrayOf(
                CamcorderProfile.QUALITY_2160P,
                CamcorderProfile.QUALITY_1080P,
                CamcorderProfile.QUALITY_720P,
                CamcorderProfile.QUALITY_HIGH,
            )
        for (q in qualities) {
            if (!hasCamcorderProfile(cameraId, q)) continue
            val p = getCamcorderProfile(cameraId, q)
            if (p.videoFrameWidth == size.width && p.videoFrameHeight == size.height) {
                return p
            }
        }
        return null
    }

    private fun aspectClose(size: Size, aspect: Float, tolerance: Float = 0.03f): Boolean {
        if (size.height <= 0) return false
        val r = size.width.toFloat() / size.height
        return abs(r - aspect) <= tolerance || abs(r - 1f / aspect) <= tolerance
    }

    private fun aspectMatches(a: Float, b: Float, tolerance: Float = 0.03f): Boolean =
        abs(a - b) <= tolerance

    private fun computeOrientationHint(
        characteristics: CameraCharacteristics,
        displayRotationDegreesOverride: Int?,
    ): Int {
        val sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)

        val windowManager =
            appContext.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
        val wmDisplayRotationDegrees =
            when (windowManager?.defaultDisplay?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }

        val rotation =
            displayRotationDegreesOverride ?: wmDisplayRotationDegrees

        val hint =
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                (sensorOrientation + rotation) % 360
            } else {
                (sensorOrientation - rotation + 360) % 360
            }

        Log.i(
            TAG,
            "[OrientationHint] sensor=$sensorOrientation facing=" +
                (if (facing == CameraCharacteristics.LENS_FACING_FRONT) "FRONT" else "BACK") +
                " seedDeg=${displayRotationDegreesOverride ?: "nil"}" +
                " wmDefaultDisplayDeg=$wmDisplayRotationDegrees" +
                " effectiveDegForFormula=$rotation" +
                " formula=" +
                (
                    if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                        "($sensorOrientation + $rotation) % 360"
                    } else {
                        "($sensorOrientation - $rotation + 360) % 360"
                    }
                ) +
                " -> orientationHint=$hint",
        )
        return hint
    }

    private fun camcorderProfileCameraId(cameraId: String): Int? = cameraId.toIntOrNull()

    private fun hasCamcorderProfile(cameraId: String, quality: Int): Boolean {
        val id = camcorderProfileCameraId(cameraId) ?: return false
        return CamcorderProfile.hasProfile(id, quality)
    }

    private fun getCamcorderProfile(cameraId: String, quality: Int): CamcorderProfile {
        val id = camcorderProfileCameraId(cameraId) ?: 0
        return CamcorderProfile.get(id, quality)
    }

    companion object {
        private const val TAG = "VoiceCamera"
        /** Minimum video-only MP4 size accepted after [MediaRecorder.stop]. */
        private const val MIN_RECORDING_BYTES = 10 * 1024L
        const val TARGET_UHD_WIDTH = 3840
        const val TARGET_UHD_HEIGHT = 2160
        private const val FRONT_MAX_WIDTH = 1920
        private const val FRONT_MAX_HEIGHT = 1080
        private const val DEFAULT_BITRATE = 20_000_000
        private const val DEFAULT_FRAME_RATE = 30
        /** Max pixels for Camera2 TextureView preview stream (≤720p). */
        private const val EMBEDDED_PREVIEW_MAX_PIXELS = 1280 * 720
        /** Default analysis YUV target — small enough that S9 FULL HAL accepts UHD record + YUV. */
        val DEFAULT_ANALYSIS_SIZE = Size(640, 480)
        /**
         * ImageReader buffer count for the analysis stream. v4.5 bumps from 3 → 4 so two ML Kit
         * frames can be in flight (one acquired, one being processed) while HAL still has two
         * buffers free, smoothing throughput when pose detection has occasional GC pauses.
         */
        private const val ANALYSIS_MAX_IMAGES = 4

        fun pickMaxAspect(sizes: Array<Size>, aspect: Float, tolerance: Float = 0.03f): Size? {
            val candidates =
                sizes.filter { aspectCloseStatic(it, aspect, tolerance) }
            return candidates.maxByOrNull { it.width.toLong() * it.height }
        }

        fun pickMax16x9(sizes: Array<Size>): Size? = pickMaxAspect(sizes, 16f / 9f, 0.05f)

        fun pickLargest(sizes: Array<Size>): Size? =
            sizes.maxByOrNull { it.width.toLong() * it.height }

        private fun aspectCloseStatic(size: Size, aspect: Float, tolerance: Float): Boolean {
            if (size.height <= 0) return false
            val r = size.width.toFloat() / size.height
            return abs(r - aspect) <= tolerance || abs(r - 1f / aspect) <= tolerance
        }
    }
}
