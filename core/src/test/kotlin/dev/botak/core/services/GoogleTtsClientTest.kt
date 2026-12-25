package dev.botak.core.services

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Unit tests for [GoogleTtsClient], driven against OkHttp's [MockWebServer] so no request reaches
 * the real Google Cloud Text-to-Speech API.
 */
class GoogleTtsClientTest {
    private val mapper = ObjectMapper()

    /**
     * Boots a fresh [MockWebServer], runs [block] with a [GoogleTtsClient] pointed at it (using
     * [apiKey]), and always shuts the server down afterwards.
     */
    private fun withClient(
        apiKey: String = "test-key",
        block: (MockWebServer, GoogleTtsClient) -> Unit,
    ) {
        val server = MockWebServer()
        server.start()
        try {
            val client =
                GoogleTtsClient(
                    apiKeyProvider = { apiKey },
                    httpClient = OkHttpClient(),
                    baseUrl = server.url("/").toString().trimEnd('/'),
                )
            block(server, client)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `listVoices sends an API key header and parses names and language codes`() {
        withClient { server, client ->
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "voices": [
                        {"languageCodes": ["id-ID"], "name": "id-ID-Chirp3-HD-Kore", "ssmlGender": "FEMALE"},
                        {"languageCodes": ["en-US", "en-GB"], "name": "multi", "naturalSampleRateHertz": 24000}
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            val voices = client.listVoices()

            assertEquals(
                listOf(
                    Voice("id-ID-Chirp3-HD-Kore", listOf("id-ID")),
                    Voice("multi", listOf("en-US", "en-GB")),
                ),
                voices,
            )
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/v1/voices", recorded.path)
            assertEquals("test-key", recorded.getHeader(GoogleTtsClient.API_KEY_HEADER))
            assertNull(recorded.getHeader("Authorization"))
        }
    }

    @Test
    fun `listVoices returns empty when the response has no voices`() {
        withClient { server, client ->
            server.enqueue(MockResponse().setBody("{}"))

            assertEquals(emptyList(), client.listVoices())
        }
    }

    @Test
    fun `synthesize posts the request json and decodes the base64 audio content`() {
        withClient { server, client ->
            val audio = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x00, 0x7f, -0x80, -0x01)
            server.enqueue(
                MockResponse().setBody("""{"audioContent": "${Base64.getEncoder().encodeToString(audio)}"}"""),
            )

            val result =
                client.synthesize(
                    text = "halo \"dunia\" é",
                    languageCode = "id-ID",
                    voiceName = "id-ID-Chirp3-HD-Kore",
                    audioConfig = AudioConfig(pitch = -3.0, speakingRate = 1.5, sampleRateHertz = 24000),
                )

            assertEquals(audio.toList(), result.toList())

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/v1/text:synthesize", recorded.path)
            assertEquals("test-key", recorded.getHeader(GoogleTtsClient.API_KEY_HEADER))
            assertNull(recorded.getHeader("Authorization"))
            assertEquals("application/json; charset=utf-8", recorded.getHeader("Content-Type"))

            val body = mapper.readTree(recorded.body.readUtf8())
            assertEquals("halo \"dunia\" é", body.path("input").path("text").asText())
            assertEquals("id-ID", body.path("voice").path("languageCode").asText())
            assertEquals("id-ID-Chirp3-HD-Kore", body.path("voice").path("name").asText())
            assertEquals("LINEAR16", body.path("audioConfig").path("audioEncoding").asText())
            assertEquals(-3.0, body.path("audioConfig").path("pitch").asDouble())
            assertEquals(1.5, body.path("audioConfig").path("speakingRate").asDouble())
            assertEquals(24000, body.path("audioConfig").path("sampleRateHertz").asInt())
        }
    }

    @Test
    fun `synthesize omits pitch and speakingRate when null in audioConfig`() {
        withClient { server, client ->
            val audio = byteArrayOf(0x01, 0x02)
            server.enqueue(
                MockResponse().setBody("""{"audioContent": "${Base64.getEncoder().encodeToString(audio)}"}"""),
            )

            client.synthesize(
                text = "hello",
                languageCode = "en-US",
                voiceName = "en-US-Journey-O",
                audioConfig = AudioConfig(pitch = null, speakingRate = null, sampleRateHertz = 24000),
            )

            val recorded = server.takeRequest()
            val audioConfigNode = mapper.readTree(recorded.body.readUtf8()).path("audioConfig")
            assertEquals("LINEAR16", audioConfigNode.path("audioEncoding").asText())
            assertEquals(24000, audioConfigNode.path("sampleRateHertz").asInt())
            assertEquals(false, audioConfigNode.has("pitch"))
            assertEquals(false, audioConfigNode.has("speakingRate"))
        }
    }

    @Test
    fun `synthesize surfaces the api error status and message`() {
        withClient { server, client ->
            server.enqueue(
                MockResponse().setResponseCode(400).setBody(
                    """
                    {
                      "error": {
                        "code": 400,
                        "message": "This voice does not support pitch parameters at this time.",
                        "status": "INVALID_ARGUMENT"
                      }
                    }
                    """.trimIndent(),
                ),
            )

            val ex =
                assertFailsWith<TtsApiException> {
                    client.synthesize("hi", "en-US", "voice", AudioConfig(1.0, 1.0, 24000))
                }

            assertEquals(400, ex.httpCode)
            assertEquals("INVALID_ARGUMENT", ex.status)
            assertEquals("This voice does not support pitch parameters at this time.", ex.message)
            assertEquals(true, GoogleTtsBackend.shouldRetryWithNeutralPitch(ex))
        }
    }

    @Test
    fun `a non-json error body falls back to a generic http message`() {
        withClient { server, client ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("<html>unavailable</html>"))

            val ex = assertFailsWith<TtsApiException> { client.listVoices() }

            assertEquals(503, ex.httpCode)
            assertNull(ex.status)
            assertEquals("Text-to-Speech API returned HTTP 503", ex.message)
        }
    }

    @Test
    fun `synthesize throws when the response has no audio content`() {
        withClient { server, client ->
            server.enqueue(MockResponse().setBody("{}"))

            val ex =
                assertFailsWith<TtsApiException> {
                    client.synthesize("hi", "en-US", "voice", AudioConfig(1.0, 1.0, 24000))
                }
            assertEquals("Synthesis response is missing audioContent", ex.message)
        }
    }

    @Test
    fun `requests fail fast without network call when api key is blank`() {
        withClient(apiKey = "   ") { server, client ->
            val voicesEx = assertFailsWith<TtsApiException> { client.listVoices() }
            assertEquals(GoogleTtsClient.MISSING_API_KEY_STATUS, voicesEx.status)
            assertEquals(0, voicesEx.httpCode)

            val synthEx =
                assertFailsWith<TtsApiException> {
                    client.synthesize("hi", "en-US", "voice", AudioConfig(1.0, 1.0, 24000))
                }
            assertEquals(GoogleTtsClient.MISSING_API_KEY_STATUS, synthEx.status)
            assertEquals(0, server.requestCount)
        }
    }
}
