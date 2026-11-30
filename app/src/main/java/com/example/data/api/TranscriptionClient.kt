package com.example.data.api

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max

private const val DEFAULT_GEMINI_API_ROOT = "https://generativelanguage.googleapis.com/"

internal fun buildDefaultTranscriptionHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(90, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.MINUTES)
    .writeTimeout(30, TimeUnit.MINUTES)
    .build()

/**
 * Transcribes local videos with the vendors' own speech-to-text APIs.
 *
 * - **Gemini** uses Google's documented transcription endpoint (`gemini-3.5-transcribe`) with its
 *   default config — no prompt, no tuning — and gets word timings plus speaker labels back. The
 *   app only groups those into subtitle cues. Audio longer than the model's 30-minute
 *   transcription window is sent as consecutive windows, so a full movie is not truncated.
 * - **Groq** sends Whisper the stock request from Groq's docs (documented model, format,
 *   granularity and temperature only).
 *
 * Both engines receive the video's compressed audio track instead of its video frames. Small
 * tracks are sent inline; larger ones use Gemini's resumable Files API and stream from disk,
 * avoiding loading hundreds of megabytes into memory.
 */
class TranscriptionClient(
    private val geminiKeyProvider: () -> String,
    private val groqKeyProvider: () -> String,
    // Kept for existing callers; transcription always uses Gemini's speech-to-text model.
    private val geminiModelProvider: () -> String = { GeminiModels.DEFAULT },
    private val groqModelProvider: () -> String = { GroqModels.DEFAULT },
    geminiApiBaseUrl: String = DEFAULT_GEMINI_API_ROOT,
    private val client: OkHttpClient = buildDefaultTranscriptionHttpClient(),
    private val audioTrackExtractor: (File) -> File = { AudioTrackExtractor.extractAudioTrack(it) },
    private val mediaDurationProvider: (File) -> Double = { readMediaDurationSeconds(it) }
) {
    private val geminiApiRoot: HttpUrl = (geminiApiBaseUrl.trimEnd('/') + "/").toHttpUrl()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Transcription always uses Google's speech-to-text model ([GeminiTranscription.MODEL]).
     * The Gemini model picked in Settings applies to translation only.
     */
    suspend fun transcribe(
        videoFile: File,
        mimeType: String = "video/mp4",
        engine: String = "gemini"
    ): List<TranscribeItem> = withContext(Dispatchers.IO) {
        if (!videoFile.isFile || !videoFile.exists()) {
            throw IOException("Video file does not exist on disk")
        }
        if (videoFile.length() <= 0L) {
            throw IOException("Video file is empty")
        }

        if (engine.equals("groq_whisper", ignoreCase = true)) {
            transcribeWithGroq(videoFile)
        } else {
            transcribeWithGemini(videoFile, mimeType)
        }
    }

    private suspend fun transcribeWithGemini(
        videoFile: File,
        mimeType: String
    ): List<TranscribeItem> {
        val apiKey = GeminiTranscription.sanitizeApiKey(geminiKeyProvider())
        if (apiKey.isEmpty()) {
            throw IOException("Gemini API key is required. Please add it in Settings.")
        }

        // Gemini can transcribe audio directly. Sending only the compressed audio track greatly
        // reduces upload size and avoids spending time uploading high-bitrate video frames.
        val media = extractAudioForGemini(videoFile, mimeType)
        try {
            val size = media.file.length()
            if (size <= 0L) throw IOException("No audio data was found in this video")
            if (size > MAX_GEMINI_FILE_SIZE_BYTES) {
                throw IOException("Gemini supports media files up to 2 GB. This transcription file is too large.")
            }

            val uploadedFile = if (size > MAX_INLINE_MEDIA_BYTES) {
                uploadGeminiFile(apiKey, media.file, media.mimeType)
            } else {
                null
            }

            try {
                if (uploadedFile != null) {
                    waitForGeminiFile(apiKey, uploadedFile)
                }
                return transcribeGeminiAudioWindows(apiKey, media, uploadedFile)
            } finally {
                // Uploaded Files API objects count against the user's storage quota. Remove them as
                // soon as transcription finishes; Gemini also expires files automatically after 48 hours.
                if (uploadedFile != null) {
                    deleteGeminiFile(apiKey, uploadedFile.name)
                }
            }
        } finally {
            media.temporaryFile?.delete()
        }
    }

    /**
     * Sends the audio in windows of at most [GeminiTranscription.MAX_REQUEST_SECONDS] and merges
     * the word timings, shifting each window by its start offset.
     */
    private fun transcribeGeminiAudioWindows(
        apiKey: String,
        media: TranscriptionMediaSource,
        uploadedFile: UploadedGeminiFile?
    ): List<TranscribeItem> {
        val duration = mediaDurationProvider(media.file)
        val windowCount = if (duration > 0.0) {
            max(1, ceil(duration / GeminiTranscription.MAX_REQUEST_SECONDS).toInt())
        } else {
            1
        }
        val windowSeconds = if (duration > 0.0) {
            duration / windowCount
        } else {
            GeminiTranscription.MAX_REQUEST_SECONDS
        }

        val cues = mutableListOf<TranscribeItem>()
        for (index in 0 until windowCount) {
            val windowStart = index * windowSeconds
            val windowEnd = if (index == windowCount - 1) duration else (index + 1) * windowSeconds
            // A single request is sent exactly as documented. Only audio longer than the model's
            // 30-minute window is clipped, which needs the start/end offsets.
            val responseBody = if (windowCount == 1) {
                requestGeminiTranscription(apiKey, media, uploadedFile, null)
            } else {
                requestGeminiTranscription(apiKey, media, uploadedFile, windowStart to windowEnd)
            }

            val words = GeminiTranscription.parseWords(responseBody)
                .map { it.copy(start = it.start + windowStart, end = it.end + windowStart) }
            if (words.isNotEmpty()) {
                cues.addAll(GeminiTranscription.toCues(words, duration))
                continue
            }

            val text = GeminiTranscription.parseTranscriptText(responseBody)
            if (text.isNotBlank()) {
                val span = if (duration > 0.0) max(0.0, windowEnd - windowStart) else 0.0
                cues.addAll(
                    GeminiTranscription.estimateCues(text, span)
                        .map { it.copy(start = it.start + windowStart, end = it.end + windowStart) }
                )
            }
        }

        return cues.sortedBy { it.start }
    }

    private fun requestGeminiTranscription(
        apiKey: String,
        media: TranscriptionMediaSource,
        uploadedFile: UploadedGeminiFile?,
        window: Pair<Double, Double>?
    ): String {
        val mediaPart = if (uploadedFile != null) {
            geminiFilePart(media.mimeType, uploadedFile.uri)
        } else {
            geminiInlinePart(media.file, media.mimeType)
        }

        if (window != null) {
            mediaPart.put(
                "videoMetadata",
                JSONObject().apply {
                    put("startOffset", window.first.asDurationString())
                    put("endOffset", window.second.asDurationString())
                }
            )
        }

        val request = Request.Builder()
            .url(geminiUrl("v1beta/models/${GeminiTranscription.MODEL}:generateContent", apiKey))
            .post(GeminiTranscription.buildRequest(mediaPart).toString().toRequestBody(jsonMediaType))
            .build()

        return client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(
                    "Gemini transcription error (${response.code}): " +
                        (GeminiTranscription.errorMessage(responseBody) ?: responseBody)
                )
            }
            responseBody
        }
    }

    private fun geminiInlinePart(mediaFile: File, mimeType: String): JSONObject {
        val base64Media = mediaFile.inputStream().use { stream ->
            Base64.encodeToString(stream.readBytes(), Base64.NO_WRAP)
        }
        return JSONObject().apply {
            put("inlineData", JSONObject().apply {
                put("mimeType", mimeType)
                put("data", base64Media)
            })
        }
    }

    private fun geminiFilePart(mimeType: String, uri: String): JSONObject = JSONObject().apply {
        put("fileData", JSONObject().apply {
            put("mimeType", mimeType)
            put("fileUri", uri)
        })
    }

    private fun extractAudioForGemini(videoFile: File, videoMimeType: String): TranscriptionMediaSource {
        val originalMimeType = videoMimeType.trim().ifBlank { "video/mp4" }
        return try {
            val audioFile = audioTrackExtractor(videoFile)
            if (audioFile == videoFile) {
                TranscriptionMediaSource(videoFile, originalMimeType)
            } else {
                TranscriptionMediaSource(audioFile, "audio/mp4", temporaryFile = audioFile)
            }
        } catch (_: Exception) {
            // Keep transcription working for containers/codecs Android cannot remux; Gemini can
            // still process the original video through the Files API.
            TranscriptionMediaSource(videoFile, originalMimeType)
        }
    }

    /** Starts a resumable Gemini upload and streams [mediaFile] directly to its upload URL. */
    private fun uploadGeminiFile(
        apiKey: String,
        mediaFile: File,
        mimeType: String
    ): UploadedGeminiFile {
        val startRequest = Request.Builder()
            .url(geminiUrl("upload/v1beta/files", apiKey))
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", mediaFile.length().toString())
            .header("X-Goog-Upload-Header-Content-Type", mimeType)
            .post(
                JSONObject().put("file", JSONObject().put("display_name", mediaFile.name))
                    .toString().toRequestBody(jsonMediaType)
            )
            .build()

        val uploadUrl = client.newCall(startRequest).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(
                    "Gemini upload could not be started (${response.code}): " +
                        (GeminiTranscription.errorMessage(responseBody) ?: responseBody)
                )
            }
            response.header("X-Goog-Upload-URL")
                ?: throw IOException("Gemini did not return a resumable upload URL")
        }

        val uploadRequest = Request.Builder()
            .url(uploadUrl)
            .header("X-Goog-Upload-Offset", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .post(mediaFile.asRequestBody(mimeType.toMediaType()))
            .build()

        return client.newCall(uploadRequest).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(
                    "Gemini media upload failed (${response.code}): " +
                        (GeminiTranscription.errorMessage(responseBody) ?: responseBody)
                )
            }

            val root = JSONObject(responseBody)
            val file = root.optJSONObject("file") ?: root
            val name = file.optString("name").trim()
            if (name.isEmpty()) {
                throw IOException("Gemini uploaded the media but returned no file identifier")
            }
            val uri = file.optString("uri").trim().ifBlank {
                geminiApiRoot.newBuilder().addPathSegments("v1beta/$name").build().toString()
            }
            val state = file.optString("state", "PROCESSING").uppercase(Locale.US)
            UploadedGeminiFile(name = name, uri = uri, state = state)
        }
    }

    /** Waits until Gemini has finished preparing the uploaded media before referencing it. */
    private suspend fun waitForGeminiFile(apiKey: String, file: UploadedGeminiFile) {
        var state = file.state.ifBlank { "ACTIVE" }
        val deadline = System.currentTimeMillis() + FILE_PROCESSING_TIMEOUT_MS

        while (state != "ACTIVE") {
            if (state == "FAILED") {
                throw IOException("Gemini could not process this media file. Try another format or use Groq Whisper.")
            }
            if (System.currentTimeMillis() >= deadline) {
                throw IOException("Gemini is still processing this video. Please try transcribing it again later.")
            }

            delay(FILE_PROCESSING_POLL_INTERVAL_MS)
            val request = Request.Builder()
                .url(geminiUrl("v1beta/${file.name}", apiKey))
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val responseBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException(
                        "Could not check Gemini media processing status (${response.code}): " +
                            (GeminiTranscription.errorMessage(responseBody) ?: responseBody)
                    )
                }
                val root = JSONObject(responseBody)
                val fileJson = root.optJSONObject("file") ?: root
                state = fileJson.optString("state", "ACTIVE").uppercase(Locale.US)
            }
        }
    }

    private fun deleteGeminiFile(apiKey: String, fileName: String) {
        try {
            val request = Request.Builder()
                .url(geminiUrl("v1beta/$fileName", apiKey))
                .delete()
                .build()
            client.newCall(request).execute().use { /* best-effort cleanup */ }
        } catch (_: Exception) {
            // Gemini expires uploaded files automatically, so cleanup failures are safe to ignore.
        }
    }

    private fun geminiUrl(path: String, apiKey: String): HttpUrl =
        geminiApiRoot.newBuilder()
            .addPathSegments(path)
            .addQueryParameter("key", apiKey)
            .build()

    /**
     * Groq's documented Whisper request: model, verbose JSON for segment timestamps, segment
     * granularity and temperature 0. Nothing else is added or overridden.
     */
    private suspend fun transcribeWithGroq(videoFile: File): List<TranscribeItem> {
        // Keys copied from settings/apps sometimes contain embedded line breaks. Groq API keys are
        // printable ASCII tokens; strip whitespace/control characters before putting one in a header.
        val groqKey = GroqTranscription.sanitizeApiKey(groqKeyProvider())
        if (groqKey.isEmpty()) {
            throw IOException("Groq API key is required for Whisper Large v3. Please set it in Settings.")
        }

        // Keep the previous direct upload for small clips. For high-bitrate/large videos, remux
        // only the audio track so the video frames do not count against Groq's 25 MB request limit.
        val extractedAudioFile = if (videoFile.length() > MAX_GROQ_AUDIO_FILE_BYTES) {
            audioTrackExtractor(videoFile)
        } else {
            null
        }
        val uploadFile = extractedAudioFile ?: videoFile
        try {
            if (uploadFile.length() > MAX_GROQ_AUDIO_FILE_BYTES) {
                val megabytes = uploadFile.length() / (1024.0 * 1024.0)
                val description = if (extractedAudioFile != null) "the extracted audio" else "the video"
                throw IOException(
                    "Groq Whisper accepts files up to 25 MB; $description is %.1f MB. "
                        .format(Locale.US, megabytes) +
                        "Choose Gemini for videos up to 2 GB or use a shorter clip."
                )
            }

            val uploadMediaType = if (extractedAudioFile != null) "audio/mp4" else "application/octet-stream"
            val requestBody = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    uploadFile.name,
                    uploadFile.asRequestBody(uploadMediaType.toMediaType())
                )
                .addFormDataPart("model", GroqModels.resolve(groqModelProvider()))
                .addFormDataPart("response_format", GroqModels.RESPONSE_FORMAT)
                .addFormDataPart("timestamp_granularities[]", GroqModels.TIMESTAMP_GRANULARITY)
                .addFormDataPart("temperature", GroqModels.TEMPERATURE)
                .build()

            val request = Request.Builder()
                .url(GroqModels.TRANSCRIPTION_URL)
                .header("Authorization", "Bearer $groqKey")
                .post(requestBody)
                .build()

            return client.newCall(request).execute().use { response ->
                val responseBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException(
                        "Groq Whisper error ${response.code}: " +
                            (GroqTranscription.errorMessage(responseBody) ?: responseBody)
                    )
                }
                GroqTranscription.parseSegments(responseBody)
            }
        } finally {
            extractedAudioFile?.delete()
        }
    }

    private fun Double.asDurationString(): String =
        String.format(Locale.US, "%.3fs", max(0.0, this))

    private data class UploadedGeminiFile(
        val name: String,
        val uri: String,
        val state: String
    )

    private data class TranscriptionMediaSource(
        val file: File,
        val mimeType: String,
        val temporaryFile: File? = null
    )

    companion object {
        /** Gemini Files API allows an individual media file up to 2 GB. */
        const val MAX_GEMINI_FILE_SIZE_BYTES: Long = 2L * 1024L * 1024L * 1024L

        /** Stay safely under the 20 MB request limit after base64 expansion and JSON overhead. */
        const val MAX_INLINE_MEDIA_BYTES: Long = 14L * 1024L * 1024L

        // Leave room below Groq's 25 MB request cap for multipart headers and form fields.
        private const val MAX_GROQ_AUDIO_FILE_BYTES = 24_000_000L
        private const val FILE_PROCESSING_TIMEOUT_MS = 15 * 60 * 1000L
        private const val FILE_PROCESSING_POLL_INTERVAL_MS = 2_000L
    }
}

/** Media duration from the file's metadata, or 0 when the platform cannot read it. */
private fun readMediaDurationSeconds(file: File): Double = try {
    val retriever = android.media.MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        val raw = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
        (raw?.toDoubleOrNull() ?: 0.0) / 1000.0
    } finally {
        retriever.release()
    }
} catch (_: Throwable) {
    0.0
}
