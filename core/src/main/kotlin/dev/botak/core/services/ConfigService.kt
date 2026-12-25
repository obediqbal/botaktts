package dev.botak.core.services

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * Central configuration provider for the BotakTTS application.
 *
 * Responsibilities:
 * - Resolves the platform-specific application data directory where user settings are stored.
 * - Loads and persists user-editable settings ([userSettings]) as JSON.
 * - Exposes typed accessors ([getString], [getDouble], [getInt]) over the bundled
 *   `application.conf` reference configuration.
 *
 * The application data directory is created on first access:
 * - Windows: `%LOCALAPPDATA%\Botak TTS\`
 * - macOS: `~/Library/Application Support/Botak TTS/`
 * - Linux: `~/.config/botak-tts/`
 */
object ConfigService {
    private val LOGGER by lazy { LoggerFactory.getLogger(ConfigService::class.java) }
    private val objectMapper = ObjectMapper()
    private val OWNER_READ_WRITE = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    private val settingsLock = Any()
    private val fileWriteLock = Any()

    /** Display name assigned to the default profile created on first launch or legacy migration. */
    const val DEFAULT_PROFILE_NAME = "Default"

    private const val MIN_PITCH = -20.0
    private const val MAX_PITCH = 20.0
    private const val MIN_SPEED = 0.25
    private const val MAX_SPEED = 4.0
    private const val MIN_VOLUME = 0.0f
    private const val MAX_VOLUME = 2.0f

    // App data directory management
    private val appDataDir: String by lazy {
        val os = System.getProperty("os.name").lowercase()
        val homeDir = System.getProperty("user.home")
        val appDataPath =
            when {
                os.contains("win") -> Paths.get(homeDir, "AppData", "Local", "Botak TTS").toString()
                os.contains("mac") -> Paths.get(homeDir, "Library", "Application Support", "Botak TTS").toString()
                else -> Paths.get(homeDir, ".config", "botak-tts").toString()
            }

        val dir = File(appDataPath)
        if (!dir.exists()) {
            dir.mkdirs()
            LOGGER.info("Created app data directory: $appDataPath")
        }
        appDataPath
    }

    /**
     * The JSON file that stores persisted user settings.
     *
     * Visibility is `internal var` so unit tests can redirect this to a temporary file
     * without touching the real production settings. Production code never reassigns it.
     */
    internal var settingsFile = File(appDataDir, "settings.json")

    /**
     * Root directory where the optional local Piper runtime and voice models are stored.
     *
     * Kept outside the application bundle so the distributable stays small until the user chooses
     * to download Piper from the settings window. Visibility is `internal var` for tests.
     */
    internal var piperDir = File(appDataDir, "piper")

    /** The loaded Typesafe (HOCON) reference configuration from `application.conf`. */
    val config = ConfigFactory.load()

    /** The currently active user settings, loaded from disk or defaults on startup. */
    val userSettings = loadUserSettings()

    /**
     * A named voice setup persisted inside [UserSettings.profiles].
     *
     * @property id Stable unique identifier for this profile.
     * @property name User-visible profile name (non-blank, unique ignoring case).
     * @property backend Selected speech synthesis backend. Defaults to [TtsBackendId.GOOGLE].
     * @property languageCode BCP-47 language code used for voice selection (e.g. `"en-US"`).
     * @property voiceName The active voice name (e.g. `"en-US-Wavenet-D"`).
     * @property pitch Voice pitch adjustment, in the range `-20.0..20.0`.
     * @property speed Speaking rate multiplier, in the range `0.25..4.0`.
     * @property volume Linear volume gain applied during playback, in the range `0.0..2.0`.
     * @property backendVoices Last selected language and voice keyed by [TtsBackendId.name] so
     *   switching backends restores each backend's previous voice choice within this profile.
     */
    data class Profile(
        val id: String,
        var name: String,
        var backend: TtsBackendId = TtsBackendId.GOOGLE,
        var languageCode: String,
        var voiceName: String,
        var pitch: Double = 0.0,
        var speed: Double = 1.0,
        var volume: Float = 1.0f,
        var backendVoices: MutableMap<String, VoiceSelection> = mutableMapOf(),
    )

    /**
     * User-editable TTS settings persisted across application restarts.
     *
     * Invariant: [profiles] is always non-empty and [activeProfileId] always matches an entry in
     * [profiles] (falling back to the first profile in [activeProfile] if temporarily mismatched).
     *
     * @property activeProfileId Identifier of the currently selected [Profile].
     * @property profiles Named voice profiles managed by the user.
     * @property subtitlesEnabled Whether the local subtitle page for OBS browser sources is served.
     *   Defaults to `false`. Global across all profiles.
     * @property googleApiKey User-supplied Google Cloud API key sent via `X-Goog-Api-Key`. Stored
     *   locally in `settings.json`; defaults to empty. Global across all profiles.
     * @property speakerPlaybackEnabled Whether spoken text is also played through the default
     *   system speakers while streaming to the virtual microphone. Defaults to `false`. Global
     *   across all profiles.
     */
    data class UserSettings(
        var activeProfileId: String,
        var profiles: MutableList<Profile>,
        var subtitlesEnabled: Boolean = false,
        var googleApiKey: String = "",
        var speakerPlaybackEnabled: Boolean = false,
    ) {
        /**
         * The currently active [Profile], falling back to the first profile if [activeProfileId]
         * does not match any entry in [profiles].
         */
        @get:JsonIgnore
        val activeProfile: Profile
            get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.first()

        /** Returns a string representation with [googleApiKey] redacted when set. */
        override fun toString(): String {
            val maskedKey = if (googleApiKey.isEmpty()) "" else "<redacted>"
            return "UserSettings(activeProfileId=$activeProfileId, profiles=$profiles, " +
                "subtitlesEnabled=$subtitlesEnabled, googleApiKey=$maskedKey, " +
                "speakerPlaybackEnabled=$speakerPlaybackEnabled)"
        }
    }

    /**
     * Runs [block] while holding the in-memory settings lock so profile reads and mutations do
     * not race with serialization snapshots.
     *
     * Lock ordering invariant: never call [saveUserSettings] from inside [block].
     *
     * @param block Action to run against [userSettings].
     * @return the value returned by [block].
     */
    internal fun <T> withSettingsLock(block: (UserSettings) -> T): T = synchronized(settingsLock) { block(userSettings) }

    /**
     * Creates a new voice profile by copying settings from [copyFrom], persists it, and optionally
     * activates it.
     *
     * @param name Display name for the new profile. Trimmed before validation; must be non-blank
     *   and unique ignoring case among existing profiles.
     * @param copyFrom Source profile whose voice, backend, pitch, speed, volume, and per-backend
     *   voice map are copied. Defaults to the currently active profile.
     * @param activate Whether to make the new profile active immediately. Defaults to `true`.
     * @return the newly created [Profile].
     * @throws IllegalArgumentException if [name] is blank or duplicates an existing profile name.
     */
    fun createProfile(
        name: String,
        copyFrom: Profile = userSettings.activeProfile,
        activate: Boolean = true,
    ): Profile {
        val profile =
            synchronized(settingsLock) {
                val trimmed = name.trim()
                require(trimmed.isNotEmpty()) { "Profile name cannot be blank" }
                require(userSettings.profiles.none { it.name.equals(trimmed, ignoreCase = true) }) {
                    "A profile named '$trimmed' already exists"
                }
                Profile(
                    id = UUID.randomUUID().toString(),
                    name = trimmed,
                    backend = copyFrom.backend,
                    languageCode = copyFrom.languageCode,
                    voiceName = copyFrom.voiceName,
                    pitch = copyFrom.pitch,
                    speed = copyFrom.speed,
                    volume = copyFrom.volume,
                    backendVoices = copyFrom.backendVoices.toMutableMap(),
                ).also {
                    userSettings.profiles.add(it)
                    if (activate) {
                        userSettings.activeProfileId = it.id
                    }
                }
            }
        saveUserSettings()
        return profile
    }

    /**
     * Renames the profile identified by [profileId] and persists the change.
     *
     * @param profileId Identifier of the profile to rename.
     * @param newName New display name. Trimmed before validation; must be non-blank and unique
     *   ignoring case among all other profiles.
     * @return the renamed [Profile].
     * @throws IllegalArgumentException if no profile matches [profileId], or if [newName] is
     *   blank or conflicts with another profile's name.
     */
    fun renameProfile(
        profileId: String,
        newName: String,
    ): Profile {
        val profile =
            synchronized(settingsLock) {
                val existing =
                    userSettings.profiles.firstOrNull { it.id == profileId }
                        ?: throw IllegalArgumentException("Profile not found: $profileId")
                val trimmed = newName.trim()
                require(trimmed.isNotEmpty()) { "Profile name cannot be blank" }
                require(userSettings.profiles.none { it.id != profileId && it.name.equals(trimmed, ignoreCase = true) }) {
                    "A profile named '$trimmed' already exists"
                }
                existing.name = trimmed
                existing
            }
        saveUserSettings()
        return profile
    }

    /**
     * Deletes the profile identified by [profileId] and persists the change.
     *
     * If the deleted profile was active, the active profile switches to the first remaining
     * profile. The last remaining profile cannot be deleted.
     *
     * @param profileId Identifier of the profile to delete.
     * @return the active [Profile] after deletion.
     * @throws IllegalArgumentException if only one profile remains or if no profile matches
     *   [profileId].
     */
    fun deleteProfile(profileId: String): Profile {
        val nextActive =
            synchronized(settingsLock) {
                require(userSettings.profiles.size > 1) { "Cannot delete the last remaining profile" }
                val index = userSettings.profiles.indexOfFirst { it.id == profileId }
                require(index >= 0) { "Profile not found: $profileId" }
                val wasActive = userSettings.activeProfileId == profileId
                userSettings.profiles.removeAt(index)
                if (wasActive) {
                    userSettings.activeProfileId = userSettings.profiles.first().id
                }
                userSettings.activeProfile
            }
        saveUserSettings()
        return nextActive
    }

    /**
     * Marks the profile identified by [profileId] as active and persists the change.
     *
     * @param profileId Identifier of the profile to activate.
     * @return the newly active [Profile].
     * @throws IllegalArgumentException if no profile matches [profileId].
     */
    fun setActiveProfile(profileId: String): Profile {
        val profile =
            synchronized(settingsLock) {
                val target =
                    userSettings.profiles.firstOrNull { it.id == profileId }
                        ?: throw IllegalArgumentException("Profile not found: $profileId")
                userSettings.activeProfileId = target.id
                target
            }
        saveUserSettings()
        return profile
    }

    /**
     * Sets the active profile's speech synthesis [backend] under the settings lock and persists
     * the change.
     *
     * @param backend Backend identifier to assign to the active profile.
     */
    fun setActiveProfileBackend(backend: TtsBackendId) {
        synchronized(settingsLock) {
            userSettings.activeProfile.backend = backend
        }
        saveUserSettings()
    }

    /** Builds a default [UserSettings] with a single [DEFAULT_PROFILE_NAME] profile from `application.conf`. */
    private fun defaultUserSettings(): UserSettings {
        val defaultProfile =
            Profile(
                id = UUID.randomUUID().toString(),
                name = DEFAULT_PROFILE_NAME,
                languageCode = getString("defaults.languageCode"),
                voiceName = getString("defaults.voiceName"),
                pitch = getDouble("defaults.pitch"),
                speed = getDouble("defaults.speed"),
                volume = getDouble("defaults.volume").toFloat(),
            )
        return UserSettings(
            activeProfileId = defaultProfile.id,
            profiles = mutableListOf(defaultProfile),
        )
    }

    /**
     * Loads the user settings from the settings file, falling back to the defaults defined in
     * `application.conf` when the file is missing or cannot be parsed.
     *
     * Visibility is `internal` so unit tests can exercise the load path directly.
     *
     * @return the loaded [UserSettings], or a default instance on any failure.
     */
    internal fun loadUserSettings(): UserSettings =
        try {
            if (settingsFile.exists()) {
                val settings = parseUserSettings(objectMapper.readTree(settingsFile))
                LOGGER.info("Loaded user settings from ${settingsFile.absolutePath}")
                settings
            } else {
                val defaults = defaultUserSettings()
                LOGGER.info("Using default settings")
                defaults
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to load user settings, using defaults: ${e.message}")
            defaultUserSettings()
        }

    /**
     * Builds [UserSettings] from the parsed settings JSON.
     *
     * In both formats, `subtitlesEnabled` falls back to the legacy `subtitleWindowEnabled` flag
     * and then to `false`. `backend` defaults to [TtsBackendId.GOOGLE] when absent or unrecognized.
     * `backendVoices` is optional and must be a JSON object when present; entries missing textual
     * `languageCode` or `voiceName` fields are skipped. `googleApiKey` defaults to `""`.
     * `speakerPlaybackEnabled` defaults to `false`. Unknown fields are ignored.
     *
     * @param root The root node of the settings JSON.
     * @return the settings described by [root].
     * @throws IllegalArgumentException if a required field is missing, blank, or has the wrong type.
     */
    private fun parseUserSettings(root: JsonNode): UserSettings {
        fun JsonNode.optionalField(name: String): JsonNode? = get(name)?.takeUnless { it.isNull }

        fun JsonNode.requiredField(name: String): JsonNode = requireNotNull(optionalField(name)) { "Settings are missing '$name'" }

        fun JsonNode.string(name: String): String {
            require(isTextual) { "Settings field '$name' must be a string" }
            return asText()
        }

        fun JsonNode.number(name: String): Double {
            require(isNumber) { "Settings field '$name' must be a number" }
            return asDouble()
        }

        fun JsonNode.boolean(name: String): Boolean {
            require(isBoolean) { "Settings field '$name' must be a boolean" }
            return asBoolean()
        }

        fun JsonNode.parseBackend(): TtsBackendId =
            optionalField("backend")?.let { TtsBackendId.fromNameOrDefault(it.string("backend")) }
                ?: TtsBackendId.GOOGLE

        fun JsonNode.parseBackendVoices(): MutableMap<String, VoiceSelection> {
            val voices = mutableMapOf<String, VoiceSelection>()
            optionalField("backendVoices")?.let { node ->
                require(node.isObject) { "Settings field 'backendVoices' must be an object" }
                node.properties().forEach { (key, value) ->
                    val lang = value.get("languageCode")?.takeIf { it.isTextual }?.asText()
                    val voice = value.get("voiceName")?.takeIf { it.isTextual }?.asText()
                    if (lang != null && voice != null) {
                        voices[key] = VoiceSelection(languageCode = lang, voiceName = voice)
                    }
                }
            }
            return voices
        }

        val subtitlesEnabled =
            root.optionalField("subtitlesEnabled")?.boolean("subtitlesEnabled")
                ?: root.optionalField("subtitleWindowEnabled")?.boolean("subtitleWindowEnabled")
                ?: false
        val googleApiKey = root.optionalField("googleApiKey")?.string("googleApiKey") ?: ""
        val speakerPlaybackEnabled = root.optionalField("speakerPlaybackEnabled")?.boolean("speakerPlaybackEnabled") ?: false

        val profilesNode = root.optionalField("profiles")
        if (profilesNode != null) {
            require(profilesNode.isArray && !profilesNode.isEmpty) { "Settings field 'profiles' must be a non-empty array" }
            val profiles =
                profilesNode
                    .map { node ->
                        require(node.isObject) { "Each profile entry must be an object" }
                        val id = node.requiredField("id").string("id")
                        val name = node.requiredField("name").string("name")
                        require(id.isNotBlank()) { "Profile field 'id' cannot be blank" }
                        require(name.isNotBlank()) { "Profile field 'name' cannot be blank" }
                        Profile(
                            id = id,
                            name = name,
                            backend = node.parseBackend(),
                            languageCode = node.requiredField("languageCode").string("languageCode"),
                            voiceName = node.requiredField("voiceName").string("voiceName"),
                            pitch = node.requiredField("pitch").number("pitch").coerceIn(MIN_PITCH, MAX_PITCH),
                            speed = node.requiredField("speed").number("speed").coerceIn(MIN_SPEED, MAX_SPEED),
                            volume =
                                node
                                    .requiredField("volume")
                                    .number("volume")
                                    .toFloat()
                                    .coerceIn(MIN_VOLUME, MAX_VOLUME),
                            backendVoices = node.parseBackendVoices(),
                        )
                    }.toMutableList()
            val requestedActiveId = root.optionalField("activeProfileId")?.string("activeProfileId")
            val activeProfileId = profiles.firstOrNull { it.id == requestedActiveId }?.id ?: profiles.first().id
            return UserSettings(
                activeProfileId = activeProfileId,
                profiles = profiles,
                subtitlesEnabled = subtitlesEnabled,
                googleApiKey = googleApiKey,
                speakerPlaybackEnabled = speakerPlaybackEnabled,
            )
        }

        // Legacy flat settings.json: migrate top-level voice settings into a single Default profile.
        val legacyLanguageCode = root.requiredField("languageCode").string("languageCode")
        val legacyVoiceName = root.requiredField("voiceName").string("voiceName")
        val migratedBackendVoices = root.parseBackendVoices()
        // In legacy flat settings, top-level languageCode/voiceName only updated for Google Cloud.
        // Preserve them under GOOGLE so loading Piper first does not erase the saved Google voice.
        if (!migratedBackendVoices.containsKey(TtsBackendId.GOOGLE.name)) {
            migratedBackendVoices[TtsBackendId.GOOGLE.name] =
                VoiceSelection(languageCode = legacyLanguageCode, voiceName = legacyVoiceName)
        }
        val migratedProfile =
            Profile(
                id = UUID.randomUUID().toString(),
                name = DEFAULT_PROFILE_NAME,
                backend = root.parseBackend(),
                languageCode = legacyLanguageCode,
                voiceName = legacyVoiceName,
                pitch = root.requiredField("pitch").number("pitch").coerceIn(MIN_PITCH, MAX_PITCH),
                speed = root.requiredField("speed").number("speed").coerceIn(MIN_SPEED, MAX_SPEED),
                volume =
                    root
                        .requiredField("volume")
                        .number("volume")
                        .toFloat()
                        .coerceIn(MIN_VOLUME, MAX_VOLUME),
                backendVoices = migratedBackendVoices,
            )
        return UserSettings(
            activeProfileId = migratedProfile.id,
            profiles = mutableListOf(migratedProfile),
            subtitlesEnabled = subtitlesEnabled,
            googleApiKey = googleApiKey,
            speakerPlaybackEnabled = speakerPlaybackEnabled,
        )
    }

    /**
     * Persists a snapshot of the current [userSettings] to the settings file as pretty-printed
     * JSON using an atomic temp-file replacement, and restricts file permissions to the current
     * owner where supported (since it may contain an API key).
     *
     * Serializes mutations and disk writes so concurrent profile changes cannot corrupt the file.
     * Failures are logged but not rethrown.
     */
    fun saveUserSettings() {
        var tempFile: File? = null
        try {
            synchronized(fileWriteLock) {
                val jsonBytes =
                    synchronized(settingsLock) {
                        objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(snapshotUserSettings())
                    }
                val targetPath = settingsFile.toPath()
                val parent = targetPath.parent ?: Paths.get(".").toAbsolutePath().normalize()
                val tempPath =
                    if (Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null) {
                        Files.createTempFile(parent, settingsFile.name, ".tmp", PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE))
                    } else {
                        Files.createTempFile(parent, settingsFile.name, ".tmp")
                    }
                val createdTemp = tempPath.toFile()
                tempFile = createdTemp
                Files.write(tempPath, jsonBytes)
                restrictToOwner(createdTemp)
                try {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
                }
                restrictToOwner(settingsFile)
                tempFile = null
                LOGGER.info("Saved user settings to ${settingsFile.absolutePath}")
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to save user settings: ${e.message}")
        } finally {
            tempFile?.let { file ->
                try {
                    Files.deleteIfExists(file.toPath())
                } catch (_: Exception) {
                    // Best-effort cleanup of temp file.
                }
            }
        }
    }

    /** Returns a deep copy of [userSettings] for thread-safe serialization. Caller must hold [settingsLock]. */
    private fun snapshotUserSettings(): UserSettings =
        userSettings.copy(
            profiles =
                userSettings.profiles
                    .map { it.copy(backendVoices = it.backendVoices.toMutableMap()) }
                    .toMutableList(),
        )

    /** Tightens [file] permissions so only the owning user can read or write it. */
    private fun restrictToOwner(file: File) {
        val path = file.toPath()
        if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null) {
            try {
                Files.setPosixFilePermissions(path, OWNER_READ_WRITE)
            } catch (e: Exception) {
                LOGGER.warn("Could not restrict permissions on ${file.absolutePath}: ${e.message}")
            }
            return
        }
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
    }

    /** Returns the string value at [key] from the reference configuration. */
    fun getString(key: String): String = config.getString(key)

    /** Returns the double value at [key] from the reference configuration. */
    fun getDouble(key: String): Double = config.getDouble(key)

    /** Returns the integer value at [key] from the reference configuration. */
    fun getInt(key: String): Int = config.getInt(key)
}
