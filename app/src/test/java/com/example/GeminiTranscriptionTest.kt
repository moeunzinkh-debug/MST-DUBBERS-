package com.example

import com.example.data.api.GeminiTranscription
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiTranscriptionTest {

  @Test
  fun `transcription config is Gemini's default verbatim config with timings and speakers`() {
    val request = GeminiTranscription.buildRequest(
      JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/mp4").put("data", "AA=="))
    )

    val config = request.getJSONObject("generationConfig").getJSONObject("audioTranscriptionConfig")
    assertTrue(config.getBoolean("wordTimestamp"))
    assertTrue(config.getBoolean("diarization"))
    // No prompt/temperature/schema override: the vendor decides the transcript.
    val parts = request.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
    assertEquals(1, parts.length())
    assertFalse(parts.getJSONObject(0).has("text"))
    assertEquals(
      "gemini-3.5-transcribe",
      GeminiTranscription.MODEL
    )
  }

  @Test
  fun `empty transcript is detected`() {
    val empty = """{"candidates":[{"content":{"parts":[{"text":""},{"audioTranscription":{"text":""}}]}}]}"""
    assertTrue(GeminiTranscription.isEmptyTranscript(empty))
    val filled = """{"candidates":[{"content":{"parts":[{"audioTranscription":{"text":"Hi"}}]}}]}"""
    assertFalse(GeminiTranscription.isEmptyTranscript(filled))
    assertTrue(GeminiTranscription.isEmptyTranscript("{}"))
  }

  @Test
  fun `transcript text is read from audioTranscription parts`() {
    val body = """
      {"candidates":[{"content":{"parts":[
        {"audioTranscription":{"text":"Hello there"}},
        {"audioTranscription":{"text":"General Kenobi"}}
      ]}}]}
    """.trimIndent()
    assertEquals("Hello there General Kenobi", GeminiTranscription.parseTranscriptText(body))
  }

  @Test
  fun `words without timings are ignored but valid words are kept`() {
    val body = """
      {"candidates":[{"content":{"parts":[{"audioTranscription":{"speakerLabel":"spk_2","words":[
        {"word":"Hello","startOffset":"0.100s","endOffset":"0.400s"},
        {"word":"untimed"},
        {"word":"world","startOffset":"0.500s","endOffset":"0.800s"}
      ]}}]}}]}
    """.trimIndent()
    val words = GeminiTranscription.parseWords(body)
    assertEquals(listOf("Hello", "world"), words.map { it.text })
    assertEquals("spk_2", words.first().speaker)
    assertEquals("male", GeminiTranscription.genderForSpeaker(words.first().speaker, 0))
  }

  @Test
  fun `estimated cues never exceed the media duration`() {
    val cues = GeminiTranscription.estimateCues("First. Second. Third.", durationSec = 6.0)
    assertEquals(3, cues.size)
    assertTrue(cues.all { it.end <= 6.0 + 0.0001 })
    assertEquals(0.0, cues.first().start, 0.0001)
  }
}
