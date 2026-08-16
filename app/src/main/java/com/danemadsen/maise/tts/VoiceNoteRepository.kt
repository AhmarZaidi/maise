package com.danemadsen.maise.tts

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

class VoiceNoteRepository(private val context: Context) {

    private val baseDir = File(context.filesDir, "exports").apply { mkdirs() }
    private val audioDir = File(baseDir, "audio").apply { mkdirs() }
    private val metaFile = File(baseDir, "notes_meta.json")

    fun getAudioFile(note: ExportedVoiceNote): File {
        return File(audioDir, note.audioFileName)
    }

    @Synchronized
    fun getAllNotes(): List<ExportedVoiceNote> {
        if (!metaFile.exists()) return emptyList()
        return try {
            val content = metaFile.readText()
            val array = JSONArray(content)
            val list = mutableListOf<ExportedVoiceNote>()
            for (i in 0 until array.length()) {
                list.add(ExportedVoiceNote.fromJson(array.getJSONObject(i)))
            }
            list.sortedByDescending { it.createdAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun saveNote(note: ExportedVoiceNote) {
        val existing = getAllNotes().toMutableList()
        existing.removeAll { it.id == note.id }
        existing.add(0, note)
        persistNotes(existing)

        // Embed metadata into the physical WAV file as well
        val audioFile = getAudioFile(note)
        if (audioFile.exists()) {
            WavMetadataHelper.embedMetadata(audioFile, note)
        }
    }

    @Synchronized
    fun updateNoteTitle(id: String, newTitle: String) {
        val existing = getAllNotes().toMutableList()
        val index = existing.indexOfFirst { it.id == id }
        if (index != -1) {
            val updated = existing[index].copy(title = newTitle)
            existing[index] = updated
            persistNotes(existing)
            val audioFile = getAudioFile(updated)
            if (audioFile.exists()) {
                WavMetadataHelper.embedMetadata(audioFile, updated)
            }
        }
    }

    @Synchronized
    fun updatePlaybackPosition(id: String, positionMs: Long) {
        val existing = getAllNotes().toMutableList()
        val index = existing.indexOfFirst { it.id == id }
        if (index != -1) {
            existing[index].lastPositionMs = positionMs
            persistNotes(existing)
        }
    }

    @Synchronized
    fun deleteNote(id: String) {
        val existing = getAllNotes().toMutableList()
        val note = existing.find { it.id == id }
        if (note != null) {
            val file = getAudioFile(note)
            if (file.exists()) file.delete()
            existing.remove(note)
            persistNotes(existing)
        }
    }

    private fun persistNotes(notes: List<ExportedVoiceNote>) {
        val array = JSONArray()
        notes.forEach { array.put(it.toJson()) }
        metaFile.writeText(array.toString())
    }

    /**
     * Imports an audio file (WAV with Maise metadata, or standard audio file) from a content Uri.
     */
    fun importAudio(uri: Uri): ExportedVoiceNote? {
        return try {
            val noteId = UUID.randomUUID().toString()
            var displayName = "Imported Audio"

            // Query file display name
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        displayName = cursor.getString(nameIdx) ?: displayName
                    }
                }
            }

            val extension = displayName.substringAfterLast(".", "wav").lowercase()
            val destFileName = "import_${noteId}.$extension"
            val destFile = File(audioDir, destFileName)

            // Copy content stream to local destination file
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null

            // 1. Try reading embedded Maise metadata from WAV file
            val extractedNote = WavMetadataHelper.extractMetadata(destFile)
            val finalNote = if (extractedNote != null) {
                extractedNote.copy(
                    id = noteId,
                    audioFileName = destFileName,
                    createdAt = System.currentTimeMillis()
                )
            } else {
                // 2. Fallback: Parse duration and audio tags via MediaMetadataRetriever
                var durationMs = 0L
                var parsedTitle = displayName.substringBeforeLast(".")
                var artist = "Imported Audio"

                try {
                    val mmr = MediaMetadataRetriever()
                    mmr.setDataSource(destFile.absolutePath)
                    val durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    durationMs = durStr?.toLongOrNull() ?: 0L
                    val tagTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    if (!tagTitle.isNullOrBlank()) parsedTitle = tagTitle
                    val tagArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    if (!tagArtist.isNullOrBlank()) artist = tagArtist
                    mmr.release()
                } catch (e: Exception) {
                    // Ignore tag parsing errors
                }

                ExportedVoiceNote(
                    id = noteId,
                    title = parsedTitle,
                    text = "",
                    voiceId = "",
                    voiceName = artist,
                    durationMs = durationMs,
                    createdAt = System.currentTimeMillis(),
                    audioFileName = destFileName,
                    timings = emptyList()
                )
            }

            saveNote(finalNote)
            finalNote
        } catch (e: Exception) {
            android.util.Log.e("VoiceNoteRepository", "Failed to import audio from $uri", e)
            null
        }
    }

    /**
     * Saves audio note to device's public Downloads directory.
     * Compatible with Android 10+ scoped storage via MediaStore and legacy storage.
     */
    fun saveToDownloads(note: ExportedVoiceNote): String? {
        val sourceFile = getAudioFile(note)
        if (!sourceFile.exists()) return null

        // Make sure metadata is embedded before saving
        WavMetadataHelper.embedMetadata(sourceFile, note)

        val cleanTitle = note.title.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(40)
        val fileName = "$cleanTitle.wav"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Maise")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null

            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            }

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Downloads/Maise/$fileName"
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Maise").apply { mkdirs() }
            val destFile = File(downloadsDir, fileName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
            destFile.absolutePath
        }
    }
}
