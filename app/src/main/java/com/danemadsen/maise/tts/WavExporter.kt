package com.danemadsen.maise.tts

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavExporter {

    /**
     * High-speed direct buffer writing of 16-bit mono PCM samples to a standard WAV file.
     */
    fun writeWavFile(pcm: ShortArray, sampleRate: Int, outputFile: File) {
        val totalAudioLen = pcm.size * 2L
        val totalDataLen = totalAudioLen + 36
        val channels = 1
        val byteRate = sampleRate * channels * 2L

        outputFile.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(outputFile), 65536).use { out ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)

            // RIFF/WAVE header
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt((totalDataLen and 0xffffffffL).toInt())
            header.put("WAVE".toByteArray(Charsets.US_ASCII))

            // 'fmt ' subchunk
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // Subchunk1Size for PCM
            header.putShort(1.toShort()) // AudioFormat (1 = PCM)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate.toInt())
            header.putShort((channels * 2).toShort()) // BlockAlign
            header.putShort(16.toShort()) // BitsPerSample

            // 'data' subchunk
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt((totalAudioLen and 0xffffffffL).toInt())

            out.write(header.array())

            // Fast bulk byte conversion (8192 shorts = 16384 bytes per batch)
            val byteBuffer = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 0
            while (offset < pcm.size) {
                val count = minOf(8192, pcm.size - offset)
                byteBuffer.clear()
                for (i in 0 until count) {
                    byteBuffer.putShort(pcm[offset + i])
                }
                out.write(byteBuffer.array(), 0, count * 2)
                offset += count
            }
            out.flush()
        }
    }
}

/**
 * Constant-memory O(1) streaming WAV file writer.
 * Appends PCM chunks directly to disk and updates the 44-byte WAV header immediately
 * so the file remains valid and playable at all times.
 */
class StreamingWavWriter(private val outputFile: File, private val sampleRate: Int = 24000) {
    private val raf: RandomAccessFile
    var totalSamplesWritten: Long = 0
        private set

    init {
        outputFile.parentFile?.mkdirs()
        raf = RandomAccessFile(outputFile, "rw")

        if (raf.length() >= 44) {
            // Existing WAV file: read existing audio length to support continuing/resuming
            raf.seek(40)
            val audioBytes = Integer.reverseBytes(raf.readInt()).toLong() and 0xffffffffL
            totalSamplesWritten = audioBytes / 2
        } else {
            // New file: write 44-byte empty placeholder header
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            buildHeader(header, 0L, sampleRate)
            raf.seek(0)
            raf.write(header.array())
        }
    }

    @Synchronized
    fun appendChunk(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        raf.seek(44 + totalSamplesWritten * 2)

        // Write PCM data in 16KB batches
        val byteBuffer = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        while (offset < pcm.size) {
            val count = minOf(8192, pcm.size - offset)
            byteBuffer.clear()
            for (i in 0 until count) {
                byteBuffer.putShort(pcm[offset + i])
            }
            raf.write(byteBuffer.array(), 0, count * 2)
            offset += count
        }
        totalSamplesWritten += pcm.size

        // Instantly update the 44-byte WAV header at byte 0
        val totalAudioLen = totalSamplesWritten * 2
        val totalDataLen = totalAudioLen + 36
        raf.seek(4)
        raf.writeInt(Integer.reverseBytes((totalDataLen and 0xffffffffL).toInt()))
        raf.seek(40)
        raf.writeInt(Integer.reverseBytes((totalAudioLen and 0xffffffffL).toInt()))
    }

    @Synchronized
    fun close() {
        try {
            raf.close()
        } catch (e: Exception) {
            // Ignore
        }
    }

    private fun buildHeader(header: ByteBuffer, totalAudioLen: Long, sampleRate: Int) {
        val totalDataLen = totalAudioLen + 36
        val channels = 1
        val byteRate = sampleRate * channels * 2L

        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((totalDataLen and 0xffffffffL).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))

        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate.toInt())
        header.putShort((channels * 2).toShort())
        header.putShort(16.toShort())

        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt((totalAudioLen and 0xffffffffL).toInt())
    }
}
