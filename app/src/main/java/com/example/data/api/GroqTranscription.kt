package com.example.data.api

import org.json.JSONObject

/** Parses a Groq Whisper `verbose_json` response into subtitle cues. */
object GroqTranscription {

    private const val MIN_SEGMENT_SECONDS = 0.5

    /**
     * Keys copied from settings/apps sometimes contain embedded line breaks. Groq API keys are
     * printable ASCII tokens; strip whitespace/control characters before putting one in a header.
     */
    fun sanitizeApiKey(raw: String): String = raw.filter { it.code in 0x21..0x7E }

    /** All usable segments, in spoken order. */
    fun parseSegments(responseBody: String): List<TranscribeItem> {
        val root = try {
            JSONObject(responseBody)
        } catch (_: Exception) {
            return emptyList()
        }
        val segments = root.optJSONArray("segments") ?: return emptyList()
        val items = mutableListOf<TranscribeItem>()
        for (i in 0 until segments.length()) {
            val segment = segments.optJSONObject(i) ?: continue
            val start = segment.optDouble("start", -1.0)
            if (start < 0.0) continue
            val end = segment.optDouble("end", start)
            val text = segment.optString("text").trim()
            if (text.isEmpty()) continue
            items.add(
                TranscribeItem(
                    start = start,
                    // Groq reports 0-length segments for very short/noisy speech; give the
                    // subtitle a minimum length so it can still be read and dubbed.
                    end = if (end > start) end else start + MIN_SEGMENT_SECONDS,
                    text = text,
                    // Alternate voices by line, as before: Groq has no speaker information.
                    gender = if (items.size % 2 == 1) "male" else "female"
                )
            )
        }
        return items.sortedBy { it.start }
    }

    /** Reads the error message from a failed Groq response body. */
    fun errorMessage(responseBody: String): String? = try {
        val root = JSONObject(responseBody)
        val error = root.optJSONObject("error")
        val message = error?.optString("message").orEmpty()
        if (message.isNotBlank()) message
        else root.optString("message").takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }
}
