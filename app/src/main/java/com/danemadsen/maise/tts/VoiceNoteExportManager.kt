package com.danemadsen.maise.tts

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class VoiceNoteExportManager(
    private val context: Context,
    private val scope: CoroutineScope
) {

    private val repository = VoiceNoteRepository(context)
    private var exportJob: Job? = null
    @Volatile
    private var isCurrentlyExporting: Boolean = false

    val isExporting: Boolean
        get() = isCurrentlyExporting && (exportJob?.isActive == true)

    fun startExport(
        text: String,
        voiceId: String,
        speed: Float,
        ttsEngine: KokoroTTS,
        onProgress: (current: Int, total: Int, percent: Int) -> Unit,
        onComplete: (note: ExportedVoiceNote) -> Unit,
        onError: (error: String) -> Unit,
        onCancelled: () -> Unit
    ) {
        cancelExport()

        val chunks = createTextChunks(text)
        if (chunks.isEmpty()) {
            onError("No text to export")
            return
        }

        val noteId = UUID.randomUUID().toString()
        val voiceName = ALL_VOICES.find { it.id == voiceId }?.displayName ?: voiceId
        val initialTitle = text.take(35).replace("\n", " ").trim() + if (text.length > 35) "…" else ""
        val audioFileName = "export_$noteId.wav"

        isCurrentlyExporting = true

        exportJob = scope.launch(Dispatchers.IO) {
            try {
                val totalChunks = chunks.size
                val pcmList = mutableListOf<ShortArray>()
                val timings = mutableListOf<ChunkTiming>()
                var totalSamples = 0L

                for ((idx, chunk) in chunks.withIndex()) {
                    if (!isActive || !isCurrentlyExporting) {
                        isCurrentlyExporting = false
                        withContext(Dispatchers.Main) { onCancelled() }
                        return@launch
                    }

                    val startMs = (totalSamples * 1000L) / SAMPLE_RATE
                    val pcm = ttsEngine.synthesize(chunk.text, voiceId, speed)
                    if (!isActive || !isCurrentlyExporting) {
                        isCurrentlyExporting = false
                        withContext(Dispatchers.Main) { onCancelled() }
                        return@launch
                    }

                    pcmList.add(pcm)
                    totalSamples += pcm.size
                    val endMs = (totalSamples * 1000L) / SAMPLE_RATE

                    timings.add(
                        ChunkTiming(
                            startChar = chunk.startCharIndex,
                            endChar = chunk.endCharIndex,
                            startMs = startMs,
                            endMs = endMs
                        )
                    )

                    val percent = ((idx + 1) * 100) / totalChunks
                    withContext(Dispatchers.Main) {
                        if (isCurrentlyExporting) {
                            onProgress(idx + 1, totalChunks, percent)
                        }
                    }
                }

                // Merge all PCM chunks
                val mergedPcm = ShortArray(totalSamples.toInt())
                var offset = 0
                for (pcm in pcmList) {
                    System.arraycopy(pcm, 0, mergedPcm, offset, pcm.size)
                    offset += pcm.size
                }

                // Write WAV file
                val audioFile = File(File(context.filesDir, "exports/audio"), audioFileName)
                WavExporter.writeWavFile(mergedPcm, SAMPLE_RATE, audioFile)

                val durationMs = (totalSamples * 1000L) / SAMPLE_RATE
                val note = ExportedVoiceNote(
                    id = noteId,
                    title = initialTitle,
                    text = text,
                    voiceId = voiceId,
                    voiceName = voiceName,
                    durationMs = durationMs,
                    createdAt = System.currentTimeMillis(),
                    audioFileName = audioFileName,
                    timings = timings
                )

                repository.saveNote(note)

                // Clear exporting flag before notifying caller on Main thread
                isCurrentlyExporting = false

                withContext(Dispatchers.Main) {
                    onComplete(note)
                }
            } catch (e: Exception) {
                isCurrentlyExporting = false
                withContext(Dispatchers.Main) {
                    onError(e.message ?: "Unknown export error")
                }
            }
        }
    }

    fun cancelExport() {
        isCurrentlyExporting = false
        exportJob?.cancel()
        exportJob = null
    }
}
