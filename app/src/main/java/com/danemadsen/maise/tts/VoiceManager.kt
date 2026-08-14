package com.danemadsen.maise.tts

import java.util.Locale

enum class Gender {
    FEMALE,
    MALE
}

data class VoiceInfo(
    val id: String,
    val name: String,
    val gender: Gender,
    val locale: Locale,
) {
    val displayName: String
        get() {
            val genderSymbol = if (gender == Gender.FEMALE) "♀" else "♂"
            val region = if (locale == Locale.UK) " (UK)" else ""
            return "$name $genderSymbol$region"
        }

    override fun toString(): String = displayName
}

val ALL_VOICES: List<VoiceInfo> = listOf(
    // ── US English Voices ──────────────────────────────────────────────────────
    VoiceInfo("en-US-heart-kokoro",       "Heart",    Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-alloy-kokoro",       "Alloy",    Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-aoede-kokoro",       "Aoede",    Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-bella-kokoro",       "Bella",    Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-jessica-kokoro",     "Jessica",  Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-kore-kokoro",        "Kore",     Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-nicole-kokoro",      "Nicole",   Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-nova-kokoro",        "Nova",     Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-river-kokoro",       "River",    Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-sarah-kokoro",       "Sarah",    Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-sky-kokoro",         "Sky",      Gender.FEMALE, Locale.US),
    VoiceInfo("en-US-adam-kokoro",        "Adam",     Gender.MALE,   Locale.US),
    VoiceInfo("en-US-echo-kokoro",        "Echo",     Gender.MALE,   Locale.US),
    VoiceInfo("en-US-eric-kokoro",        "Eric",     Gender.MALE,   Locale.US),
    VoiceInfo("en-US-fenrir-kokoro",      "Fenrir",   Gender.MALE,   Locale.US),
    VoiceInfo("en-US-liam-kokoro",        "Liam",     Gender.MALE,   Locale.US),
    VoiceInfo("en-US-michael-kokoro",     "Michael",  Gender.MALE,   Locale.US),
    VoiceInfo("en-US-onyx-kokoro",        "Onyx",     Gender.MALE,   Locale.US),
    VoiceInfo("en-US-puck-kokoro",        "Puck",     Gender.MALE,   Locale.US),
    VoiceInfo("en-US-santa-kokoro",       "Santa",    Gender.MALE,   Locale.US),

    // ── UK English Voices ──────────────────────────────────────────────────────
    VoiceInfo("en-GB-alice-kokoro",       "Alice",    Gender.FEMALE, Locale.UK),
    VoiceInfo("en-GB-emma-kokoro",        "Emma",     Gender.FEMALE, Locale.UK),
    VoiceInfo("en-GB-isabella-kokoro",    "Isabella", Gender.FEMALE, Locale.UK),
    VoiceInfo("en-GB-lily-kokoro",        "Lily",     Gender.FEMALE, Locale.UK),
    VoiceInfo("en-GB-daniel-kokoro",      "Daniel",   Gender.MALE,   Locale.UK),
    VoiceInfo("en-GB-fable-kokoro",       "Fable",    Gender.MALE,   Locale.UK),
    VoiceInfo("en-GB-george-kokoro",      "George",   Gender.MALE,   Locale.UK),
    VoiceInfo("en-GB-lewis-kokoro",       "Lewis",    Gender.MALE,   Locale.UK)
)

fun findVoiceById(id: String): VoiceInfo? = ALL_VOICES.find { it.id == id }

const val DEFAULT_VOICE_ID = "en-US-heart-kokoro"
