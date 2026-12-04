package org.example.project

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.compose.runtime.Composable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private const val SAMPLE_RATE_HZ = 16_000
private const val CHUNK_SECONDS = 2
private const val ASR_ASSET_DIR = "asr-model"
private const val ASR_TARGET_DIR = "asr-model"

private class AndroidVoiceNoteTranscriber(
    private val appContext: Context,
    private val transcribePcmChunk: suspend (ShortArray, Int) -> String,
    private val onRelease: () -> Unit = {}
) : VoiceNoteTranscriber {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _isRecording = MutableStateFlow(false)
    private val _liveTranscript = MutableStateFlow("")
    private val transcriptMutex = Mutex()
    private val segments = mutableListOf<String>()

    private var recordJob: Job? = null
    private var audioRecord: AudioRecord? = null

    override val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()
    override val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    override fun startListening() {
        if (_isRecording.value) return
        val hasPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) return

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return

        val chunkSamples = SAMPLE_RATE_HZ * CHUNK_SECONDS
        val bufferSizeInBytes = maxOf(minBuf, chunkSamples * 2)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSizeInBytes
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        scope.launch {
            transcriptMutex.withLock {
                segments.clear()
                _liveTranscript.value = ""
            }
        }

        audioRecord = recorder
        recorder.startRecording()
        _isRecording.value = true

        recordJob = scope.launch(Dispatchers.IO) {
            val pcmBuffer = ShortArray(chunkSamples)
            while (isActive && _isRecording.value) {
                var offset = 0
                while (isActive && _isRecording.value && offset < chunkSamples) {
                    val read = recorder.read(pcmBuffer, offset, chunkSamples - offset)
                    if (read > 0) {
                        offset += read
                    } else if (read < 0) {
                        break
                    }
                }
                if (offset > 0) {
                    val text = transcribePcmChunk(pcmBuffer, offset).trim()
                    if (text.isNotEmpty()) {
                        transcriptMutex.withLock {
                            segments.add(text)
                            _liveTranscript.value = segments.joinToString(" ")
                        }
                    }
                }
            }
        }
    }

    override suspend fun stopAndFormat(): VoiceNoteDraft? {
        _isRecording.value = false
        recordJob?.cancelAndJoinSafely()
        recordJob = null
        stopAndReleaseRecorder()

        val rawText = transcriptMutex.withLock {
            segments.joinToString(" ").trim()
        }
        if (rawText.isEmpty()) return null

        val draft = LectureNoteFormatter.format(rawText)
        return VoiceNoteDraft(
            title = draft.title.trim().ifEmpty { "Lecture Note" },
            formattedContent = draft.formattedContent.ifBlank { rawText }
        )
    }

    override fun release() {
        _isRecording.value = false
        recordJob?.cancel()
        recordJob = null
        stopAndReleaseRecorder()
        onRelease()
        scope.cancel()
    }

    private fun stopAndReleaseRecorder() {
        audioRecord?.let { recorder ->
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: IllegalStateException) {
            } finally {
                recorder.release()
            }
        }
        audioRecord = null
    }
}

private suspend fun Job.cancelAndJoinSafely() {
    cancel()
    try {
        join()
    } catch (_: Throwable) {
    }
}

private class OfflineRecognizerHolder(
    private val appContext: Context,
    private val assetSubdir: String = ASR_ASSET_DIR,
    private val targetDirName: String = ASR_TARGET_DIR
) {
    private val mutex = Mutex()
    private var recognizer: OfflineRecognizer? = null

    suspend fun getOrCreate(): OfflineRecognizer? = mutex.withLock {
        recognizer?.let { return@withLock it }

        val modelDir = ensureModelInFilesDir(
            context = appContext,
            assetSubdir = assetSubdir,
            targetDirName = targetDirName
        )

        val encoderFile = File(modelDir, "tiny.en-encoder.int8.onnx")
        val decoderFile = File(modelDir, "tiny.en-decoder.int8.onnx")
        val tokensFile = File(modelDir, "tiny.en-tokens.txt")
        if (!encoderFile.exists() || !decoderFile.exists() || !tokensFile.exists()) {
            return@withLock null
        }

        val whisperConfig = OfflineWhisperModelConfig(
            encoder = encoderFile.absolutePath,
            decoder = decoderFile.absolutePath,
            language = "en",
            task = "transcribe"
        )

        val modelConfig = OfflineModelConfig(
            whisper = whisperConfig,
            tokens = tokensFile.absolutePath,
            numThreads = 4,
            debug = false,
            modelType = "whisper"
        )

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = SAMPLE_RATE_HZ,
                featureDim = 80
            ),
            modelConfig = modelConfig
        )

        val created = OfflineRecognizer(config = config)
        recognizer = created
        created
    }

    fun release() {
        recognizer?.release()
        recognizer = null
    }
}

