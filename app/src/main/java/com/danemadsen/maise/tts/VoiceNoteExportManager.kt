package com.danemadsen.maise.tts

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

interface ExportProgressListener {
    fun onProgress(done: Int, total: Int, percent: Int)
    fun onComplete(note: ExportedVoiceNote)
    fun onError(error: String)
    fun onCancelled()
}

class VoiceNoteExportManager private constructor(private val context: Context) {

    companion object {
        @Volatile
        private var instance: VoiceNoteExportManager? = null

        fun getInstance(context: Context): VoiceNoteExportManager {
            return instance ?: synchronized(this) {
                instance ?: VoiceNoteExportManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repository = VoiceNoteRepository(context)
    private var exportJob: Job? = null

    @Volatile
    private var isCurrentlyExporting: Boolean = false

    @Volatile
    var currentProgressPercent: Int = 0
        private set

    @Volatile
    var currentProgressDone: Int = 0
        private set

    @Volatile
    var totalChunksCount: Int = 0
        private set

    @Volatile
    var currentExportId: String? = null
        private set

    val isExporting: Boolean
        get() = isCurrentlyExporting && (exportJob?.isActive == true)

    private val listeners = CopyOnWriteArraySet<ExportProgressListener>()

    fun addListener(listener: ExportProgressListener) {
        listeners.add(listener)
        if (isExporting) {
            listener.onProgress(currentProgressDone, totalChunksCount, currentProgressPercent)
        }
    }

    fun removeListener(listener: ExportProgressListener) {
        listeners.remove(listener)
    }

    private fun notifyProgress(done: Int, total: Int, percent: Int) {
        currentProgressDone = done
        totalChunksCount = total
        currentProgressPercent = percent
        for (l in listeners) {
            try {
                l.onProgress(done, total, percent)
            } catch (e: Exception) {
                // Ignore listener exceptions
            }
        }
    }

    private fun notifyComplete(note: ExportedVoiceNote) {
        for (l in listeners) {
            try {
                l.onComplete(note)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun notifyError(error: String) {
        for (l in listeners) {
            try {
                l.onError(error)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun notifyCancelled() {
        for (l in listeners) {
            try {
                l.onCancelled()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    fun startExport(
        text: String,
        voiceId: String,
        speed: Float,
        ttsEngine: KokoroTTS,
        onProgress: ((current: Int, total: Int, percent: Int) -> Unit)? = null,
        onComplete: ((note: ExportedVoiceNote) -> Unit)? = null,
        onError: ((error: String) -> Unit)? = null,
        onCancelled: (() -> Unit)? = null
    ) {
        cancelExport()

        if (onProgress != null || onComplete != null || onError != null || onCancelled != null) {
            addListener(object : ExportProgressListener {
                override fun onProgress(done: Int, total: Int, percent: Int) {
                    onProgress?.invoke(done, total, percent)
                }

                override fun onComplete(note: ExportedVoiceNote) {
                    onComplete?.invoke(note)
                }

                override fun onError(error: String) {
                    onError?.invoke(error)
                }

                override fun onCancelled() {
                    onCancelled?.invoke()
                }
            })
        }

        val chunks = createTextChunks(text)
        if (chunks.isEmpty()) {
            notifyError("No text to export")
            return
        }

        val noteId = UUID.randomUUID().toString()
        val voiceName = ALL_VOICES.find { it.id == voiceId }?.displayName ?: voiceId
        val initialTitle = text.take(35).replace("\n", " ").trim() + if (text.length > 35) "…" else ""
        val audioFileName = "export_$noteId.wav"

        currentExportId = noteId
        isCurrentlyExporting = true
        currentProgressPercent = 0
        currentProgressDone = 0
        totalChunksCount = chunks.size

        // Start Foreground Service safely
        VoiceNoteExportService.start(context, initialTitle)

        // Immediately notify UI of 0% progress on tap
        notifyProgress(0, chunks.size, 0)

        exportJob = appScope.launch(Dispatchers.IO) {
            var wavWriter: StreamingWavWriter? = null
            val chunkResults = ConcurrentHashMap<Int, ShortArray>()
            var workerJobs: List<Job> = emptyList()

            try {
                val totalChunks = chunks.size
                val audioDir = File(context.filesDir, "exports/audio").apply { mkdirs() }
                val audioFile = File(audioDir, audioFileName)

                // 1. Initialize O(1) RAM streaming WAV file writer
                wavWriter = StreamingWavWriter(audioFile, SAMPLE_RATE)

                // 2. Pre-create note in repository so it appears immediately in the Exports library
                val note = ExportedVoiceNote(
                    id = noteId,
                    title = initialTitle,
                    text = text,
                    voiceId = voiceId,
                    voiceName = voiceName,
                    durationMs = 0L,
                    createdAt = System.currentTimeMillis(),
                    audioFileName = audioFileName,
                    timings = emptyList()
                )
                repository.saveNote(note)

                // 3. Fast pre-phonemization pass
                val chunkPhonemes = chunks.map { chunk ->
                    if (!isActive || !isCurrentlyExporting) return@launch
                    ttsEngine.phonemizer.phonemize(chunk.text)
                }

                // 4. Parallel 2-Worker Pipelined Synthesis Pool with direct structured coroutine child jobs
                val nextChunkIndex = AtomicInteger(0)
                val completedWorkers = AtomicInteger(0)
                val workerCount = minOf(2, totalChunks)

                workerJobs = (0 until workerCount).map { workerId ->
                    launch(Dispatchers.Default) {
                        try {
                            while (isActive && isCurrentlyExporting) {
                                val idx = nextChunkIndex.getAndIncrement()
                                if (idx >= totalChunks) break

                                val phonemes = chunkPhonemes[idx]
                                val pcm = try {
                                    ttsEngine.synthesizePhonemesWorker(
                                        workerIndex = workerId,
                                        phonemes = phonemes,
                                        voiceId = voiceId,
                                        speed = speed,
                                        cacheAudio = false
                                    )
                                } catch (e: Exception) {
                                    android.util.Log.e("VoiceNoteExport", "Worker $workerId chunk $idx error", e)
                                    ShortArray(0)
                                }
                                chunkResults[idx] = pcm
                            }
                        } finally {
                            completedWorkers.incrementAndGet()
                        }
                    }
                }

                // 5. Sequential In-Order Disk Streamer & Progress Dispatcher
                var nextWriteIdx = 0
                val timings = ArrayList<ChunkTiming>(totalChunks)

                while (isActive && isCurrentlyExporting && nextWriteIdx < totalChunks) {
                    val pcm = chunkResults.remove(nextWriteIdx)
                    if (pcm != null) {
                        val chunk = chunks[nextWriteIdx]
                        val startMs = (wavWriter.totalSamplesWritten * 1000L) / SAMPLE_RATE
                        wavWriter.appendChunk(pcm)
                        val endMs = (wavWriter.totalSamplesWritten * 1000L) / SAMPLE_RATE

                        timings.add(
                            ChunkTiming(
                                startChar = chunk.startCharIndex,
                                endChar = chunk.endCharIndex,
                                startMs = startMs,
                                endMs = endMs
                            )
                        )
                        nextWriteIdx++

                        val percent = (nextWriteIdx * 100) / totalChunks
                        currentProgressDone = nextWriteIdx
                        currentProgressPercent = percent

                        VoiceNoteExportService.updateProgress(context, percent, initialTitle)

                        withContext(Dispatchers.Main) {
                            if (isCurrentlyExporting) {
                                notifyProgress(nextWriteIdx, totalChunks, percent)
                            }
                        }
                    } else {
                        // If all workers completed and missing next chunk, synthesize fallback directly
                        if (completedWorkers.get() >= workerCount && !chunkResults.containsKey(nextWriteIdx)) {
                            val fallbackPcm = try {
                                ttsEngine.synthesizePhonemesWorker(0, chunkPhonemes[nextWriteIdx], voiceId, speed, false)
                            } catch (e: Exception) {
                                ShortArray(0)
                            }
                            chunkResults[nextWriteIdx] = fallbackPcm
                        } else {
                            delay(15)
                        }
                    }
                }

                workerJobs.forEach { it.cancel() }
                wavWriter.close()

                if (!isActive || !isCurrentlyExporting || timings.size < totalChunks) {
                    isCurrentlyExporting = false
                    currentProgressPercent = 0
                    currentProgressDone = 0
                    currentExportId = null
                    VoiceNoteExportService.stop(context)
                    withContext(Dispatchers.Main) { notifyCancelled() }
                    return@launch
                }

                // Finalize note metadata and save to repository
                note.durationMs = (wavWriter.totalSamplesWritten * 1000L) / SAMPLE_RATE
                note.timings = timings
                repository.saveNote(note)

                isCurrentlyExporting = false
                currentProgressPercent = 100
                currentProgressDone = totalChunks
                currentExportId = null

                // Complete foreground notification and stop service
                VoiceNoteExportService.notifyComplete(context, note)

                withContext(Dispatchers.Main) {
                    notifyComplete(note)
                }
            } catch (e: Exception) {
                android.util.Log.e("VoiceNoteExport", "Export failed", e)
                try { wavWriter?.close() } catch (_: Exception) {}
                isCurrentlyExporting = false
                currentProgressPercent = 0
                currentProgressDone = 0
                currentExportId = null
                VoiceNoteExportService.stop(context)
                withContext(Dispatchers.Main) {
                    notifyError(e.message ?: "Unknown export error")
                }
            } finally {
                workerJobs.forEach { it.cancel() }
                chunkResults.clear()
                System.gc()
            }
        }
    }

    fun cancelExport() {
        isCurrentlyExporting = false
        currentProgressPercent = 0
        currentProgressDone = 0
        currentExportId = null
        VoiceNoteExportService.stop(context)
        exportJob?.cancel()
        exportJob = null
        System.gc()
    }
}
