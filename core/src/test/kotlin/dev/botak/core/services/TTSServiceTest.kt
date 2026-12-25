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
    fun `buildAudioConfig allows null pitch and speakingRate`() {
        val config = GoogleTtsBackend.buildAudioConfig(speed = null, pitch = null, sampleRateHertz = 24000)

        assertEquals(AudioConfig.LINEAR16, config.audioEncoding)
        assertNull(config.pitch)
        assertNull(config.speakingRate)
        assertEquals(24000, config.sampleRateHertz)
    }

    @Test
    fun `capabilitiesForVoice classifies voice families accurately`() {
        assertEquals(
            VoiceCapabilities(supportsSpeed = true, supportsPitch = false),
            GoogleTtsBackend.capabilitiesForVoice("id-ID-Chirp3-HD-Kore"),
        )
        assertEquals(
            VoiceCapabilities(supportsSpeed = false, supportsPitch = false),
            GoogleTtsBackend.capabilitiesForVoice("en-US-Chirp-HD-D"),
        )
        assertEquals(
            VoiceCapabilities(supportsSpeed = false, supportsPitch = false),
            GoogleTtsBackend.capabilitiesForVoice("en-US-Journey-O"),
        )
        listOf(
            "en-US-Wavenet-D",
            "en-US-Neural2-A",
            "en-US-Standard-A",
            "en-US-Studio-O",
            "",
            "en-US-MyJourney-A",
        ).forEach { voiceName ->
            assertEquals(
                VoiceCapabilities(supportsSpeed = true, supportsPitch = true),
                GoogleTtsBackend.capabilitiesForVoice(voiceName),
                "Expected full capabilities for '$voiceName'",
            )
        }
    }

    @Test
    fun `PiperTtsBackend reports speed supported and pitch unsupported`() {
        assertEquals(
            VoiceCapabilities(supportsSpeed = true, supportsPitch = false),
            PiperTtsBackend().voiceCapabilities("any"),
        )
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
    fun `GoogleTtsBackend omits pitch for Chirp3-HD without retrying`() {
        val pcmData = byteArrayOf(0x34, 0x12, 0x78, 0x56)
        val wavData = wavBytes(pcmData)
        val client = mockk<GoogleTtsClient>()
        val configs = mutableListOf<AudioConfig>()
        val configSlot = slot<AudioConfig>()
        every {
            client.synthesize("hello", "id-ID", "id-ID-Chirp3-HD-Kore", capture(configSlot))
        } answers {
            configs.add(configSlot.captured)
            wavData
        }

        val backend = GoogleTtsBackend(client)
        val audio = backend.synthesize(SynthesisRequest("hello", "id-ID", "id-ID-Chirp3-HD-Kore", 1.25, 4.0, 24000))

        assertEquals(24000, audio.sampleRateHz)
        assertEquals(pcmData.toList(), audio.pcmBytes.toList())
        assertEquals(1, configs.size)
        assertEquals(1.25, configs[0].speakingRate)
        assertNull(configs[0].pitch)
    }

    @Test
    fun `GoogleTtsBackend omits both pitch and speakingRate for Chirp-HD and Journey`() {
        val wavData = wavBytes(byteArrayOf(0x01, 0x02))
        listOf("en-US-Chirp-HD-D", "en-US-Journey-O").forEach { voiceName ->
            val client = mockk<GoogleTtsClient>()
            val configs = mutableListOf<AudioConfig>()
            val configSlot = slot<AudioConfig>()
            every {
                client.synthesize("hello", "en-US", voiceName, capture(configSlot))
            } answers {
                configs.add(configSlot.captured)
                wavData
            }

            val backend = GoogleTtsBackend(client)
            backend.synthesize(SynthesisRequest("hello", "en-US", voiceName, 1.5, -2.0, 24000))

            assertEquals(1, configs.size, "Expected single request for $voiceName")
            assertNull(configs[0].speakingRate, "Expected speakingRate omitted for $voiceName")
            assertNull(configs[0].pitch, "Expected pitch omitted for $voiceName")
        }
    }

    @Test
    fun `GoogleTtsBackend sends both pitch and speakingRate for WaveNet`() {
        val wavData = wavBytes(byteArrayOf(0x01, 0x02))
        val client = mockk<GoogleTtsClient>()
        val configs = mutableListOf<AudioConfig>()
        val configSlot = slot<AudioConfig>()
        every {
            client.synthesize("hello", "en-US", "en-US-Wavenet-D", capture(configSlot))
        } answers {
            configs.add(configSlot.captured)
            wavData
        }

        val backend = GoogleTtsBackend(client)
        backend.synthesize(SynthesisRequest("hello", "en-US", "en-US-Wavenet-D", 1.25, 3.0, 24000))

        assertEquals(1, configs.size)
        assertEquals(1.25, configs[0].speakingRate)
        assertEquals(3.0, configs[0].pitch)
    }

    @Test
    fun `GoogleTtsBackend retries once with omitted pitch for unknown voice rejecting pitch`() {
        val pcmData = byteArrayOf(0x34, 0x12, 0x78, 0x56)
        val wavData = wavBytes(pcmData)
        val client = mockk<GoogleTtsClient>()
        val configs = mutableListOf<AudioConfig>()
        val configSlot = slot<AudioConfig>()
        every {
            client.synthesize("hello", "en-US", "en-US-FutureVoice-X", capture(configSlot))
        } answers {
            configs.add(configSlot.captured)
            if (configs.size == 1) {
                throw TtsApiException(400, "INVALID_ARGUMENT", "This voice does not support pitch parameters at this time.")
            }
            wavData
        }

        val backend = GoogleTtsBackend(client)
        val audio = backend.synthesize(SynthesisRequest("hello", "en-US", "en-US-FutureVoice-X", 1.25, 4.0, 24000))

        assertEquals(24000, audio.sampleRateHz)
        assertEquals(pcmData.toList(), audio.pcmBytes.toList())
        assertEquals(listOf(4.0, null), configs.map { it.pitch })
        assertEquals(listOf(1.25, 1.25), configs.map { it.speakingRate })
    }

    @Test
    fun `TTSService init does not write settings file when persisted selection is unchanged`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles = ConfigService.userSettings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-nopersist", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val piperProfile =
            ConfigService.Profile(
                id = "piper-nopersist",
                name = "Piper",
                backend = TtsBackendId.PIPER,
                languageCode = "id-ID",
                voiceName = "id_ID-news_tts-medium",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("id-ID", "id_ID-news_tts-medium")),
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.add(piperProfile)
            settings.activeProfileId = piperProfile.id
        }
        try {
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> = listOf(voice("id_ID-news_tts-medium", listOf("id-ID")))

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)

            assertEquals("id_ID-news_tts-medium", service.voiceName)
            assertFalse(tempFile.exists())
        } finally {
            ConfigService.userSettings.profiles.clear()
            ConfigService.userSettings.profiles.addAll(originalProfiles)
            ConfigService.userSettings.activeProfileId = originalActiveId
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `TTSService delegates synthesis and voice refresh to injected backend`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles = ConfigService.userSettings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-test", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val piperProfile =
            ConfigService.Profile(
                id = "piper-p",
                name = "Piper",
                backend = TtsBackendId.PIPER,
                languageCode = "",
                voiceName = "",
            )
        ConfigService.userSettings.profiles.clear()
        ConfigService.userSettings.profiles.add(piperProfile)
        ConfigService.userSettings.activeProfileId = piperProfile.id
        try {
            var voices = listOf<Voice>()
            var lastRequest: SynthesisRequest? = null
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> = voices

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio {
                        lastRequest = request
                        return SynthesizedAudio(byteArrayOf(1, 2, 3, 4), 22050)
                    }
                }

            val service = TTSService(fakeBackend)
            assertEquals(TtsBackendId.PIPER, service.backendId)
            assertEquals(VoiceCapabilities(supportsSpeed = true, supportsPitch = false), service.voiceCapabilities())
            assertEquals("", service.voiceName)

            voices = listOf(voice("id_ID-news_tts-medium", listOf("id-ID")))
            service.refreshVoices()
            assertEquals("id-ID", service.languageCode)
            assertEquals("id_ID-news_tts-medium", service.voiceName)
            assertEquals("id-ID", piperProfile.languageCode)
            assertEquals("id_ID-news_tts-medium", piperProfile.voiceName)

            val audio = service.synthesize("halo")
            assertEquals(22050, audio.sampleRateHz)
            assertEquals(listOf<Byte>(1, 2, 3, 4), audio.pcmBytes.toList())
            assertEquals("halo", lastRequest?.text)
            assertEquals("id_ID-news_tts-medium", lastRequest?.voiceName)
        } finally {
            ConfigService.userSettings.profiles.clear()
            ConfigService.userSettings.profiles.addAll(originalProfiles)
            ConfigService.userSettings.activeProfileId = originalActiveId
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `TTSService edits only active profile and syncFromActiveProfile reuses cached voices`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles = ConfigService.userSettings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-profiles", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profileA =
            ConfigService.Profile(
                id = "a",
                name = "A",
                backend = TtsBackendId.GOOGLE,
                languageCode = "id-ID",
                voiceName = "id-ID-Wavenet-D",
                pitch = 10.0,
                speed = 1.0,
                volume = 1.5f,
                backendVoices = mutableMapOf("GOOGLE" to VoiceSelection("id-ID", "id-ID-Wavenet-D")),
            )
        val profileB =
            ConfigService.Profile(
                id = "b",
                name = "B",
                backend = TtsBackendId.GOOGLE,
                languageCode = "en-US",
                voiceName = "en-US-Wavenet-D",
                pitch = -3.0,
                speed = 1.25,
                volume = 0.8f,
                backendVoices = mutableMapOf("GOOGLE" to VoiceSelection("en-US", "en-US-Wavenet-D")),
            )
        ConfigService.userSettings.profiles.clear()
        ConfigService.userSettings.profiles.addAll(listOf(profileA, profileB))
        ConfigService.userSettings.activeProfileId = profileA.id
        try {
            var listVoicesCalls = 0
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.GOOGLE

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = true)

                    override fun listVoices(): List<Voice> {
                        listVoicesCalls++
                        return listOf(
                            voice("id-ID-Wavenet-D", listOf("id-ID")),
                            voice("en-US-Wavenet-D", listOf("en-US")),
                        )
                    }

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 24000)
                }

            val service = TTSService(fakeBackend)
            assertEquals(1, listVoicesCalls)
            assertEquals(10.0, service.pitch)
            assertEquals(1.0, service.speed)
            assertEquals("id-ID-Wavenet-D", service.voiceName)

            // Edit active profile A; profile B must stay untouched.
            service.pitch = 6.0
            service.speed = 0.9
            assertEquals(6.0, profileA.pitch)
            assertEquals(0.9, profileA.speed)
            assertEquals(-3.0, profileB.pitch)
            assertEquals(1.25, profileB.speed)

            // Switch to profile B and sync without writing unchanged values or refetching voices.
            tempFile.delete()
            ConfigService.userSettings.activeProfileId = profileB.id
            service.syncFromActiveProfile()

            assertEquals(1, listVoicesCalls)
            assertFalse(tempFile.exists(), "syncFromActiveProfile should not persist when selection is unchanged")
            assertEquals(-3.0, service.pitch)
            assertEquals(1.25, service.speed)
            assertEquals("en-US", service.languageCode)
            assertEquals("en-US-Wavenet-D", service.voiceName)
            assertEquals(6.0, profileA.pitch)
            assertEquals(0.9, profileA.speed)
        } finally {
            ConfigService.userSettings.profiles.clear()
            ConfigService.userSettings.profiles.addAll(originalProfiles)
            ConfigService.userSettings.activeProfileId = originalActiveId
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `TTSService refreshVoices persists fallback to the captured profile after concurrent switch`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles = ConfigService.userSettings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-race", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profileA =
            ConfigService.Profile(
                id = "a",
                name = "A",
                backend = TtsBackendId.PIPER,
                languageCode = "id-ID",
                voiceName = "id_ID-old",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("id-ID", "id_ID-old")),
            )
        val profileB =
            ConfigService.Profile(
                id = "b",
                name = "B",
                backend = TtsBackendId.PIPER,
                languageCode = "en-US",
                voiceName = "en_US-keep",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("en-US", "en_US-keep")),
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.addAll(listOf(profileA, profileB))
            settings.activeProfileId = profileA.id
        }
        try {
            var switchOnList = false
            var availableVoices = listOf(voice("id_ID-old", listOf("id-ID")))
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> {
                        if (switchOnList) {
                            // Simulate user switching to profile B mid-refresh.
                            ConfigService.withSettingsLock { it.activeProfileId = profileB.id }
                        }
                        return availableVoices
                    }

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)
            assertEquals("id_ID-old", service.voiceName)

            availableVoices = listOf(voice("id_ID-fallback", listOf("id-ID")), voice("en_US-keep", listOf("en-US")))
            switchOnList = true
            service.refreshVoices()

            // Fallback from profile A must persist to A, never overwrite profile B.
            assertEquals("id_ID-fallback", profileA.voiceName)
            assertEquals(VoiceSelection("id-ID", "id_ID-fallback"), profileA.backendVoices["PIPER"])
            assertEquals("en_US-keep", profileB.voiceName)
            assertEquals(VoiceSelection("en-US", "en_US-keep"), profileB.backendVoices["PIPER"])
        } finally {
            ConfigService.withSettingsLock { settings ->
                settings.profiles.clear()
                settings.profiles.addAll(originalProfiles)
                settings.activeProfileId = originalActiveId
            }
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `selectVoice skips update when expectedProfileId is no longer active`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles =
            ConfigService.withSettingsLock { settings ->
                settings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
            }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-expected", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profileA =
            ConfigService.Profile(
                id = "a",
                name = "A",
                backend = TtsBackendId.PIPER,
                languageCode = "id-ID",
                voiceName = "id_ID-old",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("id-ID", "id_ID-old")),
            )
        val profileB =
            ConfigService.Profile(
                id = "b",
                name = "B",
                backend = TtsBackendId.PIPER,
                languageCode = "en-US",
                voiceName = "en_US-keep",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("en-US", "en_US-keep")),
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.addAll(listOf(profileA, profileB))
            settings.activeProfileId = profileA.id
        }
        try {
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> =
                        listOf(
                            voice("id_ID-old", listOf("id-ID")),
                            voice("id_ID-downloaded", listOf("id-ID")),
                            voice("en_US-keep", listOf("en-US")),
                        )

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)
            // Simulate user switching to profile B before post-download selectVoice runs.
            ConfigService.withSettingsLock { it.activeProfileId = profileB.id }

            service.selectVoice("id-ID", "id_ID-downloaded", expectedProfileId = profileA.id)

            assertEquals("id_ID-old", profileA.voiceName)
            assertEquals("en_US-keep", profileB.voiceName)
            assertEquals(VoiceSelection("en-US", "en_US-keep"), profileB.backendVoices["PIPER"])
            assertFalse(tempFile.exists())
        } finally {
            ConfigService.withSettingsLock { settings ->
                settings.profiles.clear()
                settings.profiles.addAll(originalProfiles)
                settings.activeProfileId = originalActiveId
            }
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `refreshVoices refreshes cache without persisting when expectedProfileId is no longer active`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles =
            ConfigService.withSettingsLock { settings ->
                settings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
            }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-refresh-guard", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profileA =
            ConfigService.Profile(
                id = "a",
                name = "A",
                backend = TtsBackendId.PIPER,
                languageCode = "id-ID",
                voiceName = "id_ID-a",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("id-ID", "id_ID-a")),
            )
        val profileB =
            ConfigService.Profile(
                id = "b",
                name = "B",
                backend = TtsBackendId.PIPER,
                languageCode = "en-US",
                voiceName = "en_US-b",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("en-US", "en_US-b")),
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.addAll(listOf(profileA, profileB))
            settings.activeProfileId = profileA.id
        }
        try {
            var voices = listOf(voice("id_ID-a", listOf("id-ID")), voice("en_US-b", listOf("en-US")))
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> = voices

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)
            assertEquals("id_ID-a", service.voiceName)

            // Switch to profile B before the I/O refresh starts, and add a new downloaded voice.
            ConfigService.withSettingsLock { it.activeProfileId = profileB.id }
            voices = voices + voice("id_ID-downloaded", listOf("id-ID"))

            service.refreshVoices(expectedProfileId = profileA.id)

            // Cache includes the new model, while neither profile B nor profile A is overwritten.
            assertTrue(service.fetchListVoiceNames("id-ID").contains("id_ID-downloaded"))
            assertEquals("id_ID-a", profileA.voiceName)
            assertEquals("en_US-b", profileB.voiceName)
            assertEquals(VoiceSelection("en-US", "en_US-b"), profileB.backendVoices["PIPER"])
            assertFalse(tempFile.exists())
        } finally {
            ConfigService.withSettingsLock { settings ->
                settings.profiles.clear()
                settings.profiles.addAll(originalProfiles)
                settings.activeProfileId = originalActiveId
            }
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `refreshVoices with reconcileActiveIfMissing reconciles newly active profile when its voice was deleted`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles =
            ConfigService.withSettingsLock { settings ->
                settings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
            }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-delete-missing", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profileA =
            ConfigService.Profile(
                id = "a",
                name = "A",
                backend = TtsBackendId.PIPER,
                languageCode = "id-ID",
                voiceName = "id_ID-a",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("id-ID", "id_ID-a")),
            )
        val profileB =
            ConfigService.Profile(
                id = "b",
                name = "B",
                backend = TtsBackendId.PIPER,
                languageCode = "en-US",
                voiceName = "en_US-deleted",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("en-US", "en_US-deleted")),
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.addAll(listOf(profileA, profileB))
            settings.activeProfileId = profileA.id
        }
        try {
            var voices =
                listOf(
                    voice("id_ID-a", listOf("id-ID")),
                    voice("en_US-deleted", listOf("en-US")),
                )
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> = voices

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)
            // Switch to profile B while deleting B's model from disk.
            ConfigService.withSettingsLock { it.activeProfileId = profileB.id }
            voices = listOf(voice("id_ID-a", listOf("id-ID")))

            service.refreshVoices(expectedProfileId = profileA.id, reconcileActiveIfMissing = true)

            assertEquals("id-ID", profileB.languageCode)
            assertEquals("id_ID-a", profileB.voiceName)
            assertEquals(VoiceSelection("id-ID", "id_ID-a"), profileB.backendVoices["PIPER"])
            assertEquals("id_ID-a", service.voiceName)
            assertTrue(tempFile.exists())
        } finally {
            ConfigService.withSettingsLock { settings ->
                settings.profiles.clear()
                settings.profiles.addAll(originalProfiles)
                settings.activeProfileId = originalActiveId
            }
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }

    @Test
    fun `refreshVoices with reconcileActiveIfMissing preserves newly active profile when unrelated model was deleted`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles =
            ConfigService.withSettingsLock { settings ->
                settings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
            }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("tts-service-delete-unrelated", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profileA =
            ConfigService.Profile(
                id = "a",
                name = "A",
                backend = TtsBackendId.PIPER,
                languageCode = "id-ID",
                voiceName = "id_ID-a",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("id-ID", "id_ID-a")),
            )
        val profileB =
            ConfigService.Profile(
                id = "b",
                name = "B",
                backend = TtsBackendId.PIPER,
                languageCode = "en-US",
                voiceName = "en_US-keep",
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("en-US", "en_US-keep")),
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.addAll(listOf(profileA, profileB))
            settings.activeProfileId = profileA.id
        }
        try {
            var voices =
                listOf(
                    voice("id_ID-a", listOf("id-ID")),
                    voice("en_US-keep", listOf("en-US")),
                )
            val fakeBackend =
                object : TtsBackend {
                    override val id: TtsBackendId = TtsBackendId.PIPER

                    override fun voiceCapabilities(voiceName: String): VoiceCapabilities =
                        VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

                    override fun listVoices(): List<Voice> = voices

                    override fun synthesize(request: SynthesisRequest): SynthesizedAudio = SynthesizedAudio(ByteArray(0), 22050)
                }

            val service = TTSService(fakeBackend)
            // Switch to profile B while deleting A's unrelated model.
            ConfigService.withSettingsLock { it.activeProfileId = profileB.id }
            voices = listOf(voice("en_US-keep", listOf("en-US")))

            service.refreshVoices(expectedProfileId = profileA.id, reconcileActiveIfMissing = true)

            assertEquals("id_ID-a", profileA.voiceName)
            assertEquals("en_US-keep", profileB.voiceName)
            assertEquals(VoiceSelection("en-US", "en_US-keep"), profileB.backendVoices["PIPER"])
            assertFalse(tempFile.exists())
        } finally {
            ConfigService.withSettingsLock { settings ->
                settings.profiles.clear()
                settings.profiles.addAll(originalProfiles)
                settings.activeProfileId = originalActiveId
            }
            ConfigService.settingsFile = originalSettingsFile
            tempFile.delete()
        }
    }
}
