package dev.botak.core.services

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Mixer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit tests for [AudioStreamService].
 *
 * Covers the volume-factor validation, the pure DSP logic in [AudioStreamService.applyGain],
 * the [AudioStreamService.createAudioFormat] factory, the settings persistence path via
 * [ConfigService], and the virtual-audio-not-found error path in
 * [AudioStreamService.streamToVirtualAudio].
 *
 * No real audio hardware or network is touched: [AudioSystem] statics are mocked where needed,
 * and [ConfigService] is mocked via `mockkObject` so no real `settings.json` file is written.
 */
class AudioStreamServiceTest {
    /** Service under test, created fresh for each test to isolate the [AudioStreamService.volumeFactor] state. */
    private val service = AudioStreamService()

    /**
     * Asserts no mocking leaks across tests: [ConfigService] may be mocked by individual tests
     * via `mockkObject`, so we unmock it here to keep the global state clean.
     */
    @AfterTest
    fun tearDown() {
        unmockkObject(ConfigService)
    }

    // ---------- volumeFactor validation ----------

    /** The lower bound `0.0` is accepted (inclusive). */
    @Test
    fun `volumeFactor accepts 0_0 lower bound inclusive`() {
        service.volumeFactor = 0.0f
        assertEquals(0.0f, service.volumeFactor)
    }

    /** The upper bound `2.0` is accepted (inclusive). */
    @Test
    fun `volumeFactor accepts 2_0 upper bound inclusive`() {
        service.volumeFactor = 2.0f
        assertEquals(2.0f, service.volumeFactor)
    }

    /** The neutral gain `1.0` is accepted. */
    @Test
    fun `volumeFactor accepts 1_0`() {
        service.volumeFactor = 1.0f
        assertEquals(1.0f, service.volumeFactor)
    }

    /** A value just below the lower bound (`-0.1`) is rejected with `IllegalArgumentException`. */
    @Test
    fun `volumeFactor rejects -0_1`() {
        assertFailsWith<IllegalArgumentException> {
            service.volumeFactor = -0.1f
        }
    }

    /** A value just above the upper bound (`2.1`) is rejected with `IllegalArgumentException`. */
    @Test
    fun `volumeFactor rejects 2_1`() {
        assertFailsWith<IllegalArgumentException> {
            service.volumeFactor = 2.1f
        }
    }

    /** `NaN` is rejected with `IllegalArgumentException` (NaN is not in the closed range). */
    @Test
    fun `volumeFactor rejects NaN`() {
        assertFailsWith<IllegalArgumentException> {
            service.volumeFactor = Float.NaN
        }
    }

    /** `PositiveInfinity` is rejected with `IllegalArgumentException`. */
    @Test
    fun `volumeFactor rejects PositiveInfinity`() {
        assertFailsWith<IllegalArgumentException> {
            service.volumeFactor = Float.POSITIVE_INFINITY
        }
    }

    // ---------- applyGain DSP ----------

