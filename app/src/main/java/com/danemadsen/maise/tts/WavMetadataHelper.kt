package com.danemadsen.maise.tts

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

object WavMetadataHelper {

    private const val CHUNK_ID_MAIS = "maIs"

    /**
     * Embeds the full ExportedVoiceNote metadata into a RIFF 'maIs' subchunk
     * inside the WAV file so the note can be imported losslessly anywhere.
     */
    fun embedMetadata(wavFile: File, note: ExportedVoiceNote) {
        if (!wavFile.exists() || wavFile.length() < 44) return
        try {
            val jsonBytes = note.toJson().toString().toByteArray(Charsets.UTF_8)
            val jsonLen = jsonBytes.size

            RandomAccessFile(wavFile, "rw").use { raf ->
                val fileLen = raf.length()
                var existingMaisOffset: Long = -1

                // 1. Scan existing RIFF chunks starting after RIFF(4) + Size(4) + WAVE(4) = 12
                var pos = 12L
                while (pos + 8 <= fileLen) {
                    raf.seek(pos)
                    val chunkIdBytes = ByteArray(4)
                    raf.readFully(chunkIdBytes)
                    val chunkId = String(chunkIdBytes, Charsets.US_ASCII)
                    val chunkSize = Integer.reverseBytes(raf.readInt()).toLong() and 0xffffffffL

                    if (chunkId == CHUNK_ID_MAIS) {
                        existingMaisOffset = pos
                        break
                    }
                    pos += 8 + chunkSize + (chunkSize % 2)
                }

                // 2. Write metadata chunk
                val targetPos = if (existingMaisOffset != -1L) existingMaisOffset else fileLen
                raf.seek(targetPos)
                raf.write(CHUNK_ID_MAIS.toByteArray(Charsets.US_ASCII))
                raf.writeInt(Integer.reverseBytes(jsonLen))
                raf.write(jsonBytes)
                if (jsonLen % 2 != 0) {
                    raf.write(0) // RIFF 2-byte alignment padding
                }
                raf.setLength(raf.filePointer)

                // 3. Update top-level RIFF size at byte 4
                val totalRiffSize = (raf.length() - 8).toInt()
                raf.seek(4)
                raf.writeInt(Integer.reverseBytes(totalRiffSize))
            }
        } catch (e: Exception) {
            android.util.Log.e("WavMetadataHelper", "Failed to embed metadata into WAV", e)
        }
    }

    /**
     * Reads and parses embedded Maise metadata from a WAV file.
     * Returns null if no Maise metadata chunk exists.
     */
    fun extractMetadata(wavFile: File): ExportedVoiceNote? {
        if (!wavFile.exists() || wavFile.length() < 44) return null
        return try {
            RandomAccessFile(wavFile, "r").use { raf ->
                raf.seek(0)
                val riffHeader = ByteArray(4)
                raf.readFully(riffHeader)
                if (String(riffHeader, Charsets.US_ASCII) != "RIFF") return null

                val fileLen = raf.length()
                var pos = 12L
                while (pos + 8 <= fileLen) {
                    raf.seek(pos)
                    val chunkIdBytes = ByteArray(4)
                    raf.readFully(chunkIdBytes)
                    val chunkId = String(chunkIdBytes, Charsets.US_ASCII)
                    val chunkSize = Integer.reverseBytes(raf.readInt()).toLong() and 0xffffffffL

                    if (chunkId == CHUNK_ID_MAIS && chunkSize in 1..50_000_000) {
                        val payloadBytes = ByteArray(chunkSize.toInt())
                        raf.readFully(payloadBytes)
                        val jsonStr = String(payloadBytes, Charsets.UTF_8)
                        val json = JSONObject(jsonStr)
                        return ExportedVoiceNote.fromJson(json)
                    }
                    pos += 8 + chunkSize + (chunkSize % 2)
                }
                null
            }
        } catch (e: Exception) {
            android.util.Log.e("WavMetadataHelper", "Failed to extract metadata from WAV", e)
            null
        }
    }
}
