package com.example.rubycam

import android.content.Context
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Offline voice commands using [Vosk](https://alphacephei.com/vosk/) with the small **Mandarin**
 * model (Apache-2.0, no API keys).
 * The model is shipped inside the APK (under assets); first run copies it to app storage — no internet on device.
 */
class VoskVoiceHelper(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onInitFailed: () -> Unit,
    private val onPhoto: () -> Unit,
    private val onStartVideo: () -> Unit,
    private val onStopVideo: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile
    private var model: Model? = null

    @Volatile
    private var recognizer: Recognizer? = null

    @Volatile
    private var speechService: SpeechService? = null

    @Volatile
    private var prepareRequested = false

    @Volatile
    private var sharedMicStop = false

    private var sharedMicThread: Thread? = null
    private var sharedMicAudioRecord: AudioRecord? = null
    private var liveAacRecorder: LiveAacStreamRecorder? = null

    private var lastCommandAt = 0L

    /**
     * Stops [SpeechService] and runs a dedicated [AudioRecord] that writes 16 kHz mono PCM to
     * [aacSidecarFile] (`.vca1` live AAC) and feeds the same samples to [Recognizer] so 「停止录像」
     * still works while CameraX records **video-only** (no second mic consumer).
     *
     * @param recordAudio when false, feeds [Recognizer] only (timelapse — no AAC sidecar).
     */
    fun startSharedMicForVideo(aacSidecarFile: File, recordAudio: Boolean = true): Boolean {
        synchronized(this) {
            if (sharedMicThread != null) return false
        }
        if (recognizer == null) return false
        suspendMicForVideoRecording()
        val aacOut =
            if (recordAudio) {
                try {
                    if (aacSidecarFile.exists()) aacSidecarFile.delete()
                    aacSidecarFile.parentFile?.mkdirs()
                    LiveAacStreamRecorder(aacSidecarFile)
                } catch (e: Exception) {
                    resumeListeningAfterVideo()
                    return false
                }
            } else {
                null
            }
        liveAacRecorder = aacOut
        sharedMicStop = false
        val thread =
            Thread(
                {
                    val minBuf =
                        AudioRecord.getMinBufferSize(
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                        )
                    if (minBuf <= 0) return@Thread
                    val record =
                        AudioRecord(
                            MediaRecorder.AudioSource.CAMCORDER,
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2,
                        )
                    if (record.state != AudioRecord.STATE_INITIALIZED) {
                        return@Thread
                    }
                    synchronized(this@VoskVoiceHelper) {
                        sharedMicAudioRecord = record
                    }
                    record.startRecording()
                    val buf = ShortArray(minBuf / 2)
                    val aacOut = liveAacRecorder
                    try {
                        while (!sharedMicStop && !Thread.currentThread().isInterrupted) {
                            val n = record.read(buf, 0, buf.size)
                            if (n <= 0) break
                            aacOut?.feedPcm16(buf, n)
                            val r = recognizer ?: break
                            try {
                                if (r.acceptWaveForm(buf, n)) {
                                    val json = r.result
                                    mainHandler.post { handleHypothesis(json) }
                                }
                            } catch (_: Throwable) {
                                // ignore
                            }
                        }
                    } finally {
                        synchronized(this@VoskVoiceHelper) {
                            sharedMicAudioRecord = null
                        }
                        try {
                            aacOut?.finish()
                        } catch (_: Throwable) {
                            // ignore
                        }
                        try {
                            record.stop()
                        } catch (_: Throwable) {
                            // ignore
                        }
                        try {
                            record.release()
                        } catch (_: Throwable) {
                            // ignore
                        }
                    }
                },
                "RubyCam-SharedMic",
            )
        synchronized(this) {
            sharedMicThread = thread
        }
        thread.start()
        return true
    }

    /** Stops shared mic capture; does **not** restart [SpeechService] (caller muxes, then calls [resumeListeningAfterVideo]). */
    fun stopSharedMicCaptureForVideo() {
        sharedMicStop = true
        synchronized(this) {
            try {
                sharedMicAudioRecord?.stop()
            } catch (_: Throwable) {
            }
        }
        try {
            sharedMicThread?.interrupt()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            sharedMicThread?.join(2000)
        } catch (_: Throwable) {
            // ignore
        }
        synchronized(this) {
            sharedMicThread = null
        }
        try {
            liveAacRecorder?.finish()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            liveAacRecorder?.close()
        } catch (_: Throwable) {
            // ignore
        }
        liveAacRecorder = null
    }

    fun prepareAndStart() {
        if (prepareRequested) return
        prepareRequested = true
        onStatus(context.getString(R.string.vosk_preparing))
        worker.execute {
            try {
                ensureModelOnDisk()
                mainHandler.post {
                    try {
                        initAndListen()
                    } catch (e: Exception) {
                        prepareRequested = false
                        onStatus(context.getString(R.string.vosk_model_error, e.message ?: e.toString()))
                        onInitFailed()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    prepareRequested = false
                    onStatus(context.getString(R.string.vosk_model_error, e.message ?: e.toString()))
                    onInitFailed()
                }
            }
        }
    }

    fun setPaused(paused: Boolean) {
        speechService?.setPause(paused)
        if (!paused) {
            speechService?.reset()
        }
    }

    /**
     * Clears decoder state without toggling pause — used after video ends so the next command
     * is recognized cleanly. (Do not pause Vosk during recording: the mic is needed for stop commands.)
     */
    fun resetRecognizer() {
        mainHandler.post { speechService?.reset() }
    }

    /**
     * Stops the Vosk [SpeechService] thread so [AudioRecord] releases the microphone. Required
     * for CameraX video + [androidx.camera.video.Recorder] to capture audio; [setPause] is not
     * enough because Vosk still holds and reads the mic while paused.
     */
    fun suspendMicForVideoRecording() {
        try {
            speechService?.stop()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            recognizer?.reset()
        } catch (_: Throwable) {
            // ignore
        }
    }

    /** Restarts listening after [suspendMicForVideoRecording]. Safe to call if never suspended. */
    fun resumeListeningAfterVideo() {
        try {
            recognizer?.reset()
        } catch (_: Throwable) {
            // ignore
        }
        val svc = speechService ?: return
        try {
            if (svc.startListening(listener)) {
                onStatus(context.listeningStatusText())
            }
        } catch (_: Throwable) {
            // ignore — if start fails, user can leave and re-enter activity
        }
    }

    fun shutdown() {
        prepareRequested = false
        worker.shutdownNow()
        releaseSpeech()
    }

    private fun modelDir(): File = File(context.filesDir, MODEL_FOLDER)

    private fun isModelReady(): Boolean {
        val dir = modelDir()
        return File(dir, "am/final.mdl").exists() && File(dir, "conf/model.conf").exists()
    }

    private fun hasBundledModel(): Boolean {
        return try {
            val list = context.assets.list(MODEL_FOLDER) ?: return false
            list.contains("am") && list.contains("conf")
        } catch (_: IOException) {
            false
        }
    }

    private fun ensureModelOnDisk() {
        if (isModelReady()) return
        deleteLegacyModelDirs()
        if (!hasBundledModel()) {
            throw IOException(
                "Bundled Vosk model missing. On your PC run a Gradle sync/build once with " +
                    "internet so :app:prepareVoskModel can populate app/src/main/assets/$MODEL_FOLDER/",
            )
        }
        mainHandler.post { onStatus(context.getString(R.string.vosk_copying_model)) }
        val dir = modelDir()
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        copyAssetTree(context.assets, MODEL_FOLDER, dir)
        if (!isModelReady()) {
            throw IOException("Model copy failed under ${modelDir().absolutePath}")
        }
    }

    /** Removes other model folders (e.g. after a failed large-model install). */
    private fun deleteLegacyModelDirs() {
        for (legacy in LEGACY_MODEL_FOLDERS) {
            try {
                File(context.filesDir, legacy).deleteRecursively()
            } catch (_: Throwable) {
                // ignore
            }
        }
    }

    /**
     * Copies `assetPath` (folder under assets) to `outDir` recursively.
     * In Android, an empty [AssetManager.list] usually means a file leaf.
     */
    private fun copyAssetTree(am: AssetManager, assetPath: String, outDir: File) {
        val children = am.list(assetPath)
        if (children.isNullOrEmpty()) {
            outDir.parentFile?.mkdirs()
            am.open(assetPath).use { input ->
                FileOutputStream(outDir).use { output -> input.copyTo(output) }
            }
            return
        }
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw IOException("mkdir ${outDir.absolutePath}")
        }
        for (name in children) {
            val subAsset = "$assetPath/$name"
            val outFile = File(outDir, name)
            copyAssetTree(am, subAsset, outFile)
        }
    }

    private fun initAndListen() {
        if (speechService != null) return
        val path = modelDir().absolutePath
        val m = Model(path)
        model = m
        // No grammar list: Vosk grammar is unreliable for Chinese (often ignored / returns [unk]).
        // Commands are filtered in [classifyUtterance] — only exact whole phrases trigger actions.
        val rec = Recognizer(m, SAMPLE_RATE.toFloat())
        recognizer = rec
        val service = SpeechService(rec, SAMPLE_RATE.toFloat())
        speechService = service
        service.startListening(listener)
        onStatus(context.listeningStatusText())
    }

    private fun releaseSpeech() {
        stopSharedMicCaptureForVideo()
        try {
            speechService?.stop()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            speechService?.shutdown()
        } catch (_: Throwable) {
            // ignore
        }
        speechService = null
        try {
            recognizer?.close()
        } catch (_: Throwable) {
            // ignore
        }
        recognizer = null
        try {
            model?.close()
        } catch (_: Throwable) {
            // ignore
        }
        model = null
    }

    private val listener =
        object : RecognitionListener {
            override fun onPartialResult(hypothesis: String) {
                // Ignore partials — using them caused double triggers (partial + final) and worse lag.
            }

            override fun onResult(hypothesis: String) {
                handleHypothesis(hypothesis)
            }

            override fun onFinalResult(hypothesis: String) {
                // End-of-stream flush; utterances are already handled in [onResult]. Parsing here
                // often duplicates or differs and caused mis-routes.
            }

            override fun onError(exception: Exception?) {
                if (exception != null) {
                    mainHandler.post {
                        onStatus(context.getString(R.string.vosk_model_error, exception.message ?: ""))
                    }
                }
            }

            override fun onTimeout() {
                // no-op
            }
        }

    private fun handleHypothesis(json: String) {
        val raw = extractText(json)
        val text = normalizeUtterance(raw)
        if (text.isBlank() || text == "[unk]" || text.contains("[unk]")) return
        val now = System.currentTimeMillis()
        if (now - lastCommandAt < DEBOUNCE_MS) return

        when (classifyUtterance(text)) {
            VoiceCommand.STOP_VIDEO -> {
                lastCommandAt = now
                mainHandler.post { onStopVideo() }
            }
            VoiceCommand.START_VIDEO -> {
                lastCommandAt = now
                mainHandler.post { onStartVideo() }
            }
            VoiceCommand.PHOTO -> {
                lastCommandAt = now
                mainHandler.post { onPhoto() }
            }
            null -> {
                if (raw.isNotEmpty()) {
                    Log.d(TAG, "ignored utterance norm=\"$text\" raw=\"$raw\"")
                }
            }
        }
    }

    private fun normalizeUtterance(s: String): String {
        return s.replace(" ", "")
            .replace("\u3000", "")
            .trim()
            .replace(Regex("^[。，、！？.!,?]+"), "")
            .replace(Regex("[。，、！？.!,?]+$"), "")
            .replace(Regex("[吧了啊呢]+$"), "")
    }

    private fun extractText(json: String): String {
        return try {
            val o = JSONObject(json)
            val direct = o.optString("text").trim()
            if (direct.isNotEmpty()) return direct
            val alts = o.optJSONArray("alternatives")
            if (alts != null && alts.length() > 0) {
                val first = alts.optJSONObject(0) ?: return ""
                val t = first.optString("text").trim()
                if (t.isNotEmpty()) return t
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Whole-phrase only: the normalized utterance must equal a command exactly (not merely contain it).
     * Short forms like 「录像」 or 「停止」 alone are intentionally rejected.
     */
    private fun classifyUtterance(norm: String): VoiceCommand? =
        when {
            norm == CMD_PHOTO -> VoiceCommand.PHOTO
            norm in START_VIDEO_ALIASES -> VoiceCommand.START_VIDEO
            norm in STOP_VIDEO_ALIASES -> VoiceCommand.STOP_VIDEO
            else -> null
        }

    companion object {
        private const val TAG = "VoskVoice"
        private enum class VoiceCommand {
            STOP_VIDEO,
            START_VIDEO,
            PHOTO,
        }

        private const val SAMPLE_RATE = 16000
        private const val DEBOUNCE_MS = 1_000L

        private const val MODEL_FOLDER = "vosk-model-small-cn-0.22"

        private val LEGACY_MODEL_FOLDERS =
            listOf(
                "vosk-model-cn-0.22",
                "vosk-model-small-en-us-0.15",
            )

        private const val CMD_PHOTO = "拍照"

        /** Whole-phrase aliases for start/stop (exact match after [normalizeUtterance]). */
        private val START_VIDEO_ALIASES =
            setOf("开始录像", "开始录象", "开始录相")
        private val STOP_VIDEO_ALIASES =
            setOf("停止录像", "停止录象", "停止录相")
    }
}