    /**
     * Encodes a list of signed 16-bit samples into a little-endian [ByteArray], two bytes per
     * sample (low byte first, high byte second).
     *
     * @param samples The 16-bit PCM samples to encode.
     * @return the little-endian byte buffer containing the encoded samples.
     */
    private fun encodeSamples(samples: List<Short>): ByteArray {
        val buffer = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            val asInt = sample.toInt()
            buffer[index * 2] = (asInt and 0xFF).toByte()
            buffer[index * 2 + 1] = ((asInt shr 8) and 0xFF).toByte()
        }
        return buffer
    }

    /**
     * Decodes a little-endian [ByteArray] back into a list of signed 16-bit samples.
     *
     * @param buffer The PCM byte buffer; length is assumed even.
     * @return the decoded samples.
     */
    private fun decodeSamples(buffer: ByteArray): List<Short> {
        val samples = ArrayList<Short>(buffer.size / 2)
        var i = 0
        while (i < buffer.size - 1) {
            val low = buffer[i].toInt() and 0xFF
            val high = buffer[i + 1].toInt()
            samples.add(((high shl 8) or low).toShort())
            i += 2
        }
        return samples
    }

    /** A gain of `1.0` leaves every sample of a known buffer unchanged (identity). */
    @Test
    fun `applyGain with gain 1_0 is identity`() {
        val input = encodeSamples(listOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE, 12345))
        service.applyGain(input, 1.0f)
        assertEquals(listOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE, 12345), decodeSamples(input))
    }

    /** A gain of `0.0` zeroes every sample in the buffer. */
    @Test
    fun `applyGain with gain 0_0 zeroes every sample`() {
        val input = encodeSamples(listOf(1000, -1000, 12345, -12345))
        service.applyGain(input, 0.0f)
        assertEquals(listOf<Short>(0, 0, 0, 0), decodeSamples(input))
    }

    /** A gain of `2.0` doubles small samples (1000 -> 2000) with correct little-endian encoding. */
    @Test
    fun `applyGain with gain 2_0 doubles small samples`() {
        val input = encodeSamples(listOf(1000, -1000, 500))
        service.applyGain(input, 2.0f)
        assertEquals(listOf<Short>(2000, -2000, 1000), decodeSamples(input))
        // Explicitly verify the little-endian byte encoding of 2000 = 0x07D0 (low=0xD0, high=0x07),
        // which lives in the first sample at byte indices 0 (low) and 1 (high).
        assertEquals(0xD0.toByte(), input[0])
        assertEquals(0x07.toByte(), input[1])
    }

    /** A positive sample that overflows when scaled (30000 * 2 = 60000) clamps to [Short.MAX_VALUE]. */
    @Test
    fun `applyGain clamps positive overflow to Short MAX_VALUE`() {
        val input = encodeSamples(listOf(30000))
        service.applyGain(input, 2.0f)
        assertEquals(listOf(Short.MAX_VALUE), decodeSamples(input))
    }

    /** A negative sample that overflows when scaled (-30000 * 2 = -60000) clamps to [Short.MIN_VALUE]. */
    @Test
    fun `applyGain clamps negative overflow to Short MIN_VALUE`() {
        val input = encodeSamples(listOf(-30000))
        service.applyGain(input, 2.0f)
        assertEquals(listOf(Short.MIN_VALUE), decodeSamples(input))
    }

    /**
     * Little-endian decoding/encoding is correct: a buffer built from explicit (low, high) bytes
     * for a known sample value is decoded, scaled, and re-encoded to the expected bytes.
     */
    @Test
    fun `applyGain preserves little-endian encoding for a known sample`() {
        // Sample 0x0102 = 258: low=0x02, high=0x01. After gain 1.0 it must be unchanged.
        val input = byteArrayOf(0x02, 0x01)
        service.applyGain(input, 1.0f)
        assertEquals(0x02.toByte(), input[0])
        assertEquals(0x01.toByte(), input[1])
        assertEquals(listOf<Short>(258), decodeSamples(input))
    }

    /** On an odd-length buffer the final unpaired byte is left untouched. */
    @Test
    fun `applyGain on odd-length buffer leaves the final byte unchanged`() {
        // 2 bytes for the 1000 sample + 1 trailing odd byte = 3 bytes total (odd length).
        val input = encodeSamples(listOf(1000)) + byteArrayOf(0x77.toByte())
        service.applyGain(input, 2.0f)
        assertEquals(listOf<Short>(2000), decodeSamples(input))
        // The trailing odd byte is unpaired and must be untouched.
        assertEquals(0x77.toByte(), input[input.size - 1])
        assertEquals(3, input.size)
    }

    /** An empty buffer is a no-op: [AudioStreamService.applyGain] must not throw. */
    @Test
    fun `applyGain on empty buffer does not throw`() {
        val input = ByteArray(0)
        service.applyGain(input, 1.0f)
        assertEquals(0, input.size)
    }

    /** Negative samples keep their sign under a gain of `1.0`. */
    @Test
    fun `applyGain preserves negative sign with gain 1_0`() {
        val input = encodeSamples(listOf(-1, -32767, -100, -256))
        service.applyGain(input, 1.0f)
        assertEquals(listOf<Short>(-1, -32767, -100, -256), decodeSamples(input))
    }

    // ---------- createAudioFormat ----------

    /** The format built for 24 kHz mono matches every documented field of the service's PCM layout. */
    @Test
    fun `createAudioFormat produces correct 24kHz mono format`() {
        val format = service.createAudioFormat(24000f, 1)
        assertEquals(AudioFormat.Encoding.PCM_SIGNED, format.encoding)
        assertEquals(24000f, format.sampleRate)
        assertEquals(16, format.sampleSizeInBits)
        assertEquals(1, format.channels)
        assertEquals(2, format.frameSize)
        assertEquals(24000f, format.frameRate)
        assertFalse(format.isBigEndian)
    }

    /** The format built for 44.1 kHz stereo has the right rate, channels and doubled frame size. */
    @Test
    fun `createAudioFormat produces correct 44_1kHz stereo format`() {
        val format = service.createAudioFormat(44100f, 2)
        assertEquals(AudioFormat.Encoding.PCM_SIGNED, format.encoding)
        assertEquals(44100f, format.sampleRate)
        assertEquals(16, format.sampleSizeInBits)
        assertEquals(2, format.channels)
        assertEquals(4, format.frameSize)
        assertEquals(44100f, format.frameRate)
        assertFalse(format.isBigEndian)
    }

    /** `frameSize == channels * 2` and `frameRate == sampleRate` hold for an arbitrary channel count. */
    @Test
    fun `createAudioFormat frameSize and frameRate follow channels and sampleRate`() {
        val format = service.createAudioFormat(16000f, 2)
        assertEquals(format.channels * 2, format.frameSize)
        assertEquals(format.sampleRate, format.frameRate)
    }

    // ---------- persistVolumeFactor ----------

    /**
     * `persistVolumeFactor()` writes the current factor into the active profile and calls
     * [ConfigService.saveUserSettings] without modifying inactive profiles.
     */
    @Test
    fun `persistVolumeFactor writes volume to active profile only and saves`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles =
            ConfigService.withSettingsLock { settings ->
                settings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
            }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("audio-stream-vol", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val first =
            ConfigService.Profile(
                id = "p1",
                name = "One",
                languageCode = "id-ID",
                voiceName = "id-ID-Wavenet-D",
                volume = 0.8f,
            )
        val second =
            ConfigService.Profile(
                id = "p2",
                name = "Two",
                languageCode = "en-US",
                voiceName = "en-US-Wavenet-D",
                volume = 0.4f,
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.addAll(listOf(first, second))
            settings.activeProfileId = "p2"
        }
        try {
            service.volumeFactor = 1.5f
            service.persistVolumeFactor()

            val reloaded = ConfigService.loadUserSettings()
            assertEquals(0.8f, reloaded.profiles.first { it.id == "p1" }.volume)
            assertEquals(1.5f, reloaded.profiles.first { it.id == "p2" }.volume)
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

    /**
     * `persistVolumeFactor()` persists the lower-bound volume `0.0` correctly to disk.
     */
    @Test
    fun `persistVolumeFactor persists 0_0`() {
        val originalSettingsFile = ConfigService.settingsFile
        val originalProfiles =
            ConfigService.withSettingsLock { settings ->
                settings.profiles.map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
            }
        val originalActiveId = ConfigService.userSettings.activeProfileId
        val tempFile = kotlin.io.path.createTempFile("audio-stream-vol-zero", ".json").toFile()
        tempFile.delete()
        ConfigService.settingsFile = tempFile
        val profile =
            ConfigService.Profile(
                id = "p1",
                name = "Default",
                languageCode = "id-ID",
                voiceName = "id-ID-Wavenet-D",
                volume = 1.0f,
            )
        ConfigService.withSettingsLock { settings ->
            settings.profiles.clear()
            settings.profiles.add(profile)
            settings.activeProfileId = "p1"
        }
        try {
            service.volumeFactor = 0.0f
            service.persistVolumeFactor()

            assertEquals(0.0f, ConfigService.loadUserSettings().activeProfile.volume)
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

    // ---------- streaming error path ----------

    /**
     * When [AudioSystem] reports no mixers at all, [AudioStreamService.streamToVirtualAudio]
     * throws `IllegalStateException("Virtual Audio not found")` rather than returning a line.
     *
     * `AudioSystem` is mocked statically to return an empty mixer-info array; the coroutine body
     * runs inside `runTest` so the suspend call resolves synchronously.
     */
    @Test
    fun `streamToVirtualAudio throws when no mixer matches`() =
        runTest {
            mockkStatic(AudioSystem::class)
            every { AudioSystem.getMixerInfo() } returns emptyArray()

            val exception =
                assertFailsWith<IllegalStateException> {
                    service.streamToVirtualAudio(ByteArray(0), 24000f)
                }
            assertEquals("Virtual Audio not found", exception.message)

            unmockkStatic(AudioSystem::class)
        }

    // ---------- format fallback and resampling ----------

    @Test
    fun `candidateFormats starts with requested format and falls back to common rates and stereo`() {
        val candidates = service.candidateFormats(22050f, 1)
        assertEquals(22050f, candidates.first().sampleRate)
        assertEquals(1, candidates.first().channels)
        assertEquals(listOf(22050f, 44100f, 48000f, 24000f, 16000f), candidates.filter { it.channels == 1 }.map { it.sampleRate })
        assertEquals(listOf(22050f, 44100f, 48000f, 24000f, 16000f), candidates.filter { it.channels == 2 }.map { it.sampleRate })
    }

    @Test
    fun `convertPcmIfNeeded returns identical bytes when format already matches`() {
        val input = encodeSamples(listOf(0, 1000, -1000))
        val format = service.createAudioFormat(22050f, 1)
        assertEquals(input.toList(), service.convertPcmIfNeeded(input, format, format).toList())
    }

    @Test
    fun `convertPcmIfNeeded upsamples mono 22050Hz to stereo 44100Hz`() {
        val input = encodeSamples(listOf(0, 1000, 2000))
        val src = service.createAudioFormat(22050f, 1)
        val dst = service.createAudioFormat(44100f, 2)
        val converted = decodeSamples(service.convertPcmIfNeeded(input, src, dst))
        // Expected frames: i=0 -> 0, i=1 -> 500, i=2 -> 1000, i=3 -> 1500, i=4 -> 2000; duplicated L/R.
        assertEquals(listOf<Short>(0, 0, 500, 500, 1000, 1000, 1500, 1500, 2000, 2000), converted)
    }

    @Test
    fun `streamToSpeakers reports clear error when no audio output devices exist`() =
        runTest {
            mockkStatic(AudioSystem::class)
            every { AudioSystem.getMixerInfo() } returns emptyArray()
            every { AudioSystem.isLineSupported(any()) } returns false

            val exception =
                assertFailsWith<IllegalStateException> {
                    service.streamToSpeakers(ByteArray(0), 22050f)
                }
            assertEquals(
                "No audio output device found. Configure an audio output (ALSA/PulseAudio on Linux/WSL) and try again.",
                exception.message,
            )

            unmockkStatic(AudioSystem::class)
        }

    // ---------- runPlaybackOutputs ----------

    /** Both outputs start concurrently; a sequential implementation would deadlock on the rendezvous. */
    @Test
    fun `runPlaybackOutputs runs both outputs concurrently`() =
        runTest {
            val primaryStarted = CompletableDeferred<Unit>()
            val secondaryStarted = CompletableDeferred<Unit>()
            var primaryFinished = false
            var secondaryFinished = false

            service.runPlaybackOutputs(
                primary = {
                    primaryStarted.complete(Unit)
                    secondaryStarted.await()
                    primaryFinished = true
                },
                secondary = {
                    secondaryStarted.complete(Unit)
                    primaryStarted.await()
                    secondaryFinished = true
                },
            )

            assertTrue(primaryFinished)
            assertTrue(secondaryFinished)
        }

    /** When primary fails while secondary is still running, secondary finishes before primary's error is rethrown. */
    @Test
    fun `runPlaybackOutputs waits for secondary to finish before rethrowing primary failure`() =
        runTest {
            val primaryError = IllegalStateException("virtual audio failed")
            val primaryFailed = CompletableDeferred<Unit>()
            var secondaryFinished = false
            var reportedSecondaryError: Throwable? = null

            val thrown =
                assertFailsWith<IllegalStateException> {
                    service.runPlaybackOutputs(
                        primary = {
                            primaryFailed.complete(Unit)
                            throw primaryError
                        },
                        secondary = {
                            primaryFailed.await()
                            secondaryFinished = true
                        },
                        onSecondaryFailure = { reportedSecondaryError = it },
                    )
                }

            assertEquals(primaryError.message, thrown.message)
            assertTrue(secondaryFinished)
            assertEquals(null, reportedSecondaryError)
        }

    /** A secondary-only failure invokes [onSecondaryFailure] and does not fail the primary output. */
    @Test
    fun `runPlaybackOutputs reports secondary-only failure without throwing`() =
        runTest {
            val secondaryError = IllegalStateException("speakers unavailable")
            var primaryFinished = false
            var reportedSecondaryError: Throwable? = null

            service.runPlaybackOutputs(
                primary = { primaryFinished = true },
                secondary = { throw secondaryError },
                onSecondaryFailure = { reportedSecondaryError = it },
            )

            assertTrue(primaryFinished)
            assertSame(secondaryError, reportedSecondaryError)
        }

    /** When both outputs fail, the secondary error is reported and the primary error is rethrown. */
    @Test
    fun `runPlaybackOutputs reports secondary failure and rethrows primary when both fail`() =
        runTest {
            val primaryError = IllegalStateException("virtual audio failed")
            val secondaryError = IllegalStateException("speakers unavailable")
            var reportedSecondaryError: Throwable? = null

            val thrown =
                assertFailsWith<IllegalStateException> {
                    service.runPlaybackOutputs(
                        primary = { throw primaryError },
                        secondary = { throw secondaryError },
                        onSecondaryFailure = { reportedSecondaryError = it },
                    )
                }

            assertEquals(primaryError.message, thrown.message)
            assertSame(secondaryError, reportedSecondaryError)
        }

    /** Cancelling the caller cancels both primary and secondary outputs. */
    @Test
    fun `runPlaybackOutputs cancels both outputs when caller is cancelled`() =
        runTest {
            val primaryStarted = CompletableDeferred<Unit>()
            val secondaryStarted = CompletableDeferred<Unit>()
            val neverCompletes = CompletableDeferred<Unit>()
            var primaryCancelled = false
            var secondaryCancelled = false
            var secondaryFailureReported = false

            val job =
                launch {
                    service.runPlaybackOutputs(
                        primary = {
                            primaryStarted.complete(Unit)
                            try {
                                neverCompletes.await()
                            } finally {
                                primaryCancelled = true
                            }
                        },
                        secondary = {
                            secondaryStarted.complete(Unit)
                            try {
                                neverCompletes.await()
                            } finally {
                                secondaryCancelled = true
                            }
                        },
                        onSecondaryFailure = { secondaryFailureReported = true },
                    )
                }

            primaryStarted.await()
            secondaryStarted.await()
            job.cancel()
            job.join()

            assertTrue(primaryCancelled)
            assertTrue(secondaryCancelled)
            assertFalse(secondaryFailureReported)
        }

    // ---------- selectSpeakerMixerInfo & streamToDistinctSpeakers ----------

    /** Creates a mocked [Mixer.Info] with the given [name]. */
    private fun mixerInfo(name: String): Mixer.Info =
        mockk {
            every { this@mockk.name } returns name
        }

    /** Excludes the virtual cable (case-insensitively) and the Windows default-output alias. */
    @Test
    fun `selectSpeakerMixerInfo skips virtual cable and primary sound driver alias`() {
        val primaryAlias = mixerInfo("Primary Sound Driver")
        val virtualCable = mixerInfo("cable input (vb-audio virtual cable)")
        val speakers = mixerInfo("Speakers (Realtek Audio)")

        val selected =
            service.selectSpeakerMixerInfo(
                mixers = arrayOf(primaryAlias, virtualCable, speakers),
                excludedName = "CABLE Input (VB-Audio Virtual Cable)",
                supportsPlayback = { true },
            )

        assertSame(speakers, selected)
    }

    /** Skips distinct mixers that do not support any candidate playback format. */
    @Test
    fun `selectSpeakerMixerInfo skips unsupported mixers and picks supported fallback device`() {
        val portMixer = mixerInfo("Port Speakers (Realtek Audio)")
        val virtualCable = mixerInfo("CABLE Input (VB-Audio Virtual Cable)")
        val headphones = mixerInfo("Headphones (USB Audio)")

        val selected =
            service.selectSpeakerMixerInfo(
                mixers = arrayOf(portMixer, virtualCable, headphones),
                excludedName = "CABLE Input (VB-Audio Virtual Cable)",
                supportsPlayback = { it === headphones },
            )

        assertSame(headphones, selected)
    }

    /** Returns `null` when only the excluded virtual cable and default alias are present. */
    @Test
    fun `selectSpeakerMixerInfo returns null when no distinct speaker output exists`() {
        val primaryAlias = mixerInfo("Primary Sound Driver")
        val virtualCable = mixerInfo("CABLE Input (VB-Audio Virtual Cable)")

        val selected =
            service.selectSpeakerMixerInfo(
                mixers = arrayOf(primaryAlias, virtualCable),
                excludedName = "CABLE Input (VB-Audio Virtual Cable)",
                supportsPlayback = { true },
            )

        assertNull(selected)
    }

    /** Skips the second stream cleanly when no output device distinct from the cable exists. */
    @Test
    fun `streamToDistinctSpeakers skips playback when only virtual cable and alias exist`() =
        runTest {
            val primaryAlias = mixerInfo("Primary Sound Driver")
            val virtualCable = mixerInfo("CABLE Input (VB-Audio Virtual Cable)")
            mockkStatic(AudioSystem::class)
            try {
                every { AudioSystem.getMixerInfo() } returns arrayOf(primaryAlias, virtualCable)

                service.streamToDistinctSpeakers(
                    audioData = ByteArray(0),
                    sampleRate = 24000f,
                    channels = 1,
                    virtualAudioName = "CABLE Input (VB-Audio Virtual Cable)",
                )

                verify(exactly = 0) { AudioSystem.getMixer(any()) }
                verify(exactly = 0) { AudioSystem.getLine(any()) }
            } finally {
                unmockkStatic(AudioSystem::class)
            }
        }

    // ---------- streamAudio resource cleanup (intentionally not covered) ----------
    //
    // `streamAudio`'s line lifecycle (open/start/write/drain/stop/close) is entangled with a
    // real `javax.sound.sampled.SourceDataLine` and the `Dispatchers.IO` thread pool. Mocking a
    // `SourceDataLine` end-to-end while keeping `withContext(Dispatchers.IO)` cooperative inside
    // `runTest` is fragile: `SourceDataLine.write` is a blocking call that `runTest`'s virtual
    // time does not control, and partial mocks of a final JDK class are brittle across JVMs.
    // The `IllegalStateException` error path above already covers the only non-DSP branch that
    // does not depend on a live line, so this resource-cleanup path is intentionally left
    // uncovered rather than guarded by a flaky disabled test (JUnit Jupiter's `@Disabled` is not
    // on the test classpath, so a disabled test could not be expressed portably here).
}
