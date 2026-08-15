package com.danemadsen.maise.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.JsonReader
import com.danemadsen.maise.copyAssetToFile
import java.io.InputStreamReader
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap

private val PUNCTUATION_BEFORE = setOf(".", ",", "!", "?", ";", ":", ")", "]", "}", "\u00BB", "\u201D")
private val PUNCTUATION_AFTER  = setOf("(", "[", "{", "\u00AB", "\u201C")
private val WORD_REGEX = Regex("""[\w']+|[^\w\s]""")

// ID 0 = blank/pad ("_"), ID 1 = <en_us>, ID 2 = <end>, IDs 3-63 = phoneme symbols
private const val BLANK_ID = 0
private const val END_ID   = 2

class OpenPhonemizer(context: Context, private val env: OrtEnvironment) {

    private val session: OrtSession
    private val dictionary: Map<String, String>
    private val oovWordCache = ConcurrentHashMap<String, String>()
    @Volatile
    private var isClosed = false

    companion object {
        @Volatile
        private var cachedDictionary: Map<String, String>? = null
        private val lock = Any()
    }

    init {
        val modelFile = copyAssetToFile(context, "open-phonemizer.onnx")
        val numCores = Runtime.getRuntime().availableProcessors()
        val intraThreads = (numCores / 2).coerceIn(2, 4)
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(intraThreads)
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(true)
        }
        session = env.createSession(modelFile.absolutePath, opts)
        dictionary = getOrLoadDictionary(context)
    }

    private fun getOrLoadDictionary(context: Context): Map<String, String> {
        cachedDictionary?.let { return it }
        synchronized(lock) {
            cachedDictionary?.let { return it }
            val loaded = loadDictionary(context)
            cachedDictionary = loaded
            return loaded
        }
    }

    private fun loadDictionary(context: Context): Map<String, String> {
        return try {
            val map = HashMap<String, String>(130_000)
            context.assets.open("dictionary.json").use { stream ->
                JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val lang = reader.nextName()
                        if (lang == "en_us") {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val word     = reader.nextName()
                                val phonemes = reader.nextString()
                                map[word] = phonemes
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
            }
            map
        } catch (e: Exception) {
            emptyMap()
        }
    }

    @Synchronized
    fun phonemize(text: String): String {
        if (isClosed) return ""
        return try {
            val tokens = WORD_REGEX.findAll(normalizeText(text)).map { it.value }.toList()
            val sb = StringBuilder()

            for (token in tokens) {
                if (isClosed) return ""
                val isPunct = token.matches(Regex("""[^\w']+"""))

                if (isPunct) {
                    when {
                        token in PUNCTUATION_BEFORE -> {
                            if (sb.endsWith(" ")) sb.deleteCharAt(sb.length - 1)
                            sb.append(token)
                        }
                        token in PUNCTUATION_AFTER -> sb.append(token)
                        else -> {
                            if (sb.isNotEmpty() && !sb.endsWith(" ")) sb.append(" ")
                            sb.append(token)
                        }
                    }
                } else {
                    if (sb.isNotEmpty() && !sb.endsWith(" ") &&
                        !sb.last().toString().let { it in PUNCTUATION_AFTER }
                    ) {
                        sb.append(" ")
                    }
                    val word = token.lowercase()
                    val phonemes = dictionary[word] ?: oovWordCache.getOrPut(word) { phonemizeWord(word) }
                    sb.append(phonemes)
                }
            }

            sb.toString().trim()
        } catch (e: Exception) {
            ""
        }
    }

    private fun phonemizeWord(word: String): String {
        if (isClosed) return ""
        val encoded = encode(word)
        val padded  = LongArray(64) { i -> if (i < encoded.size) encoded[i].toLong() else 0L }

        val inputTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(padded),
            longArrayOf(1, 64)
        )

        val results = session.run(mapOf("text" to inputTensor))
        @Suppress("UNCHECKED_CAST")
        val logits = (results[0].value as Array<Array<FloatArray>>)[0]

        inputTensor.close()
        results.close()

        val argmax = IntArray(logits.size) { pos ->
            var best = 0
            for (i in 1 until logits[pos].size) {
                if (logits[pos][i] > logits[pos][best]) best = i
            }
            best
        }

        val sb = StringBuilder()
        var prev = -1
        for (id in argmax) {
            if (id == prev) continue
            prev = id
            if (id == BLANK_ID) continue
            if (id == END_ID)   break
            val sym = tokenizer.phonemeSymbols[id] ?: continue
            if (sym.startsWith("<")) continue
            sb.append(sym)
        }
        return sb.toString()
    }

    @Synchronized
    fun close() {
        if (isClosed) return
        isClosed = true
        oovWordCache.clear()
        try {
            session.close()
        } catch (e: Exception) {
            // Ignored
        }
    }
}
