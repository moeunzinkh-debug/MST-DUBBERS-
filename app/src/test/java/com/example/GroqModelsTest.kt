package com.example

import com.example.data.api.GroqModels
import com.example.data.api.GroqTranscription
import com.example.data.api.TranscribeItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroqModelsTest {

  @Test
  fun `stock Groq request uses Groq's documented defaults`() {
    assertEquals("whisper-large-v3", GroqModels.DEFAULT)
    assertEquals("verbose_json", GroqModels.RESPONSE_FORMAT)
    assertEquals("segment", GroqModels.TIMESTAMP_GRANULARITY)
    assertEquals("0.0", GroqModels.TEMPERATURE)
    assertEquals(
      "https://api.groq.com/openai/v1/audio/transcriptions",
      GroqModels.TRANSCRIPTION_URL
    )
  }

  @Test
  fun `resolve keeps offered whisper models and falls back otherwise`() {
    assertEquals("whisper-large-v3-turbo", GroqModels.resolve(" whisper-large-v3-turbo "))
    assertEquals(GroqModels.DEFAULT, GroqModels.resolve(null))
    assertEquals(GroqModels.DEFAULT, GroqModels.resolve(""))
    assertEquals(GroqModels.DEFAULT, GroqModels.resolve("whisper-large-v2"))
  }

  @Test
  fun `segments parse in order and keep at least a visible length`() {
    val body = """
      {"segments":[
        {"start":2.0,"end":3.0,"text":" Second "},
        {"start":0.0,"end":0.0,"text":"First"}
      ]}
    """.trimIndent()

    val items = GroqTranscription.parseSegments(body)

    assertEquals(listOf("First", "Second"), items.map { it.text })
    assertEquals(0.0, items[0].start, 0.0001)
    assertEquals(0.5, items[0].end, 0.0001)
    assertEquals(2.0, items[1].start, 0.0001)
  }

  @Test
  fun `blank segments are dropped`() {
    val body = """{"segments":[{"start":0,"end":1,"text":"   "},{"start":1,"end":2,"text":"Hi"}]}"""
    assertEquals(listOf(TranscribeItem(1.0, 2.0, "Hi", "female")), GroqTranscription.parseSegments(body))
  }

  @Test
  fun `error message comes from the error object`() {
    assertEquals(
      "Invalid API Key",
      GroqTranscription.errorMessage("""{"error":{"message":"Invalid API Key"}}""")
    )
    assertNull(GroqTranscription.errorMessage("not json"))
  }
}
