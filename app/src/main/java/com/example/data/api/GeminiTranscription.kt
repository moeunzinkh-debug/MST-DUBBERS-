package com.example.data.api

import org.json.JSONArray
import org.json.JSONObject

/** One recognized word with its timing, as returned by Gemini's audio transcription. */
data class TranscribedWord(
    val text: String,
    val start: Double,
    val end: Double,
    val speaker: String? = null
)

/**
 * Google's dedicated speech-to-text endpoint (`gemini-3.5-transcribe`) through `generateContent`.
 *
 * This is the vendor's documented transcription API: a file plus `audioTranscriptionConfig`, with
 * **no prompt** — the model returns the transcript (and word timings) itself. Word timings are then
 * grouped into short subtitle cues so the dub lines up with the spoken audio.
 *
 * https://ai.google.dev/gemini-api/docs/generate-content/transcribe
 */
object GeminiTranscription {
    /** Gemini's speech-to-text model code. */
    const val MODEL = "gemini-3.5-transcribe"

    /**
     * Unary requests accept up to 1 hour of audio, but only 30 minutes when word timestamps or
     * diarization are enabled (both are). Longer audio is silently truncated by the API, so the
     * caller splits it into windows of at most this length.
     */
    const val MAX_REQUEST_SECONDS: Double = 30.0 * 60.0

    /** Upper bound for one subtitle cue, in seconds. */
    private const val MAX_CUE_SECONDS = 6.5

    /** Split a cue when it would grow past roughly this many characters. */
    private const val MAX_CUE_CHARS = 90

    /** A pause longer than this starts a new cue. */
    private const val PAUSE_SPLIT_SECONDS = 0.9

    /** Never emit a cue shorter than this, so it can be seen and voiced. */
    private const val MIN_CUE_SECONDS = 0.6

    /** Small tail so a cue does not end exactly on the last phoneme. */
    private const val CUE_TAIL_SECONDS = 0.12

    /** Average speaking speed used only when the media duration is unknown. */
    private const val FALLBACK_CHARS_PER_SECOND = 14.0

