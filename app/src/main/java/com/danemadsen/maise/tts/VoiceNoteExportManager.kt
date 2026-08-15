package com.danemadsen.maise.tts

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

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

        // Immediately notify UI of 0% progress on tap
        onProgress(0, chunks.size, 0)

        exportJob = scope.launch(Dispatchers.IO) {
            try {
                val totalChunks = chunks.size

                // 1. Fast pre-phonemization pass
                val chunkPhonemes = chunks.map { chunk ->
                    if (!isActive || !isCurrentlyExporting) return@launch
                    ttsEngine.phonemizer.phonemize(chunk.text)
                }

                // 2. Parallel 2-Worker Pipelined Synthesis Pool
                val pcmResults = arrayOfNulls<ShortArray>(totalChunks)
                val completedCount = AtomicInteger(0)

                // Channel queue for chunk tasks
                val taskChannel = Channel<Int>(totalChunks)
                for (i in 0 until totalChunks) {
                    taskChannel.send(i)
                }
                taskChannel.close()

                // Spawn 2 parallel worker coroutines
                val workerCount = minOf(2, totalChunks)
                val workers = (0 until workerCount).map { workerId ->
                    async(Dispatchers.Default) {
                        for (chunkIdx in taskChannel) {
                            if (!isActive || !isCurrentlyExporting) break

                            val phonemes = chunkPhonemes[chunkIdx]
                            val pcm = ttsEngine.synthesizePhonemesWorker(workerId, phonemes, voiceId, speed)
                            if (!isActive || !isCurrentlyExporting) break

                            pcmResults[chunkIdx] = pcm
                            val done = completedCount.incrementAndGet()
                            val percent = (done * 100) / totalChunks

                            withContext(Dispatchers.Main) {
                                if (isCurrentlyExporting) {
                                    onProgress(done, totalChunks, percent)
                                }
                            }
                        }
                    }
                }

                // Await all workers
                workers.forEach { it.await() }

                if (!isActive || !isCurrentlyExporting || pcmResults.any { it == null }) {
                    isCurrentlyExporting = false
                    withContext(Dispatchers.Main) { onCancelled() }
                    return@launch
                }

                // 3. Assemble audio and calculate chunk timing metadata
                var totalSamples = 0L
                val timings = mutableListOf<ChunkTiming>()

                for (i in 0 until totalChunks) {
                    val pcm = pcmResults[i] ?: ShortArray(0)
                    val chunk = chunks[i]
                    val startMs = (totalSamples * 1000L) / SAMPLE_RATE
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
                }

                // 4. Merge PCM array
                val mergedPcm = ShortArray(totalSamples.toInt())
                var offset = 0
                for (pcm in pcmResults) {
                    val arr = pcm ?: continue
                    System.arraycopy(arr, 0, mergedPcm, offset, arr.size)
                    offset += arr.size
                }

                // 5. Fast bulk WAV file writing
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

                // Clear exporting state before notifying caller on Main thread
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
