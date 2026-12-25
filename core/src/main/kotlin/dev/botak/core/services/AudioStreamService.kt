package dev.botak.core.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine
import kotlin.math.min

/**
 * Streams PCM audio data to an audio output line using the Java Sound API.
 *
 * Audio is played back in 16-bit signed little-endian PCM, chunked through a [SourceDataLine] and
 * volume-adjusted in place via [applyGain] before being written. The service supports streaming
 * either to the system default speakers or to a named virtual audio device (e.g. VB-Audio Virtual
 * Cable) so the output can be captured by voice chat applications as microphone input.
 *
 * Playback runs on [Dispatchers.IO] and is cancellable: streaming checks coroutine activity
 * between chunks, so cancelling the calling coroutine stops playback promptly.
 */
class AudioStreamService {
    companion object {
        private val LOGGER = LoggerFactory.getLogger(AudioStreamService::class.java)

        /**
         * Generic Windows DirectSound alias that forwards to the OS default output device.
         *
         * Excluded when selecting a distinct speaker output alongside a virtual cable because
         * Java Sound cannot tell whether this alias currently points to the virtual cable.
         */
        private const val DEFAULT_OUTPUT_ALIAS = "Primary Sound Driver"
    }

    /** The currently active voice profile in [ConfigService.userSettings]. */
    private val activeProfile: ConfigService.Profile
        get() = ConfigService.userSettings.activeProfile

    /**
     * Linear volume gain applied to each audio chunk before playback.
     * Must be in the range `0.0..2.0` (`1.0` is the original volume).
     */
    var volumeFactor: Float = activeProfile.volume
        set(value) {
            require(value in 0.0..2.0) {
                "Volume factor must be between 0.0 and 2.0"
            }
            LOGGER.debug("Volume factor set to $value")
            field = value
        }

    /** Persists the current [volumeFactor] to the active profile in user settings. */
    fun persistVolumeFactor() {
        ConfigService.withSettingsLock { it.activeProfile.volume = volumeFactor }
        ConfigService.saveUserSettings()
    }

    /**
     * Builds a 16-bit signed PCM [AudioFormat] for the given [sampleRate] and channel count.
     *
     * @param sampleRate Sample rate in hertz.
     * @param channels Number of audio channels (1 for mono, 2 for stereo).
     * @return the configured [AudioFormat].
     */
    internal fun createAudioFormat(
        sampleRate: Float,
        channels: Int,
    ): AudioFormat =
        AudioFormat(
            AudioFormat.Encoding.PCM_SIGNED,
            sampleRate,
            16,
            channels,
            channels * 2,
            sampleRate,
            false,
        )

    /**
     * Streams the given [audioData] to the system default audio output (speakers).
     *
     * When the system output does not advertise direct support for [sampleRate] and [channels],
     * falls back to a supported 16-bit signed little-endian PCM format (resampling and/or upmixing
     * mono to stereo as needed).
     *
     * @param audioData Raw 16-bit signed little-endian PCM audio bytes.
     * @param sampleRate Sample rate of the audio in hertz.
     * @param channels Number of audio channels; defaults to mono (`1`).
     * @throws IllegalStateException if no audio output device supports PCM playback.
     */
    suspend fun streamToSpeakers(
        audioData: ByteArray,
        sampleRate: Float,
        channels: Int = 1,
    ) = withContext(Dispatchers.IO) {
        val requestedFormat = createAudioFormat(sampleRate, channels)
        val (line, targetFormat) = openLineWithFallback(requestedFormat, mixer = null)
        val preparedAudio = convertPcmIfNeeded(audioData, requestedFormat, targetFormat)
        streamAudio(line, preparedAudio, "to speakers")
    }

