package dev.botak.core.services

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Audio output settings sent with a Google Cloud synthesis request.
 *
 * @property pitch Pitch adjustment in semitones, in the range `-20.0..20.0`, or `null` to omit
 *   `pitch` from the JSON request.
 * @property speakingRate Speaking rate multiplier, in the range `0.25..4.0` (`1.0` is normal
 *   speed), or `null` to omit `speakingRate` from the JSON request.
 * @property sampleRateHertz Sample rate of the synthesized audio in hertz (e.g. `24000`).
 * @property audioEncoding The API audio encoding name. Always `"LINEAR16"`, which the API returns
 *   as a WAV stream.
 */
data class AudioConfig(
    val pitch: Double?,
    val speakingRate: Double?,
    val sampleRateHertz: Int,
    val audioEncoding: String = LINEAR16,
) {
    companion object {
        /** The API name of the 16-bit linear PCM encoding. */
        const val LINEAR16 = "LINEAR16"
    }
}

/**
 * Minimal client for the Google Cloud Text-to-Speech REST API (`v1`).
 *
 * Only the two calls the application needs are implemented: listing voices and synthesizing text.
 * Requests are plain JSON over HTTPS and authenticated with a user-supplied Google Cloud API key
 * via the `X-Goog-Api-Key` header, which keeps the application free of both the gRPC client stack
 * and a hosted token issuer.
 *
 * @param apiKeyProvider Supplies the Google Cloud API key; invoked once per request.
 * @param httpClient The OkHttp client to issue requests with.
 * @param baseUrl API base URL without a trailing slash; overridable so tests can target a mock server.
 */
internal class GoogleTtsClient(
    private val apiKeyProvider: () -> String,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    companion object {
        /** The production endpoint of the Google Cloud Text-to-Speech API. */
        const val DEFAULT_BASE_URL = "https://texttospeech.googleapis.com"

        /** HTTP header carrying the Google Cloud API key. */
        const val API_KEY_HEADER = "X-Goog-Api-Key"

        /** Error status reported when no API key has been configured locally. */
        const val MISSING_API_KEY_STATUS = "MISSING_API_KEY"

        private val MAPPER = ObjectMapper()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Builds the default HTTP client. The read timeout is raised above OkHttp's 10 second
         * default because synthesizing a long text can take longer than that to answer.
         */
        private fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
    }

    /**
     * Fetches every voice the API offers.
     *
     * @return the available [Voice]s; voices without a name are skipped.
     * @throws TtsApiException if the API key is blank or the API answers with a non-2xx response.
     * @throws java.io.IOException if the request fails at the network level.
     */
    fun listVoices(): List<Voice> {
        val request = withApiKey("$baseUrl/v1/voices").get().build()
        val root = execute(request)
        return root.path("voices").mapNotNull { node ->
            val name = node.path("name").takeIf { it.isTextual }?.asText() ?: return@mapNotNull null
            Voice(
                name = name,
                languageCodes = node.path("languageCodes").map { it.asText() },
            )
        }
    }

    /**
     * Synthesizes [text] with the given voice and audio settings.
     *
     * @param text The plain text to speak.
     * @param languageCode BCP-47 language code of the voice.
     * @param voiceName Name of the voice to speak with.
     * @param audioConfig Audio output settings.
     * @return the decoded `audioContent` of the response. For `LINEAR16` this is a WAV stream.
     * @throws TtsApiException if the API key is blank, the API answers with a non-2xx response, or
     *   the response omits audio content.
     * @throws java.io.IOException if the request fails at the network level.
     */
    fun synthesize(
        text: String,
        languageCode: String,
        voiceName: String,
        audioConfig: AudioConfig,
    ): ByteArray {
        val body = MAPPER.createObjectNode()
        body.putObject("input").put("text", text)
        body
            .putObject("voice")
            .put("languageCode", languageCode)
            .put("name", voiceName)
        val configNode =
            body
                .putObject("audioConfig")
                .put("audioEncoding", audioConfig.audioEncoding)
                .put("sampleRateHertz", audioConfig.sampleRateHertz)
        audioConfig.pitch?.let { configNode.put("pitch", it) }
        audioConfig.speakingRate?.let { configNode.put("speakingRate", it) }

        val request =
            withApiKey("$baseUrl/v1/text:synthesize")
                .post(MAPPER.writeValueAsString(body).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        val audioContent =
            execute(request).path("audioContent").takeIf { it.isTextual }?.asText()
                ?: throw TtsApiException(200, null, "Synthesis response is missing audioContent")
        return Base64.getDecoder().decode(audioContent)
    }

    /**
     * Starts a request to [url] carrying the API key from [apiKeyProvider].
     *
     * @throws TtsApiException if the configured API key is blank.
     */
    private fun withApiKey(url: String): Request.Builder {
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            throw TtsApiException(
                httpCode = 0,
                status = MISSING_API_KEY_STATUS,
                message = "Google Cloud API key is not set. Open Settings to add one.",
            )
        }
        return Request
            .Builder()
            .url(url)
            .header(API_KEY_HEADER, apiKey)
    }

    /**
     * Executes [request] and parses the JSON response body.
     *
     * @return the root node of the response JSON.
     * @throws TtsApiException if the response is not 2xx.
     */
    private fun execute(request: Request): JsonNode =
        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw toApiException(response, body)
            }
            MAPPER.readTree(body)
        }

    /**
     * Converts a failed [response] into a [TtsApiException], reading the status name and message
     * from the standard Google API error body (`{"error": {"status": ..., "message": ...}}`) when
     * [body] contains one.
     */
    private fun toApiException(
        response: Response,
        body: String,
    ): TtsApiException {
        val error =
            try {
                MAPPER.readTree(body).path("error")
            } catch (e: Exception) {
                MAPPER.missingNode()
            }
        return TtsApiException(
            httpCode = response.code,
            status = error.path("status").takeIf { it.isTextual }?.asText(),
            message =
                error.path("message").takeIf { it.isTextual }?.asText()
                    ?: "Text-to-Speech API returned HTTP ${response.code}",
        )
    }
}
