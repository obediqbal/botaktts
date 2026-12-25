package dev.botak.core.services

import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioSystem

/**
 * Identifiers for the speech synthesis backends supported by BotakTTS.
 *
 * @property displayName Human-readable name shown in the settings window.
 */
enum class TtsBackendId(
    val displayName: String,
) {
    /** Google Cloud Text-to-Speech REST API. Requires a user-supplied API key. */
    GOOGLE("Google Cloud"),

    /** Local offline Piper neural TTS executable downloaded on demand by the user. */
    PIPER("Piper (local)"),
    ;

    override fun toString(): String = displayName

    companion object {
        /**
         * Parses a persisted backend identifier by enum name, falling back to [GOOGLE] when
         * [value] is null or unrecognized.
         *
         * @param value The raw string read from settings JSON.
         * @return the matching [TtsBackendId], or [GOOGLE] if none matches.
         */
        fun fromNameOrDefault(value: String?): TtsBackendId = entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: GOOGLE
    }
}

/**
 * A voice offered by a [TtsBackend].
 *
 * @property name The backend-specific voice identifier used to select it for synthesis
 *   (e.g. `"id-ID-Chirp3-HD-Kore"` or `"id_ID-news_tts-medium"`).
 * @property languageCodes The BCP-47 language codes the voice supports (e.g. `["id-ID"]`).
 */
data class Voice(
    val name: String,
    val languageCodes: List<String>,
)

/**
 * Persisted voice choice scoped to a single [TtsBackendId].
 *
 * @property languageCode BCP-47 language code (e.g. `"id-ID"`).
 * @property voiceName Backend-specific voice identifier.
 */
data class VoiceSelection(
    val languageCode: String,
    val voiceName: String,
)

/**
 * Describes which synthesis parameters a [TtsBackend] honors for a given voice.
 *
 * @property supportsSpeed Whether speaking rate adjustments are honored for the voice.
 * @property supportsPitch Whether pitch adjustments are honored for the voice.
 */
data class VoiceCapabilities(
    val supportsSpeed: Boolean = true,
    val supportsPitch: Boolean = true,
)

/**
 * Parameters for a single synthesis call passed to a [TtsBackend].
 *
 * @property text Plain text to speak.
 * @property languageCode BCP-47 language code of the selected voice.
 * @property voiceName Backend-specific voice identifier.
 * @property speed Speaking rate multiplier in `0.25..4.0` (`1.0` is normal speed). Ignored when
 *   [TtsBackend.voiceCapabilities] reports `supportsSpeed = false` for [voiceName].
 * @property pitch Pitch adjustment in semitones in `-20.0..20.0`. Ignored when
 *   [TtsBackend.voiceCapabilities] reports `supportsPitch = false` for [voiceName].
 * @property sampleRateHz Preferred sample rate in hertz for backends that allow requesting one.
 */
data class SynthesisRequest(
    val text: String,
    val languageCode: String,
    val voiceName: String,
    val speed: Double,
    val pitch: Double,
    val sampleRateHz: Int,
)

/**
 * Raw PCM audio returned by a [TtsBackend], paired with its actual sample rate.
 *
 * Pairing the sample rate with the bytes keeps playback accurate when switching between backends
 * with different native rates (for example 24000 Hz for Google Cloud and 22050 Hz for Piper).
 *
 * @property pcmBytes Headerless 16-bit signed little-endian mono PCM audio bytes.
 * @property sampleRateHz Sample rate of [pcmBytes] in hertz.
 */
data class SynthesizedAudio(
    val pcmBytes: ByteArray,
    val sampleRateHz: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SynthesizedAudio) return false
        return sampleRateHz == other.sampleRateHz && pcmBytes.contentEquals(other.pcmBytes)
    }

    override fun hashCode(): Int = 31 * pcmBytes.contentHashCode() + sampleRateHz
}

/**
 * Raised when a speech synthesis backend returns an error response or fails to produce audio.
 *
 * @property httpCode HTTP status code when the backend speaks HTTP (e.g. `400`), or `0` for
 *   local/non-HTTP failures.
 * @property status Optional machine-readable error code (e.g. Google's `"INVALID_ARGUMENT"`).
 * @param message Human-readable description of the failure.
 */
class TtsApiException(
    val httpCode: Int,
    val status: String?,
    message: String,
) : RuntimeException(message)

/**
 * Strategy interface for stateless speech synthesis backends.
 *
 * State management (selected voice, speed, pitch, voice caching, and persistence) lives in
 * [TTSService]; implementations only list available voices and synthesize PCM audio.
 */
interface TtsBackend {
    /** Identifier of this backend. */
    val id: TtsBackendId

    /**
     * Returns the synthesis parameter capabilities supported for [voiceName].
     *
     * @param voiceName Backend-specific voice identifier.
     * @return [VoiceCapabilities] indicating whether speed and pitch adjustments are honored.
     */
    fun voiceCapabilities(voiceName: String): VoiceCapabilities

    /**
     * Returns every voice currently available from this backend.
     *
     * @return available [Voice]s; may be empty when a local backend has no downloaded models yet.
     * @throws TtsApiException if the backend fails to list voices.
     * @throws java.io.IOException if a network or disk read fails.
     */
    fun listVoices(): List<Voice>

    /**
     * Synthesizes speech for [request] and returns raw 16-bit signed little-endian mono PCM.
     *
     * @param request Synthesis parameters.
     * @return synthesized PCM audio paired with its actual sample rate.
     * @throws TtsApiException if synthesis fails.
     * @throws java.io.IOException if a network or process I/O error occurs.
     */
    fun synthesize(request: SynthesisRequest): SynthesizedAudio
}

/**
 * Decodes a RIFF/WAVE stream containing LINEAR16 PCM into raw PCM frame bytes.
 *
 * Prevents WAV header bytes from being sent to a [javax.sound.sampled.SourceDataLine].
 *
 * @param audioContent WAV-wrapped LINEAR16 audio bytes.
 * @return raw PCM payload bytes from the WAV data chunk.
 * @throws javax.sound.sampled.UnsupportedAudioFileException if [audioContent] is not a supported
 *   WAV stream.
 */
internal fun decodeLinear16AudioContent(audioContent: ByteArray): ByteArray =
    AudioSystem.getAudioInputStream(ByteArrayInputStream(audioContent)).use { audioInputStream ->
        audioInputStream.readBytes()
    }

/**
 * Builds the [TtsBackend] implementation corresponding to [id].
 *
 * @param id Backend identifier to instantiate.
 * @return a new [TtsBackend] instance for [id].
 */
fun createTtsBackend(id: TtsBackendId): TtsBackend =
    when (id) {
        TtsBackendId.GOOGLE -> GoogleTtsBackend()
        TtsBackendId.PIPER -> PiperTtsBackend()
    }
