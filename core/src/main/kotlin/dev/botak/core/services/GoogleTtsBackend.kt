package dev.botak.core.services

import org.slf4j.LoggerFactory

/**
 * [TtsBackend] implementation backed by the Google Cloud Text-to-Speech REST API.
 *
 * Uses [GoogleTtsClient] authenticated with the user-supplied API key from [ConfigService].
 * Known voice families that do not support `pitch` and/or `speakingRate` have those fields omitted
 * from synthesis requests up front. Unknown voices that still reject pitch parameters are retried
 * once with `pitch` omitted.
 *
 * @param client Google Cloud REST client; overridable in tests.
 */
internal class GoogleTtsBackend(
    private val client: GoogleTtsClient = defaultClient(),
) : TtsBackend {
    override val id: TtsBackendId = TtsBackendId.GOOGLE

    override fun voiceCapabilities(voiceName: String): VoiceCapabilities = capabilitiesForVoice(voiceName)

    override fun listVoices(): List<Voice> = client.listVoices()

    override fun synthesize(request: SynthesisRequest): SynthesizedAudio {
        val capabilities = voiceCapabilities(request.voiceName)
        val speed = if (capabilities.supportsSpeed) request.speed else null
        val pitch = if (capabilities.supportsPitch) request.pitch else null
        val config =
            buildAudioConfig(
                speed = speed,
                pitch = pitch,
                sampleRateHertz = request.sampleRateHz,
            )
        val wavBytes =
            try {
                client.synthesize(request.text, request.languageCode, request.voiceName, config)
            } catch (e: TtsApiException) {
                if (pitch != null && shouldRetryWithNeutralPitch(e)) {
                    LOGGER.warn(e.message)
                    val retryConfig = buildAudioConfig(speed = speed, pitch = null, sampleRateHertz = request.sampleRateHz)
                    client.synthesize(request.text, request.languageCode, request.voiceName, retryConfig)
                } else {
                    throw e
                }
            }
        return SynthesizedAudio(
            pcmBytes = decodeLinear16AudioContent(wavBytes),
            sampleRateHz = request.sampleRateHz,
        )
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger(GoogleTtsBackend::class.java)
        private val VOICE_FAMILY_RULES: List<Pair<Regex, VoiceCapabilities>> =
            listOf(
                Regex("""(^|-)chirp3-hd(-|$)""", RegexOption.IGNORE_CASE) to
                    VoiceCapabilities(supportsSpeed = true, supportsPitch = false),
                Regex("""(^|-)chirp-hd(-|$)""", RegexOption.IGNORE_CASE) to
                    VoiceCapabilities(supportsSpeed = false, supportsPitch = false),
                Regex("""(^|-)journey(-|$)""", RegexOption.IGNORE_CASE) to
                    VoiceCapabilities(supportsSpeed = false, supportsPitch = false),
            )
        private val DEFAULT_CAPABILITIES = VoiceCapabilities(supportsSpeed = true, supportsPitch = true)

        /** Builds the default [GoogleTtsClient] wired to [ConfigService] and `application.conf`. */
        private fun defaultClient(): GoogleTtsClient =
            GoogleTtsClient(
                apiKeyProvider = { ConfigService.userSettings.googleApiKey },
                baseUrl = ConfigService.getString("ttsApiUrl").trimEnd('/'),
            )

        /**
         * Returns the synthesis parameter capabilities for the given Google Cloud [voiceName]
         * based on its voice family token.
         *
         * @param voiceName Google Cloud voice identifier (e.g. `"id-ID-Chirp3-HD-Kore"`).
         * @return [VoiceCapabilities] for the matching family, or full support by default.
         */
        internal fun capabilitiesForVoice(voiceName: String): VoiceCapabilities =
            VOICE_FAMILY_RULES.firstOrNull { (pattern, _) -> pattern.containsMatchIn(voiceName) }?.second
                ?: DEFAULT_CAPABILITIES

        /**
         * Builds an [AudioConfig] for LINEAR16 audio at the given sample rate.
         *
         * @param speed Speaking rate multiplier, or `null` to omit `speakingRate` from the request.
         * @param pitch Pitch adjustment in semitones, or `null` to omit `pitch` from the request.
         * @param sampleRateHertz Sample rate in hertz.
         * @return the constructed [AudioConfig].
         */
        internal fun buildAudioConfig(
            speed: Double?,
            pitch: Double?,
            sampleRateHertz: Int,
        ): AudioConfig =
            AudioConfig(
                pitch = pitch,
                speakingRate = speed,
                sampleRateHertz = sampleRateHertz,
            )

        /**
         * Determines whether a [TtsApiException] indicates the selected voice does not support pitch
         * parameters, in which case synthesis should be retried with `pitch` omitted.
         *
         * @param e the exception raised by the synthesize call.
         * @return `true` when the error is the specific unsupported-pitch `INVALID_ARGUMENT` failure.
         */
        internal fun shouldRetryWithNeutralPitch(e: TtsApiException): Boolean =
            e.status == "INVALID_ARGUMENT" &&
                e.message?.contains("does not support pitch parameters") == true
    }
}
