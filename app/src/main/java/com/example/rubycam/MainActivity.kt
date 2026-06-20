package com.example.rubycam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.view.Display
import android.hardware.camera2.CameraCharacteristics
import android.util.TypedValue
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import com.example.rubycam.camera.Camera2PreviewController
import com.example.rubycam.camera.Camera2TextureViewTransform
import com.example.rubycam.camera.Camera2VideoRecorder
import com.example.rubycam.camera.CameraEntry
import com.example.rubycam.camera.CameraEnumerator
import com.example.rubycam.camera.CaptureResolutionResolver
import com.example.rubycam.camera.CaptureResolutionTier
import com.example.rubycam.camera.RecordSessionController
import com.example.rubycam.camera.VideoProbe
import com.example.rubycam.databinding.ActivityMainBinding
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voice-controlled camera with offline Mandarin commands (Vosk).
 *
 * **Pure Camera2 architecture:** idle preview and still capture on [Camera2PreviewController];
 * video uses [Camera2VideoRecorder] with embedded TextureView preview. Person detection samples
 * the [TextureView] via [PreviewFramePersonAnalyzer] (idle and during record).
 * External audio is muxed via [VideoPcmAacMuxer].
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var idlePreview: Camera2PreviewController
    private var previewFramePersonAnalyzer: PreviewFramePersonAnalyzer? = null
    private var personDetector: PersonDetector? = null
    private var personWatchdog: PersonWatchdog? = null
    /** True between voice “开始录像” clip and [beginVideoCapture]. */
    private var videoStartPending = false
    /**
     * True from record request (voice clip / person auto-start) until [onRecordingStarted]
     * or any abort — blocks duplicate auto-starts while Camera2 is opening.
     */
    private var videoCaptureInProgress = false
    private var lastPersonCount: Int = 0
    private var statusRotator: StatusRotator? = null
    private var voskVoiceHelper: VoskVoiceHelper? = null
    /** Camera2 + MediaRecorder path active. */
    private var camera2RecordingActive = false
    /** Timelapse-with-audio: idle preview stays up; video encoded incrementally on each still. */
    private var slideshowRecordingActive = false
    private var slideshowVideoRecorder: TimelapseSlideshowRecorder? = null
    private var slideshowStartElapsedMs = 0L
    private var slideshowCaptureRunnable: Runnable? = null
    private var slideshowStillInFlight = false
    private var slideshowStopPending = false
    private var slideshowStopHadError = false
    private var slideshowStopErrText: String? = null
    /** Active during Camera2 record — drives embedded preview transform. */
    private var camera2EmbeddedVideoConfig: Camera2VideoRecorder.VideoConfig? = null
    private var camera2EmbeddedLensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    /** Surface created for embedded preview during record; released on stop. */
    private var recordingEmbeddedSurface: Surface? = null
    private val camera2PreviewLayoutListener =
        View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateCamera2EmbeddedPreviewTransform()
        }
    private var recordSessionController: RecordSessionController? = null
    /** Path used for the current or most recent record session. */
    private var currentRecordPath: RecordSessionController.RecordPath? = null
    /** Set when capture starts; cleared when recording ends (any path). */
    private var recordingStartMode: RecordingStartMode? = null
    /**
     * Path of the session that just ended — used to pick restore delay before
     * [currentRecordPath] is cleared in [onVideoRecordingEnded].
     */
    private var lastRecordPathForRestore: RecordSessionController.RecordPath? = null
    private var restoreIdleAttempt = 0
    private var cameraStarted = false
    private var cameraEntries: List<CameraEntry> = emptyList()
    private var cameraIndex = 0
    /** Blocks double-taps while aspect snapshot blur + Camera2 rebind runs. */
    private var aspectTransitionInProgress = false
    private var aspectTransitionSession: PreviewAspectTransition.Session? = null
    private var aspectTransitionOverlay: ImageView? = null
    private var aspectTransitionTimeoutRunnable: Runnable? = null
    /** True while a video is recording → keep torch on through camera-flip etc. */
    private var torchKeepOn = false
    private val storageMonitorHandler = Handler(Looper.getMainLooper())
    private var storagePollRunnable: Runnable? = null
    private var storageLowWarningShown = false

    private fun isVideoRecording(): Boolean =
        camera2RecordingActive || slideshowRecordingActive

    private fun isCaptureBusy(): Boolean =
        isVideoRecording() || videoStartPending || videoCaptureInProgress

    /** Clears startup latch so person auto-record can arm again. */
    private fun endVideoCaptureStartup() {
        videoCaptureInProgress = false
        updatePreviewAspectButton()
    }

    private fun stopActiveVideoRecording() {
        when {
            camera2RecordingActive ->
                recordSessionController?.camera2?.stopRecording()
            slideshowRecordingActive ->
                stopSlideshowRecording(hadError = false, errText = null)
        }
    }

    private fun releaseRecordingEmbeddedSurface() {
        try {
            recordingEmbeddedSurface?.release()
        } catch (_: Throwable) {
        }
        recordingEmbeddedSurface = null
    }

    private var remoteManager: RemoteTransferManager? = null
    private var remoteEnabled = false
    private var remoteTogglePending = false
    private var lastRemoteToggleClickMs = 0L
    private var remoteConnectionDialog: AlertDialog? = null
    private var settingsDialog: AlertDialog? = null
    private val keepAwakeWhenCharging = KeepAwakeWhenCharging(this)
    private lateinit var screenIdleDimmer: ScreenIdleDimmer
    private lateinit var voiceCommandPhrases: VoiceCommandPhrases
    /** Pulses the yellow highlight behind [binding.btnRemote] while remote transfer is ON. */
    private var remotePulseAnimator: ValueAnimator? = null

    private var pendingVideoFile: File? = null
    /** Live AAC sidecar ([LiveAacStreamRecorder]); legacy builds used `.pcm`. */
    private var pendingAudioSidecar: File? = null
    private var pendingVideoDisplayName: String? = null
    /** Android 10+ pending MediaStore row — [finalizeRecordedVideo] muxes here when the HAL allows. */
    private var pendingVideoPublishUri: Uri? = null
    /** True when the active/pending capture is video-only timelapse (no audio mux). */
    private var pendingVideoTimelapse = false
    /** True when the active/pending capture is timelapse with muxed audio. */
    private var pendingVideoTimelapseWithAudio = false

    private val photoPublishExecutor = Executors.newSingleThreadExecutor()
    private var listeningResumeRunnable: Runnable? = null

    /**
     * Coalesces restore-idle callbacks after record ends.
     */
    private val deferredRestoreIdleRunnable = Runnable {
        restoreIdlePreviewImmediate()
    }

    /** Deferred Camera2 start after idle preview pauses. */
    private var pendingCamera2StartRunnable: Runnable? = null

    /**
     * Safety-net auto-stop for PERSON_AUTO recordings on the Camera2 path (v4.5 Bug B fix).
     *
     * [PreviewFramePersonAnalyzer] drives normal no-person auto-stop from the embedded preview.
     * This cap is a backup if preview sampling stalls or embedded preview failed to configure.
     */
    private var personAutoMaxDurationStopRunnable: Runnable? = null

    /**
     * Incremented on every cancel and captured when scheduling — stale runnables no-op without
     * relying solely on [Handler.removeCallbacks] (some builds/queues are unreliable).
     */
    private var personAutoMaxDurationCapSeq: Long = 0L

    private var autoPersonRecordEnabled: Boolean
        get() = prefs().getBoolean(PREF_AUTO_PERSON_RECORD, true)
        set(value) {
            prefs().edit().putBoolean(PREF_AUTO_PERSON_RECORD, value).apply()
            personWatchdog?.resetTimers()
            if (!value) {
                stopPreviewFramePersonDetection()
                stopStatusRotator()
                if (listeningResumeRunnable == null && !isCaptureBusy()) {
                    binding.statusText.text = listeningStatusText(voiceCommandPhrases)
                }
            } else if (canRunStatusRotator()) {
                startStatusRotatorIfIdle()
            }
            if (value && cameraStarted) {
                startPreviewFramePersonDetection()
            }
        }

    private var personDetectionSensitivity: PersonDetectionSensitivity
        get() =
            PersonDetectionSensitivity.fromPref(
                prefs().getString(PREF_PERSON_DETECTION_SENSITIVITY, null),
            )
        set(value) {
            val current =
                PersonDetectionSensitivity.fromPref(
                    prefs().getString(PREF_PERSON_DETECTION_SENSITIVITY, null),
                )
            if (value == current) return
            prefs().edit().putString(PREF_PERSON_DETECTION_SENSITIVITY, value.prefValue).apply()
            if (personDetector != null) {
                applyPersonDetectionSensitivity(value)
            }
        }

    /** Shutter / voice clips during record start, stop, and photo capture. Default off. */
    private var audioFeedbackEnabled: Boolean
        get() = prefs().getBoolean(PREF_AUDIO_FEEDBACK, false)
        set(value) {
            prefs().edit().putBoolean(PREF_AUDIO_FEEDBACK, value).apply()
        }

    /** Photo + video capture quality tier (preview stream unchanged). Default highest. */
    private var captureResolutionTier: CaptureResolutionTier
        get() = CaptureResolutionTier.fromPref(prefs().getString(PREF_CAPTURE_RESOLUTION, null))
        set(value) {
            prefs().edit().putString(PREF_CAPTURE_RESOLUTION, value.prefValue).apply()
        }

    /** Idle preview framing: full bleed, 16:9, or 4:3 letterbox. */
    private var previewAspectMode: PreviewAspectMode
        get() = PreviewAspectMode.fromPref(prefs().getString(PREF_PREVIEW_ASPECT, null))
        set(value) {
            prefs().edit().putString(PREF_PREVIEW_ASPECT, value.prefValue).apply()
        }

    private var timelapseEnabled: Boolean
        get() = prefs().getBoolean(PREF_TIMELAPSE_ENABLED, false)
        set(value) {
            prefs().edit().putBoolean(PREF_TIMELAPSE_ENABLED, value).apply()
        }

    private var timelapseWithAudioEnabled: Boolean
        get() = prefs().getBoolean(PREF_TIMELAPSE_WITH_AUDIO, false)
        set(value) {
            prefs().edit().putBoolean(PREF_TIMELAPSE_WITH_AUDIO, value).apply()
        }

    private fun anyTimelapseEnabled(): Boolean = timelapseEnabled || timelapseWithAudioEnabled

    private var timelapseIntervalSec: Float
        get() =
            prefs().getFloat(PREF_TIMELAPSE_INTERVAL_SEC, DEFAULT_TIMELAPSE_INTERVAL_SEC)
                .coerceIn(MIN_TIMELAPSE_INTERVAL_SEC, MAX_TIMELAPSE_INTERVAL_SEC)
        set(value) {
            prefs().edit()
                .putFloat(
                    PREF_TIMELAPSE_INTERVAL_SEC,
                    value.coerceIn(MIN_TIMELAPSE_INTERVAL_SEC, MAX_TIMELAPSE_INTERVAL_SEC),
                )
                .apply()
        }

    private var personAutoStartHoldSec: Float
        get() =
            prefs().getFloat(PREF_PERSON_AUTO_START_HOLD_SEC, DEFAULT_PERSON_AUTO_START_HOLD_SEC)
                .coerceIn(MIN_PERSON_AUTO_HOLD_SEC, MAX_PERSON_AUTO_HOLD_SEC)
        set(value) {
            prefs().edit()
                .putFloat(
                    PREF_PERSON_AUTO_START_HOLD_SEC,
                    value.coerceIn(MIN_PERSON_AUTO_HOLD_SEC, MAX_PERSON_AUTO_HOLD_SEC),
                )
                .apply()
            personWatchdog?.resetTimers()
        }

    private var personAutoStopHoldSec: Float
        get() =
            prefs().getFloat(PREF_PERSON_AUTO_STOP_HOLD_SEC, DEFAULT_PERSON_AUTO_STOP_HOLD_SEC)
                .coerceIn(MIN_PERSON_AUTO_HOLD_SEC, MAX_PERSON_AUTO_HOLD_SEC)
        set(value) {
            prefs().edit()
                .putFloat(
                    PREF_PERSON_AUTO_STOP_HOLD_SEC,
                    value.coerceIn(MIN_PERSON_AUTO_HOLD_SEC, MAX_PERSON_AUTO_HOLD_SEC),
                )
                .apply()
            personWatchdog?.resetTimers()
        }

    private fun personAutoStartHoldMs(): Long = (personAutoStartHoldSec * 1000f).toLong()

    private fun personAutoStopHoldMs(): Long = (personAutoStopHoldSec * 1000f).toLong()

    private fun formatPersonHoldSec(sec: Float): String =
        if (sec % 1f == 0f) {
            sec.toInt().toString()
        } else {
            sec.toString()
        }

    private fun settingsInlineSentenceSegment(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_text_secondary))
            includeFontPadding = false
        }

    private fun settingsInlineNumberEdit(initial: String): EditText =
        EditText(this).apply {
            setText(initial)
            inputType =
                android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            applySettingsInlineEditStyle()
            minWidth = settingsDp(28)
            setSelectAllOnFocus(true)
        }

    private fun settingsInlineTextEdit(initial: String, hint: String): EditText =
        EditText(this).apply {
            setText(initial)
            this.hint = hint
            applySettingsInlineEditStyle()
            setSelectAllOnFocus(true)
        }

    private fun EditText.applySettingsInlineEditStyle() {
        setBackgroundResource(R.drawable.bg_settings_inline_number)
        textSize = 13f
        setTextColor(ContextCompat.getColor(context, R.color.settings_text_secondary))
        typeface = android.graphics.Typeface.DEFAULT
        includeFontPadding = false
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(settingsDp(4), settingsDp(0), settingsDp(4), settingsDp(0))
        minHeight = 0
        minimumHeight = 0
        maxLines = 1
        isSingleLine = true
    }

    private fun addPersonAutoHoldInlineRow(
        container: android.widget.LinearLayout,
        startSec: Float,
        stopSec: Float,
    ): Pair<EditText, EditText> {
        val startInput = settingsInlineNumberEdit(formatPersonHoldSec(startSec))
        val stopInput = settingsInlineNumberEdit(formatPersonHoldSec(stopSec))
        val flow =
            InlineFlowLayout(this).apply {
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = settingsDp(4)
                    }
                addView(settingsInlineSentenceSegment(getString(R.string.settings_person_auto_hold_before_start)))
                addView(startInput)
                addView(settingsInlineSentenceSegment(getString(R.string.settings_person_auto_hold_between)))
                addView(stopInput)
                addView(settingsInlineSentenceSegment(getString(R.string.settings_person_auto_hold_after_stop)))
            }
        container.addView(flow)
        return startInput to stopInput
    }

    private fun addVoiceCommandInlineRow(
        container: android.widget.LinearLayout,
        labelRes: Int,
        initial: String,
        hintRes: Int,
    ): EditText {
        val row =
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                isBaselineAligned = true
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = settingsDp(4)
                    }
            }
        row.addView(
            settingsInlineSentenceSegment(getString(labelRes)).apply {
                minWidth = settingsDp(52)
                setPadding(0, 0, settingsDp(8), 0)
            },
        )
        val input =
            settingsInlineTextEdit(initial, getString(hintRes)).apply {
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        0,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
            }
        row.addView(input)
        container.addView(row)
        return input
    }

    private fun settingsDp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun addSettingsSectionTitle(
        parent: android.widget.LinearLayout,
        title: CharSequence,
        first: Boolean = false,
    ) {
        parent.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_section_title))
                setPadding(0, settingsDp(if (first) 4 else 14), 0, settingsDp(6))
            },
        )
    }

    private fun createSettingsSectionCard(parent: android.widget.LinearLayout): android.widget.LinearLayout {
        val card =
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(settingsDp(12), settingsDp(10), settingsDp(12), settingsDp(10))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_settings_section)
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = settingsDp(4)
                    }
            }
        parent.addView(card)
        return card
    }

    private fun addSettingsSubLabel(
        parent: android.widget.LinearLayout,
        text: CharSequence,
        topPaddingDp: Int = 8,
    ) {
        parent.addView(
            TextView(this).apply {
                this.text = text
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_text_secondary))
                setPadding(0, settingsDp(topPaddingDp), 0, settingsDp(4))
            },
        )
    }

    private fun addSettingsDetailLine(
        parent: android.widget.LinearLayout,
        text: CharSequence,
    ) {
        parent.addView(
            TextView(this).apply {
                this.text = text
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_text_secondary))
                setPadding(0, settingsDp(2), 0, settingsDp(4))
                setTextIsSelectable(true)
            },
        )
    }

    private fun addSettingsProminentValue(
        parent: android.widget.LinearLayout,
        text: CharSequence,
    ) {
        parent.addView(
            TextView(this).apply {
                this.text = text
                textSize = 28f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_section_title))
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(0, settingsDp(4), 0, settingsDp(4))
                setTextIsSelectable(true)
            },
        )
    }

    private fun addSettingsSecondaryLine(
        parent: android.widget.LinearLayout,
        text: CharSequence,
    ) {
        parent.addView(
            TextView(this).apply {
                this.text = text
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_text_muted))
                setPadding(0, settingsDp(2), 0, settingsDp(2))
                setTextIsSelectable(true)
            },
        )
    }

    private fun compactCheckBox(textRes: Int, initChecked: Boolean): CheckBox =
        CheckBox(this).apply {
            text = getString(textRes)
            isChecked = initChecked
            textSize = 14f
            setPadding(settingsDp(0), settingsDp(2), 0, settingsDp(2))
        }

    private fun compactRadioButton(textRes: Int, checked: Boolean): android.widget.RadioButton =
        android.widget.RadioButton(this).apply {
            text = getString(textRes)
            isChecked = checked
            textSize = 14f
            setPadding(settingsDp(0), settingsDp(0), settingsDp(8), settingsDp(0))
        }

    private fun addTimelapseIntervalInlineRow(
        container: android.widget.LinearLayout,
        intervalSec: Float,
    ): EditText {
        val intervalInput = settingsInlineNumberEdit(formatPersonHoldSec(intervalSec))
        val flow =
            InlineFlowLayout(this).apply {
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = settingsDp(6)
                    }
                addView(settingsInlineSentenceSegment(getString(R.string.settings_timelapse_interval_before)))
                addView(intervalInput)
                addView(settingsInlineSentenceSegment(getString(R.string.settings_timelapse_interval_after)))
            }
        container.addView(flow)
        return intervalInput
    }

    /** Saved STREAM_MUSIC volume to restore after feedback finishes. */
    private var savedMusicVolume: Int? = null
    /** Number of in-flight feedback plays. STREAM_MUSIC is restored when this reaches 0. */
    private var feedbackActiveCount = 0

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            binding.previewView.doOnLayout { startCamera() }
        } else {
            setStatusTextRes(R.string.status_need_permissions)
        }
    }

    /** Public gallery folder for photos and videos (same as built-in camera). */
    private val dcimRubyCamRelativePath: String
        get() = "${Environment.DIRECTORY_DCIM}/RubyCam"

    /** Matches `themes.xml` `colorPrimary` — action bar when not recording video. */
    private val actionBarColorIdle = Color.parseColor("#1B5E20")

    /** Action bar + status bar while video is actively recording. */
    private val actionBarColorRecording = Color.parseColor("#B71C1C")

    /** Bottom inset of the Android navigation bar — preview stays above this. */
    private var navigationBarInsetBottom = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        screenIdleDimmer = ScreenIdleDimmer(this)
        voiceCommandPhrases = VoiceCommandPhrases.load(prefs())
        idlePreview = Camera2PreviewController(this, binding.previewView)
        wirePreviewContainerInsets()
        applyPreviewAspectMode()
        updatePreviewAspectButton()
        recordSessionController = RecordSessionController(applicationContext)
        applyTopBarIdleColor()
        wireTopBarButtons()
        wirePreviewTap()
        binding.storageWarningDismiss.setOnClickListener {
            binding.storageWarningBanner.visibility = View.GONE
        }
        initPersonDetection()
        updateRemoteButtonAppearance()
        setStatusTextRes(R.string.vosk_intro)
        initAudioFeedback()
        ensurePermissions()
        maybePreviewStorageWarning(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybePreviewStorageWarning(intent)
    }

    private var pendingStorageWarningPreview = false

    private fun wantsStorageWarningPreview(intent: android.content.Intent?): Boolean {
        if (intent == null) return false
        if (intent.getBooleanExtra(EXTRA_PREVIEW_STORAGE_WARNING, false)) return true
        return intent.getStringExtra(EXTRA_PREVIEW_STORAGE_WARNING)?.equals("true", ignoreCase = true) == true
    }

    private fun maybePreviewStorageWarning(intent: android.content.Intent?) {
        if (wantsStorageWarningPreview(intent)) {
            pendingStorageWarningPreview = true
        }
    }

    /** Shows the low-storage banner for UI preview / instrumentation tests. */
    internal fun showStorageWarningPreview() {
        storageLowWarningShown = true
        binding.storageWarningBanner.visibility = View.VISIBLE
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    private fun initPersonDetection() {
        val sensitivity = personDetectionSensitivity
        personDetector = createPersonDetector(sensitivity)
        previewFramePersonAnalyzer = createPreviewFramePersonAnalyzer(personDetector!!)
        personWatchdog =
            PersonWatchdog(
                personHoldMs = { personAutoStartHoldMs() },
                noPersonHoldMs = { personAutoStopHoldMs() },
                isEnabled = { autoPersonRecordEnabled },
                isRecording = { isVideoRecording() || videoCaptureInProgress },
                isAutoStartedRecording = {
                    recordingStartMode == RecordingStartMode.PERSON_AUTO
                },
                canStartRecording = { !isCaptureBusy() },
                onAutoStartRecording = { runOnUiThread { startVideoRecordingAuto() } },
                onAutoStopRecording = {
                    runOnUiThread {
                        setStatusTextRes(R.string.status_person_auto_stop)
                        if (camera2RecordingActive) {
                            stopActiveVideoRecording()
                        } else if (videoCaptureInProgress) {
                            abortPendingPersonAutoCapture()
                        }
                    }
                },
                onPresenceHint = { count, recording ->
                    runOnUiThread { updatePersonPresenceStatus(count, recording) }
                },
            )
    }

    private fun createPersonDetector(sensitivity: PersonDetectionSensitivity): PersonDetector =
        PersonDetector(
            applicationContext,
            minLikelihood = sensitivity.minLikelihood,
            minConfidentLandmarks = sensitivity.minConfidentLandmarks,
        )

    private fun createPreviewFramePersonAnalyzer(
        detector: PersonDetector,
    ): PreviewFramePersonAnalyzer =
        PreviewFramePersonAnalyzer(
            personDetector = detector,
            onPersonCount = { count -> personWatchdog?.onPersonCount(count) ?: Unit },
            minIntervalMs = PERSON_ANALYSIS_INTERVAL_MS,
        )

    private fun applyPersonDetectionSensitivity(sensitivity: PersonDetectionSensitivity) {
        val shouldRun = autoPersonRecordEnabled && cameraStarted
        stopPreviewFramePersonDetection()
        try {
            personDetector?.close()
        } catch (_: Throwable) {
            // ignore
        }
        personDetector = createPersonDetector(sensitivity)
        previewFramePersonAnalyzer = createPreviewFramePersonAnalyzer(personDetector!!)
        personWatchdog?.resetTimers()
        if (shouldRun) {
            startPreviewFramePersonDetection()
        }
    }

    private fun updatePersonPresenceStatus(personCount: Int, recording: Boolean) {
        lastPersonCount = personCount
        if (!autoPersonRecordEnabled || recording || isCaptureBusy()) {
            return
        }
        if (listeningResumeRunnable != null) return
        statusRotator?.takeIf { it.isRunning() }?.refreshPersonIfShowing()
    }

    private fun personPresenceMessage(count: Int): String =
        if (count > 0) {
            getString(
                R.string.status_person_watching,
                count,
                formatPersonHoldSec(personAutoStartHoldSec),
            )
        } else {
            getString(R.string.status_person_watching_none)
        }

    private fun canRunStatusRotator(): Boolean =
        autoPersonRecordEnabled &&
            !isCaptureBusy() &&
            listeningResumeRunnable == null

    private fun startStatusRotatorIfIdle() {
        if (!canRunStatusRotator()) return
        val rotator =
            statusRotator ?: StatusRotator(binding.statusText).also { statusRotator = it }
        rotator.start(listeningStatusText(voiceCommandPhrases)) { personPresenceMessage(lastPersonCount) }
    }

    private fun stopStatusRotator() {
        statusRotator?.stop()
    }

    private fun setStatusText(text: CharSequence) {
        stopStatusRotator()
        binding.statusText.text = text
    }

    private fun setStatusTextRes(resId: Int) {
        stopStatusRotator()
        binding.statusText.setText(resId)
    }

    private fun showIdleListeningStatus() {
        listeningResumeRunnable?.let { binding.statusText.removeCallbacks(it) }
        listeningResumeRunnable = null
        if (canRunStatusRotator()) {
            startStatusRotatorIfIdle()
        } else {
            stopStatusRotator()
            binding.statusText.text = listeningStatusText(voiceCommandPhrases)
        }
    }

    private fun onVoskStatus(msg: String) {
        runOnUiThread {
            if (msg == listeningStatusText(voiceCommandPhrases)) {
                showIdleListeningStatus()
            } else {
                setStatusText(msg)
            }
        }
    }

    private fun wireTopBarButtons() {
        binding.btnSettings.setOnClickListener {
            screenIdleDimmer.notifyUserActivity()
            showSettingsDialog()
        }
        binding.btnPreviewAspect.setOnClickListener {
            screenIdleDimmer.notifyUserActivity()
            cyclePreviewAspectMode()
        }
        binding.btnCameraSwitch.setOnClickListener {
            screenIdleDimmer.notifyUserActivity()
            cycleCamera()
        }
        binding.btnRemote.setOnClickListener {
            screenIdleDimmer.notifyUserActivity()
            onRemoteToggleClicked()
        }
    }

    private fun cyclePreviewAspectMode() {
        if (isCaptureBusy() || aspectTransitionInProgress) return
        previewAspectMode = previewAspectMode.next()
        updatePreviewAspectButton()
        beginPreviewAspectTransition()
    }

    /** Snapshot blur overlay, then rebind idle Camera2 preview for the new aspect. */
    private fun beginPreviewAspectTransition() {
        if (!cameraStarted || isCaptureBusy()) return
        val entry = cameraEntries.getOrNull(cameraIndex) ?: return

        aspectTransitionInProgress = true
        val srcRect = previewSnapshotSrcRect()
        if (srcRect == null) {
            aspectTransitionInProgress = false
            rebindIdlePreviewForAspectChangeFallback(entry)
            return
        }
        PreviewAspectTransition.beginSession(this, srcRect) { session ->
            if (session == null) {
                aspectTransitionInProgress = false
                rebindIdlePreviewForAspectChangeFallback(entry)
                return@beginSession
            }

            aspectTransitionSession?.recycle()
            aspectTransitionSession = session
            scheduleAspectTransitionTimeout()

            val overlay = createAspectTransitionOverlay()
            PreviewAspectTransition.animateBlurIn(overlay, session) {
                applyPreviewAspectMode()
                idlePreview.onPreviewStreaming = {
                    finishPreviewAspectTransition()
                }
                startIdlePreviewForEntry(entry)
                Log.i(
                    TAG,
                    "Preview aspect → ${previewAspectMode.name} preview=${idlePreviewTargetSize()}",
                )
            }
        }
    }

    private fun createAspectTransitionOverlay(): ImageView {
        removeAspectTransitionOverlay()
        return ImageView(this).apply {
            layoutParams =
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            binding.previewContainer.addView(this)
            aspectTransitionOverlay = this
        }
    }

    private fun removeAspectTransitionOverlay() {
        aspectTransitionOverlay?.let { overlay ->
            overlay.animate().cancel()
            binding.previewContainer.removeView(overlay)
            aspectTransitionOverlay = null
        }
    }

    private fun finishPreviewAspectTransition() {
        cancelAspectTransitionTimeout()
        idlePreview.onPreviewStreaming = null
        val session = aspectTransitionSession
        val overlay = aspectTransitionOverlay
        if (overlay == null) {
            aspectTransitionSession = null
            aspectTransitionInProgress = false
            return
        }
        idlePreview.runAfterNextPreviewFrame {
            PreviewAspectTransition.fadeOutOverlay(overlay, session) {
                removeAspectTransitionOverlay()
                aspectTransitionSession = null
                aspectTransitionInProgress = false
            }
        }
    }

    /** Clears overlay / transition state; keeps live TextureView visible. */
    private fun ensurePreviewVisible() {
        cancelAspectTransitionTimeout()
        binding.previewView.alpha = 1f
        if (::idlePreview.isInitialized) {
            idlePreview.onPreviewStreaming = null
        }
        PreviewAspectTransition.dismissOverlayImmediate(
            aspectTransitionOverlay,
            aspectTransitionSession,
        )
        removeAspectTransitionOverlay()
        aspectTransitionSession = null
        aspectTransitionInProgress = false
    }

    private fun scheduleAspectTransitionTimeout() {
        cancelAspectTransitionTimeout()
        val r =
            Runnable {
                if (!aspectTransitionInProgress) return@Runnable
                Log.w(TAG, "aspect transition timeout — forcing preview visible")
                ensurePreviewVisible()
            }
        aspectTransitionTimeoutRunnable = r
        binding.previewView.postDelayed(r, ASPECT_TRANSITION_TIMEOUT_MS)
    }

    private fun cancelAspectTransitionTimeout() {
        aspectTransitionTimeoutRunnable?.let { binding.previewView.removeCallbacks(it) }
        aspectTransitionTimeoutRunnable = null
    }

    /** Rebind without snapshot overlay when PixelCopy is unavailable. */
    private fun rebindIdlePreviewForAspectChangeFallback(entry: CameraEntry) {
        ensurePreviewVisible()
        applyPreviewAspectMode()
        startIdlePreviewForEntry(entry)
        Log.i(
            TAG,
            "Preview aspect → ${previewAspectMode.name} preview=${idlePreviewTargetSize()} (no snapshot)",
        )
    }

    /** Keeps preview layout in sync when navigation-bar insets change. */
    private fun wirePreviewContainerInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            if (navBottom != navigationBarInsetBottom) {
                navigationBarInsetBottom = navBottom
                applyPreviewAspectMode()
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    /** Window-space crop for aspect-transition snapshot (preview strip under top bar). */
    private fun previewSnapshotSrcRect(): Rect? {
        val bounds = previewContainerBounds() ?: return null
        val (w, h) = bounds
        val rootLoc = IntArray(2)
        binding.root.getLocationInWindow(rootLoc)
        val left = rootLoc[0]
        val top = rootLoc[1] + binding.topBar.bottom
        return Rect(left, top, left + w, top + h)
    }

    /** Usable preview region: app top bar bottom → Android nav bar top. */
    private fun previewContainerBounds(): Pair<Int, Int>? {
        val containerW = binding.root.width
        if (containerW <= 0) return null
        val containerH =
            (binding.root.height - binding.topBar.bottom - navigationBarInsetBottom)
                .coerceAtLeast(0)
        if (containerH <= 0) return null
        return containerW to containerH
    }

    /** Applies [previewAspectMode] to preview layout ratio and scale type. */
    private fun applyPreviewAspectMode() {
        val mode = previewAspectMode
        idlePreview.setFitCenter(true)

        binding.root.post {
            val container = previewContainerBounds()
            if (container == null) {
                binding.root.post { applyPreviewAspectMode() }
                return@post
            }
            val (containerW, containerH) = container
            val targetW = containerW
            val targetH = containerH

            val lp = binding.previewContainer.layoutParams as ConstraintLayout.LayoutParams
            lp.topToBottom = R.id.topBar
            lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            lp.verticalBias = 0.5f
            lp.horizontalBias = 0.5f
            lp.bottomMargin = navigationBarInsetBottom
            lp.constrainedHeight = false
            lp.constrainedWidth = false
            lp.matchConstraintMaxHeight = 0
            lp.matchConstraintMaxWidth = 0
            lp.dimensionRatio = null
            lp.width = targetW
            lp.height = targetH
            lp.matchConstraintDefaultHeight = ConstraintLayout.LayoutParams.MATCH_CONSTRAINT_SPREAD
            lp.matchConstraintDefaultWidth = ConstraintLayout.LayoutParams.MATCH_CONSTRAINT_SPREAD
            Log.i(
                TAG,
                "Preview bounds mode=${mode.name} container=${containerW}x$containerH " +
                    "viewport=${targetW}x$targetH navInset=$navigationBarInsetBottom",
            )
            binding.previewContainer.layoutParams = lp
            binding.previewContainer.requestLayout()
            binding.previewView.post {
                if (::idlePreview.isInitialized) {
                    idlePreview.refreshTransform()
                }
                if (camera2EmbeddedVideoConfig != null) {
                    updateCamera2EmbeddedPreviewTransform()
                }
            }
        }
    }

    private fun updatePreviewAspectButton() {
        val mode = previewAspectMode
        binding.btnPreviewAspect.text = getString(mode.labelRes)
        val canChange = !isCaptureBusy() && !aspectTransitionInProgress
        binding.btnPreviewAspect.isEnabled = canChange
        binding.btnPreviewAspect.alpha = if (canChange) 1f else 0.45f
    }

    /** Tap preview → start video when idle, stop when recording (same as voice stop command). */
    private fun wirePreviewTap() {
        binding.previewView.setOnClickListener { onPreviewTapped() }
    }

    private fun onPreviewTapped() {
        screenIdleDimmer.notifyUserActivity()
        if (isVideoRecording()) {
            stopActiveVideoRecording()
        } else {
            startVideoRecording()
        }
    }

    private fun initAudioFeedback() {
        // No init needed: bundled raw audio clips are decoded on demand by MediaPlayer.
    }

    /**
     * Locks STREAM_MUSIC at [FEEDBACK_VOLUME_FRACTION] of max for the duration of audio feedback,
     * then restores the user's original volume when the last in-flight feedback finishes.
     * Re-entrant: stacked plays share one save/restore cycle.
     */
    private fun beginFeedbackVolumeLock() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (feedbackActiveCount == 0) {
            try {
                savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = (max * FEEDBACK_VOLUME_FRACTION).toInt().coerceAtLeast(1)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not lock feedback volume", e)
            }
        }
        feedbackActiveCount++
    }

    private fun endFeedbackVolumeLock() {
        feedbackActiveCount = (feedbackActiveCount - 1).coerceAtLeast(0)
        if (feedbackActiveCount == 0) {
            val saved = savedMusicVolume
            savedMusicVolume = null
            if (saved != null) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    am?.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
                } catch (e: Throwable) {
                    Log.w(TAG, "Could not restore feedback volume", e)
                }
            }
        }
    }

    /** Plays the bundled shutter click. Fire-and-forget. */
    private fun playShutterClip() {
        if (!audioFeedbackEnabled) return
        playRawClip(R.raw.shutter, after = null, fallbackMs = SHUTTER_FALLBACK_RELEASE_MS)
    }

    /** Fire-and-forget voice clip — used for "video saved" after the mic has been released. */
    private fun playVoiceClip(rawId: Int) {
        if (!audioFeedbackEnabled) return
        playRawClip(rawId, after = null, fallbackMs = VOICE_FALLBACK_RELEASE_MS)
    }

    /**
     * Plays [rawId], then runs [after] on the main thread when playback completes (or fails).
     * Used to chain "开始录像" → mic + camera start, so the announcement is never recorded.
     */
    private fun playVoiceClipThenRun(rawId: Int, after: Runnable) {
        if (!audioFeedbackEnabled) {
            after.run()
            return
        }
        playRawClip(rawId, after = after, fallbackMs = VOICE_FALLBACK_RELEASE_MS)
    }

    /**
     * Decodes [rawId] via [MediaPlayer], plays it once at full gain on STREAM_MUSIC (which is locked
     * to [FEEDBACK_VOLUME_FRACTION]), and tears the player down on completion / error / timeout.
     * The completion callback also fires [after] (if any) on the main thread.
     */
    private fun playRawClip(rawId: Int, after: Runnable?, fallbackMs: Long) {
        beginFeedbackVolumeLock()
        val fired = AtomicBoolean(false)
        val cleanup = Runnable {
            if (fired.compareAndSet(false, true)) {
                endFeedbackVolumeLock()
                after?.run()
            }
        }

        val mp: MediaPlayer? =
            try {
                MediaPlayer.create(this, rawId)
            } catch (e: Throwable) {
                Log.w(TAG, "MediaPlayer.create failed for raw $rawId", e)
                null
            }
        if (mp == null) {
            cleanup.run()
            return
        }

        mp.setOnCompletionListener { player ->
            try { player.release() } catch (_: Throwable) { /* ignore */ }
            runOnUiThread(cleanup)
        }
        mp.setOnErrorListener { player, what, extra ->
            Log.w(TAG, "MediaPlayer error what=$what extra=$extra for raw $rawId")
            try { player.release() } catch (_: Throwable) { /* ignore */ }
            runOnUiThread(cleanup)
            true
        }
        try {
            mp.setVolume(1.0f, 1.0f)
            mp.start()
        } catch (e: Throwable) {
            Log.w(TAG, "MediaPlayer.start failed for raw $rawId", e)
            try { mp.release() } catch (_: Throwable) { /* ignore */ }
            cleanup.run()
            return
        }

        // Safety net: if the player never reports completion (extremely rare on this device class)
        // we still release the volume lock and chain any follow-up action.
        binding.statusText.postDelayed({
            if (!fired.get()) {
                try { mp.release() } catch (_: Throwable) { /* ignore */ }
            }
            cleanup.run()
        }, fallbackMs)
    }

    private fun ensurePermissions() {
        val needed = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        val toAsk = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (toAsk.isEmpty()) {
            binding.previewView.doOnLayout { startCamera() }
        } else {
            permissionLauncher.launch(toAsk.toTypedArray())
        }
    }

    private fun startCamera() {
        synchronized(this) {
            if (cameraStarted) return
        }
        cameraEntries = CameraEnumerator.enumerate(this)
        val backIndex =
            cameraEntries.indexOfFirst { it.facing == CameraCharacteristics.LENS_FACING_BACK }
        cameraIndex = if (backIndex >= 0) backIndex else 0
        val first = cameraEntries.getOrNull(cameraIndex)
        if (first != null) {
            synchronized(this) { cameraStarted = true }
            ensurePreviewVisible()
            startIdlePreviewForEntry(first)
        } else {
            setStatusText(getString(R.string.status_error, "no available camera"))
        }
        initVoskIfNeeded()
    }

    private fun startIdlePreviewForEntry(entry: CameraEntry) {
        recordSessionController?.camera2?.setLensFacing(entry.facing)
        val target = idlePreviewTargetSize()
        val previewSize =
            idlePreview.pickPreviewSize(
                entry.cameraId,
                target,
                previewAspectMode.previewAspectRatio(),
            )
        val aspect = previewAspectMode.previewAspectRatio()
        val tier = captureResolutionTier
        val mgr = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val jpegSizes = CaptureResolutionResolver.queryJpegSizes(mgr, entry.cameraId)
        val jpegSize =
            CaptureResolutionResolver.resolveJpegSize(jpegSizes, aspect, tier)
                ?: android.util.Size(1920, 1080)
        val config =
            Camera2PreviewController.Config(
                cameraId = entry.cameraId,
                previewSize = previewSize,
                jpegSize = jpegSize,
            )
        idlePreview.configure(config)
        binding.previewView.doOnLayout {
            if (::idlePreview.isInitialized) {
                idlePreview.refreshTransform()
            }
        }
        startPreviewFramePersonDetection()
    }

    private fun startPreviewFramePersonDetection() {
        if (!autoPersonRecordEnabled || !cameraStarted) return
        val analyzer = previewFramePersonAnalyzer ?: return
        analyzer.start(binding.previewView, idlePreview.previewDetectionRotation())
        personWatchdog?.resetTimers()
        if (!isCaptureBusy()) {
            startStatusRotatorIfIdle()
        }
    }

    private fun stopPreviewFramePersonDetection() {
        previewFramePersonAnalyzer?.stop()
        personWatchdog?.resetTimers()
    }

    private fun updatePreviewFramePersonDetectionRotation() {
        val analyzer = previewFramePersonAnalyzer ?: return
        if (camera2RecordingActive) {
            val cfg = camera2EmbeddedVideoConfig ?: return
            analyzer.updateRotation(
                personDetectionRotationForConfig(cfg, camera2EmbeddedLensFacing),
            )
        } else {
            analyzer.updateRotation(idlePreview.previewDetectionRotation())
        }
    }

    private fun personDetectionRotationForConfig(
        config: Camera2VideoRecorder.VideoConfig,
        lensFacing: Int,
    ): Int {
        val displayDeg =
            Camera2TextureViewTransform.surfaceRotationToDegrees(
                displayForEmbeddedPreview().rotation,
            )
        return Camera2TextureViewTransform.previewRotationDegrees(
            config.sensorOrientation,
            displayDeg,
            lensFacing,
        )
    }

    private fun idlePreviewTargetSize(): Size = previewAspectMode.idlePreviewTargetSize()

    private fun initVoskIfNeeded() {
        if (voskVoiceHelper != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        voskVoiceHelper =
            VoskVoiceHelper(
                context = applicationContext,
                voicePhrases = voiceCommandPhrases,
                onStatus = { msg -> onVoskStatus(msg) },
                onInitFailed = {
                    voskVoiceHelper?.shutdown()
                    voskVoiceHelper = null
                },
                onPhoto = {
                    screenIdleDimmer.notifyUserActivity()
                    capturePhoto()
                },
                onStartVideo = {
                    screenIdleDimmer.notifyUserActivity()
                    if (!isVideoRecording()) {
                        startVideoRecording()
                    }
                },
                onStopVideo = {
                    screenIdleDimmer.notifyUserActivity()
                    stopActiveVideoRecording()
                },
            )
        voskVoiceHelper?.prepareAndStart()
    }

    private fun capturePhoto() {
        if (isVideoRecording() || videoStartPending) {
            setStatusTextRes(R.string.status_photo_busy_recording)
            scheduleReturnToListeningPrompt()
            return
        }
        voskVoiceHelper?.setPaused(true)
        playShutterClip()
        val name =
            "IMG_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())}.jpg"
        val temp = File(cacheDir, "vcapture_${System.currentTimeMillis()}.jpg")
        idlePreview.captureStill(
            object : Camera2PreviewController.StillCaptureCallback {
                override fun onCaptured(jpegBytes: ByteArray) {
                    runOnUiThread { flashTorchPulse() }
                    photoPublishExecutor.execute {
                        var ok = false
                        try {
                            temp.writeBytes(jpegBytes)
                            ok = publishJpegFromFile(temp, name)
                        } catch (e: Exception) {
                            Log.e(TAG, "publishJpegFromFile crashed", e)
                        }
                        val publishOk = ok
                        runOnUiThread {
                            if (!temp.delete()) {
                                Log.w(TAG, "Could not delete temp capture ${temp.absolutePath}")
                            }
                            voskVoiceHelper?.setPaused(false)
                            if (publishOk) {
                                setStatusTextRes(R.string.status_saved_photo)
                            } else {
                                setStatusText(
                                    getString(R.string.status_error, "Could not publish photo"),
                                )
                            }
                            scheduleReturnToListeningPrompt()
                        }
                    }
                }

                override fun onError(message: String) {
                    if (temp.exists()) temp.delete()
                    Log.e(TAG, "captureStill failed: $message")
                    voskVoiceHelper?.setPaused(false)
                    setStatusText(getString(R.string.status_error, message))
                    scheduleReturnToListeningPrompt()
                }
            },
        )
    }

    /** Lights the LED briefly as photo-taken feedback. */
    private fun flashTorchPulse() {
        setTorch(true)
        binding.statusText.postDelayed({ setTorch(false) }, PHOTO_TORCH_PULSE_MS)
    }

    /** Recolors the top band + system status bar for the recording state. */
    private fun setTopBarVideoRecording(active: Boolean) {
        val c = if (active) actionBarColorRecording else actionBarColorIdle
        binding.topBar.setBackgroundColor(c)
        window.statusBarColor = c
        updatePreviewAspectButton()
        if (!active) {
            hideStorageWarningAfterRecording()
        }
    }

    private fun storageMonitorPath(): File = Environment.getExternalStorageDirectory()

    private fun startStorageMonitor() {
        updateStorageStatusUi()
        scheduleNextStoragePoll()
    }

    private fun stopStorageMonitor() {
        storagePollRunnable?.let { storageMonitorHandler.removeCallbacks(it) }
        storagePollRunnable = null
    }

    private fun scheduleNextStoragePoll() {
        storagePollRunnable?.let { storageMonitorHandler.removeCallbacks(it) }
        storagePollRunnable =
            Runnable {
                if (!isFinishing) {
                    updateStorageStatusUi()
                    scheduleNextStoragePoll()
                }
            }
        storageMonitorHandler.postDelayed(
            storagePollRunnable!!,
            RecordingStorageMonitor.POLL_INTERVAL_MS,
        )
    }

    private fun updateStorageStatusUi() {
        val snapshot = RecordingStorageMonitor.querySnapshot(storageMonitorPath())
        val level = RecordingStorageMonitor.fillLevel(snapshot)
        val barLevel = RecordingStorageMonitor.barLevel(snapshot)
        binding.recordingStorageBar.setStorage(level, snapshot.freeBytes, barLevel)
        if (isVideoRecording() &&
            RecordingStorageMonitor.isLowStorage(snapshot.freeBytes) &&
            !storageLowWarningShown
        ) {
            storageLowWarningShown = true
            binding.storageWarningBanner.visibility = View.VISIBLE
        }
    }

    private fun resetStorageWarningForRecording() {
        storageLowWarningShown = false
        binding.storageWarningBanner.visibility = View.GONE
    }

    private fun hideStorageWarningAfterRecording() {
        binding.storageWarningBanner.visibility = View.GONE
        storageLowWarningShown = false
    }

    private fun applyTopBarIdleColor() {
        binding.topBar.setBackgroundColor(actionBarColorIdle)
        window.statusBarColor = actionBarColorIdle
    }

    private fun restoreIdlePreviewImmediate() {
        if (isVideoRecording() || videoStartPending) {
            restoreIdleAttempt = 0
            return
        }
        releaseRecordingEmbeddedSurface()
        val entry = cameraEntries.getOrNull(cameraIndex) ?: run {
            restoreIdleAttempt = 0
            return
        }
        ensurePreviewVisible()
        startIdlePreviewForEntry(entry)
        applyPreviewAspectMode()
        restoreIdleAttempt = 0
        lastRecordPathForRestore = null
        binding.previewView.post { updatePreviewFramePersonDetectionRotation() }
    }

    private fun restoreIdlePreviewAfterRecording() {
        if (!::binding.isInitialized) {
            restoreIdlePreviewImmediate()
            return
        }
        binding.previewView.removeCallbacks(deferredRestoreIdleRunnable)
        restoreIdleAttempt = 0
        binding.previewView.postDelayed(
            deferredRestoreIdleRunnable,
            RESTORE_IDLE_PREVIEW_DELAY_MS,
        )
    }

    /**
     * Toggles the LED torch via idle preview capture requests (or CameraManager on API 33+).
     */
    private fun setTorch(on: Boolean) {
        if (on && !idlePreview.hasFlash()) return
        if (on) {
            tryDimTorch()
        }
        idlePreview.setTorch(on)
    }

    /** Best-effort variable-brightness torch on Android 13+. No-op on older devices. */
    private fun tryDimTorch() {
        val cameraId = dimmableBackCameraId ?: return
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager ?: return
            val maxLevel = mgr.getCameraCharacteristics(cameraId)
                .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)
                ?: 1
            val target = (maxLevel * FEEDBACK_TORCH_FRACTION).toInt().coerceAtLeast(1)
            mgr.turnOnTorchWithStrengthLevel(cameraId, target)
        } catch (e: Throwable) {
            Log.d(TAG, "variable torch brightness unsupported; using full LED", e)
        }
    }

    /**
     * True only when the OS *and* hardware support variable LED brightness. Used to decide whether
     * the video torch should be lit at all — on devices that can only do on/off LED we skip the
     * video torch entirely so it does not blow out the recording.
     */
    private val canDimVideoTorch: Boolean by lazy { dimmableBackCameraId != null }

    /** Returns the back-camera id whose flash supports `strength > 1`, or null if no such lens. */
    private val dimmableBackCameraId: String? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@lazy null
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager
                ?: return@lazy null
            mgr.cameraIdList.firstOrNull { id ->
                val ch = mgr.getCameraCharacteristics(id)
                val facing = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                val isBack =
                    facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
                val hasFlash =
                    ch.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val maxLevel = ch.get(
                    android.hardware.camera2.CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL,
                ) ?: 1
                isBack && hasFlash && maxLevel > 1
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Cycles to the next available camera in [cameraEntries]. Loops through every lens CameraX
     * exposes for this device — typically `[back, front]`, but on phones that expose multiple
     * physical back lenses (wide/ultra-wide/tele) each is its own stop in the cycle.
     * Refused while a video is recording so the muxer/mic flow is never interrupted.
     */
    private fun cycleCamera() {
        if (isVideoRecording()) {
            setStatusTextRes(R.string.status_camera_switch_busy)
            scheduleReturnToListeningPrompt()
            return
        }
        if (cameraEntries.size <= 1) {
            val msg = if (cameraEntries.isEmpty()) "no cameras" else "only one camera"
            setStatusText(getString(R.string.status_camera_switch_failed, msg))
            scheduleReturnToListeningPrompt()
            return
        }
        val next = (cameraIndex + 1) % cameraEntries.size
        val entry = cameraEntries[next]
        ensurePreviewVisible()
        startIdlePreviewForEntry(entry)
        cameraIndex = next
        setStatusText(getString(R.string.status_camera_using, entry.label))
        scheduleReturnToListeningPrompt()
    }

    private fun scheduleReturnToListeningPrompt() {
        stopStatusRotator()
        listeningResumeRunnable?.let { binding.statusText.removeCallbacks(it) }
        val r = Runnable { showIdleListeningStatus() }
        listeningResumeRunnable = r
        binding.statusText.postDelayed(r, LISTENING_STATUS_RESUME_MS)
    }

    /**
     * Copies [tempFile] into **DCIM/RubyCam** via MediaStore (Q+) or direct file + scan (older).
     */
    private fun publishJpegFromFile(tempFile: File, displayName: String): Boolean {
        if (!tempFile.exists() || tempFile.length() == 0L) {
            Log.e(TAG, "publishJpegFromFile: missing or empty temp")
            return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, dcimRubyCamRelativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(collection, cv)
            if (uri == null) {
                Log.e(TAG, "MediaStore insert returned null (collection=$collection)")
                return saveJpegToDcimAndScan(tempFile, displayName)
            }
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    tempFile.inputStream().use { input -> input.copyTo(out) }
                } ?: run {
                    Log.e(TAG, "openOutputStream returned null for $uri")
                    contentResolver.delete(uri, null, null)
                    return saveJpegToDcimAndScan(tempFile, displayName)
                }
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                contentResolver.update(uri, done, null, null)
                true
            } catch (e: Exception) {
                Log.e(TAG, "publish to MediaStore failed", e)
                try {
                    contentResolver.delete(uri, null, null)
                } catch (_: Throwable) {
                    // ignore
                }
                saveJpegToDcimAndScan(tempFile, displayName)
            }
        } else {
            saveJpegToDcimAndScan(tempFile, displayName)
        }
    }

    private fun saveJpegToDcimAndScan(tempFile: File, displayName: String): Boolean {
        return try {
            val dir =
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "RubyCam",
                ).apply { mkdirs() }
            val dest = File(dir, displayName)
            tempFile.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(
                this,
                arrayOf(dest.absolutePath),
                arrayOf("image/jpeg"),
            ) { _, _ -> }
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveJpegToDcimAndScan failed", e)
            false
        }
    }

    /**
     * Allocates **unique** cache paths per recording. Second-precision timestamps alone caused
     * `rc_v_*` / `rc_a_*` collisions when back-to-back auto clips stopped in the same second — the
     * new encode could overwrite files still read by [finalizeRecordedVideo], hanging mux at
     * “saving”.
     */
    private fun allocateVideoCaptureArtifacts(): Triple<File, File, String> {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())
        val unique = "${ts}_${System.nanoTime()}"
        val videoFile = File(cacheDir, "rc_v_$unique.mp4")
        val audioSidecar =
            File(cacheDir, "rc_a_$unique.${LiveAacStreamRecorder.FILE_EXTENSION}")
        val displayName = "VID_$ts.mp4"
        return Triple(videoFile, audioSidecar, displayName)
    }

    private fun startVideoRecording() {
        if (!cameraStarted || isCaptureBusy()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val (videoFile, audioSidecar, name) = allocateVideoCaptureArtifacts()
        pendingVideoFile = videoFile
        pendingAudioSidecar = audioSidecar
        pendingVideoDisplayName = name
        pendingVideoPublishUri = createPendingVideoMediaUri(name)
        personWatchdog?.resetTimers()

        videoCaptureInProgress = true
        // Play "开始录像" first so the announcement is NOT captured by the mic.
        videoStartPending = true
        updatePreviewAspectButton()
        playVoiceClipThenRun(R.raw.voice_start_video) {
            videoStartPending = false
            updatePreviewAspectButton()
            if (isVideoRecording()) {
                endVideoCaptureStartup()
                return@playVoiceClipThenRun
            }
            if (pendingVideoFile !== videoFile) {
                endVideoCaptureStartup()
                return@playVoiceClipThenRun
            }
            if (!videoCaptureInProgress) return@playVoiceClipThenRun
            beginVideoCapture(videoFile, audioSidecar, autoStarted = false)
        }
    }

    /** Person held in frame ≥2 s — same voice clip + capture flow as manual start. */
    private fun startVideoRecordingAuto() {
        if (!cameraStarted) return
        if (!autoPersonRecordEnabled) return
        if (isCaptureBusy()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val (videoFile, audioSidecar, name) = allocateVideoCaptureArtifacts()
        pendingVideoFile = videoFile
        pendingAudioSidecar = audioSidecar
        pendingVideoDisplayName = name
        pendingVideoPublishUri = createPendingVideoMediaUri(name)
        personWatchdog?.resetTimers()
        setStatusTextRes(R.string.status_person_auto_start)

        videoCaptureInProgress = true
        videoStartPending = true
        updatePreviewAspectButton()
        playVoiceClipThenRun(R.raw.voice_start_video) {
            videoStartPending = false
            updatePreviewAspectButton()
            if (isVideoRecording()) {
                endVideoCaptureStartup()
                return@playVoiceClipThenRun
            }
            if (pendingVideoFile !== videoFile) {
                endVideoCaptureStartup()
                return@playVoiceClipThenRun
            }
            if (!videoCaptureInProgress) return@playVoiceClipThenRun
            beginVideoCapture(videoFile, audioSidecar, autoStarted = true)
        }
    }

    private fun beginVideoCapture(
        videoFile: File,
        audioSidecar: File,
        autoStarted: Boolean,
    ) {
        if (isVideoRecording()) return
        if (!videoCaptureInProgress) {
            videoCaptureInProgress = true
        }
        if (::binding.isInitialized) {
            binding.previewView.removeCallbacks(deferredRestoreIdleRunnable)
        }
        cancelPendingCamera2Start()
        restoreIdleAttempt = 0
        recordingStartMode =
            if (autoStarted) RecordingStartMode.PERSON_AUTO else RecordingStartMode.MANUAL
        pendingVideoTimelapse = timelapseEnabled
        pendingVideoTimelapseWithAudio = timelapseWithAudioEnabled
        val recordAudio = !timelapseEnabled
        if (timelapseWithAudioEnabled) {
            beginSlideshowTimelapseCapture(videoFile, audioSidecar, autoStarted)
            return
        }
        if (voskVoiceHelper?.startSharedMicForVideo(audioSidecar, recordAudio = recordAudio) != true) {
            pendingVideoTimelapse = false
            pendingVideoTimelapseWithAudio = false
            recordingStartMode = null
            abandonPendingVideoMediaUri()
            clearPendingVideoFiles()
            endVideoCaptureStartup()
            setStatusText(getString(R.string.status_error, "Could not start microphone for video"))
            scheduleReturnToListeningPrompt()
            return
        }

        val entry = cameraEntries.getOrNull(cameraIndex)
        val controller = recordSessionController
        if (entry == null || controller == null) {
            abortVideoCaptureStart(
                videoFile,
                audioSidecar,
                showError = "Camera not ready",
            )
            return
        }

        val startMode = recordingStartMode ?: RecordingStartMode.MANUAL
        val path = controller.pathFor(startMode)
        currentRecordPath = path
        controller.logPathChoice(entry.cameraId, path)
        Log.i(
            TAG,
            "record start lens=${entry.cameraId} facing=${facingLabel(entry.facing)} " +
                "startMode=$startMode path=${controller.pathLabel(path)}",
        )

        beginCamera2VideoCapture(
            videoFile,
            audioSidecar,
            autoStarted,
            entry,
            controller,
        )
    }

    /**
     * Timelapse with audio: continuous mic + periodic JPEG stills; each still is encoded into
     * the video file as it arrives ([TimelapseSlideshowRecorder]). Stop only muxes AAC.
     */
    private fun beginSlideshowTimelapseCapture(
        videoFile: File,
        audioSidecar: File,
        autoStarted: Boolean,
    ) {
        recordingStartMode =
            if (autoStarted) RecordingStartMode.PERSON_AUTO else RecordingStartMode.MANUAL
        if (voskVoiceHelper?.startSharedMicForVideo(audioSidecar, recordAudio = true) != true) {
            pendingVideoTimelapseWithAudio = false
            recordingStartMode = null
            abandonPendingVideoMediaUri()
            clearPendingVideoFiles()
            endVideoCaptureStartup()
            setStatusText(getString(R.string.status_error, "Could not start microphone for video"))
            scheduleReturnToListeningPrompt()
            return
        }
        slideshowVideoRecorder = TimelapseSlideshowRecorder(videoFile)
        slideshowStartElapsedMs = SystemClock.elapsedRealtime()
        slideshowRecordingActive = true
        slideshowStopPending = false
        endVideoCaptureStartup()
        Log.i(
            TAG,
            "slideshow timelapse start interval=${timelapseIntervalSec}s incremental video encode",
        )
        onVideoRecordingStarted(autoStarted)
        if (autoStarted) {
            scheduleCamera2PersonAutoMaxDurationCap()
        }
        captureSlideshowStill()
    }

    private fun cancelSlideshowCaptureTimer() {
        slideshowCaptureRunnable?.let { mainHandler.removeCallbacks(it) }
        slideshowCaptureRunnable = null
    }

    private fun clearSlideshowSession() {
        cancelSlideshowCaptureTimer()
        slideshowRecordingActive = false
        slideshowStillInFlight = false
        slideshowStopPending = false
        slideshowStopHadError = false
        slideshowStopErrText = null
        val recorder = slideshowVideoRecorder
        slideshowVideoRecorder = null
        if (recorder != null) {
            photoPublishExecutor.execute { recorder.cancel() }
        }
    }

    private fun captureSlideshowStill() {
        if (!slideshowRecordingActive || slideshowStillInFlight) return
        slideshowStillInFlight = true
        idlePreview.captureStill(
            object : Camera2PreviewController.StillCaptureCallback {
                override fun onCaptured(jpegBytes: ByteArray) {
                    val elapsedMs =
                        (SystemClock.elapsedRealtime() - slideshowStartElapsedMs).coerceAtLeast(0L)
                    photoPublishExecutor.execute {
                        val recorder = slideshowVideoRecorder
                        if (recorder != null && !slideshowStopHadError) {
                            if (!recorder.onStillCaptured(jpegBytes, elapsedMs)) {
                                Log.e(TAG, "slideshow incremental encode failed at ${elapsedMs}ms")
                            } else {
                                Log.d(
                                    TAG,
                                    "slideshow still #${recorder.capturedStillCount} " +
                                        "(${jpegBytes.size} bytes, ${elapsedMs}ms)",
                                )
                            }
                        }
                        runOnUiThread {
                            slideshowStillInFlight = false
                            if (slideshowStopPending) {
                                finishSlideshowRecordingOnExecutor()
                            } else if (slideshowRecordingActive) {
                                scheduleNextSlideshowCapture()
                            }
                        }
                    }
                }

                override fun onError(message: String) {
                    Log.w(TAG, "slideshow still capture failed: $message")
                    runOnUiThread {
                        slideshowStillInFlight = false
                        if (slideshowStopPending) {
                            finishSlideshowRecordingOnExecutor()
                        } else if (slideshowRecordingActive) {
                            scheduleNextSlideshowCapture()
                        }
                    }
                }
            },
        )
    }

    private fun scheduleNextSlideshowCapture() {
        if (!slideshowRecordingActive) return
        val intervalMs = (timelapseIntervalSec * 1000f).toLong().coerceAtLeast(1_000L)
        cancelSlideshowCaptureTimer()
        slideshowCaptureRunnable =
            Runnable {
                slideshowCaptureRunnable = null
                if (slideshowRecordingActive) {
                    captureSlideshowStill()
                }
            }
        mainHandler.postDelayed(slideshowCaptureRunnable!!, intervalMs)
    }

    private fun stopSlideshowRecording(hadError: Boolean, errText: String?) {
        if (!slideshowRecordingActive && !slideshowStopPending) return
        slideshowRecordingActive = false
        cancelSlideshowCaptureTimer()
        slideshowStopHadError = hadError
        slideshowStopErrText = errText
        slideshowStopPending = true
        if (slideshowStillInFlight) {
            return
        }
        finishSlideshowRecordingOnExecutor()
    }

    private fun finishSlideshowRecordingOnExecutor() {
        slideshowStopPending = false
        val hadError = slideshowStopHadError
        val errText = slideshowStopErrText
        val stopElapsedMs =
            (SystemClock.elapsedRealtime() - slideshowStartElapsedMs).coerceAtLeast(1L)
        photoPublishExecutor.execute {
            val recorder = slideshowVideoRecorder
            val ok =
                if (hadError) {
                    recorder?.cancel()
                    false
                } else if (recorder == null || recorder.capturedStillCount == 0) {
                    recorder?.cancel()
                    false
                } else {
                    recorder.finish(stopElapsedMs)
                }
            slideshowVideoRecorder = null
            runOnUiThread {
                onVideoRecordingEnded(
                    hadError = hadError || !ok,
                    errText =
                        when {
                            hadError -> errText
                            !ok -> "No timelapse frames captured"
                            else -> null
                        },
                )
            }
        }
    }

    private fun abortVideoCaptureStart(
        videoFile: File,
        audioSidecar: File,
        showError: String? = null,
    ) {
        detachCamera2EmbeddedPreview()
        abandonPendingVideoMediaUri()
        cancelPendingCamera2Start()
        cancelCamera2PersonAutoMaxDurationCap()
        setTopBarVideoRecording(false)
        torchKeepOn = false
        setTorch(false)
        recordingStartMode = null
        pendingVideoTimelapse = false
        pendingVideoTimelapseWithAudio = false
        clearSlideshowSession()
        currentRecordPath = null
        endVideoCaptureStartup()
        restoreIdlePreviewAfterRecording()
        voskVoiceHelper?.stopSharedMicCaptureForVideo()
        voskVoiceHelper?.resumeListeningAfterVideo()
        clearPendingVideoFiles()
        try {
            videoFile.delete()
        } catch (_: Throwable) {
        }
        try {
            audioSidecar.delete()
        } catch (_: Throwable) {
        }
        if (showError != null) {
            setStatusText(getString(R.string.status_error, showError))
        }
        scheduleReturnToListeningPrompt()
    }

    /**
     * Person left frame during PERSON_AUTO startup (voice clip / Camera2 open) — cancel without
     * treating it as a record failure.
     */
    private fun abortPendingPersonAutoCapture() {
        if (camera2RecordingActive) {
            stopActiveVideoRecording()
            return
        }
        if (slideshowRecordingActive) {
            stopSlideshowRecording(hadError = false, errText = null)
            personWatchdog?.resetTimers()
            return
        }
        if (!videoCaptureInProgress) return
        val vf = pendingVideoFile
        val af = pendingAudioSidecar
        if (vf == null || af == null) {
            endVideoCaptureStartup()
            personWatchdog?.resetTimers()
            scheduleReturnToListeningPrompt()
            return
        }
        cancelPendingCamera2Start()
        recordSessionController?.camera2?.stopRecording()
        abortVideoCaptureStart(vf, af, showError = null)
        personWatchdog?.resetTimers()
    }

    private fun facingLabel(facing: Int): String =
        when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            else -> "facing=$facing"
        }

    private fun cancelPendingCamera2Start() {
        pendingCamera2StartRunnable?.let { binding.previewView.removeCallbacks(it) }
        pendingCamera2StartRunnable = null
    }

    private fun scheduleCamera2PersonAutoMaxDurationCap() {
        cancelCamera2PersonAutoMaxDurationCap()
        val capToken = personAutoMaxDurationCapSeq
        val r =
            Runnable {
                personAutoMaxDurationStopRunnable = null
                if (personAutoMaxDurationCapSeq != capToken) {
                    return@Runnable
                }
                Log.i(
                    TAG,
                    "PERSON_AUTO Camera2 max-duration cap " +
                        "(${PERSON_AUTO_CAMERA2_MAX_DURATION_MS}ms) reached → stop",
                )
                if (isVideoRecording()) {
                    setStatusTextRes(R.string.status_person_auto_max_duration)
                    stopActiveVideoRecording()
                }
            }
        personAutoMaxDurationStopRunnable = r
        mainHandler.postDelayed(r, PERSON_AUTO_CAMERA2_MAX_DURATION_MS)
    }

    private fun cancelCamera2PersonAutoMaxDurationCap() {
        personAutoMaxDurationStopRunnable?.let { mainHandler.removeCallbacks(it) }
        personAutoMaxDurationStopRunnable = null
        personAutoMaxDurationCapSeq++
    }

    private fun beginCamera2VideoCapture(
        videoFile: File,
        audioSidecar: File,
        autoStarted: Boolean,
        entry: CameraEntry,
        controller: RecordSessionController,
    ) {
        setStatusTextRes(R.string.status_video_preparing)
        cancelPendingCamera2Start()

        val recorder = controller.camera2
        recorder.setLensFacing(entry.facing)
        val callback =
            object : Camera2VideoRecorder.Callback {
                override fun onRecordingStarted(config: Camera2VideoRecorder.VideoConfig) {
                    camera2RecordingActive = true
                    endVideoCaptureStartup()
                    attachCamera2EmbeddedPreview(config, entry.facing)
                    Log.i(
                        TAG,
                        "recording Camera2 ${config.videoSize.width}x${config.videoSize.height} " +
                            "previewFramePersonDetection=active",
                    )
                    onVideoRecordingStarted(autoStarted)
                    updatePreviewFramePersonDetectionRotation()
                    if (autoStarted) {
                        Log.i(
                            TAG,
                            "Camera2 PERSON_AUTO recording: scheduling max-duration cap " +
                                "${PERSON_AUTO_CAMERA2_MAX_DURATION_MS}ms " +
                                "(previewFrameDetection=active)",
                        )
                        scheduleCamera2PersonAutoMaxDurationCap()
                    }
                }

                override fun onRecordingStopped(path: String, success: Boolean, error: String?) {
                    camera2RecordingActive = false
                    endVideoCaptureStartup()
                    cancelCamera2PersonAutoMaxDurationCap()
                    val hadError = !success || error != null
                    val errText = error ?: "Camera2 stop failed"
                    onVideoRecordingEnded(hadError, if (hadError) errText else null)
                }

                override fun onError(message: String) {
                    cancelCamera2PersonAutoMaxDurationCap()
                    endVideoCaptureStartup()
                    if (camera2RecordingActive) {
                        camera2RecordingActive = false
                        onVideoRecordingEnded(hadError = true, errText = message)
                    } else {
                        abortVideoCaptureStart(videoFile, audioSidecar, showError = message)
                    }
                }
            }

        val startRunnable =
            Runnable {
                pendingCamera2StartRunnable = null
                if (pendingVideoFile !== videoFile) {
                    runOnUiThread {
                        restoreIdlePreviewAfterRecording()
                        abortVideoCaptureStart(videoFile, audioSidecar)
                    }
                    return@Runnable
                }
                val surfaceRotForSeed = embeddedHostDisplaySurfaceRotation()
                recorder.notifyDisplayRotationForNextResolve(surfaceRotForSeed)
                val recordAspect = previewAspectMode.previewAspectRatio()
                Log.i(
                    TAG,
                    "recording aspect=${previewAspectMode.name} ratio=$recordAspect",
                )
                photoPublishExecutor.execute {
                    val baseConfig =
                        recorder.resolveVideoConfig(
                            aspectRatio = recordAspect,
                            tier = captureResolutionTier,
                        )
                    val config = applyTimelapseCaptureConfig(baseConfig)
                    runOnUiThread {
                        if (pendingVideoFile !== videoFile) {
                            restoreIdlePreviewAfterRecording()
                            abortVideoCaptureStart(videoFile, audioSidecar)
                            return@runOnUiThread
                        }
                        if (config == null) {
                            restoreIdlePreviewAfterRecording()
                            abortVideoCaptureStart(
                                videoFile,
                                audioSidecar,
                                showError = "No Camera2 video size for this lens",
                            )
                            return@runOnUiThread
                        }
                        Log.i(
                            TAG,
                            "recording Camera2 encoded target " +
                                "${config.videoSize.width}x${config.videoSize.height}" +
                                " personDetection=previewFrame",
                        )
                        releaseRecordingEmbeddedSurface()
                        val embeddedSurface =
                            config.previewSize?.let { ps ->
                                idlePreview.createRecordingPreviewSurface(ps).also {
                                    recordingEmbeddedSurface = it
                                }
                            }
                        if (embeddedSurface != null) {
                            attachCamera2EmbeddedPreview(config, entry.facing)
                        }
                        recorder.startRecording(
                            videoFile,
                            config,
                            callback,
                            previewSurface = embeddedSurface,
                        )
                    }
                }
            }
        idlePreview.pauseForRecording {
            pendingCamera2StartRunnable = startRunnable
            binding.previewView.postDelayed(startRunnable, CAMERA2_AFTER_PAUSE_DELAY_MS)
        }
    }

    private fun applyTimelapseCaptureConfig(
        config: Camera2VideoRecorder.VideoConfig?,
    ): Camera2VideoRecorder.VideoConfig? {
        if (config == null || !timelapseEnabled) return config
        val captureFps = 1.0 / timelapseIntervalSec.toDouble()
        return config.copy(captureFps = captureFps)
    }

    private fun onVideoRecordingStarted(autoStarted: Boolean) {
        resetStorageWarningForRecording()
        setTopBarVideoRecording(true)
        if (canDimVideoTorch) {
            torchKeepOn = true
            setTorch(true)
        }
        setStatusTextRes(
            when {
                pendingVideoTimelapse -> R.string.status_video_timelapse_started
                pendingVideoTimelapseWithAudio -> R.string.status_video_timelapse_audio_started
                autoStarted -> R.string.status_video_started_auto
                else -> R.string.status_video_started
            },
        )
    }

    private fun onVideoRecordingEnded(hadError: Boolean, errText: String?) {
        cancelCamera2PersonAutoMaxDurationCap()
        endVideoCaptureStartup()
        detachCamera2EmbeddedPreview()
        releaseRecordingEmbeddedSurface()
        setTopBarVideoRecording(false)
        torchKeepOn = false
        setTorch(false)
        recordingStartMode = null
        lastRecordPathForRestore = currentRecordPath
        currentRecordPath = null
        personWatchdog?.resetTimers()
        val vf = pendingVideoFile
        val audioSidecar = pendingAudioSidecar
        val displayName = pendingVideoDisplayName
        val targetPublishUri = pendingVideoPublishUri
        val wasTimelapse = pendingVideoTimelapse
        val wasTimelapseSlideshow = pendingVideoTimelapseWithAudio
        pendingVideoPublishUri = null
        clearPendingVideoFiles()
        restoreIdlePreviewAfterRecording()
        if (vf == null || displayName == null) {
            deletePendingVideoPublishUri(targetPublishUri)
            photoPublishExecutor.execute {
                voskVoiceHelper?.stopSharedMicCaptureForVideo()
                runOnUiThread {
                    voskVoiceHelper?.resumeListeningAfterVideo()
                    if (hadError && errText != null) {
                        setStatusText(getString(R.string.status_error, errText))
                    }
                    scheduleReturnToListeningPrompt()
                }
            }
            return
        }
        if (!wasTimelapse && audioSidecar == null) {
            deletePendingVideoPublishUri(targetPublishUri)
            photoPublishExecutor.execute {
                voskVoiceHelper?.stopSharedMicCaptureForVideo()
                runOnUiThread {
                    voskVoiceHelper?.resumeListeningAfterVideo()
                    if (hadError && errText != null) {
                        setStatusText(getString(R.string.status_error, errText))
                    }
                    scheduleReturnToListeningPrompt()
                }
            }
            return
        }
        if (!hadError) {
            setStatusTextRes(R.string.status_video_saving)
        }
        finalizeRecordedVideo(
            vf,
            audioSidecar,
            displayName,
            targetPublishUri,
            hadError,
            errText,
            isTimelapse = wasTimelapse,
            isTimelapseSlideshow = wasTimelapseSlideshow,
        )
    }

    private fun finalizeRecordedVideo(
        vf: File,
        audioSidecar: File?,
        displayName: String,
        publishUri: Uri?,
        hadError: Boolean,
        errText: String?,
        isTimelapse: Boolean,
        isTimelapseSlideshow: Boolean = false,
    ) {
        photoPublishExecutor.execute {
            val stopDcimT0 = SystemClock.elapsedRealtime()
            voskVoiceHelper?.stopSharedMicCaptureForVideo()
            val saveFailed =
                hadError ||
                    (isTimelapseSlideshow && (!vf.exists() || vf.length() == 0L))
            if (!saveFailed && !isTimelapse) {
                runOnUiThread { playVoiceClip(R.raw.voice_video_done) }
            }
            var published = false
            if (!saveFailed &&
                publishUri != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            ) {
                if (isTimelapse) {
                    published = copyVideoFileToPendingUri(vf, publishUri)
                } else {
                val muxed = File(cacheDir, "rc_m_${System.nanoTime()}.mp4")
                try {
                    var wroteToUri = false
                    try {
                        contentResolver.openFileDescriptor(publishUri, "w", null)?.use { pfd ->
                            wroteToUri =
                                VideoPcmAacMuxer.muxToParcelFileDescriptor(
                                    vf,
                                    audioSidecar!!,
                                    pfd,
                                )
                        }
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "muxToParcelFileDescriptor failed (fallback to cache+mux+copy)",
                            e,
                        )
                    }
                    if (!wroteToUri) {
                        val muxOk =
                            VideoPcmAacMuxer.mux(vf, audioSidecar!!, muxed) &&
                                muxed.exists() &&
                                muxed.length() > 0L
                        if (muxOk) {
                            try {
                                contentResolver.openOutputStream(publishUri)?.use { out ->
                                    muxed.inputStream().use { input -> input.copyTo(out) }
                                    wroteToUri = true
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "copy muxed MP4 to MediaStore Uri failed", e)
                            }
                        }
                    }
                    if (wroteToUri) {
                        contentResolver.update(
                            publishUri,
                            ContentValues().apply {
                                put(MediaStore.MediaColumns.IS_PENDING, 0)
                            },
                            null,
                            null,
                        )
                        published = true
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "pending MediaStore mux/copy failed", e)
                } finally {
                    try {
                        muxed.delete()
                    } catch (_: Throwable) {
                    }
                }
                }
                if (!published) {
                    try {
                        contentResolver.delete(publishUri, null, null)
                    } catch (_: Throwable) {
                    }
                }
            }
            if (!published && !saveFailed) {
                published =
                    if (isTimelapse) {
                        publishMp4FromFile(vf, displayName)
                    } else {
                val muxed = File(cacheDir, "rc_m_${System.currentTimeMillis()}.mp4")
                val muxOk =
                    VideoPcmAacMuxer.mux(vf, audioSidecar!!, muxed) &&
                        muxed.exists() &&
                        muxed.length() > 0L
                val src = if (muxOk) muxed else vf
                val ok =
                    try {
                        publishMp4FromFile(src, displayName)
                    } catch (e: Exception) {
                        Log.e(TAG, "publishMp4FromFile", e)
                        false
                    }
                if (muxOk) {
                    try {
                        muxed.delete()
                    } catch (_: Throwable) {
                    }
                }
                ok
                    }
            }
            Log.i(TAG, "stop→dcim ms=${SystemClock.elapsedRealtime() - stopDcimT0}")
            try {
                vf.delete()
            } catch (_: Throwable) {
            }
            try {
                audioSidecar?.delete()
            } catch (_: Throwable) {
            }
            runOnUiThread {
                voskVoiceHelper?.resumeListeningAfterVideo()
                when {
                    saveFailed && errText != null ->
                        setStatusText(getString(R.string.status_error, errText))
                    saveFailed ->
                        setStatusText(
                            getString(
                                R.string.status_error,
                                if (isTimelapseSlideshow) {
                                    "Could not build timelapse video"
                                } else {
                                    "Could not save video"
                                },
                            ),
                        )
                    published -> setStatusTextRes(R.string.status_video_saved)
                    else ->
                        setStatusText(getString(R.string.status_error, "Could not save video"))
                }
                scheduleReturnToListeningPrompt()
            }
        }
    }

    private fun clearPendingVideoFiles() {
        pendingVideoFile = null
        pendingAudioSidecar = null
        pendingVideoDisplayName = null
        pendingVideoTimelapse = false
        pendingVideoTimelapseWithAudio = false
    }

    private fun copyVideoFileToPendingUri(videoFile: File, publishUri: Uri): Boolean {
        if (!videoFile.exists() || videoFile.length() == 0L) return false
        return try {
            contentResolver.openOutputStream(publishUri)?.use { out ->
                videoFile.inputStream().use { input -> input.copyTo(out) }
            } ?: return false
            contentResolver.update(
                publishUri,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                },
                null,
                null,
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "copyVideoFileToPendingUri failed", e)
            false
        }
    }

    private fun createPendingVideoMediaUri(displayName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val cv =
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, dcimRubyCamRelativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            contentResolver.insert(collection, cv)
        } catch (e: Exception) {
            Log.e(TAG, "createPendingVideoMediaUri failed", e)
            null
        }
    }

    private fun abandonPendingVideoMediaUri() {
        val uri = pendingVideoPublishUri ?: return
        pendingVideoPublishUri = null
        deletePendingVideoPublishUri(uri)
    }

    private fun deletePendingVideoPublishUri(uri: Uri?) {
        if (uri == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            contentResolver.delete(uri, null, null)
        } catch (_: Throwable) {
        }
    }

    private fun attachCamera2EmbeddedPreview(
        config: Camera2VideoRecorder.VideoConfig,
        lensFacing: Int,
    ) {
        applyPreviewAspectMode()
        val previewSize = config.previewSize ?: return
        camera2EmbeddedVideoConfig = config
        camera2EmbeddedLensFacing = lensFacing
        Log.i(
            TAG,
            "[EmbedPreview] attach buffer=${previewSize.width}x${previewSize.height} " +
                "videoEncode=${config.videoSize.width}x${config.videoSize.height} " +
                "orientationHint(encoder)=${config.orientationHint}",
        )
        binding.previewView.addOnLayoutChangeListener(camera2PreviewLayoutListener)
        binding.previewView.post {
            updateCamera2EmbeddedPreviewTransform()
            updatePreviewFramePersonDetectionRotation()
        }
    }

    private fun detachCamera2EmbeddedPreview() {
        binding.previewView.removeOnLayoutChangeListener(camera2PreviewLayoutListener)
        camera2EmbeddedVideoConfig = null
        applyPreviewAspectMode()
        binding.previewView.let { tv ->
            tv.pivotX = 0f
            tv.pivotY = 0f
            tv.scaleX = 1f
            tv.scaleY = 1f
            tv.translationX = 0f
            tv.translationY = 0f
            tv.setTransform(Matrix())
        }
    }

    /** Fallback chain for [Display.rotation]; seeds [Camera2VideoRecorder] orientation hints. */
    @SuppressLint("DEPRECATION")
    private fun embeddedHostDisplaySurfaceRotation(): Int {
        val d =
            binding.root.display
                ?: binding.previewView.display
                ?: display
                ?: windowManager.defaultDisplay
        return d.rotation
    }

    /** Display used for rotation math — prefer the activity window. */
    private fun displayForEmbeddedPreview(): Display =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display ?: binding.root.display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }

    /**
     * Embedded Camera2 [TextureView]: [Camera2TextureViewTransform] (codelab FIT_CENTER + display
     * rotation only; sensor orientation is not re-applied in the matrix).
     */
    private fun updateCamera2EmbeddedPreviewTransform() {
        val cfg = camera2EmbeddedVideoConfig ?: return
        val bufferSize = cfg.previewSize ?: return
        val tv = binding.previewView

        Camera2TextureViewTransform.apply(
            tv,
            bufferSize,
            cfg.sensorOrientation,
            embeddedLensFacingToCharacteristics(camera2EmbeddedLensFacing),
            displayForEmbeddedPreview(),
        )
    }

    private fun embeddedLensFacingToCharacteristics(lensFacing: Int): Int =
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

    private fun publishMp4FromFile(tempFile: File, displayName: String): Boolean {
        if (!tempFile.exists() || tempFile.length() == 0L) {
            Log.e(TAG, "publishMp4FromFile: missing or empty temp")
            return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val cv =
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, dcimRubyCamRelativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            val uri = contentResolver.insert(collection, cv)
            if (uri == null) {
                Log.e(TAG, "MediaStore video insert null")
                return saveMp4ToDcimAndScan(tempFile, displayName)
            }
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    tempFile.inputStream().use { input -> input.copyTo(out) }
                } ?: run {
                    contentResolver.delete(uri, null, null)
                    return saveMp4ToDcimAndScan(tempFile, displayName)
                }
                val done =
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                contentResolver.update(uri, done, null, null)
                true
            } catch (e: Exception) {
                Log.e(TAG, "publish video MediaStore failed", e)
                try {
                    contentResolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                saveMp4ToDcimAndScan(tempFile, displayName)
            }
        } else {
            saveMp4ToDcimAndScan(tempFile, displayName)
        }
    }

    private fun saveMp4ToDcimAndScan(tempFile: File, displayName: String): Boolean {
        return try {
            val dir =
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "RubyCam",
                ).apply { mkdirs() }
            val dest = File(dir, displayName)
            if (dest.exists()) dest.delete()
            val moved =
                try {
                    Files.move(
                        tempFile.toPath(),
                        dest.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                    true
                } catch (_: Exception) {
                    false
                }
            if (!moved) {
                tempFile.copyTo(dest, overwrite = true)
            }
            MediaScannerConnection.scanFile(
                this,
                arrayOf(dest.absolutePath),
                arrayOf("video/mp4"),
            ) { _, _ -> }
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveMp4ToDcimAndScan failed", e)
            false
        }
    }

    // ---- Remote transfer (LAN mode: embedded HTTP file server, no hotspot) ---------------------

    private fun onRemoteToggleClicked() {
        if (remoteTogglePending) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRemoteToggleClickMs < REMOTE_TOGGLE_DEBOUNCE_MS) return
        lastRemoteToggleClickMs = now
        remoteTogglePending = true
        updateRemoteButtonAppearance()
        if (remoteEnabled) stopRemoteTransfer() else startRemoteTransfer()
    }

    private fun clearRemoteTogglePending() {
        if (!remoteTogglePending) return
        remoteTogglePending = false
        updateRemoteButtonAppearance()
    }

    private fun startRemoteTransfer() {
        setStatusTextRes(R.string.status_remote_enabling_wifi)
        val rootDir = RubyCamMedia.dcimRubyCamDir().apply { mkdirs() }
        val mgr = remoteManager ?: RemoteTransferManager(this, rootDir).also { remoteManager = it }
        mgr.start { event ->
            when (event) {
                is RemoteTransferManager.Event.Started -> {
                    remoteEnabled = true
                    clearRemoteTogglePending()
                    updateRemoteButtonAppearance()
                    setStatusText(getString(R.string.status_remote_on, event.info.serverUrl))
                    showRemoteConnectionDialog(event.info)
                    scheduleReturnToListeningPrompt()
                }
                is RemoteTransferManager.Event.Failed -> {
                    remoteEnabled = false
                    clearRemoteTogglePending()
                    updateRemoteButtonAppearance()
                    dismissRemoteConnectionDialog()
                    setStatusText(
                        when (event.reason) {
                            RemoteTransferManager.REASON_NO_WIFI ->
                                getString(R.string.status_remote_no_wifi)
                            RemoteTransferManager.REASON_WIFI_PANEL ->
                                getString(R.string.status_remote_wifi_panel)
                            RemoteTransferManager.REASON_PORT_IN_USE ->
                                getString(R.string.status_remote_port_in_use)
                            else -> getString(R.string.status_remote_failed, event.reason)
                        },
                    )
                    scheduleReturnToListeningPrompt()
                }
                is RemoteTransferManager.Event.Stopped -> {
                    remoteEnabled = false
                    clearRemoteTogglePending()
                    updateRemoteButtonAppearance()
                    dismissRemoteConnectionDialog()
                    setStatusTextRes(R.string.status_remote_off)
                    scheduleReturnToListeningPrompt()
                }
                is RemoteTransferManager.Event.IdleTimeout -> {
                    remoteEnabled = false
                    clearRemoteTogglePending()
                    updateRemoteButtonAppearance()
                    dismissRemoteConnectionDialog()
                    setStatusTextRes(R.string.status_remote_idle)
                    scheduleReturnToListeningPrompt()
                }
                is RemoteTransferManager.Event.AuthLockout -> {
                    remoteEnabled = false
                    clearRemoteTogglePending()
                    updateRemoteButtonAppearance()
                    dismissRemoteConnectionDialog()
                    setStatusTextRes(R.string.status_remote_lockout)
                    scheduleReturnToListeningPrompt()
                }
                is RemoteTransferManager.Event.FilesDelivered -> {
                    val removed = consumeFilesAfterRemoteDelivery(event.files)
                    setStatusText(getString(R.string.status_remote_consumed, removed))
                    scheduleReturnToListeningPrompt()
                }
            }
        }
    }

    /**
     * Called after the remote "Download all & remove from phone" finished streaming a ZIP
     * successfully. Deletes the source files from disk and ensures the gallery index updates.
     * Runs on the main thread (the manager dispatches via the main handler).
     */
    private fun consumeFilesAfterRemoteDelivery(files: List<RemoteMediaFile>): Int {
        var removed = 0
        val deletedPaths = mutableListOf<String>()
        for (item in files) {
            try {
                if (RubyCamMedia.delete(this, item)) {
                    removed++
                    item.file?.absolutePath?.let { deletedPaths.add(it) }
                } else {
                    Log.w(TAG, "Could not delete ${item.displayName}")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Delete threw for ${item.displayName}", e)
            }
        }
        if (deletedPaths.isNotEmpty() && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                MediaScannerConnection.scanFile(
                    this,
                    deletedPaths.toTypedArray(),
                    null,
                    null,
                )
            } catch (e: Throwable) {
                Log.w(TAG, "MediaScanner scanFile after delete failed", e)
            }
        }
        return removed
    }

    private fun stopRemoteTransfer() {
        remoteManager?.stop()
        remoteEnabled = false
        clearRemoteTogglePending()
        updateRemoteButtonAppearance()
        dismissRemoteConnectionDialog()
        setStatusTextRes(R.string.status_remote_off)
        scheduleReturnToListeningPrompt()
    }

    @SuppressLint("UseCompatLoadingForDrawables")
    private fun updateRemoteButtonAppearance() {
        remotePulseAnimator?.cancel()
        remotePulseAnimator = null

        binding.btnRemote.isEnabled = !remoteTogglePending
        binding.btnRemote.alpha = if (remoteTogglePending) 0.5f else 1f

        val src = binding.btnRemote.drawable ?: return
        val wrapped = DrawableCompat.wrap(src.mutate())
        if (remoteEnabled) {
            DrawableCompat.setTint(wrapped, REMOTE_BTN_ICON_ON)
            binding.btnRemote.setImageDrawable(wrapped)
            binding.btnRemote.setBackgroundResource(R.drawable.bg_remote_button_on)
            binding.btnRemote.background?.mutate()?.alpha = 255
            remotePulseAnimator =
                ValueAnimator.ofInt(255, 110).apply {
                    duration = REMOTE_PULSE_DURATION_MS
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener { anim ->
                        binding.btnRemote.background?.alpha = anim.animatedValue as Int
                    }
                    start()
                }
        } else {
            DrawableCompat.setTint(wrapped, REMOTE_BTN_ICON_OFF)
            binding.btnRemote.setImageDrawable(wrapped)
            binding.btnRemote.background?.alpha = 255
            val tv = TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
                binding.btnRemote.setBackgroundResource(tv.resourceId)
            } else {
                binding.btnRemote.background = null
            }
        }
    }

    // ---- Remote connection dialog -------------------------------------------------------------

    private fun showRemoteConnectionDialog(info: RemoteTransferManager.Info) {
        dismissRemoteConnectionDialog()
        val ll =
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(settingsDp(16), settingsDp(4), settingsDp(16), settingsDp(12))
            }

        addSettingsSectionTitle(ll, getString(R.string.remote_connection_section_pin), first = true)
        createSettingsSectionCard(ll).apply {
            addSettingsSubLabel(this, getString(R.string.remote_connection_pin_label), topPaddingDp = 0)
            addSettingsProminentValue(this, info.pin)
        }

        addSettingsSectionTitle(ll, getString(R.string.remote_connection_section_urls))
        createSettingsSectionCard(ll).apply {
            addSettingsSubLabel(this, getString(R.string.remote_connection_url_label), topPaddingDp = 0)
            addSettingsDetailLine(this, info.serverUrl)
            addSettingsDetailLine(this, getString(R.string.remote_connection_hostname, info.hostname))
            addSettingsSubLabel(this, getString(R.string.remote_connection_ip_url_label))
            addSettingsDetailLine(this, LanTransferHost.httpsUrlForIp(info.ipAddress))
        }

        addSettingsSectionTitle(ll, getString(R.string.remote_connection_section_trust))
        createSettingsSectionCard(ll).apply {
            addSettingsSecondaryLine(this, getString(R.string.remote_connection_https_required))
            addSettingsDetailLine(this, getString(R.string.remote_connection_ca_url, "${info.serverUrl}ca.crt"))
            addSettingsSecondaryLine(this, getString(R.string.remote_connection_https_trust))
            addSettingsSecondaryLine(this, getString(R.string.remote_connection_ca_hint))
        }

        addSettingsSectionTitle(ll, getString(R.string.remote_connection_section_notes))
        createSettingsSectionCard(ll).apply {
            addSettingsSecondaryLine(this, getString(R.string.settings_wifi_hint))
            addSettingsSecondaryLine(this, getString(R.string.settings_idle_note))
        }

        val scrollView =
            ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                addView(ll)
                layoutParams =
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        (resources.displayMetrics.heightPixels * 0.82).toInt(),
                    )
            }

        screenIdleDimmer.setBlocked(true)
        remoteConnectionDialog =
            AlertDialog.Builder(this)
                .setTitle(R.string.remote_connection_title)
                .setView(scrollView)
                .setPositiveButton(R.string.settings_close, null)
                .setOnDismissListener {
                    remoteConnectionDialog = null
                    screenIdleDimmer.setBlocked(false)
                }
                .show()
    }

    private fun dismissRemoteConnectionDialog() {
        remoteConnectionDialog?.dismiss()
        remoteConnectionDialog = null
    }

    // ---- Settings dialog ----------------------------------------------------------------------

    private fun applyVoiceCommandsFromSettings(
        photoRaw: String,
        startRaw: String,
        stopRaw: String,
    ): Boolean {
        val parsed =
            VoiceCommandPhrases.parseAndValidate(
                photoRaw.trim(),
                startRaw.trim(),
                stopRaw.trim(),
            ) ?: return false
        voiceCommandPhrases = parsed
        VoiceCommandPhrases.save(prefs(), parsed)
        voskVoiceHelper?.updatePhrases(parsed)
        if (listeningResumeRunnable == null && !isCaptureBusy()) {
            showIdleListeningStatus()
        }
        return true
    }

    private fun appVersionName(): String =
        try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }

    private fun showSettingsDialog() {
        val info = remoteManager?.currentInfo()
        val ll = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(settingsDp(16), settingsDp(4), settingsDp(16), settingsDp(12))
        }
        ll.addView(
            TextView(this).apply {
                text = getString(R.string.settings_version, appVersionName())
                textSize = 12f
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.settings_text_muted))
                setPadding(0, 0, 0, settingsDp(8))
            },
        )

        addSettingsSectionTitle(ll, getString(R.string.settings_section_person_detection))
        val personSection = createSettingsSectionCard(ll)
        val autoPersonRow =
            compactCheckBox(R.string.settings_auto_person, autoPersonRecordEnabled).apply {
                setOnCheckedChangeListener { _, checked ->
                    autoPersonRecordEnabled = checked
                }
            }
        personSection.addView(autoPersonRow)
        val (personStartHoldInput, personStopHoldInput) =
            addPersonAutoHoldInlineRow(personSection, personAutoStartHoldSec, personAutoStopHoldSec)
        addSettingsSubLabel(personSection, getString(R.string.settings_sensitivity_label))
        val sensitivityGroup =
            android.widget.RadioGroup(this).apply {
                orientation = android.widget.RadioGroup.HORIZONTAL
            }
        val currentSensitivity = personDetectionSensitivity
        for (sensitivity in PersonDetectionSensitivity.entries) {
            val rb =
                compactRadioButton(sensitivity.labelRes, sensitivity == currentSensitivity).apply {
                    id = View.generateViewId()
                    isEnabled = !isCaptureBusy()
                    setOnCheckedChangeListener { _, checked ->
                        if (!checked) return@setOnCheckedChangeListener
                        if (personDetectionSensitivity == sensitivity) return@setOnCheckedChangeListener
                        personDetectionSensitivity = sensitivity
                    }
                }
            sensitivityGroup.addView(rb)
        }
        personSection.addView(sensitivityGroup)

        addSettingsSectionTitle(ll, getString(R.string.settings_section_general))
        val generalSection = createSettingsSectionCard(ll)
        val audioFeedbackRow =
            compactCheckBox(R.string.settings_audio_feedback, audioFeedbackEnabled).apply {
                setOnCheckedChangeListener { _, checked ->
                    audioFeedbackEnabled = checked
                }
            }
        generalSection.addView(audioFeedbackRow)

        addSettingsSectionTitle(ll, getString(R.string.settings_voice_commands))
        val voiceSection = createSettingsSectionCard(ll)
        val photoVoiceInput =
            addVoiceCommandInlineRow(
                voiceSection,
                R.string.settings_voice_photo,
                VoiceCommandPhrases.joinAliases(voiceCommandPhrases.photoAliases),
                R.string.settings_voice_photo_hint,
            )
        val startVoiceInput =
            addVoiceCommandInlineRow(
                voiceSection,
                R.string.settings_voice_start,
                VoiceCommandPhrases.joinAliases(voiceCommandPhrases.startVideoAliases),
                R.string.settings_voice_start_hint,
            )
        val stopVoiceInput =
            addVoiceCommandInlineRow(
                voiceSection,
                R.string.settings_voice_stop,
                VoiceCommandPhrases.joinAliases(voiceCommandPhrases.stopVideoAliases),
                R.string.settings_voice_stop_hint,
            )

        addSettingsSectionTitle(ll, getString(R.string.settings_timelapse))
        val timelapseSection = createSettingsSectionCard(ll)
        val timelapseToggleRow =
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
            }
        val timelapseRow =
            compactCheckBox(R.string.settings_timelapse_enable, timelapseEnabled).apply {
                isEnabled = !isCaptureBusy()
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        val timelapseWithAudioRow =
            compactCheckBox(R.string.settings_timelapse_with_audio_enable, timelapseWithAudioEnabled).apply {
                isEnabled = !isCaptureBusy()
                setPadding(0, paddingTop, paddingRight, paddingBottom)
                maxLines = 1
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        timelapseToggleRow.addView(timelapseRow)
        timelapseToggleRow.addView(timelapseWithAudioRow)
        timelapseSection.addView(timelapseToggleRow)
        val intervalInput = addTimelapseIntervalInlineRow(timelapseSection, timelapseIntervalSec)
        fun syncTimelapseUi() {
            val timelapseOn = timelapseEnabled || timelapseWithAudioEnabled
            intervalInput.isEnabled = timelapseOn && !isCaptureBusy()
        }
        timelapseRow.setOnCheckedChangeListener { _, checked ->
            timelapseEnabled = checked
            if (checked) {
                timelapseWithAudioEnabled = false
                timelapseWithAudioRow.isChecked = false
            }
            syncTimelapseUi()
        }
        timelapseWithAudioRow.setOnCheckedChangeListener { _, checked ->
            timelapseWithAudioEnabled = checked
            if (checked) {
                timelapseEnabled = false
                timelapseRow.isChecked = false
            }
            syncTimelapseUi()
        }
        syncTimelapseUi()

        addSettingsSectionTitle(ll, getString(R.string.settings_capture_resolution))
        val resolutionSection = createSettingsSectionCard(ll)
        val resolutionGroup =
            android.widget.RadioGroup(this).apply {
                orientation = android.widget.RadioGroup.VERTICAL
            }
        val resolutionOptions =
            listOf(
                CaptureResolutionTier.HIGHEST to R.string.settings_resolution_highest,
                CaptureResolutionTier.UHD to R.string.settings_resolution_uhd,
                CaptureResolutionTier.FHD to R.string.settings_resolution_fhd,
                CaptureResolutionTier.SD to R.string.settings_resolution_sd,
            )
        val currentTier = captureResolutionTier
        for ((tier, labelRes) in resolutionOptions) {
            val rb =
                compactRadioButton(labelRes, tier == currentTier).apply {
                    id = android.view.View.generateViewId()
                    isEnabled = !isCaptureBusy()
                    setOnCheckedChangeListener { _, checked ->
                        if (!checked) return@setOnCheckedChangeListener
                        if (captureResolutionTier == tier) return@setOnCheckedChangeListener
                        captureResolutionTier = tier
                        if (!isCaptureBusy() && cameraStarted) {
                            ensurePreviewVisible()
                            cameraEntries.getOrNull(cameraIndex)?.let { startIdlePreviewForEntry(it) }
                        }
                    }
                }
            resolutionGroup.addView(rb)
        }
        resolutionSection.addView(resolutionGroup)

        if (info != null) {
            addSettingsSectionTitle(ll, getString(R.string.settings_section_remote))
            val remoteSection = createSettingsSectionCard(ll)
            val failed = remoteManager?.failedAuthAttempts() ?: 0
            addSettingsSecondaryLine(remoteSection, getString(R.string.settings_failed_attempts, failed))
            addSettingsSecondaryLine(remoteSection, getString(R.string.settings_server_url, info.serverUrl))
            addSettingsSecondaryLine(remoteSection, getString(R.string.settings_pin, info.pin))
            addSettingsSecondaryLine(
                remoteSection,
                getString(R.string.remote_connection_ca_url, "${info.serverUrl}ca.crt"),
            )
            addSettingsSecondaryLine(remoteSection, getString(R.string.settings_idle_note))
        }

        val scrollView =
            ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                addView(ll)
                layoutParams =
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        (resources.displayMetrics.heightPixels * 0.82).toInt(),
                    )
            }

        val savedIntervalSec = timelapseIntervalSec
        val savedPersonStartHoldSec = personAutoStartHoldSec
        val savedPersonStopHoldSec = personAutoStopHoldSec
        screenIdleDimmer.setBlocked(true)
        settingsDialog =
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_title)
                .setView(scrollView)
                .setPositiveButton(R.string.settings_close) { _, _ ->
                    val voiceOk =
                        applyVoiceCommandsFromSettings(
                            photoVoiceInput.text.toString(),
                            startVoiceInput.text.toString(),
                            stopVoiceInput.text.toString(),
                        )
                    if (!voiceOk) {
                        Toast.makeText(
                            this,
                            getString(R.string.settings_voice_invalid),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    val raw = intervalInput.text.toString().trim()
                    val parsed = raw.toFloatOrNull()
                    if (parsed == null ||
                        parsed < MIN_TIMELAPSE_INTERVAL_SEC ||
                        parsed > MAX_TIMELAPSE_INTERVAL_SEC
                    ) {
                        Toast.makeText(
                            this,
                            getString(R.string.settings_timelapse_interval_invalid),
                            Toast.LENGTH_SHORT,
                        ).show()
                        intervalInput.setText(formatPersonHoldSec(savedIntervalSec))
                    } else {
                        timelapseIntervalSec = parsed
                    }
                    val startRaw = personStartHoldInput.text.toString().trim()
                    val startParsed = startRaw.toFloatOrNull()
                    if (startParsed == null ||
                        startParsed < MIN_PERSON_AUTO_HOLD_SEC ||
                        startParsed > MAX_PERSON_AUTO_HOLD_SEC
                    ) {
                        Toast.makeText(
                            this,
                            getString(R.string.settings_person_auto_start_hold_invalid),
                            Toast.LENGTH_SHORT,
                        ).show()
                        personStartHoldInput.setText(formatPersonHoldSec(savedPersonStartHoldSec))
                    } else {
                        personAutoStartHoldSec = startParsed
                    }
                    val stopRaw = personStopHoldInput.text.toString().trim()
                    val stopParsed = stopRaw.toFloatOrNull()
                    if (stopParsed == null ||
                        stopParsed < MIN_PERSON_AUTO_HOLD_SEC ||
                        stopParsed > MAX_PERSON_AUTO_HOLD_SEC
                    ) {
                        Toast.makeText(
                            this,
                            getString(R.string.settings_person_auto_stop_hold_invalid),
                            Toast.LENGTH_SHORT,
                        ).show()
                        personStopHoldInput.setText(formatPersonHoldSec(savedPersonStopHoldSec))
                    } else {
                        personAutoStopHoldSec = stopParsed
                    }
                }
                .setOnDismissListener {
                    settingsDialog = null
                    screenIdleDimmer.setBlocked(false)
                }
                .show()
    }

    override fun onResume() {
        super.onResume()
        keepAwakeWhenCharging.onResume()
        screenIdleDimmer.onResume()
        startStorageMonitor()
        if (pendingStorageWarningPreview) {
            pendingStorageWarningPreview = false
            binding.root.post { showStorageWarningPreview() }
        }
    }

    override fun onPause() {
        stopStorageMonitor()
        screenIdleDimmer.onPause()
        keepAwakeWhenCharging.onPause()
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        screenIdleDimmer.notifyUserActivity()
    }

    override fun onDestroy() {
        torchKeepOn = false
        try {
            setTorch(false)
        } catch (_: Throwable) {
            // ignore
        }
        setTopBarVideoRecording(false)
        listeningResumeRunnable?.let { binding.statusText.removeCallbacks(it) }
        listeningResumeRunnable = null
        binding.previewView.removeCallbacks(deferredRestoreIdleRunnable)
        cancelPendingCamera2Start()
        cancelCamera2PersonAutoMaxDurationCap()
        endVideoCaptureStartup()
        if (::binding.isInitialized) {
            ensurePreviewVisible()
        }
        detachCamera2EmbeddedPreview()
        releaseRecordingEmbeddedSurface()
        photoPublishExecutor.shutdownNow()
        stopPreviewFramePersonDetection()
        previewFramePersonAnalyzer = null
        if (::idlePreview.isInitialized) {
            idlePreview.shutdown()
        }
        try {
            personDetector?.close()
        } catch (_: Throwable) {
            // ignore
        }
        personDetector = null
        personWatchdog = null
        // Make sure we don't leave the user's media volume pinned at 50% if we're killed mid-feedback.
        if (feedbackActiveCount > 0) {
            feedbackActiveCount = 1
            endFeedbackVolumeLock()
        }
        remotePulseAnimator?.cancel()
        remotePulseAnimator = null
        dismissRemoteConnectionDialog()
        try {
            remoteManager?.stop()
        } catch (_: Throwable) {
            // ignore
        }
        remoteManager = null
        stopStorageMonitor()
        super.onDestroy()
        voskVoiceHelper?.shutdown()
        voskVoiceHelper = null
        try {
            stopActiveVideoRecording()
        } catch (_: Throwable) {
            // ignore
        }
        camera2RecordingActive = false
        slideshowRecordingActive = false
        clearSlideshowSession()
        recordingStartMode = null
        recordSessionController?.release()
        recordSessionController = null
    }

    companion object {
        private const val TAG = "RubyCam"
        const val EXTRA_PREVIEW_STORAGE_WARNING = "preview_storage_warning"
        private const val PREFS_NAME = "rubycam_prefs"
        private const val PREF_AUTO_PERSON_RECORD = "auto_person_record"
        private const val PREF_PERSON_DETECTION_SENSITIVITY = "person_detection_sensitivity"
        private const val PREF_AUDIO_FEEDBACK = "audio_feedback"
        private const val PREF_CAPTURE_RESOLUTION = "capture_resolution"
        private const val PREF_PREVIEW_ASPECT = "preview_aspect"
        private const val PREF_TIMELAPSE_ENABLED = "timelapse_enabled"
        private const val PREF_TIMELAPSE_WITH_AUDIO = "timelapse_with_audio"
        private const val PREF_TIMELAPSE_INTERVAL_SEC = "timelapse_interval_sec"
        private const val PREF_PERSON_AUTO_START_HOLD_SEC = "person_auto_start_hold_sec"
        private const val PREF_PERSON_AUTO_STOP_HOLD_SEC = "person_auto_stop_hold_sec"
        private const val DEFAULT_TIMELAPSE_INTERVAL_SEC = 5f
        private const val DEFAULT_PERSON_AUTO_START_HOLD_SEC = 2f
        private const val DEFAULT_PERSON_AUTO_STOP_HOLD_SEC = 5f
        private const val MIN_TIMELAPSE_INTERVAL_SEC = 1f
        private const val MAX_TIMELAPSE_INTERVAL_SEC = 3600f
        private const val MIN_PERSON_AUTO_HOLD_SEC = 1f
        private const val MAX_PERSON_AUTO_HOLD_SEC = 120f
        private const val LISTENING_STATUS_RESUME_MS = 900L

        /** Person analyzer interval while idle / during record (TextureView sampling). */
        private const val PERSON_ANALYSIS_INTERVAL_MS = 200L

        /** Fraction of STREAM_MUSIC max used while audio feedback plays. */
        private const val FEEDBACK_VOLUME_FRACTION = 0.5f

        /** Safety-net release for the shutter clip (~170 ms long). */
        private const val SHUTTER_FALLBACK_RELEASE_MS = 1_000L

        /** Safety-net release for voice clips (开始录像 / 录像完成, ≤ 2 s long). */
        private const val VOICE_FALLBACK_RELEASE_MS = 3_500L

        /** How long the LED blinks as photo-taken feedback. */
        private const val PHOTO_TORCH_PULSE_MS = 100L

        /**
         * Target LED brightness (0..1). Only honored on Android 13+ devices whose hardware reports
         * `FLASH_INFO_STRENGTH_MAXIMUM_LEVEL > 1`. Otherwise the LED is on/off only.
         */
        private const val FEEDBACK_TORCH_FRACTION = 0.3f

        /** Remote ON: red Wi‑Fi icon on a pulsing yellow tile. */
        private val REMOTE_BTN_ICON_ON = Color.parseColor("#D32F2F")
        private val REMOTE_BTN_ICON_OFF = Color.parseColor("#9E9E9E")
        /** One full bright→dim→bright cycle on the yellow background. */
        private const val REMOTE_PULSE_DURATION_MS = 500L
        private const val REMOTE_TOGGLE_DEBOUNCE_MS = 1500L

        /** Delay before Camera2 record after idle preview pauses. */
        private const val CAMERA2_AFTER_PAUSE_DELAY_MS = 50L

        /** Delay before resuming idle preview after record ends. */
        private const val RESTORE_IDLE_PREVIEW_DELAY_MS = 550L

        /** Safety net if Camera2 rebind never signals streaming during aspect toggle. */
        private const val ASPECT_TRANSITION_TIMEOUT_MS = 2_500L

        /**
         * v4.5 Bug B fix: Hard max-duration safety cap for PERSON_AUTO Camera2 recordings.
         *
         * Intentionally **not** 60 s (same as screen-idle dim) to avoid stopping auto-record when
         * the user expects only the display to dim. Manual voice/tap stop and the no-person watchdog
         * still end clips sooner.
         */
        private const val PERSON_AUTO_CAMERA2_MAX_DURATION_MS = 600_000L
    }

    private enum class PreviewAspectMode(
        val prefValue: String,
        val labelRes: Int,
    ) {
        RATIO_16_9("16_9", R.string.preview_aspect_16_9),
        RATIO_4_3("4_3", R.string.preview_aspect_4_3),
        ;

        /** HAL buffer aspect (width/height) for [Camera2PreviewController.pickPreviewSize]. */
        fun previewAspectRatio(): Float =
            when (this) {
                RATIO_16_9 -> 16f / 9f
                RATIO_4_3 -> 3f / 4f
            }

        /** Preview stream target — landscape sizes match typical SurfaceTexture HAL output. */
        fun idlePreviewTargetSize(): Size =
            when (this) {
                RATIO_16_9 -> Size(1920, 1080)
                RATIO_4_3 -> Size(1440, 1080)
            }

        fun next(): PreviewAspectMode =
            when (this) {
                RATIO_16_9 -> RATIO_4_3
                RATIO_4_3 -> RATIO_16_9
            }

        companion object {
            fun fromPref(value: String?): PreviewAspectMode =
                when (value) {
                    RATIO_4_3.prefValue -> RATIO_4_3
                    RATIO_16_9.prefValue, "full" -> RATIO_16_9
                    else -> RATIO_16_9
                }
        }
    }
}
