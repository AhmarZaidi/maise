package com.danemadsen.maise.tts

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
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
    }

    @Synchronized
    fun updateNoteTitle(id: String, newTitle: String) {
        val existing = getAllNotes().toMutableList()
        val index = existing.indexOfFirst { it.id == id }
        if (index != -1) {
            existing[index].title = newTitle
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
     * Saves audio note to device's public Downloads directory.
     * Compatible with Android 10+ scoped storage via MediaStore and legacy storage.
     */
    fun saveToDownloads(note: ExportedVoiceNote): String? {
        val sourceFile = getAudioFile(note)
        if (!sourceFile.exists()) return null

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
