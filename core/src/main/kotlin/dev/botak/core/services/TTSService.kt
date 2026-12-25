package dev.botak.core.services

import org.slf4j.LoggerFactory
import kotlin.math.min

/**
 * Coordinates speech synthesis over a pluggable [TtsBackend].
 *
 * Owns user-facing state (selected language and voice, speaking rate, pitch, cached voice list)
 * and persists changes through [ConfigService]. Network and local subprocess details stay inside
 * the [TtsBackend] implementation.
 *
 * @param backend Speech synthesis backend strategy to delegate voice listing and synthesis to.
 */
class TTSService(
    private val backend: TtsBackend = createTtsBackend(ConfigService.userSettings.activeProfile.backend),
) {
    companion object {
        private val LOGGER = LoggerFactory.getLogger(TTSService::class.java)
        private val DEFAULT_SAMPLE_RATE = ConfigService.getInt("defaults.sampleRate")

        /**
         * Validates that [value] is within the supported pitch range.
         *
         * @param value the pitch to validate.
         * @throws IllegalArgumentException if [value] is outside `-20.0..20.0` or not a finite number.
         */
        internal fun validatePitch(value: Double) {
            require(value in -20.0..20.0) {
                "Pitch must be between -20.0 and 20.0"
            }
        }

        /**
         * Validates that [value] is within the supported speaking-rate range.
         *
         * @param value the speed to validate.
         * @throws IllegalArgumentException if [value] is outside `0.25..4.0` or not a finite number.
         */
        internal fun validateSpeed(value: Double) {
            require(value in 0.25..4.0) {
                "Speed must be between 0.25 and 4.0"
            }
        }

        /**
         * Returns the subset of [voices] that support the given [languageCode].
         *
         * @param voices the full list of available [Voice]s.
         * @param languageCode the BCP-47 language code to match against each voice's language codes.
         * @return the voices whose language codes contain [languageCode].
         */
        internal fun filterVoicesByLanguage(
            voices: List<Voice>,
            languageCode: String,
        ): List<Voice> = voices.filter { it.languageCodes.contains(languageCode) }

        /**
         * Returns the distinct set of BCP-47 language codes supported by [voices].
         *
         * @param voices the full list of available [Voice]s.
         * @return a deduplicated list of language codes.
         */
        internal fun distinctLanguageCodes(voices: List<Voice>): List<String> =
            voices
                .flatMap { it.languageCodes }
                .distinct()

        /**
         * Finds the first voice in [voices] whose name equals [name].
         *
         * @param voices the list of [Voice]s to search.
         * @param name the voice name to match.
         * @return the first matching [Voice], or `null` when none match.
         */
        internal fun findVoiceByName(
            voices: List<Voice>,
            name: String,
        ): Voice? = voices.firstOrNull { it.name == name }

        /**
         * Picks the initial voice selection from [voices], preferring [preferred] when present and
         * otherwise falling back to the first available voice.
         *
         * @return the resolved [VoiceSelection], or `null` when [voices] is empty.
         */
        internal fun resolveInitialVoice(
            voices: List<Voice>,
            preferred: VoiceSelection?,
        ): VoiceSelection? {
            if (voices.isEmpty()) return null
            if (preferred != null) {
                val matching = filterVoicesByLanguage(voices, preferred.languageCode)
                if (findVoiceByName(matching, preferred.voiceName) != null) {
                    return preferred
                }
            }
            val fallbackVoice = voices.first()
            val fallbackLang = fallbackVoice.languageCodes.firstOrNull() ?: return null
            return VoiceSelection(languageCode = fallbackLang, voiceName = fallbackVoice.name)
        }
    }

    /** Identifier of the active [TtsBackend]. */
    val backendId: TtsBackendId
        get() = backend.id

    /**
     * Returns the synthesis parameter capabilities supported for [voiceName].
     *
     * @param voiceName Backend-specific voice identifier; defaults to the currently selected voice.
     * @return [VoiceCapabilities] indicating whether speed and pitch adjustments are honored.
     */
    fun voiceCapabilities(voiceName: String = this.voiceName): VoiceCapabilities = backend.voiceCapabilities(voiceName)

    /** The BCP-47 language code of the currently selected voice, or empty if none is available. */
    @Volatile
    var languageCode: String = ""
        private set

    /** The name of the currently selected voice, or empty if none is available. */
    @Volatile
    var voiceName: String = ""
        private set

    /** The currently active voice profile in [ConfigService.userSettings]. */
    private val activeProfile: ConfigService.Profile
        get() = ConfigService.userSettings.activeProfile

    @Volatile
    private var pitchValue: Double = activeProfile.pitch

    @Volatile
    private var speedValue: Double = activeProfile.speed

    /**
     * Voice pitch. Must be in the range `-20.0..20.0`. Assigning a new value persists the setting
     * to the active profile and logs the change.
     */
    var pitch: Double
        get() = pitchValue
        set(value) {
            validatePitch(value)
            pitchValue = value
            ConfigService.withSettingsLock { it.activeProfile.pitch = value }
            ConfigService.saveUserSettings()
            LOGGER.info("Set pitch to $pitchValue")
        }

    /**
     * Speaking rate multiplier. Must be in the range `0.25..4.0` (`1.0` is normal speed).
     * Assigning a new value persists the setting to the active profile and logs the change.
     */
    var speed: Double
        get() = speedValue
        set(value) {
            validateSpeed(value)
            speedValue = value
            ConfigService.withSettingsLock { it.activeProfile.speed = value }
            ConfigService.saveUserSettings()
            LOGGER.info("Set speed to $speedValue")
        }

    /** The preferred sample rate (in hertz) sent to backends that support requesting one. */
    var sampleRateHz: Int = DEFAULT_SAMPLE_RATE
        private set

    private val voicesLock = Any()

    @Volatile
    private var allVoicesCache: List<Voice>? = null

    /**
     * Returns every voice supported by the backend, fetching and caching the list on first access.
     */
    private fun getAllVoices(): List<Voice> {
        allVoicesCache?.let { cached ->
            LOGGER.debug("Using cached all voices for ${backend.id}")
            return cached
        }
        return synchronized(voicesLock) {
            allVoicesCache?.let { cached ->
                LOGGER.debug("Using cached all voices for ${backend.id}")
                return@synchronized cached
            }
            LOGGER.debug("Fetching all voices from ${backend.id}...")
            backend.listVoices().also { allVoicesCache = it }
        }
    }

    init {
        val (profile, preferred) =
            ConfigService.withSettingsLock { settings ->
                val current = settings.activeProfile
                current to preferredSelectionFor(current)
            }
        reconcileSelection(getAllVoices(), profile, preferred, onlyPersistIfChanged = true)
    }

    /**
     * Refreshes in-memory pitch, speed, and voice selection from the currently active profile
     * using the cached voice list without refetching voices or writing unchanged values to disk.
     *
     * Captures the target profile once so a concurrent profile switch cannot redirect fallback
     * persistence to the newly active profile. Persists only if the captured profile's preferred
     * voice is unavailable and falls back to another voice in the cache.
     */
    fun syncFromActiveProfile() {
        val (profile, preferred) =
            ConfigService.withSettingsLock { settings ->
                val current = settings.activeProfile
                pitchValue = current.pitch
                speedValue = current.speed
                current to preferredSelectionFor(current)
            }
        reconcileSelection(getAllVoices(), profile, preferred, onlyPersistIfChanged = true)
    }

    /**
     * Clears the cached voice list and reloads it from the active backend, preserving the current
     * voice if it still exists or falling back to the first available voice.
     *
     * When [expectedProfileId] is supplied and no longer matches the active profile, the cached
     * voice list is still refreshed, and the stale service's in-memory voice is never written to
     * the newly active profile. When [reconcileActiveIfMissing] is `true` (for example after
     * deleting a local model), the newly active profile is reconciled using its own saved voice
     * only if that voice is no longer present in the refreshed list.
     *
     * @param expectedProfileId Optional profile id guard; when non-null and no longer active,
     *   skips applying the stale service's in-memory voice to the new profile.
     * @param reconcileActiveIfMissing When `true`, also reconciles the currently active profile
     *   if its own saved voice for this backend is missing from the refreshed voice list.
     */
    fun refreshVoices(
        expectedProfileId: String? = null,
        reconcileActiveIfMissing: Boolean = false,
    ) {
        val target =
            ConfigService.withSettingsLock { settings ->
                if (expectedProfileId != null && settings.activeProfileId != expectedProfileId) {
                    return@withSettingsLock null
                }
                val active = settings.activeProfile
                val preferred =
                    if (languageCode.isNotBlank() && voiceName.isNotBlank()) {
                        VoiceSelection(languageCode, voiceName)
                    } else {
                        preferredSelectionFor(active)
                    }
                active to preferred
            }
        val voices =
            synchronized(voicesLock) {
                allVoicesCache = null
                LOGGER.debug("Fetching all voices from ${backend.id}...")
                backend.listVoices().also { allVoicesCache = it }
            }
        if (target != null) {
            reconcileSelection(voices, target.first, target.second, onlyPersistIfChanged = true)
            if (reconcileActiveIfMissing) {
                val activeIdNow = ConfigService.withSettingsLock { it.activeProfileId }
                if (activeIdNow != target.first.id) {
                    reconcileActiveProfileIfVoiceMissing(voices)
                }
            }
            return
        }
        if (reconcileActiveIfMissing) {
            reconcileActiveProfileIfVoiceMissing(voices)
        }
    }

    /**
     * Reconciles the currently active profile using its own saved selection if that voice is
     * missing from [voices] and the profile uses this service's backend.
     */
    private fun reconcileActiveProfileIfVoiceMissing(voices: List<Voice>) {
        val (active, preferred) =
            ConfigService.withSettingsLock { settings ->
                val current = settings.activeProfile
                current to preferredSelectionFor(current)
            }
        if (active.backend != backend.id) return
        if (preferred != null && resolveInitialVoice(voices, preferred) == preferred) return
        reconcileSelection(voices, active, preferred, onlyPersistIfChanged = true)
    }

    /**
     * Returns the distinct list of BCP-47 language codes supported by the available voices.
     *
     * @return a deduplicated list of language codes.
     */
    fun getLanguages(): List<String> = distinctLanguageCodes(getAllVoices())

    /**
     * Selects the voice to use for synthesis.
     *
     * The voice must exist for the given [languageCode]; otherwise an [IllegalArgumentException]
     * is thrown. The selection is persisted to user settings under the active backend id.
     * When [expectedProfileId] is supplied, the selection is skipped if the active profile has
     * changed before the lock is acquired.
     *
     * @param languageCode BCP-47 language code; defaults to the currently selected one.
     * @param voiceName Name of the voice; defaults to the currently selected one.
     * @param expectedProfileId Optional profile id guard; when non-null and no longer active,
     *   the call returns without modifying any profile.
     * @throws IllegalArgumentException if [voiceName] is not available for [languageCode].
     */
    fun selectVoice(
        languageCode: String = this.languageCode,
        voiceName: String = this.voiceName,
        expectedProfileId: String? = null,
    ) {
        LOGGER.debug("Attempting to select voice for backend=${backend.id}, language=$languageCode, voiceName=$voiceName")
        val targetProfile =
            ConfigService.withSettingsLock { settings ->
                if (expectedProfileId != null && settings.activeProfileId != expectedProfileId) {
                    return@withSettingsLock null
                }
                settings.activeProfile
            } ?: return
        val listVoices = fetchListVoices(languageCode)
        val voice = findVoiceByName(listVoices, voiceName)
        require(voice != null) { "Can't find $voiceName in $languageCode" }

        applyAndPersistSelection(VoiceSelection(languageCode, voiceName), targetProfile)
        LOGGER.info("Selected voice $voiceName (${backend.id})")
    }

    /**
     * Synthesizes the given [text] into raw LINEAR16 PCM audio paired with its sample rate.
     *
     * @param text The text to synthesize.
     * @return synthesized PCM bytes and their actual sample rate in hertz.
     * @throws TtsApiException if the backend fails to synthesize audio.
     * @throws java.io.IOException if a network or local process I/O error occurs.
     */
    fun synthesize(text: String): SynthesizedAudio {
        LOGGER.debug("Synthesizing speech via ${backend.id}... text=$text")
        val request =
            SynthesisRequest(
                text = text,
                languageCode = languageCode,
                voiceName = voiceName,
                speed = speed,
                pitch = pitch,
                sampleRateHz = sampleRateHz,
            )
        return try {
            backend.synthesize(request)
        } finally {
            LOGGER.info("Synthesized speech for text=${text.take(min(15, text.length))}")
        }
    }

    /**
     * Returns the names of the voices available for the given [languageCode].
     *
     * @param languageCode BCP-47 language code; defaults to the currently selected language.
     * @return a list of voice names.
     */
    fun fetchListVoiceNames(languageCode: String = this.languageCode): List<String> = fetchListVoices(languageCode).map { it.name }

    /**
     * Returns the voices that support the given [languageCode], filtered from the cached voice list.
     *
     * @param languageCode BCP-47 language code; defaults to the currently selected language.
     * @return the list of matching [Voice]s.
     */
    fun fetchListVoices(languageCode: String = this.languageCode): List<Voice> = filterVoicesByLanguage(getAllVoices(), languageCode)

    /** Resolves and applies an initial or refreshed selection onto [targetProfile] without failing on empty lists. */
    private fun reconcileSelection(
        voices: List<Voice>,
        targetProfile: ConfigService.Profile,
        preferred: VoiceSelection?,
        onlyPersistIfChanged: Boolean = false,
    ) {
        val resolved = resolveInitialVoice(voices, preferred)
        if (resolved == null) {
            if (ConfigService.withSettingsLock { it.activeProfileId == targetProfile.id }) {
                languageCode = ""
                voiceName = ""
            }
            return
        }
        applyAndPersistSelection(resolved, targetProfile, onlyPersistIfChanged = onlyPersistIfChanged)
    }

    /** Returns the preferred voice selection stored on [profile] for this service's backend. */
    private fun preferredSelectionFor(profile: ConfigService.Profile): VoiceSelection? =
        profile.backendVoices[backend.id.name]
            ?: if (backend.id == profile.backend) {
                VoiceSelection(profile.languageCode, profile.voiceName)
            } else {
                null
            }

    /**
     * Persists [selection] onto [targetProfile] under this service's backend id and updates
     * in-memory fields only if [targetProfile] is still the active profile.
     */
    private fun applyAndPersistSelection(
        selection: VoiceSelection,
        targetProfile: ConfigService.Profile,
        onlyPersistIfChanged: Boolean = false,
    ) {
        var shouldSave = false
        ConfigService.withSettingsLock { settings ->
            if (settings.activeProfileId == targetProfile.id) {
                languageCode = selection.languageCode
                voiceName = selection.voiceName
            }
            val persistedTarget = settings.profiles.firstOrNull { it.id == targetProfile.id } ?: return@withSettingsLock
            val previous = persistedTarget.backendVoices[backend.id.name]
            val primaryUnchanged =
                backend.id != persistedTarget.backend ||
                    (persistedTarget.languageCode == selection.languageCode && persistedTarget.voiceName == selection.voiceName)
            val changed = previous != selection || !primaryUnchanged
            if (!onlyPersistIfChanged || changed) {
                persistedTarget.backendVoices[backend.id.name] = selection
                if (backend.id == persistedTarget.backend) {
                    persistedTarget.languageCode = selection.languageCode
                    persistedTarget.voiceName = selection.voiceName
                }
                shouldSave = true
            }
        }
        if (shouldSave) {
            ConfigService.saveUserSettings()
        }
    }
}

fun main() {
    val ttsService = TTSService()
    println(ttsService.fetchListVoices())
}
