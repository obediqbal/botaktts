package dev.botak.core.services

import org.slf4j.LoggerFactory

/**
 * [TtsBackend] implementation backed by the Google Cloud Text-to-Speech REST API.
 *
 * Uses [CredentialsService] to obtain short-lived OAuth access tokens and [GoogleTtsClient] for
 * HTTP requests. Voices that reject pitch parameters (such as Chirp3-HD voices) are retried once
 * with a neutral pitch (`0.0`).
 *
 * @param client Google Cloud REST client; overridable in tests.
 */
internal class GoogleTtsBackend(
    private val client: GoogleTtsClient = defaultClient(),
) : TtsBackend {
    override val id: TtsBackendId = TtsBackendId.GOOGLE
    override val supportsPitch: Boolean = true

    override fun listVoices(): List<Voice> = client.listVoices()

    override fun synthesize(request: SynthesisRequest): SynthesizedAudio {
        val config =
            buildAudioConfig(
                speed = request.speed,
                pitch = request.pitch,
                sampleRateHertz = request.sampleRateHz,
            )
        val wavBytes =
            try {
                client.synthesize(request.text, request.languageCode, request.voiceName, config)
            } catch (e: TtsApiException) {
                if (shouldRetryWithNeutralPitch(e)) {
                    LOGGER.warn(e.message)
                    val neutralConfig = buildAudioConfig(request.speed, 0.0, request.sampleRateHz)
                    client.synthesize(request.text, request.languageCode, request.voiceName, neutralConfig)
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

        /** Builds the default [GoogleTtsClient] wired to [CredentialsService] and `application.conf`. */
        private fun defaultClient(): GoogleTtsClient {
            val credentialsService = CredentialsService()
            return GoogleTtsClient(
                accessTokenProvider = { credentialsService.obtainAccessToken().tokenValue },
                baseUrl = ConfigService.getString("ttsApiUrl").trimEnd('/'),
            )
        }

        /**
         * Builds an [AudioConfig] for LINEAR16 audio at the given sample rate.
         *
         * @param speed Speaking rate multiplier.
         * @param pitch Pitch adjustment.
         * @param sampleRateHertz Sample rate in hertz.
         * @return the constructed [AudioConfig].
         */
        internal fun buildAudioConfig(
            speed: Double,
            pitch: Double,
            sampleRateHertz: Int,
        ): AudioConfig =
            AudioConfig(
                pitch = pitch,
                speakingRate = speed,
                sampleRateHertz = sampleRateHertz,
            )

        /**
         * Determines whether a [TtsApiException] indicates the selected voice does not support pitch
         * parameters, in which case synthesis should be retried with a neutral pitch.
         *
         * @param e the exception raised by the synthesize call.
         * @return `true` when the error is the specific unsupported-pitch `INVALID_ARGUMENT` failure.
         */
        internal fun shouldRetryWithNeutralPitch(e: TtsApiException): Boolean =
            e.status == "INVALID_ARGUMENT" &&
                e.message?.contains("does not support pitch parameters") == true
    }
}
