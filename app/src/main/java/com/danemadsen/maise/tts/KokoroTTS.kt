package com.danemadsen.maise.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import androidx.collection.LruCache
import com.danemadsen.maise.copyAssetToFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap

private const val STYLE_DIM = 256
private const val MAX_PHONEME_LENGTH = 510
const val SAMPLE_RATE = 24000
private const val OPTIMAL_CHUNK_CHAR_LIMIT = 350
// Max 10MB in-memory LRU cache for synthesized audio chunks
private const val AUDIO_CACHE_MAX_KB = 10 * 1024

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
 * Splits input text into optimal sentence chunks (up to ~350 characters)
 * to maximize ONNX throughput and reduce graph invocation overhead.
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
        } else if (currentChunkText.length + trimmed.length + 1 <= OPTIMAL_CHUNK_CHAR_LIMIT) {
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
 * High-performance Kokoro TTS neural synthesis pipeline with multi-threading,
 * dual-session parallel inference, in-memory LRU chunk audio caching,
 * style caching, zero-allocation tokenization, and vector PCM conversion.
 */
class KokoroTTS(private val context: Context) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    val phonemizer: OpenPhonemizer

    // Dual ONNX sessions to support parallel chunk synthesis during export
    private val sessionA: OrtSession
    private val sessionB: OrtSession
    private val voiceCache = ConcurrentHashMap<String, FloatArray>()

    // In-memory LRU cache for synthesized audio chunks (size in KB)
    private val audioCache = object : LruCache<String, ShortArray>(AUDIO_CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: ShortArray): Int {
            return (value.size * 2) / 1024 // Size in KB
        }
    }

    @Volatile
    private var isClosed = false

    init {
        phonemizer = OpenPhonemizer(context, env)

        val modelFile = copyAssetToFile(context, "kokoro-quantized.onnx")
        val intraThreads = 2

        fun createOpts(): OrtSession.SessionOptions {
            return OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(intraThreads)
                setMemoryPatternOptimization(true)
                setCPUArenaAllocator(true)
            }
        }

        sessionA = env.createSession(modelFile.absolutePath, createOpts())
        sessionB = env.createSession(modelFile.absolutePath, createOpts())

        // Asynchronously pre-warm default voice style
        CoroutineScope(Dispatchers.IO).launch {
            try {
                loadVoiceStyle(DEFAULT_VOICE_ID, 0)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    /**
     * Pre-warm a specific voice style into memory cache.
     */
    fun prewarmVoice(voiceId: String) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                loadVoiceStyle(voiceId, 0)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    /**
     * Synthesize [text] using [voiceId] at [speed] (1.0 = normal).
     * Returns raw 16-bit PCM samples at [SAMPLE_RATE] Hz, mono.
     */
    fun synthesize(text: String, voiceId: String, speed: Float = 1.0f): ShortArray {
        if (isClosed) return ShortArray(0)
        return try {
            val phonemes = phonemizer.phonemize(text)
            if (isClosed || phonemes.isEmpty()) return ShortArray(0)

            synthesizePhonemesWithSession(sessionA, phonemes, voiceId, speed)
        } catch (e: Exception) {
            ShortArray(0)
        }
    }

    /**
     * Direct phoneme-level synthesis on primary session.
     */
    fun synthesizePhonemes(phonemes: String, voiceId: String, speed: Float = 1.0f): ShortArray {
        return synthesizePhonemesWithSession(sessionA, phonemes, voiceId, speed)
    }

    /**
     * Direct phoneme-level synthesis with specific session (0 for sessionA, 1 for sessionB).
     * Enables parallel multi-chunk synthesis for fast exports.
     */
    fun synthesizePhonemesWorker(
        workerIndex: Int,
        phonemes: String,
        voiceId: String,
        speed: Float = 1.0f,
        cacheAudio: Boolean = false
    ): ShortArray {
        val targetSession = if (workerIndex % 2 == 0) sessionA else sessionB
        return synthesizePhonemesWithSession(targetSession, phonemes, voiceId, speed, cacheAudio)
    }

    private fun synthesizePhonemesWithSession(
        session: OrtSession,
        phonemes: String,
        voiceId: String,
        speed: Float,
        cacheAudio: Boolean = true
    ): ShortArray {
        if (isClosed || phonemes.isEmpty()) return ShortArray(0)

        // Check LRU audio cache first for instant 0.00ms hit
        val cacheKey = "$voiceId:$speed:$phonemes"
        synchronized(audioCache) {
            audioCache.get(cacheKey)?.let { return it.clone() }
        }

        synchronized(session) {
            if (isClosed) return ShortArray(0)
            return try {
                // 1. Zero-allocation Tokenize phonemes
                val tokens = OpenPhonemizerOutputTokenizer.encode(phonemes)
                if (tokens.isEmpty()) return ShortArray(0)

                // n_tokens is phoneme count without the two wrapping special tokens, capped at 509
                val nTokens = minOf(maxOf(tokens.size - 2, 0), MAX_PHONEME_LENGTH - 1)

                // 2. Load voice style embedding from memory cache
                val styleData = loadVoiceStyle(voiceId, nTokens)

                // 3. Build ONNX inputs
                val inputIdsBuf = LongBuffer.wrap(LongArray(tokens.size) { tokens[it].toLong() })
                val inputIds = OnnxTensor.createTensor(env, inputIdsBuf, longArrayOf(1, tokens.size.toLong()))

                val styleBuf = FloatBuffer.wrap(styleData)
                val style = OnnxTensor.createTensor(env, styleBuf, longArrayOf(1, STYLE_DIM.toLong()))

                val speedBuf = FloatBuffer.wrap(floatArrayOf(speed))
                val speedTensor = OnnxTensor.createTensor(env, speedBuf, longArrayOf(1))

                // 4. Run inference
                val inputs = mapOf(
                    "input_ids" to inputIds,
                    "style"     to style,
                    "speed"     to speedTensor,
                )
                val results = session.run(inputs)

                // 5. Extract waveform — shape [1, N] or [N]
                val waveform: FloatArray = extractWaveform(results[0].value)

                inputIds.close()
                style.close()
                speedTensor.close()
                results.close()

                // 6. Fast direct branchless Float32 [-1, 1] -> Int16 PCM vector conversion
                val pcm = ShortArray(waveform.size)
                var i = 0
                val limit = waveform.size - 4
                while (i <= limit) {
                    val s0 = waveform[i];     pcm[i]     = (s0.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
                    val s1 = waveform[i + 1]; pcm[i + 1] = (s1.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
                    val s2 = waveform[i + 2]; pcm[i + 2] = (s2.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
                    val s3 = waveform[i + 3]; pcm[i + 3] = (s3.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
                    i += 4
                }
                while (i < waveform.size) {
                    val s = waveform[i]
                    pcm[i] = (s.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
                    i++
                }

                // Store into audio LRU cache if requested
                if (cacheAudio) {
                    synchronized(audioCache) {
                        audioCache.put(cacheKey, pcm)
                    }
                }

                pcm
            } catch (e: Exception) {
                ShortArray(0)
            }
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

    fun close() {
        if (isClosed) return
        isClosed = true
        voiceCache.clear()
        synchronized(audioCache) {
            audioCache.evictAll()
        }
        try {
            phonemizer.close()
            sessionA.close()
            sessionB.close()
        } catch (e: Exception) {
            // Ignored
        }
    }
}

object KokoroHolder {
    @Volatile
    private var instance: KokoroTTS? = null

    fun getInstance(context: Context): KokoroTTS {
        return instance ?: synchronized(this) {
            instance ?: KokoroTTS(context.applicationContext).also { instance = it }
        }
    }

    fun release() {
        synchronized(this) {
            instance?.close()
            instance = null
        }
    }
}

