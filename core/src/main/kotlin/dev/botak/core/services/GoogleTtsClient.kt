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
 * A voice offered by the Google Cloud Text-to-Speech API.
 *
 * @property name The voice name used to select it for synthesis (e.g. `"id-ID-Chirp3-HD-Kore"`).
 * @property languageCodes The BCP-47 language codes the voice supports (e.g. `["id-ID"]`).
 */
data class Voice(
    val name: String,
    val languageCodes: List<String>,
)

/**
 * Audio output settings sent with a synthesis request.
 *
 * @property pitch Pitch adjustment in semitones, in the range `-20.0..20.0`.
 * @property speakingRate Speaking rate multiplier, in the range `0.25..4.0` (`1.0` is normal speed).
 * @property sampleRateHertz Sample rate of the synthesized audio in hertz (e.g. `24000`).
 * @property audioEncoding The API audio encoding name. Always `"LINEAR16"`, which the API returns
 *   as a WAV stream.
 */
data class AudioConfig(
    val pitch: Double,
    val speakingRate: Double,
    val sampleRateHertz: Int,
    val audioEncoding: String = LINEAR16,
) {
    companion object {
        /** The API name of the 16-bit linear PCM encoding. */
        const val LINEAR16 = "LINEAR16"
    }
}

/**
 * Raised when the Google Cloud Text-to-Speech API returns a non-2xx response or a malformed 2xx
 * response (such as a synthesis response without `audioContent`).
 *
 * @property httpCode The HTTP status code of the response (e.g. `400`, or `200` when the body was
 *   missing required fields).
 * @property status The canonical Google API status name from the error body (e.g.
 *   `"INVALID_ARGUMENT"`), or `null` when the body carried none.
 * @param message The error message from the error body, or a generic `HTTP <code>` description
 *   when the body carried none.
 */
class TtsApiException(
    val httpCode: Int,
    val status: String?,
    message: String,
) : RuntimeException(message)

/**
 * Minimal client for the Google Cloud Text-to-Speech REST API (`v1`).
 *
 * Only the two calls the application needs are implemented: listing voices and synthesizing text.
 * Requests are plain JSON over HTTPS and authenticated with an OAuth bearer token, which keeps the
 * application free of the much larger gRPC client stack.
 *
 * @param accessTokenProvider Supplies a currently valid OAuth access token; invoked once per request.
 * @param httpClient The OkHttp client to issue requests with.
 * @param baseUrl API base URL without a trailing slash; overridable so tests can target a mock server.
 */
internal class GoogleTtsClient(
    private val accessTokenProvider: () -> String,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    companion object {
        /** The production endpoint of the Google Cloud Text-to-Speech API. */
        const val DEFAULT_BASE_URL = "https://texttospeech.googleapis.com"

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
     * @throws TtsApiException if the API answers with a non-2xx response.
     * @throws java.io.IOException if the request fails at the network level.
     */
    fun listVoices(): List<Voice> {
        val request = authorized("$baseUrl/v1/voices").get().build()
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
     * @throws TtsApiException if the API answers with a non-2xx response or without audio content.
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
        body
            .putObject("audioConfig")
            .put("audioEncoding", audioConfig.audioEncoding)
            .put("pitch", audioConfig.pitch)
            .put("speakingRate", audioConfig.speakingRate)
            .put("sampleRateHertz", audioConfig.sampleRateHertz)

        val request =
            authorized("$baseUrl/v1/text:synthesize")
                .post(MAPPER.writeValueAsString(body).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        val audioContent =
            execute(request).path("audioContent").takeIf { it.isTextual }?.asText()
                ?: throw TtsApiException(200, null, "Synthesis response is missing audioContent")
        return Base64.getDecoder().decode(audioContent)
    }

    /** Starts a request to [url] carrying the bearer token from [accessTokenProvider]. */
    private fun authorized(url: String): Request.Builder =
        Request
            .Builder()
            .url(url)
            .header("Authorization", "Bearer ${accessTokenProvider()}")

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
