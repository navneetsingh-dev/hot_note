package org.example.project

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private class IosVoiceNoteTranscriber : VoiceNoteTranscriber {
    private val _isRecording = MutableStateFlow(false)
    override val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    override val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    override fun startListening() {
        _isRecording.value = true
    }

    override suspend fun stopAndFormat(): VoiceNoteDraft? {
        _isRecording.value = false
        val text = _liveTranscript.value.trim()
        if (text.isEmpty()) return null
        return LectureNoteFormatter.format(text)
    }

    override fun release() {
        _isRecording.value = false
    }
}

@Composable
actual fun rememberVoiceNoteTranscriber(): VoiceNoteTranscriber {
    val transcriber = remember { IosVoiceNoteTranscriber() }
    DisposableEffect(transcriber) {
        onDispose { transcriber.release() }
    }
    return transcriber
}