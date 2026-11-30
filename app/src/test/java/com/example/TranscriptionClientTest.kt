package com.example

import android.util.Base64
import com.example.data.api.GeminiTranscription
import com.example.data.api.GroqModels
import com.example.data.api.TranscribeItem
import com.example.data.api.TranscribedWord
import com.example.data.api.TranscriptionClient
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TranscriptionClientTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** A gemini-3.5-transcribe response with word timings and speaker labels. */
    private fun transcriptionResponse(vararg parts: JSONObject): String {
        val partArray = JSONArray()
        parts.forEach { partArray.put(it) }
        return JSONObject()
            .put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put("role", "model").put("parts", partArray)
                    )
                )
            )
            .toString()
    }

    /** A stand-in for the audio track the extractor would cut out of a video. */
    private fun extractedAudio(): File =
        File.createTempFile("mst_test_audio_", ".m4a", temporaryFolder.root).apply { writeText("audio") }

    private fun audioTranscriptionPart(
        speaker: String?,
        vararg words: Triple<String, String, String>
    ): JSONObject {
        val wordArray = JSONArray()
        words.forEach { (word, start, end) ->
            wordArray.put(
                JSONObject().put("word", word).put("startOffset", start).put("endOffset", end)
            )
        }
        val transcription = JSONObject().put("text", words.joinToString(" ") { it.first })
            .put("words", wordArray)
        if (speaker != null) transcription.put("speakerLabel", speaker)
        return JSONObject().put("audioTranscription", transcription)
    }

    /** Value of one multipart text field, e.g. `model` in the Groq form. */
    private fun multipartField(body: String, name: String): String? {
        val pattern = Regex("name=\"" + Regex.escape(name) + "\"[\\s\\S]*?\\r\\n\\r\\n([^\\r]*)")
        return pattern.find(body)?.groupValues?.get(1)
    }

    private fun fakeClient(handler: (Request) -> Pair<String, Headers>): OkHttpClient =
        fakeClientWithStatus { request ->
            val (body, headers) = handler(request)
            Triple(200, body, headers)
        }

    private fun fakeClientWithStatus(handler: (Request) -> Triple<Int, String, Headers>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val (code, body, headers) = handler(chain.request())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Error")
                    .headers(headers)
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun `Gemini uses the documented transcribe model with no prompt`() = runBlocking {
        val videoFile = temporaryFolder.newFile("video.mp4").apply { writeText("audio") }
        val seenRequests = mutableListOf<Request>()

        val client = fakeClient { request ->
            seenRequests += request
            assertEquals(
                "/v1beta/models/${GeminiTranscription.MODEL}:generateContent",
                request.url.encodedPath
            )
            assertEquals("test-gemini-key", request.url.queryParameter("key"))

            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val requestJson = JSONObject(buffer.readUtf8())
            val parts = requestJson.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            assertEquals("Stock API takes one media part, no prompt text", 1, parts.length())
            assertTrue(parts.getJSONObject(0).has("inlineData"))
            assertEquals(
                "audio/mp4",
                parts.getJSONObject(0).getJSONObject("inlineData").getString("mimeType")
            )
            val config = requestJson.getJSONObject("generationConfig")
                .getJSONObject("audioTranscriptionConfig")
            assertTrue(config.getBoolean("wordTimestamp"))
            assertTrue(config.getBoolean("diarization"))

            transcriptionResponse(
                audioTranscriptionPart(
                    "spk_1",
                    Triple("Hello", "0.100s", "0.400s"),
                    Triple("there", "0.450s", "0.700s")
                )
            ) to Headers.Builder().build()
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "test-gemini-key" },
            groqKeyProvider = { "test-groq-key" },
            client = client,
            audioTrackExtractor = { extractedAudio() },
            mediaDurationProvider = { 0.0 }
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "gemini")

        assertEquals(1, seenRequests.size)
        assertEquals(listOf(TranscribeItem(0.1, 0.82, "Hello there", "female")), items)
    }

    @Test
    fun `Gemini cues break on speaker changes so each speaker keeps one voice`() = runBlocking {
        val videoFile = temporaryFolder.newFile("dialogue.mp4").apply { writeText("audio") }

        val client = fakeClient {
            transcriptionResponse(
                audioTranscriptionPart(
                    "spk_1",
                    Triple("Hello", "0.000s", "0.400s"),
                    Triple("there.", "0.450s", "0.800s")
                ),
                audioTranscriptionPart(
                    "spk_2",
                    Triple("General", "1.000s", "1.400s"),
                    Triple("Kenobi.", "1.450s", "1.900s")
                ),
                audioTranscriptionPart(
                    "spk_1",
                    Triple("You", "3.000s", "3.200s"),
                    Triple("are.", "3.250s", "3.400s")
                )
            ) to Headers.Builder().build()
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "k" },
            groqKeyProvider = { "g" },
            client = client,
            audioTrackExtractor = { extractedAudio() },
            mediaDurationProvider = { 0.0 }
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "gemini")

        assertEquals(listOf("Hello there.", "General Kenobi.", "You are."), items.map { it.text })
        assertEquals(listOf("female", "male", "female"), items.map { it.gender })
    }

    @Test
    fun `Gemini splits long audio into 30 minute windows instead of truncating`() = runBlocking {
        val videoFile = temporaryFolder.newFile("movie.mp4").apply { writeText("audio") }
        val offsets = mutableListOf<Pair<String, String>>()

        val client = fakeClient { request ->
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val mediaPart = JSONObject(buffer.readUtf8())
                .getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            val metadata = mediaPart.getJSONObject("videoMetadata")
            val start = metadata.getString("startOffset")
            val end = metadata.getString("endOffset")
            offsets += start to end

            // Second window: the model's offsets restart at 0 for that window.
            val wordStart = if (offsets.size == 1) "10.000s" else "5.000s"
            val wordEnd = if (offsets.size == 1) "10.500s" else "5.500s"
            transcriptionResponse(
                audioTranscriptionPart(
                    "spk_1",
                    Triple(if (offsets.size == 1) "First" else "Second", wordStart, wordEnd)
                )
            ) to Headers.Builder().build()
        }

        val durationSec = 45.0 * 60.0
        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "k" },
            groqKeyProvider = { "g" },
            client = client,
            audioTrackExtractor = { extractedAudio() },
            mediaDurationProvider = { durationSec }
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "gemini")

        assertEquals(listOf("0.000s" to "1350.000s", "1350.000s" to "2700.000s"), offsets)
        assertEquals(listOf("First", "Second"), items.map { it.text })
        assertEquals(10.0, items[0].start, 0.001)
        assertEquals(10.62, items[0].end, 0.001)
        // The second window's word offsets restart at 0, so they must be shifted by 30 minutes.
        assertEquals(1355.0, items[1].start, 0.001)
        assertEquals(1355.62, items[1].end, 0.001)
    }

    @Test
    fun `Gemini falls back to text when the model returns no word timings`() = runBlocking {
        val videoFile = temporaryFolder.newFile("plain.mp4").apply { writeText("audio") }

        val client = fakeClient {
            transcriptionResponse(
                JSONObject().put(
                    "audioTranscription",
                    JSONObject().put("text", "First line. Second line.")
                )
            ) to Headers.Builder().build()
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "k" },
            groqKeyProvider = { "g" },
            client = client,
            audioTrackExtractor = { extractedAudio() },
            mediaDurationProvider = { 10.0 }
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "gemini")

        assertEquals(listOf("First line.", "Second line."), items.map { it.text })
        assertEquals(0.0, items.first().start, 0.001)
        assertTrue(items.last().end <= 10.0 + 0.001)
    }

    @Test
    fun `Gemini reports the API error message on a failed transcription`() = runBlocking {
        val videoFile = temporaryFolder.newFile("blocked.mp4").apply { writeText("audio") }

        val client = fakeClientWithStatus {
            Triple(
                400,
                """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key."}}""",
                Headers.Builder().build()
            )
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "bad-key" },
            groqKeyProvider = { "g" },
            client = client,
            audioTrackExtractor = { extractedAudio() },
            mediaDurationProvider = { 0.0 }
        )

        val error = runCatching { transcriber.transcribe(videoFile, "video/mp4", "gemini") }
            .exceptionOrNull()

        assertTrue(error is java.io.IOException)
        assertTrue(error!!.message.orEmpty().contains("API key not valid"))
    }

    @Test
    fun `Groq reports the API error message on a failed transcription`() = runBlocking {
        val videoFile = temporaryFolder.newFile("groq-bad.mp4").apply { writeText("video") }

        val client = fakeClientWithStatus {
            Triple(
                401,
                """{"error":{"message":"Invalid API Key","type":"invalid_request_error"}}""",
                Headers.Builder().build()
            )
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "k" },
            groqKeyProvider = { "gsk_bad" },
            client = client
        )

        val error = runCatching { transcriber.transcribe(videoFile, "video/mp4", "groq_whisper") }
            .exceptionOrNull()

        assertTrue(error is java.io.IOException)
        assertTrue(error!!.message.orEmpty().contains("Invalid API Key"))
    }

    @Test
    fun `Gemini videos over 500 MB use streamed Files API upload`() = runBlocking {
        val videoFile = temporaryFolder.newFile("large-video.mp4")
        val largeVideoSize = 500L * 1024L * 1024L + 1L
        RandomAccessFile(videoFile, "rw").use { it.setLength(largeVideoSize) }

        val seenPaths = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                seenPaths += request.url.encodedPath

                val (body, headers) = when (request.url.encodedPath) {
                    "/upload/v1beta/files" -> {
                        assertEquals("resumable", request.header("X-Goog-Upload-Protocol"))
                        assertEquals("start", request.header("X-Goog-Upload-Command"))
                        assertEquals(
                            largeVideoSize.toString(),
                            request.header("X-Goog-Upload-Header-Content-Length")
                        )
                        assertEquals("video/mp4", request.header("X-Goog-Upload-Header-Content-Type"))
                        "{}" to Headers.Builder()
                            .add("X-Goog-Upload-URL", "https://gemini.test/upload/session")
                            .build()
                    }

                    "/upload/session" -> {
                        assertEquals("upload, finalize", request.header("X-Goog-Upload-Command"))
                        assertEquals("0", request.header("X-Goog-Upload-Offset"))
                        assertEquals(largeVideoSize, request.body?.contentLength() ?: -1L)
                        """{"file":{"name":"files/test-video","uri":"https://gemini.test/v1beta/files/test-video","state":"ACTIVE"}}""" to
                            Headers.Builder().build()
                    }

                    "/v1beta/models/${GeminiTranscription.MODEL}:generateContent" -> {
                        val buffer = Buffer()
                        request.body!!.writeTo(buffer)
                        val mediaPart = JSONObject(buffer.readUtf8())
                            .getJSONArray("contents").getJSONObject(0)
                            .getJSONArray("parts").getJSONObject(0)
                        assertFalse("Large videos should use fileData", mediaPart.has("inlineData"))
                        assertEquals(
                            "https://gemini.test/v1beta/files/test-video",
                            mediaPart.getJSONObject("fileData").getString("fileUri")
                        )
                        transcriptionResponse(
                            audioTranscriptionPart("spk_1", Triple("Hello", "0.000s", "1.000s"))
                        ) to Headers.Builder().build()
                    }

                    "/v1beta/files/test-video" -> {
                        assertEquals("DELETE", request.method)
                        "{}" to Headers.Builder().build()
                    }

                    else -> throw AssertionError("Unexpected request: ${request.method} ${request.url}")
                }

                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .headers(headers)
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "test-gemini-key" },
            groqKeyProvider = { "test-groq-key" },
            geminiApiBaseUrl = "https://gemini.test/",
            client = client,
            audioTrackExtractor = { it },
            mediaDurationProvider = { 0.0 }
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "gemini")

        assertEquals(listOf(TranscribeItem(0.0, 1.12, "Hello", "female")), items)
        assertEquals(
            listOf(
                "/upload/v1beta/files",
                "/upload/session",
                "/v1beta/models/${GeminiTranscription.MODEL}:generateContent",
                "/v1beta/files/test-video"
            ),
            seenPaths
        )
        assertTrue(TranscriptionClient.MAX_GEMINI_FILE_SIZE_BYTES > largeVideoSize)
    }

    @Test
    fun `Groq sends Groq's documented Whisper request unchanged`() = runBlocking {
        val videoFile = temporaryFolder.newFile("groq-small.mp4").apply { writeText("video") }
        var authorizationHeader: String? = null
        val fields = mutableMapOf<String, String>()

        val client = fakeClient { request ->
            authorizationHeader = request.header("Authorization")
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val multipart = buffer.readUtf8()
            listOf(
                "model",
                "response_format",
                "timestamp_granularities[]",
                "temperature",
                "prompt",
                "language"
            ).forEach { field ->
                multipartField(multipart, field)?.let { fields[field] = it }
            }
            """{"segments":[{"start":0,"end":1,"text":"Hello"}]}""" to Headers.Builder().build()
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "test-gemini-key" },
            groqKeyProvider = { " gsk_test_\nkey\r\n " },
            client = client
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "groq_whisper")

        assertEquals("Bearer gsk_test_key", authorizationHeader)
        assertFalse(authorizationHeader.orEmpty().contains('\n'))
        assertEquals(GroqModels.WHISPER_LARGE_V3, fields["model"])
        assertEquals("verbose_json", fields["response_format"])
        assertEquals("segment", fields["timestamp_granularities[]"])
        assertEquals("0.0", fields["temperature"])
        assertFalse("No custom prompt is sent to Groq", fields.containsKey("prompt"))
        assertFalse("No language hint is sent, Groq auto-detects", fields.containsKey("language"))
        assertEquals(listOf(TranscribeItem(0.0, 1.0, "Hello", "female")), items)
    }

    @Test
    fun `Groq receives the extracted audio track for large videos`() = runBlocking {
        val videoFile = temporaryFolder.newFile("big-video.mp4")
        val audioFile = temporaryFolder.newFile("big-audio.m4a").apply { writeText("audio") }
        RandomAccessFile(videoFile, "rw").use { it.setLength(30L * 1024L * 1024L) }
        var uploadedName: String? = null
        var uploadedType: String? = null

        val client = fakeClient { request ->
            val multipart = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            uploadedName = Regex("filename=\\\"([^\\\"]+)\\\"").find(multipart)?.groupValues?.get(1)
            uploadedType = Regex("filename=\"[^\"]+\"\\r\\nContent-Type: (\\S+)")
                .find(multipart)?.groupValues?.get(1)
            """{"segments":[{"start":1.0,"end":2.0,"text":"Hi"}]}""" to Headers.Builder().build()
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "k" },
            groqKeyProvider = { "gsk_test" },
            client = client,
            audioTrackExtractor = { audioFile }
        )

        val items = transcriber.transcribe(videoFile, "video/mp4", "groq_whisper")

        assertEquals("big-audio.m4a", uploadedName)
        assertEquals("audio/mp4", uploadedType)
        assertEquals(listOf(TranscribeItem(1.0, 2.0, "Hi", "female")), items)
        assertFalse("Temporary extracted audio should be removed", audioFile.exists())
    }

    @Test
    fun `word timings become readable cues for spaced and unspaced scripts`() {
        val english = GeminiTranscription.toCues(
            listOf(
                TranscribedWord("Hello", 0.0, 0.4),
                TranscribedWord("world.", 0.45, 0.9),
                TranscribedWord("Next", 2.0, 2.3),
                TranscribedWord("line.", 2.35, 2.7)
            )
        )
        assertEquals(listOf("Hello world.", "Next line."), english.map { it.text })

        val khmer = GeminiTranscription.toCues(
            listOf(
                TranscribedWord("សួស្តី", 0.0, 0.4),
                TranscribedWord("ពិភពលោក", 0.45, 0.9)
            )
        )
        assertEquals(listOf("សួស្តីពិភពលោក"), khmer.map { it.text })
    }

    @Test
    fun `thai and chinese words are joined without spaces`() {
        assertEquals("สวัสดีครับ", GeminiTranscription.joinWords("สวัสดี", "ครับ"))
        assertEquals("你好世界", GeminiTranscription.joinWords("你好", "世界"))
        assertEquals("Hello world", GeminiTranscription.joinWords("Hello", "world"))
    }

    @Test
    fun `gemini durations parse with and without the s suffix`() {
        assertEquals(12.34, GeminiTranscription.parseOffset("12.340s"), 0.0001)
        assertEquals(1000.0, GeminiTranscription.parseOffset("1000s"), 0.0001)
        assertEquals(0.1, GeminiTranscription.parseOffset("0.1"), 0.0001)
        assertTrue(GeminiTranscription.parseOffset(null) < 0)
        assertTrue(GeminiTranscription.parseOffset("") < 0)
    }

    @Test
    fun `Gemini key line breaks are stripped before the request`() {
        assertEquals("AIzaTestKey", GeminiTranscription.sanitizeApiKey(" AIza\tTest\nKey \r\n"))
        assertEquals("gsk_test_key", com.example.data.api.GroqTranscription.sanitizeApiKey(" gsk_test_key\n "))
    }

    @Test
    fun `inline audio is still the extracted audio track`() = runBlocking {
        val videoFile = temporaryFolder.newFile("video.mp4").apply { writeText("video frames") }
        val audioFile = temporaryFolder.newFile("audio.m4a").apply { writeText("audio track") }

        val client = fakeClient { request ->
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val mediaPart = JSONObject(buffer.readUtf8())
                .getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0)
            assertFalse(mediaPart.has("fileData"))
            val inlineAudio = mediaPart.getJSONObject("inlineData")
            assertEquals("audio/mp4", inlineAudio.getString("mimeType"))
            assertEquals(
                "audio track",
                String(Base64.decode(inlineAudio.getString("data"), Base64.DEFAULT), Charsets.UTF_8)
            )
            transcriptionResponse(
                audioTranscriptionPart("spk_1", Triple("Hello", "0.000s", "2.000s"))
            ) to Headers.Builder().build()
        }

        val transcriber = TranscriptionClient(
            geminiKeyProvider = { "k" },
            groqKeyProvider = { "g" },
            client = client,
            audioTrackExtractor = { audioFile },
            mediaDurationProvider = { 0.0 }
        )

        assertEquals(
            listOf(TranscribeItem(0.0, 2.12, "Hello", "female")),
            transcriber.transcribe(videoFile, "video/mp4", "gemini")
        )
        assertFalse("Temporary extracted audio should be removed", audioFile.exists())
    }
}
