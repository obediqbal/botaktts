package dev.botak.core.services

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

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
     * User-editable TTS settings persisted across application restarts.
     *
     * @property languageCode BCP-47 language code used for voice selection (e.g. `"en-US"`).
     * @property voiceName The active voice name (e.g. `"en-US-Wavenet-D"`).
     * @property pitch Voice pitch adjustment, in the range `-20.0..20.0`.
     * @property speed Speaking rate multiplier, in the range `0.25..4.0`.
     * @property volume Linear volume gain applied during playback, in the range `0.0..2.0`.
     * @property subtitlesEnabled Whether the local subtitle page for OBS browser sources is served.
     *   Defaults to `false`.
     * @property backend Selected speech synthesis backend. Defaults to [TtsBackendId.GOOGLE].
     * @property backendVoices Last selected language and voice keyed by [TtsBackendId.name] so
     *   switching backends restores each backend's previous voice choice.
     * @property googleApiKey User-supplied Google Cloud API key sent via `X-Goog-Api-Key`. Stored
     *   locally in `settings.json`; defaults to empty.
     * @property speakerPlaybackEnabled Whether spoken text is also played through the default
     *   system speakers while streaming to the virtual microphone. Defaults to `false`.
     */
    data class UserSettings(
        var languageCode: String,
        var voiceName: String,
        var pitch: Double,
        var speed: Double,
        var volume: Float,
        var subtitlesEnabled: Boolean = false,
        var backend: TtsBackendId = TtsBackendId.GOOGLE,
        var backendVoices: MutableMap<String, VoiceSelection> = mutableMapOf(),
        var googleApiKey: String = "",
        var speakerPlaybackEnabled: Boolean = false,
    ) {
        /** Returns a string representation with [googleApiKey] redacted when set. */
        override fun toString(): String {
            val maskedKey = if (googleApiKey.isEmpty()) "" else "<redacted>"
            return "UserSettings(languageCode=$languageCode, voiceName=$voiceName, pitch=$pitch, " +
                "speed=$speed, volume=$volume, subtitlesEnabled=$subtitlesEnabled, " +
                "backend=$backend, backendVoices=$backendVoices, googleApiKey=$maskedKey, " +
                "speakerPlaybackEnabled=$speakerPlaybackEnabled)"
        }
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
                val defaults =
                    UserSettings(
                        languageCode = getString("defaults.languageCode"),
                        voiceName = getString("defaults.voiceName"),
                        pitch = getDouble("defaults.pitch"),
                        speed = getDouble("defaults.speed"),
                        volume = getDouble("defaults.volume").toFloat(),
                    )
                LOGGER.info("Using default settings")
                defaults
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to load user settings, using defaults: ${e.message}")
            UserSettings(
                languageCode = getString("defaults.languageCode"),
                voiceName = getString("defaults.voiceName"),
                pitch = getDouble("defaults.pitch"),
                speed = getDouble("defaults.speed"),
                volume = getDouble("defaults.volume").toFloat(),
            )
        }

    /**
     * Builds [UserSettings] from the parsed settings JSON.
     *
     * `languageCode`, `voiceName`, `pitch`, `speed` and `volume` are required. `subtitlesEnabled`
     * is optional: when absent it falls back to the legacy `subtitleWindowEnabled` flag written by
     * versions that showed subtitles in a window, and then to `false`. `backend` is optional and
     * defaults to [TtsBackendId.GOOGLE] when absent or unrecognized. `backendVoices` is optional
     * and must be a JSON object when present; entries missing textual `languageCode` or `voiceName`
     * fields are skipped. `googleApiKey` is optional and defaults to `""` when absent.
     * `speakerPlaybackEnabled` is optional and defaults to `false` when absent. Unknown fields
     * (including the legacy subtitle window bounds) are ignored.
     *
     * @param root The root node of the settings JSON.
     * @return the settings described by [root].
     * @throws IllegalArgumentException if a required field is missing or a field has the wrong type.
     */
    private fun parseUserSettings(root: JsonNode): UserSettings {
        fun optional(name: String): JsonNode? = root.get(name)?.takeUnless { it.isNull }

        fun required(name: String): JsonNode = requireNotNull(optional(name)) { "Settings are missing '$name'" }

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

        val backend =
            optional("backend")?.let { TtsBackendId.fromNameOrDefault(it.string("backend")) }
                ?: TtsBackendId.GOOGLE
        val backendVoices = mutableMapOf<String, VoiceSelection>()
        optional("backendVoices")?.let { node ->
            require(node.isObject) { "Settings field 'backendVoices' must be an object" }
            node.properties().forEach { (key, value) ->
                val lang = value.get("languageCode")?.takeIf { it.isTextual }?.asText()
                val voice = value.get("voiceName")?.takeIf { it.isTextual }?.asText()
                if (lang != null && voice != null) {
                    backendVoices[key] = VoiceSelection(languageCode = lang, voiceName = voice)
                }
            }
        }

        return UserSettings(
            languageCode = required("languageCode").string("languageCode"),
            voiceName = required("voiceName").string("voiceName"),
            pitch = required("pitch").number("pitch"),
            speed = required("speed").number("speed"),
            volume = required("volume").number("volume").toFloat(),
            subtitlesEnabled =
                optional("subtitlesEnabled")?.boolean("subtitlesEnabled")
                    ?: optional("subtitleWindowEnabled")?.boolean("subtitleWindowEnabled")
                    ?: false,
            backend = backend,
            backendVoices = backendVoices,
            googleApiKey = optional("googleApiKey")?.string("googleApiKey") ?: "",
            speakerPlaybackEnabled = optional("speakerPlaybackEnabled")?.boolean("speakerPlaybackEnabled") ?: false,
        )
    }

    /**
     * Persists the current [userSettings] to the settings file as pretty-printed JSON and restricts
     * file permissions to the current owner where supported (since it may contain an API key).
     * Failures are logged but not rethrown.
     */
    fun saveUserSettings() {
        try {
            createRestrictedFileIfMissing(settingsFile)
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(settingsFile, userSettings)
            restrictToOwner(settingsFile)
            LOGGER.info("Saved user settings to ${settingsFile.absolutePath}")
        } catch (e: Exception) {
            LOGGER.error("Failed to save user settings: ${e.message}")
        }
    }

    /** Creates [file] with owner-only POSIX permissions when it does not yet exist and POSIX is supported. */
    private fun createRestrictedFileIfMissing(file: File) {
        val path = file.toPath()
        if (Files.exists(path)) return
        val parent = path.parent
        if (parent != null && Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE))
        }
    }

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
