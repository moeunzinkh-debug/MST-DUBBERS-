package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppSettings
import com.example.data.SettingsRepository
import com.example.data.api.GeminiModels
import com.example.data.api.GroqModels
import com.example.data.api.SeaLionModels
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsRepositoryTest {

  private fun repository(): SettingsRepository =
    SettingsRepository(ApplicationProvider.getApplicationContext<Context>())

  @Test
  fun `fresh install runs both engines on vendor defaults`() {
    val repository = repository()
    val settings = repository.settings.value

    assertEquals("gemini", settings.transcriptionEngine)
    assertEquals(GeminiModels.DEFAULT, settings.geminiModel)
    assertEquals(GroqModels.DEFAULT, settings.groqModel)
    assertEquals("gemini", settings.translationEngine)
  }

  @Test
  fun `reset restores Gemini and Groq defaults but keeps API keys`() {
    val repository = repository()
    repository.saveSettings(
      AppSettings().copy(
        apiKey = "gemini-key",
        groqApiKey = "groq-key",
        geminiModel = GeminiModels.GEMINI_3_6_FLASH,
        groqModel = GroqModels.WHISPER_LARGE_V3_TURBO,
        transcriptionEngine = "groq_whisper",
        translationEngine = "sealion",
        sealionModel = SeaLionModels.LLAMA_V3_70B,
        language = "English",
        fitIndex = 3
      )
    )

    val reset = repository.resetToDefaults()

    assertEquals("gemini", reset.transcriptionEngine)
    assertEquals(GroqModels.DEFAULT, reset.groqModel)
    assertEquals(GeminiModels.DEFAULT, reset.geminiModel)
    assertEquals("gemini", reset.translationEngine)
    assertEquals(SeaLionModels.DEFAULT, reset.sealionModel)
    assertEquals("Khmer", reset.language)
    // Keys survive a reset so the user does not have to paste them again.
    assertEquals("gemini-key", reset.apiKey)
    assertEquals("groq-key", reset.groqApiKey)
    // Audio mix/timing preferences are part of the default too.
    assertEquals(2, reset.fitIndex)
    assertEquals(1.0f, reset.originalVolume, 0.0001f)
    assertEquals(1.0f, reset.dubVolume, 0.0001f)
  }

  @Test
  fun `gemini and groq model choices survive a save`() {
    val repository = repository()
    repository.saveSettings(
      AppSettings().copy(
        groqModel = GroqModels.WHISPER_LARGE_V3_TURBO,
        transcriptionEngine = "groq_whisper"
      )
    )

    assertEquals(GroqModels.WHISPER_LARGE_V3_TURBO, repository.settings.value.groqModel)
    assertEquals("groq_whisper", repository.settings.value.transcriptionEngine)
  }
}
