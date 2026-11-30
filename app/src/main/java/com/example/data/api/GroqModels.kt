package com.example.data.api

/**
 * Groq Whisper transcription parameters exactly as Groq documents them.
 *
 * Every value here is Groq's own shipped default — no prompt, no temperature tuning, no
 * timestamp customisation — so a transcript from this app matches the plain
 * `POST https://api.groq.com/openai/v1/audio/transcriptions` request from
 * https://console.groq.com/docs/speech-to-text
 */
object GroqModels {
    /** Groq's highest-accuracy multilingual Whisper model. */
    const val WHISPER_LARGE_V3 = "whisper-large-v3"

    /** Same family, lower cost and faster. */
    const val WHISPER_LARGE_V3_TURBO = "whisper-large-v3-turbo"

    /** Used when nothing is selected (fresh installs and "reset to defaults"). */
    const val DEFAULT = WHISPER_LARGE_V3

    const val TRANSCRIPTION_URL = "https://api.groq.com/openai/v1/audio/transcriptions"

    /** `verbose_json` is required to receive the segment timestamps used for subtitles. */
    const val RESPONSE_FORMAT = "verbose_json"

    /** Groq's default granularity; full segment metadata with start/end timestamps. */
    const val TIMESTAMP_GRANULARITY = "segment"

    /** Groq's recommended temperature for transcription and translation. */
    const val TEMPERATURE = "0.0"

    /** Groq rejects uploads above 25 MB (100 MB on the dev tier). */
    const val MAX_FILE_SIZE_BYTES: Long = 25L * 1024L * 1024L

    private val SUPPORTED = setOf(WHISPER_LARGE_V3, WHISPER_LARGE_V3_TURBO)

    /** Returns [id] when Groq still serves it, otherwise [DEFAULT]. */
    fun resolve(id: String?): String =
        id?.trim()?.takeIf { it in SUPPORTED } ?: DEFAULT

    /** Display name, e.g. "Whisper Large v3". */
    fun labelFor(id: String?): String = when (resolve(id)) {
        WHISPER_LARGE_V3_TURBO -> "Whisper Large v3 Turbo"
        else -> "Whisper Large v3"
    }
}
