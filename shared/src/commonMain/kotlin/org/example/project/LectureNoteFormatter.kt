package org.example.project

object LectureNoteFormatter {
    private val sectionCues = listOf(
        "next topic",
        "moving on to",
        "definition of",
        "in summary",
        "key point",
        "important"
    )

    fun format(rawTranscript: String): VoiceNoteDraft {
        val cleaned = rawTranscript.trim()
        if (cleaned.isEmpty()) {
            return VoiceNoteDraft("Untitled Lecture", "")
        }

        val sentences = cleaned
            .split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val title = sentences.firstOrNull()
            ?.removeSuffix(".")
            ?.take(60)
            ?.ifBlank { "Lecture Notes" } ?: "Lecture Notes"

        val builder = StringBuilder()
        builder.appendLine("## Overview")

        for (sentence in sentences) {
            val lower = sentence.lowercase()
            val matchedCue = sectionCues.firstOrNull { lower.contains(it) }
            if (matchedCue != null) {
                val heading = sentence.removeSuffix(".").take(50)
                builder.appendLine("\n## $heading")
            }
            builder.appendLine("- $sentence")
        }

        return VoiceNoteDraft(
            title = title,
            formattedContent = builder.toString().trim()
        )
    }
}