private suspend fun ensureModelInFilesDir(
    context: Context,
    assetSubdir: String,
    targetDirName: String
): File = withContext(Dispatchers.IO) {
    val outDir = File(context.filesDir, targetDirName)
    val readyMarker = File(outDir, ".ready")
    if (readyMarker.exists() && outDir.listFiles()?.isNotEmpty() == true) {
        return@withContext outDir
    }

    if (outDir.exists()) {
        outDir.deleteRecursively()
    }
    outDir.mkdirs()

    copyAssetDirectory(
        context = context,
        assetPath = assetSubdir,
        destDir = outDir
    )
    readyMarker.createNewFile()
    outDir
}

private fun copyAssetDirectory(
    context: Context,
    assetPath: String,
    destDir: File
) {
    val assetManager = context.assets
    val children = assetManager.list(assetPath).orEmpty()

    if (children.isEmpty()) {
        assetManager.open(assetPath).use { input ->
            FileOutputStream(destDir).use { output ->
                input.copyTo(output)
            }
        }
    } else {
        destDir.mkdirs()
        for (child in children) {
            copyAssetDirectory(
                context = context,
                assetPath = "$assetPath/$child",
                destDir = File(destDir, child)
            )
        }
    }
}

private fun pcmShortsToFloat(buffer: ShortArray, length: Int): FloatArray {
    val safeLen = length.coerceIn(0, buffer.size)
    return FloatArray(safeLen) { i ->
        (buffer[i].toInt() / 32768.0f).coerceIn(-1.0f, 1.0f)
    }
}

private suspend fun recognizeChunk(
    recognizer: OfflineRecognizer,
    sampleRate: Int,
    pcmChunk: ShortArray,
    length: Int
): String = withContext(Dispatchers.Default) {
    if (length <= 0) return@withContext ""
    val samples = pcmShortsToFloat(pcmChunk, length)
    val stream = recognizer.createStream()
    try {
        stream.acceptWaveform(samples, sampleRate)
        recognizer.decode(stream)
        recognizer.getResult(stream).text.trim()
    } finally {
        stream.release()
    }
}

@Composable
actual fun rememberVoiceNoteTranscriber(): VoiceNoteTranscriber {
    val context = LocalContext.current
    val transcriber = remember(context) {
        val appCtx = context.applicationContext
        val recognizerHolder = OfflineRecognizerHolder(appCtx)

        AndroidVoiceNoteTranscriber(
            appContext = appCtx,
            transcribePcmChunk = { buffer, read ->
                val recognizer = recognizerHolder.getOrCreate() ?: return@AndroidVoiceNoteTranscriber ""
                recognizeChunk(
                    recognizer = recognizer,
                    sampleRate = SAMPLE_RATE_HZ,
                    pcmChunk = buffer,
                    length = read
                )
            },
            onRelease = {
                recognizerHolder.release()
            }
        )
    }

    DisposableEffect(transcriber) {
        onDispose { transcriber.release() }
    }

    return transcriber
}

@Composable
actual fun PlatformVoiceLectureBridge(
    viewModel: NoteViewModel,
    content: @Composable (
        isRecording: Boolean,
        liveTranscript: String,
        onToggleRecording: () -> Unit,
        onSaveDraft: () -> Unit
    ) -> Unit
) {
    val context = LocalContext.current
    val transcriber = rememberVoiceNoteTranscriber()
    val coroutineScope = rememberCoroutineScope()

    val isRecording by transcriber.isRecording.collectAsState()
    val liveTranscript by transcriber.liveTranscript.collectAsState()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            transcriber.startListening()
        }
    }

    val startWithPermissionCheck: () -> Unit = {
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (hasPermission) {
            transcriber.startListening()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val onToggleRecording: () -> Unit = {
        if (isRecording) {
            coroutineScope.launch {
                val draft = transcriber.stopAndFormat()
                draft?.let { viewModel.saveTranscribedNote(it) }
            }
            Unit
        } else {
            startWithPermissionCheck()
        }
    }

    val onSaveDraft: () -> Unit = {
        coroutineScope.launch {
            val draft = transcriber.stopAndFormat()
            draft?.let { viewModel.saveTranscribedNote(it) }
        }
        Unit
    }

    content(isRecording, liveTranscript, onToggleRecording, onSaveDraft)
}