    /**
     * Writes [audioData] to [sourceLine] in fixed-size chunks, applying the current
     * [volumeFactor] to each chunk and yielding to coroutine cancellation between writes.
     *
     * The line is stopped and closed in a `finally` block so resources are released even if the
     * coroutine is cancelled. On normal completion the line is drained so all buffered audio
     * finishes playing; on cancellation the buffer is flushed so playback stops promptly instead
     * of continuing until the Java Sound buffer empties.
     *
     * @param sourceLine The open line to write to.
     * @param audioData The PCM audio bytes to play.
     * @param logMessage Descriptor used in debug log messages.
     */
    private suspend fun streamAudio(
        sourceLine: SourceDataLine,
        audioData: ByteArray,
        logMessage: String,
    ) = withContext(Dispatchers.IO) {
        LOGGER.debug("Streaming audio data $logMessage")

        sourceLine.start()

        try {
            val bufferSize = 4096
            var offset = 0
            while (offset < audioData.size) {
                val length = min(bufferSize, audioData.size - offset)
                val chunk = audioData.copyOfRange(offset, offset + length)

                applyGain(chunk, volumeFactor)
                sourceLine.write(chunk, 0, chunk.size)

                offset += length
                ensureActive()
            }
        } finally {
            if (coroutineContext.isActive) {
                // Normal completion: wait for queued audio to finish playing.
                sourceLine.drain()
            } else {
                // Cancelled: discard buffered audio so playback stops promptly.
                sourceLine.flush()
            }
            sourceLine.stop()
            sourceLine.close()
            LOGGER.debug("Completed streaming audio data $logMessage")
        }
    }

    /**
     * Streams the given [audioData] to a virtual audio device so it can be picked up as microphone
     * input by voice chat applications.
     *
     * When [alsoPlayToSpeakers] is `true`, the same audio is also streamed concurrently to a
     * speaker output device distinct from [virtualAudioName] via [runPlaybackOutputs]. If no
     * distinct output device is available, the speaker stream is skipped with a warning. Failures
     * on the speaker output are logged via a warning and do not fail the virtual audio output.
     *
     * @param audioData Raw 16-bit signed little-endian PCM audio bytes.
     * @param sampleRate Sample rate of the audio in hertz.
     * @param virtualAudioName Substring used to match the target mixer by name; defaults to the
     *   VB-Audio Virtual Cable input.
     * @param channels Number of audio channels; defaults to mono (`1`).
     * @param alsoPlayToSpeakers When `true`, also streams [audioData] to a distinct speaker output
     *   concurrently. Defaults to `false`.
     * @throws IllegalStateException if no mixer matching [virtualAudioName] is found.
     */
    suspend fun streamToVirtualAudio(
        audioData: ByteArray,
        sampleRate: Float,
        virtualAudioName: String = "CABLE Input (VB-Audio Virtual Cable)",
        channels: Int = 1,
        alsoPlayToSpeakers: Boolean = false,
    ) {
        if (!alsoPlayToSpeakers) {
            streamToVirtualAudioDevice(audioData, sampleRate, virtualAudioName, channels)
            return
        }
        runPlaybackOutputs(
            primary = { streamToVirtualAudioDevice(audioData, sampleRate, virtualAudioName, channels) },
            secondary = { streamToDistinctSpeakers(audioData, sampleRate, channels, virtualAudioName) },
        )
    }

