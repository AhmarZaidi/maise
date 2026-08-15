package com.danemadsen.maise.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.danemadsen.maise.copyAssetToFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap

private const val STYLE_DIM = 256
private const val MAX_PHONEME_LENGTH = 510
const val SAMPLE_RATE = 24000

data class TextChunk(
    val index: Int,
    val text: String,
    val startCharIndex: Int,
    val endCharIndex: Int,
    var startSample: Int = 0,
    var endSample: Int = 0,
    var pcm: ShortArray? = null,
    var voiceId: String? = null,
    var speed: Float? = null
) {
    val sampleCount: Int get() = endSample - startSample
}

/**
 * Splits input text into optimal sentence chunks with exact character offsets
 * to enable real-time sentence highlighting, auto-scrolling, and mid-stream adjustments.
 */
fun createTextChunks(text: String): List<TextChunk> {
    val rawMatches = Regex("(?<=[.!?\\n])(?:\\s+|$)").split(text)
    val chunks = mutableListOf<TextChunk>()

    var searchOffset = 0
    var currentChunkText = StringBuilder()
    var chunkStartChar = -1
    var chunkEndChar = -1

    for (rawSentence in rawMatches) {
        val trimmed = rawSentence.trim()
        if (trimmed.isEmpty()) continue

        val sentenceStart = text.indexOf(trimmed, searchOffset).takeIf { it >= 0 } ?: searchOffset
        val sentenceEnd = sentenceStart + trimmed.length
        searchOffset = sentenceEnd

        if (currentChunkText.isEmpty()) {
            currentChunkText.append(trimmed)
            chunkStartChar = sentenceStart
            chunkEndChar = sentenceEnd
        } else if (currentChunkText.length + trimmed.length + 1 <= 200) {
            currentChunkText.append(" ").append(trimmed)
            chunkEndChar = sentenceEnd
        } else {
            chunks.add(
                TextChunk(
                    index = chunks.size,
                    text = currentChunkText.toString(),
                    startCharIndex = chunkStartChar,
                    endCharIndex = chunkEndChar
                )
            )
            currentChunkText = StringBuilder(trimmed)
            chunkStartChar = sentenceStart
            chunkEndChar = sentenceEnd
        }
    }

    if (currentChunkText.isNotEmpty()) {
        chunks.add(
            TextChunk(
                index = chunks.size,
                text = currentChunkText.toString(),
                startCharIndex = chunkStartChar,
                endCharIndex = chunkEndChar
            )
        )
    }

    return chunks
}

fun splitSentences(text: String): List<String> {
    return createTextChunks(text).map { it.text }
}

/**
 * Full Kokoro TTS pipeline with multi-threading and style embedding caching.
 */
class KokoroTTS(private val context: Context) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val phonemizer: OpenPhonemizer
    private val session: OrtSession
    private val voiceCache = ConcurrentHashMap<String, FloatArray>()
    @Volatile
    private var isClosed = false

    init {
        phonemizer = OpenPhonemizer(context, env)

        val modelFile = copyAssetToFile(context, "kokoro-quantized.onnx")
        val numCores = Runtime.getRuntime().availableProcessors()
        val intraThreads = (numCores / 2).coerceIn(2, 4)
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(intraThreads)
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(true)
        }
        session = env.createSession(modelFile.absolutePath, opts)
    }

    /**
     * Synthesize [text] using [voiceId] at [speed] (1.0 = normal).
     * Returns raw 16-bit PCM samples at [SAMPLE_RATE] Hz, mono.
     */
    @Synchronized
    fun synthesize(text: String, voiceId: String, speed: Float = 1.0f): ShortArray {
        if (isClosed) return ShortArray(0)
        return try {
            // 1. Phonemize
            val phonemes = phonemizer.phonemize(text)
            if (isClosed || phonemes.isEmpty()) return ShortArray(0)

            // 2. Tokenize phonemes (wraps with special token 0 on both ends)
            val tokens = OpenPhonemizerOutputTokenizer.encode(phonemes)
            if (tokens.isEmpty()) return ShortArray(0)

            // n_tokens is phoneme count without the two wrapping special tokens, capped at 509
            val nTokens = minOf(maxOf(tokens.size - 2, 0), MAX_PHONEME_LENGTH - 1)

            // 3. Load voice style embedding from memory cache
            val styleData = loadVoiceStyle(voiceId, nTokens)

            // 4. Build ONNX inputs
            val inputIdsBuf = LongBuffer.wrap(LongArray(tokens.size) { tokens[it].toLong() })
            val inputIds = OnnxTensor.createTensor(env, inputIdsBuf, longArrayOf(1, tokens.size.toLong()))

            val styleBuf = FloatBuffer.wrap(styleData)
            val style = OnnxTensor.createTensor(env, styleBuf, longArrayOf(1, STYLE_DIM.toLong()))

            val speedBuf = FloatBuffer.wrap(floatArrayOf(speed))
            val speedTensor = OnnxTensor.createTensor(env, speedBuf, longArrayOf(1))

            // 5. Run inference
            val inputs = mapOf(
                "input_ids" to inputIds,
                "style"     to style,
                "speed"     to speedTensor,
            )
            val results = session.run(inputs)

            // 6. Extract waveform — shape [1, N] or [N]
            val waveform: FloatArray = extractWaveform(results[0].value)

            inputIds.close()
            style.close()
            speedTensor.close()
            results.close()

            // 7. Fast Direct Float32 [-1, 1] -> Int16 PCM conversion without intermediate allocations
            val pcm = ShortArray(waveform.size)
            for (i in waveform.indices) {
                val sample = waveform[i]
                pcm[i] = if (sample >= 1.0f) 32767
                else if (sample <= -1.0f) -32767
                else (sample * 32767f).toInt().toShort()
            }
            pcm
        } catch (e: Exception) {
            ShortArray(0)
        }
    }

    private fun loadVoiceStyle(voiceId: String, nTokens: Int): FloatArray {
        val allFloats = voiceCache.getOrPut(voiceId) {
            val assetPath = "voices/$voiceId.bin"
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val floatCount = bytes.size / 4
            val floats = FloatArray(floatCount)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
            floats
        }

        val floatCount = allFloats.size
        val offset = nTokens * STYLE_DIM
        return if (offset + STYLE_DIM <= floatCount) {
            allFloats.copyOfRange(offset, offset + STYLE_DIM)
        } else {
            val safeOffset = maxOf(0, floatCount - STYLE_DIM)
            allFloats.copyOfRange(safeOffset, safeOffset + STYLE_DIM)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractWaveform(value: Any?): FloatArray = when (value) {
        is FloatArray -> value
        is Array<*>  -> {
            val inner = (value as Array<FloatArray>)[0]
            inner
        }
        else -> FloatArray(0)
    }

    @Synchronized
    fun close() {
        if (isClosed) return
        isClosed = true
        voiceCache.clear()
        try {
            phonemizer.close()
            session.close()
        } catch (e: Exception) {
            // Ignored
        }
    }
}