    /**
     * Request body: the media part plus the documented transcription config.
     *
     * `wordTimestamp` gives per-word offsets; `diarization` labels each speaker, which the app uses
     * to keep one voice per speaker instead of guessing male/female line by line.
     */
    fun buildRequest(mediaPart: JSONObject): JSONObject = JSONObject().apply {
        put(
            "contents",
            JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(mediaPart))
                }
            )
        )
        put(
            "generationConfig",
            JSONObject().apply {
                put(
                    "audioTranscriptionConfig",
                    JSONObject().apply {
                        put("wordTimestamp", true)
                        put("diarization", true)
                    }
                )
            }
        )
    }

    /** Removes line breaks or stray spaces a settings app may have pasted into an API key. */
    fun sanitizeApiKey(raw: String): String = raw.filter { it.code in 0x21..0x7E }

    /** True when the response carried no usable transcript at all. */
    fun isEmptyTranscript(responseBody: String): Boolean =
        parseWords(responseBody).isEmpty() && parseTranscriptText(responseBody).isBlank()

    /** Reads the error message Gemini puts in a failed response body. */
    fun errorMessage(responseBody: String): String? = try {
        JSONObject(responseBody).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /** All word timings in the response, in spoken order. */
    fun parseWords(responseBody: String): List<TranscribedWord> {
        val candidates = try {
            JSONObject(responseBody).optJSONArray("candidates") ?: return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }

        val words = mutableListOf<TranscribedWord>()
        for (c in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(c)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: continue
            for (p in 0 until parts.length()) {
                val transcription = parts.optJSONObject(p)?.optJSONObject("audioTranscription")
                    ?: continue
                val speaker = transcription.optString("speakerLabel").trim().ifBlank { null }
                val wordArray = transcription.optJSONArray("words") ?: continue
                for (w in 0 until wordArray.length()) {
                    val word = wordArray.optJSONObject(w) ?: continue
                    val text = word.optString("word").trim()
                    if (text.isEmpty()) continue
                    val start = parseOffset(word.optString("startOffset"))
                    val end = parseOffset(word.optString("endOffset"))
                    if (start < 0.0) continue
                    words.add(
                        TranscribedWord(
                            text = text,
                            start = start,
                            end = if (end > start) end else start,
                            speaker = speaker
                        )
                    )
                }
            }
        }
        return words.sortedBy { it.start }
    }

    /** The plain transcript text (used when the response has no word timings). */
    fun parseTranscriptText(responseBody: String): String {
        val candidates = try {
            JSONObject(responseBody).optJSONArray("candidates") ?: return ""
        } catch (_: Exception) {
            return ""
        }
        val builder = StringBuilder()
        for (c in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(c)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: continue
            for (p in 0 until parts.length()) {
                val part = parts.optJSONObject(p) ?: continue
                val recorded = part.optJSONObject("audioTranscription")?.optString("text").orEmpty()
                if (recorded.isNotBlank()) {
                    if (builder.isNotEmpty()) builder.append(' ')
                    builder.append(recorded.trim())
                } else {
                    val text = part.optString("text").trim()
                    if (text.isNotEmpty()) {
                        if (builder.isNotEmpty()) builder.append(' ')
                        builder.append(text)
                    }
                }
            }
        }
        return builder.toString().trim()
    }

    /** Parses a protobuf duration such as `"12.340s"` (or a bare number) into seconds. */
    fun parseOffset(raw: String?): Double {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return -1.0
        val withoutSuffix = if (clean.endsWith("s", ignoreCase = true)) clean.dropLast(1) else clean
        return withoutSuffix.toDoubleOrNull() ?: -1.0
    }

    /**
     * Groups word timings into subtitle cues.
     *
     * A new cue starts at a pause, a speaker change, a sentence end, or when the cue reaches
     * [MAX_CUE_SECONDS] / [MAX_CUE_CHARS] — the shape a dubbing line needs.
     */
    fun toCues(words: List<TranscribedWord>, durationSec: Double = 0.0): List<TranscribeItem> {
        val usable = words.mapNotNull { word ->
            val text = word.text.replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty() || word.start < 0.0) return@mapNotNull null
            word.copy(text = text, end = if (word.end > word.start) word.end else word.start)
        }.sortedBy { it.start }

        if (usable.isEmpty()) return emptyList()

        val cues = mutableListOf<TranscribeItem>()
        var current = CueBuilder()
        for (word in usable) {
            if (!current.isEmpty() && current.shouldBreak(word)) {
                cues.add(current.build())
                current = CueBuilder()
            }
            current.add(word)
        }
        if (!current.isEmpty()) cues.add(current.build())

        return cues.map { cue ->
            if (durationSec <= 0.0) return@map cue
            cue.copy(
                start = cue.start.coerceIn(0.0, durationSec),
                end = cue.end.coerceIn(0.0, durationSec)
            )
        }.filter { it.end > it.start }
    }

    /**
     * Last-resort timing when Gemini returns text without word timings: sentence-sized cues laid
     * out proportionally over [durationSec] (or at a natural reading speed when it is unknown).
     */
    fun estimateCues(text: String, durationSec: Double = 0.0): List<TranscribeItem> {
        val sentences = text.replace(Regex("\\s+"), " ")
            .split(Regex("(?<=[.!?។။।…])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (sentences.isEmpty()) return emptyList()

        val totalChars = sentences.sumOf { it.length }.coerceAtLeast(1)
        val speakingSpan = if (durationSec > 1.0) {
            durationSec
        } else {
            totalChars / FALLBACK_CHARS_PER_SECOND
        }

        var cursor = 0.0
        val cues = mutableListOf<TranscribeItem>()
        sentences.forEachIndexed { index, sentence ->
            val share = speakingSpan * sentence.length / totalChars
            val start = cursor
            val end = cursor + share
            cursor = end
            cues.add(
                TranscribeItem(
                    start = start,
                    end = end.coerceAtLeast(start + MIN_CUE_SECONDS),
                    text = sentence,
                    gender = genderForSpeaker(null, index)
                )
            )
        }
        return cues
    }

    /**
     * One voice per detected speaker: `spk_1` → female, `spk_2` → male, and so on. Without a
     * speaker label the previous alternating-by-line behaviour is kept.
     */
    fun genderForSpeaker(speaker: String?, cueIndex: Int): String {
        if (speaker == null) return if (cueIndex % 2 == 1) "male" else "female"
        val digits = speaker.filter { it.isDigit() }
        val number = digits.toIntOrNull() ?: return if (cueIndex % 2 == 1) "male" else "female"
        return if (number % 2 == 0) "male" else "female"
    }

    /**
     * Joins words the way the language is written: Latin/Cyrillic/Arabic text is space separated,
     * while Khmer, Thai, Lao, Myanmar, Chinese and Japanese are written without spaces.
     */
    fun joinWords(previous: String, next: String): String {
        if (previous.isEmpty()) return next
        val last = previous.last()
        val first = next.first()
        val separator = if (isUnspacedScript(last) || isUnspacedScript(first)) "" else " "
        return previous + separator + next
    }

    private fun isUnspacedScript(c: Char): Boolean {
        val code = c.code
        return code in 0x0E00..0x0EFF || // Thai, Lao
            code in 0x1000..0x109F || // Myanmar
            code in 0x1780..0x17FF || // Khmer
            code in 0x3040..0x30FF || // Hiragana, Katakana
            code in 0x3400..0x4DBF || // CJK extension A
            code in 0x4E00..0x9FFF || // CJK unified ideographs
            code in 0xF900..0xFAFF || // CJK compatibility ideographs
            code in 0xFF00..0xFFEF // Half-width/full-width forms
    }

    private fun endsSentence(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        return trimmed.last() in ".!?។။।…"
    }

    /** Accumulates words into one cue. */
    private class CueBuilder {
        private var start = 0.0
        private var end = 0.0
        private var text = ""
        private var speaker: String? = null
        private var lastWordEnd = 0.0
        private var lastWordText = ""
        private var count = 0

        fun isEmpty(): Boolean = count == 0

        fun shouldBreak(word: TranscribedWord): Boolean = when {
            word.start - lastWordEnd > PAUSE_SPLIT_SECONDS -> true
            word.end - start > MAX_CUE_SECONDS -> true
            text.length + word.text.length + 1 > MAX_CUE_CHARS -> true
            speaker != null && word.speaker != null && word.speaker != speaker -> true
            end - start >= 1.5 && GeminiTranscription.endsSentence(lastWordText) -> true
            else -> false
        }

        fun add(word: TranscribedWord) {
            if (count == 0) {
                start = word.start
                speaker = word.speaker
            }
            text = GeminiTranscription.joinWords(text, word.text)
            end = word.end
            lastWordEnd = word.end
            lastWordText = word.text
            count++
        }

        fun build(): TranscribeItem {
            val cueEnd = (end + CUE_TAIL_SECONDS).coerceAtLeast(start + MIN_CUE_SECONDS)
            return TranscribeItem(
                start = start,
                end = cueEnd,
                text = text.trim(),
                gender = GeminiTranscription.genderForSpeaker(speaker, 0)
            )
        }
    }
}
