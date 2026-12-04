package org.example.project

import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.StateFlow

data class VoiceNoteDraft(
    val title: String,
    val formattedContent: String
)

interface VoiceNoteTranscriber {
    val isRecording: StateFlow<Boolean>
    val liveTranscript: StateFlow<String>
    fun startListening()
    suspend fun stopAndFormat(): VoiceNoteDraft?
    fun release()
}

@Composable
expect fun rememberVoiceNoteTranscriber(): VoiceNoteTranscriber
@Composable
expect fun PlatformVoiceLectureBridge(
    viewModel: NoteViewModel,
    content: @Composable (
        isRecording: Boolean,
        liveTranscript: String,
        onToggleRecording: () -> Unit,
        onSaveDraft: () -> Unit
    ) -> Unit
)