    /**
     * Streams [audioData] to the first output mixer that is distinct from [virtualAudioName] and
     * supports [sampleRate]/[channels] or one of its [candidateFormats].
     *
     * Fallback formats are tried strictly on the selected mixer so playback cannot fall back to
     * the virtual cable. If no distinct output device supports playback, logs a warning and skips
     * the stream.
     *
     * @param audioData Raw 16-bit signed little-endian PCM audio bytes.
     * @param sampleRate Sample rate of the audio in hertz.
     * @param channels Number of audio channels.
     * @param virtualAudioName Substring identifying the virtual audio device to exclude.
     */
    internal suspend fun streamToDistinctSpeakers(
        audioData: ByteArray,
        sampleRate: Float,
        channels: Int,
        virtualAudioName: String,
    ) = withContext(Dispatchers.IO) {
        val requestedFormat = createAudioFormat(sampleRate, channels)
        val candidates =
            candidateFormats(
                requestedRate = requestedFormat.sampleRate,
                requestedChannels = requestedFormat.channels,
            )
        val speakerMixerInfo =
            selectSpeakerMixerInfo(
                mixers = AudioSystem.getMixerInfo(),
                excludedName = virtualAudioName,
                supportsPlayback = { info ->
                    val mixer = AudioSystem.getMixer(info)
                    candidates.any { format ->
                        mixer.isLineSupported(DataLine.Info(SourceDataLine::class.java, format))
                    }
                },
            )
        if (speakerMixerInfo == null) {
            LOGGER.warn(
                "Skipping speaker playback because no output device distinct from '$virtualAudioName' is available.",
            )
            return@withContext
        }
        val speakerMixer = AudioSystem.getMixer(speakerMixerInfo)
        val (line, targetFormat) = openLineWithFallback(requestedFormat, mixer = speakerMixer)
        val preparedAudio = convertPcmIfNeeded(audioData, requestedFormat, targetFormat)
        streamAudio(line, preparedAudio, "to ${speakerMixerInfo.name}")
    }

    /**
     * Selects the first mixer in [mixers] that is distinct from [excludedName] and passes
     * [supportsPlayback], or returns `null` when no distinct output is available.
     *
     * Excludes mixers whose name contains [excludedName] (case-insensitive) and the generic
     * [DEFAULT_OUTPUT_ALIAS] wrapper, which may route to the excluded virtual cable when the cable
     * is the OS default output.
     *
     * @param mixers Available Java Sound mixers in platform order.
     * @param excludedName Substring identifying the virtual audio device to exclude.
     * @param supportsPlayback Predicate returning whether the mixer supports a playable format.
     * @return the selected [Mixer.Info], or `null` if none qualify.
     */
    internal fun selectSpeakerMixerInfo(
        mixers: Array<Mixer.Info>,
        excludedName: String,
        supportsPlayback: (Mixer.Info) -> Boolean,
    ): Mixer.Info? =
        mixers.firstOrNull { info ->
            !info.name.contains(excludedName, ignoreCase = true) &&
                !info.name.equals(DEFAULT_OUTPUT_ALIAS, ignoreCase = true) &&
                supportsPlayback(info)
        }

    /**
     * Runs [primary] (virtual audio) and [secondary] (speakers) concurrently under a
     * [supervisorScope].
     *
     * - Both outputs start concurrently and cancel together when the caller is cancelled.
     * - If [primary] fails, waits for [secondary] to finish and then rethrows the primary error.
     * - If only [secondary] fails, passes the error to [onSecondaryFailure] and returns normally.
     * - If both fail, passes the secondary error to [onSecondaryFailure] and rethrows the primary
     *   error.
     *
     * Marked `internal` so unit tests can verify concurrency, error isolation, and cancellation
     * without requiring real audio devices.
     *
     * @param primary Suspending block for the required virtual audio output.
     * @param secondary Suspending block for the optional speaker output.
     * @param onSecondaryFailure Callback invoked when [secondary] fails; defaults to logging a
     *   warning.
     * @throws Throwable the error thrown by [primary], if any.
     */
    internal suspend fun runPlaybackOutputs(
        primary: suspend () -> Unit,
        secondary: suspend () -> Unit,
        onSecondaryFailure: (Throwable) -> Unit = { error ->
            LOGGER.warn("Failed to play audio through speakers: ${error.message}", error)
        },
    ) {
        supervisorScope {
            var primaryFailure: Throwable? = null
            var secondaryFailure: Throwable? = null

            val primaryJob =
                launch {
                    try {
                        primary()
                    } catch (e: CancellationException) {
                        if (!coroutineContext.isActive) throw e
                        primaryFailure = e
                    } catch (e: Throwable) {
                        primaryFailure = e
                    }
                }
            val secondaryJob =
                launch {
                    try {
                        secondary()
                    } catch (e: CancellationException) {
                        if (!coroutineContext.isActive) throw e
                        secondaryFailure = e
                    } catch (e: Throwable) {
                        secondaryFailure = e
                    }
                }

            primaryJob.join()
            secondaryJob.join()

            secondaryFailure?.let(onSecondaryFailure)
            primaryFailure?.let { throw it }
        }
    }

