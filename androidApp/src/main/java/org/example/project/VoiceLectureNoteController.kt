package org.example.project

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

@Composable
fun VoiceLectureNoteController(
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
