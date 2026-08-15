package com.danemadsen.maise.tts

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavExporter {

    /**
     * Writes 16-bit mono PCM samples to a standard WAV audio file.
     */
    fun writeWavFile(pcm: ShortArray, sampleRate: Int, outputFile: File) {
        val totalAudioLen = pcm.size * 2L
        val totalDataLen = totalAudioLen + 36
        val channels = 1
        val byteRate = sampleRate * channels * 2L

        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { out ->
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

            // Write PCM samples in chunks of 4096 bytes
            val byteBuf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in pcm) {
                if (!byteBuf.hasRemaining()) {
                    out.write(byteBuf.array(), 0, byteBuf.position())
                    byteBuf.clear()
                }
                byteBuf.putShort(sample)
            }
            if (byteBuf.position() > 0) {
                out.write(byteBuf.array(), 0, byteBuf.position())
            }
        }
    }
}