    /**
     * Opens the mixer matching [virtualAudioName] and streams [audioData] to it on
     * [Dispatchers.IO].
     *
     * @throws IllegalStateException if no mixer matching [virtualAudioName] is found.
     */
    private suspend fun streamToVirtualAudioDevice(
        audioData: ByteArray,
        sampleRate: Float,
        virtualAudioName: String,
        channels: Int,
    ) = withContext(Dispatchers.IO) {
        val requestedFormat = createAudioFormat(sampleRate, channels)

        val mixerInfo =
            AudioSystem.getMixerInfo().firstOrNull { it.name.contains(virtualAudioName) }
                ?: throw IllegalStateException("Virtual Audio not found")

        val mixer = AudioSystem.getMixer(mixerInfo)
        val (line, targetFormat) = openLineWithFallback(requestedFormat, mixer = mixer)
        val preparedAudio = convertPcmIfNeeded(audioData, requestedFormat, targetFormat)

        streamAudio(line, preparedAudio, "to $virtualAudioName")
    }

    /**
     * Opens a [SourceDataLine] on [mixer] (or the system default when `null`), trying
     * [requestedFormat] first and then falling back to common PCM rates and mono/stereo layouts.
     *
     * @throws IllegalStateException if no compatible output line is available.
     */
    private fun openLineWithFallback(
        requestedFormat: AudioFormat,
        mixer: javax.sound.sampled.Mixer?,
    ): Pair<SourceDataLine, AudioFormat> {
        val candidates =
            candidateFormats(
                requestedRate = requestedFormat.sampleRate,
                requestedChannels = requestedFormat.channels,
            )
        for (format in candidates) {
            val info = DataLine.Info(SourceDataLine::class.java, format)
            val supported = mixer?.isLineSupported(info) ?: AudioSystem.isLineSupported(info)
            if (supported) {
                val line = (mixer?.getLine(info) ?: AudioSystem.getLine(info)) as SourceDataLine
                line.open(format)
                if (format.sampleRate != requestedFormat.sampleRate || format.channels != requestedFormat.channels) {
                    LOGGER.debug(
                        "Resampling PCM from ${requestedFormat.sampleRate}Hz/${requestedFormat.channels}ch " +
                            "to ${format.sampleRate}Hz/${format.channels}ch",
                    )
                }
                return line to format
            }
        }
        val mixerCount = AudioSystem.getMixerInfo().size
        throw IllegalStateException(
            if (mixer == null && mixerCount == 0) {
                "No audio output device found. Configure an audio output (ALSA/PulseAudio on Linux/WSL) and try again."
            } else {
                "No audio output line supports PCM playback (requested ${requestedFormat.sampleRate}Hz, " +
                    "${requestedFormat.channels}ch)."
            },
        )
    }

    /**
     * Returns candidate 16-bit signed LE PCM formats in preference order starting with the exact
     * requested format, then common hardware rates with the same channel count, then stereo.
     */
    internal fun candidateFormats(
        requestedRate: Float,
        requestedChannels: Int,
    ): List<AudioFormat> {
        val fallbackRates =
            if (requestedRate == 22050f || requestedRate == 11025f) {
                listOf(44100f, 48000f, 24000f, 16000f)
            } else {
                listOf(24000f, 48000f, 44100f, 16000f)
            }
        val rates = (listOf(requestedRate) + fallbackRates).distinct()
        val channelOptions =
            if (requestedChannels == 1) listOf(1, 2) else listOf(requestedChannels)
        return channelOptions.flatMap { ch ->
            rates.map { rate -> createAudioFormat(rate, ch) }
        }
    }

