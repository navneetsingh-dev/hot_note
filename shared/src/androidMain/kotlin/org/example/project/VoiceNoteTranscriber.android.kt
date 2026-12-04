package org.example.project

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.annotation.RequiresPermission
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.withContext

private class AndroidVoiceNoteTranscriber(
    private val appContext: Context,
    private val transcribePcmChunk: suspend (ShortArray, Int) -> String
) : VoiceNoteTranscriber {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recordingJob: Job? = null
    private var audioRecord: AudioRecord? = null

    private val _isRecording = MutableStateFlow(false)
    override val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    override val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun startListening() {
        if (_isRecording.value) return
        if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val sampleRate = 16_000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBufSize <= 0) return

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            audioFormat,
            minBufSize * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        audioRecord = recorder
        _liveTranscript.value = ""
        _isRecording.value = true
        recorder.startRecording()

        recordingJob = scope.launch {
            val buffer = ShortArray(sampleRate * 2)
            while (isActive && _isRecording.value) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val spokenText = transcribePcmChunk(buffer, read).trim()
                    if (spokenText.isNotEmpty()) {
                        val current = _liveTranscript.value
                        _liveTranscript.value = if (current.isBlank()) spokenText else "$current $spokenText"
                    }
                }
            }
        }
    }

    override suspend fun stopAndFormat(): VoiceNoteDraft? {
        _isRecording.value = false
        recordingJob?.join()
        recordingJob = null
        stopAndReleaseRecorder()

        val fullText = withContext(Dispatchers.Default) {
            _liveTranscript.value.trim()
        }
        if (fullText.isEmpty()) return null
        return LectureNoteFormatter.format(fullText)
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

    override fun release() {
        _isRecording.value = false
        recordingJob?.cancel()
        recordingJob = null
        stopAndReleaseRecorder()
        scope.cancel()
    }
}

@Composable
actual fun rememberVoiceNoteTranscriber(): VoiceNoteTranscriber {
    val context = LocalContext.current
    val transcriber = remember(context) {
        AndroidVoiceNoteTranscriber(
            appContext = context.applicationContext,
            transcribePcmChunk = { _, _ -> "" }
        )
    }

    DisposableEffect(transcriber) {
        onDispose { transcriber.release() }
    }

    return transcriber
}
