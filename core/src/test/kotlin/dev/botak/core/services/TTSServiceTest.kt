package dev.botak.core.services

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for [TTSService], [GoogleTtsBackend] helpers, and shared audio decoding.
 */
class TTSServiceTest {
    private fun voice(
        name: String,
        codes: List<String>,
    ): Voice = Voice(name, codes)

    private fun wavBytes(pcmData: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        output.write("RIFF".toByteArray(Charsets.US_ASCII))
        output.writeIntLE(36 + pcmData.size)
        output.write("WAVE".toByteArray(Charsets.US_ASCII))
        output.write("fmt ".toByteArray(Charsets.US_ASCII))
        output.writeIntLE(16)
        output.writeShortLE(1)
        output.writeShortLE(1)
        output.writeIntLE(24_000)
        output.writeIntLE(24_000 * 2)
        output.writeShortLE(2)
        output.writeShortLE(16)
        output.write("data".toByteArray(Charsets.US_ASCII))
        output.writeIntLE(pcmData.size)
        output.write(pcmData)
        return output.toByteArray()
    }

    private fun ByteArrayOutputStream.writeIntLE(value: Int) {
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
    }

    private fun ByteArrayOutputStream.writeShortLE(value: Int) {
        write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array())
    }

    @Test
    fun `decodeLinear16AudioContent strips WAV header and returns only PCM payload`() {
        val pcmData = byteArrayOf(0x34, 0x12, 0x78, 0x56, 0x00, 0x00)
        val wavData = wavBytes(pcmData)

        val decoded = decodeLinear16AudioContent(wavData)

        assertEquals(pcmData.toList(), decoded.toList())
    }

    @Test
    fun `validatePitch accepts boundary and valid in-range values`() {
        TTSService.validatePitch(-20.0)
        TTSService.validatePitch(20.0)
        TTSService.validatePitch(0.0)
        TTSService.validatePitch(10.5)
        TTSService.validatePitch(-10.5)
    }

    @Test
    fun `validatePitch rejects out-of-range and non-finite values`() {
        listOf(-20.1, 20.1, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { value ->
            val ex =
                kotlin.test.assertFailsWith<IllegalArgumentException> {
                    TTSService.validatePitch(value)
                }
            assertTrue(
                ex.message?.contains("Pitch must be between") == true,
                "Expected pitch error for $value, got: ${ex.message}",
            )
        }
    }

    @Test
    fun `validateSpeed accepts boundary and valid in-range values`() {
        TTSService.validateSpeed(0.25)
        TTSService.validateSpeed(4.0)
        TTSService.validateSpeed(1.0)
        TTSService.validateSpeed(2.0)
    }

    @Test
    fun `validateSpeed rejects out-of-range and non-finite values`() {
        listOf(0.24, 4.1, 0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { value ->
            val ex =
                kotlin.test.assertFailsWith<IllegalArgumentException> {
                    TTSService.validateSpeed(value)
                }
            assertTrue(
                ex.message?.contains("Speed must be between") == true,
                "Expected speed error for $value, got: ${ex.message}",
            )
        }
    }

    @Test
    fun `buildAudioConfig sets LINEAR16 encoding, pitch, rate and sample rate`() {
        val config = GoogleTtsBackend.buildAudioConfig(speed = 1.5, pitch = -3.0, sampleRateHertz = 24000)

        assertEquals(AudioConfig.LINEAR16, config.audioEncoding)
        assertEquals(-3.0, config.pitch)
        assertEquals(1.5, config.speakingRate)
        assertEquals(24000, config.sampleRateHertz)
    }

    @Test
    fun `buildAudioConfig honors a custom sample rate of 48000`() {
        val config = GoogleTtsBackend.buildAudioConfig(speed = 2.0, pitch = 5.0, sampleRateHertz = 48000)

        assertEquals(AudioConfig.LINEAR16, config.audioEncoding)
        assertEquals(5.0, config.pitch)
        assertEquals(2.0, config.speakingRate)
        assertEquals(48000, config.sampleRateHertz)
    }

    @Test
    fun `filterVoicesByLanguage returns only voices supporting the given code`() {
        val usOnly = voice("us-only", listOf("en-US"))
        val gbOnly = voice("gb-only", listOf("en-GB"))
        val both = voice("both", listOf("en-US", "en-GB"))
        val voices = listOf(usOnly, gbOnly, both)

        assertEquals(listOf(usOnly, both), TTSService.filterVoicesByLanguage(voices, "en-US"))
        assertEquals(listOf(gbOnly, both), TTSService.filterVoicesByLanguage(voices, "en-GB"))
    }

    @Test
    fun `filterVoicesByLanguage returns empty when no voice matches`() {
        val voices = listOf(voice("a", listOf("en-US")), voice("b", listOf("en-GB")))
        assertTrue(TTSService.filterVoicesByLanguage(voices, "id-ID").isEmpty())
    }

    @Test
    fun `distinctLanguageCodes returns each code once regardless of order`() {
        val voices =
            listOf(
                voice("a", listOf("en-US", "en-GB")),
                voice("b", listOf("en-US")),
                voice("c", listOf("id-ID")),
            )

        val codes = TTSService.distinctLanguageCodes(voices)

        assertEquals(3, codes.size)
        assertTrue(codes.toSet() == setOf("en-US", "en-GB", "id-ID"))
    }

    @Test
    fun `distinctLanguageCodes returns empty for an empty voice list`() {
        assertTrue(TTSService.distinctLanguageCodes(emptyList()).isEmpty())
    }

    @Test
    fun `findVoiceByName returns the matching voice`() {
        val a = voice("A", listOf("en-US"))
        val b = voice("B", listOf("en-US"))
        val c = voice("C", listOf("en-US"))

        assertEquals(b, TTSService.findVoiceByName(listOf(a, b, c), "B"))
    }

    @Test
    fun `findVoiceByName returns null when no voice matches`() {
        val voices = listOf(voice("A", listOf("en-US")), voice("B", listOf("en-US")))
        assertNull(TTSService.findVoiceByName(voices, "Z"))
    }

    @Test
    fun `resolveInitialVoice returns preferred when present and falls back otherwise`() {
        val voices =
            listOf(
                voice("id_ID-news_tts-medium", listOf("id-ID")),
                voice("en_US-lessac-medium", listOf("en-US")),
            )

        assertEquals(
            VoiceSelection("en-US", "en_US-lessac-medium"),
            TTSService.resolveInitialVoice(voices, VoiceSelection("en-US", "en_US-lessac-medium")),
        )
        assertEquals(
            VoiceSelection("id-ID", "id_ID-news_tts-medium"),
            TTSService.resolveInitialVoice(voices, VoiceSelection("id-ID", "id-ID-Chirp3-HD-Kore")),
        )
        assertNull(TTSService.resolveInitialVoice(emptyList(), VoiceSelection("id-ID", "missing")))
    }

    @Test
    fun `shouldRetryWithNeutralPitch returns true for the exact unsupported-pitch error`() {
        val e = TtsApiException(400, "INVALID_ARGUMENT", "This voice does not support pitch parameters at this time.")
        assertTrue(GoogleTtsBackend.shouldRetryWithNeutralPitch(e))
    }

    @Test
    fun `shouldRetryWithNeutralPitch returns false for INVALID_ARGUMENT with a different message`() {
        val e = TtsApiException(400, "INVALID_ARGUMENT", "Some other invalid argument error")
        assertTrue(!GoogleTtsBackend.shouldRetryWithNeutralPitch(e))
    }

    @Test
    fun `shouldRetryWithNeutralPitch returns false for a non-INVALID_ARGUMENT code`() {
        val e = TtsApiException(503, "UNAVAILABLE", "This voice does not support pitch parameters at this time.")
        assertTrue(!GoogleTtsBackend.shouldRetryWithNeutralPitch(e))
    }

    @Test
    fun `GoogleTtsBackend retries once with neutral pitch on unsupported-pitch error`() {
        val pcmData = byteArrayOf(0x34, 0x12, 0x78, 0x56)
        val wavData = wavBytes(pcmData)
        val client = mockk<GoogleTtsClient>()
        val configs = mutableListOf<AudioConfig>()
        val configSlot = slot<AudioConfig>()
        every {
            client.synthesize("hello", "id-ID", "id-ID-Chirp3-HD-Kore", capture(configSlot))
        } answers {
            configs.add(configSlot.captured)
            if (configs.size == 1) {
                throw TtsApiException(400, "INVALID_ARGUMENT", "This voice does not support pitch parameters at this time.")
            }
            wavData
        }

        val backend = GoogleTtsBackend(client)
        val audio = backend.synthesize(SynthesisRequest("hello", "id-ID", "id-ID-Chirp3-HD-Kore", 1.25, 4.0, 24000))

        assertEquals(24000, audio.sampleRateHz)
        assertEquals(pcmData.toList(), audio.pcmBytes.toList())
        assertEquals(listOf(4.0, 0.0), configs.map { it.pitch })
    }

    @Test
    fun `TTSService init does not write settings file when persisted selection is unchanged`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalVoices = ConfigService.userSettings.backendVoices.toMutableMap()
        val tempFile = kotlin.io.path.createTempFile("tts-service-nopersist", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        ConfigService.userSettings.backendVoices["PIPER"] = VoiceSelection("id-ID", "id_ID-news_tts-medium")
        try {
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER
                    override val supportsPitch: Boolean = false

                    override fun listVoices(): List<Voice> = listOf(voice("id_ID-news_tts-medium", listOf("id-ID")))

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)

            assertEquals("id_ID-news_tts-medium", service.voiceName)
            assertFalse(tempFile.exists())
        } finally {
            ConfigService.userSettings.backendVoices.clear()
            ConfigService.userSettings.backendVoices.putAll(originalVoices)
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `TTSService delegates synthesis and voice refresh to injected backend`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalVoices = ConfigService.userSettings.backendVoices.toMutableMap()
        val tempFile = kotlin.io.path.createTempFile("tts-service-test", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        ConfigService.userSettings.backendVoices.clear()
        try {
            var voices = listOf<Voice>()
            var lastRequest: SynthesisRequest? = null
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER
                    override val supportsPitch: Boolean = false

                    override fun listVoices(): List<Voice> = voices

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio {
                        lastRequest = request
                        return SynthesizedAudio(byteArrayOf(1, 2, 3, 4), 22050)
                    }
                }

            val service = TTSService(fakeBackend)
            assertEquals(TtsBackendId.PIPER, service.backendId)
            assertEquals(false, service.supportsPitch)
            assertEquals("", service.voiceName)

            voices = listOf(voice("id_ID-news_tts-medium", listOf("id-ID")))
            service.refreshVoices()
            assertEquals("id-ID", service.languageCode)
            assertEquals("id_ID-news_tts-medium", service.voiceName)

            val audio = service.synthesize("halo")
            assertEquals(22050, audio.sampleRateHz)
            assertEquals(listOf<Byte>(1, 2, 3, 4), audio.pcmBytes.toList())
            assertEquals("halo", lastRequest?.text)
            assertEquals("id_ID-news_tts-medium", lastRequest?.voiceName)
        } finally {
            ConfigService.userSettings.backendVoices.clear()
            ConfigService.userSettings.backendVoices.putAll(originalVoices)
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }
}
