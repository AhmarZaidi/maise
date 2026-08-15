package com.danemadsen.maise.tts

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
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