    /**
     * Converts raw 16-bit signed LE PCM bytes from [source] format to [target] format using linear
     * interpolation for sample-rate conversion and channel duplication for mono-to-stereo upmix.
     *
     * Returns [audioData] unchanged when sample rate and channel count already match.
     */
    internal fun convertPcmIfNeeded(
        audioData: ByteArray,
        source: AudioFormat,
        target: AudioFormat,
    ): ByteArray {
        if (source.sampleRate == target.sampleRate && source.channels == target.channels) {
            return audioData
        }
        val srcChannels = source.channels
        val dstChannels = target.channels
        val srcFrameSize = srcChannels * 2
        val srcFrames = audioData.size / srcFrameSize
        if (srcFrames == 0) return ByteArray(0)

        val ratio = source.sampleRate.toDouble() / target.sampleRate.toDouble()
        val dstFrames = ((srcFrames - 1) / ratio).toInt() + 1
        val output = ByteArray(dstFrames * dstChannels * 2)

        fun readSample(
            frame: Int,
            channel: Int,
        ): Int {
            val offset = frame * srcFrameSize + channel * 2
            val low = audioData[offset].toInt() and 0xFF
            val high = audioData[offset + 1].toInt()
            return (high shl 8) or low
        }

        var outIndex = 0
        for (i in 0 until dstFrames) {
            val srcPos = i * ratio
            val f0 = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val f1 = min(f0 + 1, srcFrames - 1)
            val frac = srcPos - f0
            for (ch in 0 until dstChannels) {
                val srcCh = min(ch, srcChannels - 1)
                val s0 = readSample(f0, srcCh)
                val s1 = readSample(f1, srcCh)
                val sample =
                    (s0 + (s1 - s0) * frac)
                        .toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                output[outIndex++] = (sample and 0xFF).toByte()
                output[outIndex++] = ((sample shr 8) and 0xFF).toByte()
            }
        }
        return output
    }

    /**
     * Applies a linear [gain] to [audioData] in place by decoding each 16-bit little-endian
     * sample, scaling it, clamping to the signed 16-bit range, and re-encoding it.
     *
     * Marked `internal` so unit tests can exercise the DSP logic directly without going through
     * the Java Sound line machinery. Behavior is unchanged.
     *
     * @param audioData The PCM byte buffer to mutate; length must be even.
     * @param gain The linear gain factor to apply.
     */
    internal fun applyGain(
        audioData: ByteArray,
        gain: Float,
    ) {
        var i = 0
        while (i < audioData.size - 1) {
            // Convert 2 bytes (little endian) -> 16-bit sample
            val low = audioData[i].toInt() and 0xFF
            val high = audioData[i + 1].toInt()
            var sample = (high shl 8) or low

            // Scale
            sample = (sample * gain).toInt()

            // Clamp to 16-bit signed range
            if (sample > Short.MAX_VALUE) sample = Short.MAX_VALUE.toInt()
            if (sample < Short.MIN_VALUE) sample = Short.MIN_VALUE.toInt()

            // Back to bytes
            audioData[i] = (sample and 0xFF).toByte()
            audioData[i + 1] = ((sample shr 8) and 0xFF).toByte()

            i += 2
        }
    }
}

fun main() {
    val mixerInfo = AudioSystem.getMixerInfo()
    for (info in mixerInfo) {
        val mixer = AudioSystem.getMixer(info)
        val lineInfo = mixer.getSourceLineInfo()
        for (line in lineInfo) {
            if (line is DataLine.Info) {
                val dataLineInfo = line
                val formats = dataLineInfo.getFormats()
                for (format in formats) {
                    println("Mixer: " + info.getName() + ", Format: " + format + " Sample rate: ")
                }
            }
        }
    }
}
