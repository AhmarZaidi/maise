package com.danemadsen.maise.tts

/**
 * Character-level tokenizer for the Kokoro TTS model.
 * Uses a zero-allocation flat primitive lookup table for instant O(1) CPU array indexing.
 */
object OpenPhonemizerOutputTokenizer {

    private const val SPECIAL_ID = 0  // "$" — pad / unk / sequence wrapper

    // Pre-allocated flat primitive lookup table (65536 chars) for 0-allocation O(1) encoding
    private val CHAR_TO_TOKEN_ID = IntArray(65536) { SPECIAL_ID }

    init {
        val vocab: Map<String, Int> = mapOf(
            "$"  to 0,
            ";"  to 1,
            ":"  to 2,
            ","  to 3,
            "."  to 4,
            "!"  to 5,
            "?"  to 6,
            "\u2014" to 9,   // em dash —
            "\u2026" to 10,  // ellipsis …
            "\""     to 11,
            "("      to 12,
            ")"      to 13,
            "\u201C" to 14,  // left double quotation mark "
            "\u201D" to 15,  // right double quotation mark "
            " "      to 16,
            "\u0303" to 17,  // combining tilde ̃
            "\u02A3" to 18,  // ʣ
            "\u02A5" to 19,  // ʥ
            "\u02A6" to 20,  // ʦ
            "\u02A8" to 21,  // ʨ
            "\u1D5D" to 22,  // ᵝ
            "\uAB67" to 23,  // ꭧ
            "A"      to 24,
            "I"      to 25,
            "O"      to 31,
            "Q"      to 33,
            "S"      to 35,
            "T"      to 36,
            "W"      to 39,
            "Y"      to 41,
            "\u1D4A" to 42,  // ᵊ
            "a"      to 43,
            "b"      to 44,
            "c"      to 45,
            "d"      to 46,
            "e"      to 47,
            "f"      to 48,
            "g"      to 49,
            "h"      to 50,
            "i"      to 51,
            "j"      to 52,
            "k"      to 53,
            "l"      to 54,
            "m"      to 55,
            "n"      to 56,
            "o"      to 57,
            "p"      to 58,
            "q"      to 59,
            "r"      to 60,
            "s"      to 61,
            "t"      to 62,
            "u"      to 63,
            "v"      to 64,
            "w"      to 65,
            "x"      to 66,
            "y"      to 67,
            "z"      to 68,
            "\u0251" to 69,  // ɑ
            "\u0250" to 70,  // ɐ
            "\u0252" to 71,  // ɒ
            "\u00E6" to 72,  // æ
            "\u03B2" to 75,  // β
            "\u0254" to 76,  // ɔ
            "\u0255" to 77,  // ɕ
            "\u00E7" to 78,  // ç
            "\u0256" to 80,  // ɖ
            "\u00F0" to 81,  // ð
            "\u02A4" to 82,  // ʤ
            "\u0259" to 83,  // ə
            "\u025A" to 85,  // ɚ
            "\u025B" to 86,  // ɛ
            "\u025C" to 87,  // ɜ
            "\u025F" to 90,  // ɟ
            "\u0261" to 92,  // ɡ
            "\u0265" to 99,  // ɥ
            "\u0268" to 101, // ɨ
            "\u026A" to 102, // ɪ
            "\u029D" to 103, // ʝ
            "\u0270" to 111, // ɰ
            "\u014B" to 112, // ŋ
            "\u0273" to 113, // ɳ
            "\u0272" to 114, // ɲ
            "\u0274" to 115, // ɴ
            "\u00F8" to 116, // ø
            "\u0278" to 118, // ɸ
            "\u03B8" to 119, // θ
            "\u0153" to 120, // œ
            "\u0279" to 123, // ɹ
            "\u027E" to 125, // ɾ
            "\u027B" to 126, // ɻ
            "\u0281" to 128, // ʁ
            "\u027D" to 129, // ɽ
            "\u0282" to 130, // ʂ
            "\u0283" to 131, // ʃ
            "\u0288" to 132, // ʈ
            "\u02A7" to 133, // ʧ
            "\u028A" to 135, // ʊ
            "\u028B" to 136, // ʋ
            "\u028C" to 138, // ʌ
            "\u0263" to 139, // ɣ
            "\u0264" to 140, // ɤ
            "\u03C7" to 142, // χ
            "\u028E" to 143, // ʎ
            "\u0292" to 147, // ʒ
            "\u02C8" to 156, // ˈ primary stress
            "\u02CC" to 157, // ˌ secondary stress
            "\u02D0" to 158, // ː long vowel
            "\u02B0" to 162, // ʰ aspiration
            "\u02B2" to 164, // ʲ palatalization
            "\u2193" to 169, // ↓ downstep
            "\u2192" to 171, // → level
            "\u2197" to 172, // ↗ rise
            "\u2198" to 173, // ↘ fall
            "\u1D3B" to 177, // ᵻ
        )

        for ((str, id) in vocab) {
            if (str.isNotEmpty()) {
                val code = str[0].code
                if (code < 65536) {
                    CHAR_TO_TOKEN_ID[code] = id
                }
            }
        }
    }

    /**
     * Fast zero-allocation encoding of phoneme string to token IDs.
     * Wraps with special token 0 on both ends: [0, id1, id2, ..., idN, 0]
     */
    fun encode(phonemes: String): IntArray {
        val len = phonemes.length
        val out = IntArray(len + 2)
        out[0] = SPECIAL_ID

        for (i in 0 until len) {
            val code = phonemes[i].code
            out[i + 1] = if (code < 65536) CHAR_TO_TOKEN_ID[code] else SPECIAL_ID
        }

        out[len + 1] = SPECIAL_ID
        return out
    }
}
