package dev.botak.core.services

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [ConfigService].
 *
 * Covers:
 * - The [ConfigService.UserSettings] data contract (equality, copy, components).
 * - Typed read-only accessors ([ConfigService.getString], [ConfigService.getDouble],
 *   [ConfigService.getInt]) over the bundled `application.conf`.
 * - The save/load round-trip for persisted user settings, including pretty-printed JSON on disk.
 * - Default fallbacks when the settings file is missing.
 * - Default fallbacks (no throw) when the settings file contains invalid JSON.
 * - Fault tolerance of [ConfigService.saveUserSettings] when the target path is unwritable.
 *
 * To avoid corrupting the real production `settings.json`, each test redirects
 * [ConfigService.settingsFile] to a temporary file in [beforeTest] and restores the
 * original reference in [afterTest] (guarded by try/finally).
 *
 * Note on lifecycle: the shared `subprojects` build only places `kotlin("test")` on the test
 * compile classpath, so JUnit Jupiter's `@BeforeEach`/`@AfterEach`/`@TempDir` are not resolvable.
 * `kotlin.test.BeforeTest`/`AfterTest` (framework-agnostic, runs on the configured JUnit
 * Platform) are used instead, and the temporary directory is created/deleted manually.
 */
class ConfigServiceTest {
    /** Per-test temporary directory, created in [beforeTest] and deleted in [afterTest]. */
    private lateinit var tempDir: Path

    /** Snapshot of the real production settings file, restored in [afterTest]. */
    private lateinit var originalSettingsFile: File

    /** Snapshot of [ConfigService.userSettings] state, restored in [afterTest]. */
    private var originalActiveProfileId: String = ""
    private var originalProfiles: List<ConfigService.Profile> = emptyList()
    private var originalSubtitlesEnabled: Boolean = false
    private var originalGoogleApiKey: String = ""

    /** Shared mapper used to validate JSON written to disk. */
    private val objectMapper = ObjectMapper()

    /** Deep-copies a [ConfigService.Profile] for test isolation. */
    private fun copyProfile(p: ConfigService.Profile): ConfigService.Profile = p.copy(backendVoices = p.backendVoices.toMutableMap())

    /** Builds a [ConfigService.Profile] with convenient defaults for tests. */
    private fun profile(
        id: String = "p1",
        name: String = ConfigService.DEFAULT_PROFILE_NAME,
        backend: TtsBackendId = TtsBackendId.GOOGLE,
        languageCode: String = "id-ID",
        voiceName: String = "id-ID-Chirp3-HD-Kore",
        pitch: Double = 0.0,
        speed: Double = 1.0,
        volume: Float = 1.0f,
        backendVoices: MutableMap<String, VoiceSelection> = mutableMapOf(),
    ): ConfigService.Profile =
        ConfigService.Profile(
            id = id,
            name = name,
            backend = backend,
            languageCode = languageCode,
            voiceName = voiceName,
            pitch = pitch,
            speed = speed,
            volume = volume,
            backendVoices = backendVoices,
        )

    /** Asserts that [actual] matches the single-profile defaults declared in `application.conf`. */
    private fun assertDefaultSettings(actual: ConfigService.UserSettings) {
        assertEquals(1, actual.profiles.size)
        val defaultProfile = actual.profiles.single()
        assertEquals(defaultProfile.id, actual.activeProfileId)
        assertEquals(ConfigService.DEFAULT_PROFILE_NAME, defaultProfile.name)
        assertEquals(TtsBackendId.GOOGLE, defaultProfile.backend)
        assertEquals(ConfigService.getString("defaults.languageCode"), defaultProfile.languageCode)
        assertEquals(ConfigService.getString("defaults.voiceName"), defaultProfile.voiceName)
        assertEquals(ConfigService.getDouble("defaults.pitch"), defaultProfile.pitch)
        assertEquals(ConfigService.getDouble("defaults.speed"), defaultProfile.speed)
        assertEquals(ConfigService.getDouble("defaults.volume").toFloat(), defaultProfile.volume)
        assertFalse(actual.subtitlesEnabled)
        assertEquals("", actual.googleApiKey)
    }

    /**
     * Saves the production [ConfigService.settingsFile] reference and live settings snapshot,
     * creates a fresh temporary directory, and redirects [ConfigService.settingsFile] to a temp
     * file inside it so tests never touch real user data.
     */
    @BeforeTest
    fun beforeTest() {
        originalSettingsFile = ConfigService.settingsFile
        val live = ConfigService.userSettings
        originalActiveProfileId = live.activeProfileId
        originalProfiles = live.profiles.map(::copyProfile)
        originalSubtitlesEnabled = live.subtitlesEnabled
        originalGoogleApiKey = live.googleApiKey
        tempDir = Files.createTempDirectory("config-service-test").toAbsolutePath()
        val tempFile = Files.createTempFile(tempDir, "settings", ".json").toFile()
        // start from a clean slate: no leftover bytes from createTempFile
        tempFile.delete()
        ConfigService.settingsFile = tempFile
    }

    /**
     * Restores the original production [ConfigService.settingsFile] reference and live settings,
     * and deletes the temporary directory, even if a test failed mid-flight.
     */
    @AfterTest
    fun afterTest() {
        try {
            val live = ConfigService.userSettings
            live.profiles.clear()
            live.profiles.addAll(originalProfiles.map(::copyProfile))
            live.activeProfileId = originalActiveProfileId
            live.subtitlesEnabled = originalSubtitlesEnabled
            live.googleApiKey = originalGoogleApiKey
            ConfigService.settingsFile = originalSettingsFile
        } finally {
            // best-effort cleanup of the manual temp directory.
            tempDir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // UserSettings & Profile data class contract
    // ------------------------------------------------------------------

    /**
     * Two [ConfigService.UserSettings] instances built from identical field values should
     * be equal and share the same hash code.
     */
    @Test
    fun `UserSettings equal instances are equal`() {
        val a = ConfigService.UserSettings(activeProfileId = "p1", profiles = mutableListOf(profile()))
        val b = ConfigService.UserSettings(activeProfileId = "p1", profiles = mutableListOf(profile()))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    /**
     * Differing any single field should make two [ConfigService.UserSettings] instances
     * unequal.
     */
    @Test
    fun `UserSettings instances differ when a field differs`() {
        val base = ConfigService.UserSettings(activeProfileId = "p1", profiles = mutableListOf(profile()))
        assertFalse(base == base.copy(activeProfileId = "p2"), "differing activeProfileId should break equality")
        assertFalse(
            base == base.copy(profiles = mutableListOf(profile(voiceName = "en-US-Wavenet-D"))),
            "differing profile voiceName should break equality",
        )
        assertFalse(
            base == base.copy(profiles = mutableListOf(profile(pitch = 5.0))),
            "differing profile pitch should break equality",
        )
        assertFalse(
            base == base.copy(subtitlesEnabled = true),
            "differing subtitlesEnabled should break equality",
        )
        assertFalse(
            base == base.copy(googleApiKey = "key"),
            "differing googleApiKey should break equality",
        )
    }

    /** [ConfigService.UserSettings.copy] should produce an instance equal to the original. */
    @Test
    fun `UserSettings copy produces equal instance`() {
        val original = ConfigService.UserSettings(activeProfileId = "p1", profiles = mutableListOf(profile()))
        assertEquals(original, original.copy())
    }

    /** [ConfigService.UserSettings.activeProfile] falls back to the first profile when id is unknown. */
    @Test
    fun `activeProfile falls back to first profile when activeProfileId does not match`() {
        val first = profile(id = "first", name = "First")
        val second = profile(id = "second", name = "Second")
        val settings = ConfigService.UserSettings(activeProfileId = "missing", profiles = mutableListOf(first, second))
        assertEquals(first, settings.activeProfile)
    }

    /**
     * The data-class component functions should expose the constructor field values
     * positionally.
     */
    @Test
    fun `UserSettings componentN values match constructor args`() {
        val p = profile(id = "p1", name = "Work", languageCode = "en-US", voiceName = "en-US-Wavenet-D")
        val settings =
            ConfigService.UserSettings(
                activeProfileId = "p1",
                profiles = mutableListOf(p),
                subtitlesEnabled = true,
                googleApiKey = "abc",
            )
        assertEquals("p1", settings.component1())
        assertEquals(mutableListOf(p), settings.component2())
        assertEquals(true, settings.component3())
        assertEquals("abc", settings.component4())
    }

    // ------------------------------------------------------------------
    // Typed accessors over application.conf
    // ------------------------------------------------------------------

    /** The TTS API URL should match the value declared in `application.conf`. */
    @Test
    fun `getString returns tts api url`() {
        assertEquals(
            "https://texttospeech.googleapis.com",
            ConfigService.getString("ttsApiUrl"),
        )
    }

    /** The default voice name should match the value declared in `application.conf`. */
    @Test
    fun `getString returns default voice name`() {
        assertEquals("id-ID-Chirp3-HD-Kore", ConfigService.getString("defaults.voiceName"))
    }

    /** The default language code should match the value declared in `application.conf`. */
    @Test
    fun `getString returns default language code`() {
        assertEquals("id-ID", ConfigService.getString("defaults.languageCode"))
    }

    /** The default pitch should be `0.0`. */
    @Test
    fun `getDouble returns default pitch`() {
        assertEquals(0.0, ConfigService.getDouble("defaults.pitch"))
    }

    /** The default speed should be `1.0`. */
    @Test
    fun `getDouble returns default speed`() {
        assertEquals(1.0, ConfigService.getDouble("defaults.speed"))
    }

    /** The default volume should be `1.0`. */
    @Test
    fun `getDouble returns default volume`() {
        assertEquals(1.0, ConfigService.getDouble("defaults.volume"))
    }

    /** The default sample rate should be `24000`. */
    @Test
    fun `getInt returns default sample rate`() {
        assertEquals(24000, ConfigService.getInt("defaults.sampleRate"))
    }

    /** Requesting a key that does not exist in the config should throw. */
    @Test
    fun `getString throws for missing key`() {
        assertFailsWith<Exception> {
            ConfigService.getString("nonexistent.key")
        }
    }

    // ------------------------------------------------------------------
    // saveUserSettings / loadUserSettings round-trip
    // ------------------------------------------------------------------

    /**
     * Saving then loading should reproduce multiple [ConfigService.Profile] entries and global
     * settings exactly, while omitting `@JsonIgnore` `activeProfile` and legacy top-level fields.
     */
    @Test
    fun `saveUserSettings then loadUserSettings round-trips multi-profile json cleanly`() {
        val p1 =
            profile(
                id = "id-1",
                name = "Cloud ID",
                backend = TtsBackendId.GOOGLE,
                languageCode = "id-ID",
                voiceName = "id-ID-Wavenet-D",
                pitch = 10.0,
                speed = 1.0,
                volume = 1.5f,
                backendVoices = mutableMapOf("GOOGLE" to VoiceSelection("id-ID", "id-ID-Wavenet-D")),
            )
        val p2 =
            profile(
                id = "id-2",
                name = "Local Piper",
                backend = TtsBackendId.PIPER,
                languageCode = "en-US",
                voiceName = "en_US-lessac-medium",
                pitch = -2.0,
                speed = 1.25,
                volume = 0.75f,
                backendVoices = mutableMapOf("PIPER" to VoiceSelection("en-US", "en_US-lessac-medium")),
            )
        val live = ConfigService.userSettings
        live.profiles.clear()
        live.profiles.addAll(listOf(p1, p2))
        live.activeProfileId = p2.id
        live.subtitlesEnabled = true
        live.googleApiKey = "test-key"

        ConfigService.saveUserSettings()

        val file = ConfigService.settingsFile
        assertTrue(file.exists(), "settings file should have been created by saveUserSettings")

        val tree = objectMapper.readTree(file)
        assertFalse(tree.has("activeProfile"), "activeProfile must be omitted via @JsonIgnore")
        listOf("languageCode", "voiceName", "pitch", "speed", "volume", "backend", "backendVoices").forEach { legacyKey ->
            assertFalse(tree.has(legacyKey), "legacy top-level field '$legacyKey' must not be written")
        }
        assertEquals("id-2", tree["activeProfileId"].asText())
        assertEquals(2, tree["profiles"].size())

        val reloaded = ConfigService.loadUserSettings()
        assertEquals(live, reloaded)
    }

    // ------------------------------------------------------------------
    // loadUserSettings default fallbacks
    // ------------------------------------------------------------------

    /**
     * When the settings file does not exist, [ConfigService.loadUserSettings] should
     * return a single Default profile built from `application.conf`.
     */
    @Test
    fun `loadUserSettings returns defaults when file is missing`() {
        val missingFile = tempDir.resolve("does-not-exist.json").toFile()
        assertFalse(missingFile.exists())
        ConfigService.settingsFile = missingFile

        assertDefaultSettings(ConfigService.loadUserSettings())
    }

    /**
     * When the settings file contains invalid JSON, [ConfigService.loadUserSettings]
     * should swallow the parse error and return the `application.conf` defaults rather
     * than throwing.
     */
    @Test
    fun `loadUserSettings returns defaults when file has invalid json`() {
        val garbageFile = Files.createTempFile(tempDir, "garbage", ".json").toFile()
        garbageFile.writeText("{ this is :: not valid json !!!")
        ConfigService.settingsFile = garbageFile

        assertDefaultSettings(ConfigService.loadUserSettings())
    }

    /** Missing or unknown `activeProfileId` falls back to the first parsed profile. */
    @Test
    fun `loadUserSettings falls back to first profile when activeProfileId does not match`() {
        ConfigService.settingsFile.writeText(
            """
            {
              "activeProfileId": "nonexistent",
              "profiles": [
                {"id": "first", "name": "First", "languageCode": "id-ID", "voiceName": "id-ID-Wavenet-D",
                 "pitch": 0.0, "speed": 1.0, "volume": 1.0},
                {"id": "second", "name": "Second", "languageCode": "en-US", "voiceName": "en-US-Wavenet-D",
                 "pitch": 2.0, "speed": 1.2, "volume": 0.8}
              ]
            }
            """.trimIndent(),
        )
        val loaded = ConfigService.loadUserSettings()
        assertEquals("first", loaded.activeProfileId)
        assertEquals("First", loaded.activeProfile.name)
    }

    /** Empty or non-array `profiles` and blank profile ids/names fall back to defaults. */
    @Test
    fun `loadUserSettings rejects empty profiles or blank id or name`() {
        listOf(
            """{"profiles": []}""",
            """{"profiles": {}}""",
            """
            {"profiles": [{"id": " ", "name": "Valid", "languageCode": "en-US", "voiceName": "v",
                           "pitch": 0, "speed": 1, "volume": 1}]}
            """.trimIndent(),
            """
            {"profiles": [{"id": "p1", "name": " ", "languageCode": "en-US", "voiceName": "v",
                           "pitch": 0, "speed": 1, "volume": 1}]}
            """.trimIndent(),
        ).forEach { badJson ->
            ConfigService.settingsFile.writeText(badJson)
            assertDefaultSettings(ConfigService.loadUserSettings())
        }
    }

    /** Out-of-range pitch, speed, and volume values are clamped on load. */
    @Test
    fun `loadUserSettings clamps out-of-range pitch speed and volume`() {
        ConfigService.settingsFile.writeText(
            """
            {
              "activeProfileId": "p1",
              "profiles": [
                {"id": "p1", "name": "Extreme", "languageCode": "en-US", "voiceName": "en-US-Wavenet-D",
                 "pitch": 99.0, "speed": 0.01, "volume": 5.0},
                {"id": "p2", "name": "Low", "languageCode": "en-US", "voiceName": "en-US-Wavenet-D",
                 "pitch": -99.0, "speed": 20.0, "volume": -1.0}
              ]
            }
            """.trimIndent(),
        )
        val loaded = ConfigService.loadUserSettings()
        assertEquals(20.0, loaded.profiles[0].pitch)
        assertEquals(0.25, loaded.profiles[0].speed)
        assertEquals(2.0f, loaded.profiles[0].volume)
        assertEquals(-20.0, loaded.profiles[1].pitch)
        assertEquals(4.0, loaded.profiles[1].speed)
        assertEquals(0.0f, loaded.profiles[1].volume)
    }

    // ------------------------------------------------------------------
    // saveUserSettings fault tolerance
    // ------------------------------------------------------------------

    /**
     * [ConfigService.saveUserSettings] should not throw when the target path's parent
     * directory does not exist (Jackson would fail to create the file, and the catch
     * block should swallow the error).
     */
    @Test
    fun `saveUserSettings does not throw when parent dir does not exist`() {
        val unreachable = tempDir.resolve("no-such-dir").resolve("settings.json").toFile()
        assertFalse(unreachable.parentFile.exists())
        ConfigService.settingsFile = unreachable

        // must not throw — fault is logged and swallowed internally
        ConfigService.saveUserSettings()

        // the file should not have been created since the parent is missing
        assertFalse(unreachable.exists())
    }

    // ------------------------------------------------------------------
    // Speaker playback settings
    // ------------------------------------------------------------------

    /** Speaker playback is disabled by default when the settings file is missing. */
    @Test
    fun `loadUserSettings defaults speakerPlaybackEnabled to false when file is missing`() {
        assertFalse(ConfigService.loadUserSettings().speakerPlaybackEnabled)
    }

    /** A settings JSON without `speakerPlaybackEnabled` defaults it to `false`. */
    @Test
    fun `settings json missing speakerPlaybackEnabled defaults to false`() {
        ConfigService.settingsFile.writeText(
            """{"languageCode":"en-US","voiceName":"en-US-Wavenet-D","pitch":0.0,"speed":1.0,"volume":1.0}""",
        )
        assertFalse(ConfigService.loadUserSettings().speakerPlaybackEnabled)
    }

    /** The speaker playback flag survives a save/load round-trip when enabled. */
    @Test
    fun `speakerPlaybackEnabled round-trips true through save and load`() {
        val original = ConfigService.userSettings.speakerPlaybackEnabled
        try {
            ConfigService.userSettings.speakerPlaybackEnabled = true
            ConfigService.saveUserSettings()

            assertTrue(ConfigService.loadUserSettings().speakerPlaybackEnabled)
        } finally {
            ConfigService.userSettings.speakerPlaybackEnabled = original
        }
    }

    // ------------------------------------------------------------------
    // Legacy migration & global settings
    // ------------------------------------------------------------------

    /** Subtitles are disabled by default when the settings file is missing. */
    @Test
    fun `loadUserSettings defaults subtitlesEnabled to false when file is missing`() {
        assertEquals(false, ConfigService.loadUserSettings().subtitlesEnabled)
    }

    /** The subtitles flag survives a save/load round-trip. */
    @Test
    fun `subtitlesEnabled round-trips through save and load`() {
        ConfigService.userSettings.subtitlesEnabled = true
        ConfigService.saveUserSettings()

        assertEquals(true, ConfigService.loadUserSettings().subtitlesEnabled)
    }

    /** A legacy flat JSON migrates all fields into a single Default profile while keeping globals. */
    @Test
    fun `legacy flat settings json migrates into Default profile`() {
        ConfigService.settingsFile.writeText(
            """
            {
              "languageCode": "id-ID",
              "voiceName": "id-ID-Wavenet-D",
              "pitch": 10.0,
              "speed": 1.15,
              "volume": 1.5,
              "backend": "PIPER",
              "backendVoices": {"PIPER": {"languageCode": "id-ID", "voiceName": "id_ID-news_tts-medium"}},
              "googleApiKey": "legacy-key",
              "subtitlesEnabled": true
            }
            """.trimIndent(),
        )
        val loaded = ConfigService.loadUserSettings()
        assertEquals(1, loaded.profiles.size)
        val migrated = loaded.activeProfile
        assertEquals(migrated.id, loaded.activeProfileId)
        assertEquals(ConfigService.DEFAULT_PROFILE_NAME, migrated.name)
        assertEquals("id-ID", migrated.languageCode)
        assertEquals("id-ID-Wavenet-D", migrated.voiceName)
        assertEquals(10.0, migrated.pitch)
        assertEquals(1.15, migrated.speed)
        assertEquals(1.5f, migrated.volume)
        assertEquals(TtsBackendId.PIPER, migrated.backend)
        assertEquals(VoiceSelection("id-ID", "id_ID-news_tts-medium"), migrated.backendVoices["PIPER"])
        assertEquals(VoiceSelection("id-ID", "id-ID-Wavenet-D"), migrated.backendVoices["GOOGLE"])
        assertEquals("legacy-key", loaded.googleApiKey)
        assertTrue(loaded.subtitlesEnabled)
    }

    /** A settings JSON without any subtitle field deserializes with subtitles disabled. */
    @Test
    fun `settings json missing subtitle fields deserializes with defaults`() {
        ConfigService.settingsFile.writeText(
            """{"languageCode":"en-US","voiceName":"en-US-Wavenet-D","pitch":0.0,"speed":1.0,"volume":1.0}""",
        )
        assertEquals(false, ConfigService.loadUserSettings().subtitlesEnabled)
    }

    /**
     * A settings JSON written by a version that showed subtitles in a window keeps its on/off
     * choice through the legacy `subtitleWindowEnabled` flag, and its window bounds are ignored.
     */
    @Test
    fun `legacy subtitle window settings carry over the enabled flag`() {
        ConfigService.settingsFile.writeText(
            """
            {"languageCode":"en-US","voiceName":"en-US-Wavenet-D","pitch":0.0,"speed":1.0,"volume":1.0,
             "subtitleWindowEnabled":true,"subtitleWindowX":100,"subtitleWindowY":null,
             "subtitleWindowWidth":800,"subtitleWindowHeight":250}
            """.trimIndent(),
        )
        val loaded = ConfigService.loadUserSettings()
        assertEquals(true, loaded.subtitlesEnabled)
        assertEquals("en-US-Wavenet-D", loaded.activeProfile.voiceName)
    }

    /** The new `subtitlesEnabled` flag wins over the legacy one when both are present. */
    @Test
    fun `subtitlesEnabled takes precedence over the legacy flag`() {
        ConfigService.settingsFile.writeText(
            """
            {"languageCode":"en-US","voiceName":"en-US-Wavenet-D","pitch":0.0,"speed":1.0,"volume":1.0,
             "subtitlesEnabled":false,"subtitleWindowEnabled":true}
            """.trimIndent(),
        )
        assertEquals(false, ConfigService.loadUserSettings().subtitlesEnabled)
    }

    /** Legacy settings JSON without backend fields defaults to Google Cloud and preserves its voice. */
    @Test
    fun `settings json missing backend fields defaults to google`() {
        ConfigService.settingsFile.writeText(
            """{"languageCode":"id-ID","voiceName":"id-ID-Chirp3-HD-Kore","pitch":0.0,"speed":1.0,"volume":1.0}""",
        )
        val loaded = ConfigService.loadUserSettings()
        assertEquals(TtsBackendId.GOOGLE, loaded.activeProfile.backend)
        assertEquals(
            VoiceSelection("id-ID", "id-ID-Chirp3-HD-Kore"),
            loaded.activeProfile.backendVoices[TtsBackendId.GOOGLE.name],
        )
        assertEquals("", loaded.googleApiKey)
    }

    /** Google Cloud API key round-trips through save and load. */
    @Test
    fun `googleApiKey round-trips through save and load`() {
        ConfigService.userSettings.googleApiKey = "test-api-key"
        ConfigService.saveUserSettings()

        assertEquals("test-api-key", ConfigService.loadUserSettings().googleApiKey)
    }

    /** Concurrent profile deletions and saves keep settings.json valid and consistent. */
    @Test
    fun `concurrent profile mutations and saves never corrupt settings file`() {
        val live = ConfigService.userSettings
        ConfigService.withSettingsLock {
            it.profiles.clear()
            val anchor = profile(id = "anchor", name = "Anchor")
            it.profiles.add(anchor)
            it.activeProfileId = anchor.id
            repeat(8) { i ->
                val p = profile(id = "p-$i", name = "Profile $i")
                it.profiles.add(p)
            }
        }
        ConfigService.saveUserSettings()

        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val mutator =
            Thread {
                try {
                    repeat(8) { i ->
                        ConfigService.deleteProfile("p-$i")
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        val saver =
            Thread {
                try {
                    repeat(40) {
                        ConfigService.saveUserSettings()
                        val raw = ConfigService.settingsFile.readText()
                        // Every observed on-disk version must be valid JSON.
                        objectMapper.readTree(raw)
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }

        mutator.start()
        saver.start()
        mutator.join()
        saver.join()

        assertTrue(errors.isEmpty(), "Unexpected concurrent errors: $errors")
        val reloaded = ConfigService.loadUserSettings()
        assertEquals(1, reloaded.profiles.size)
        assertEquals("anchor", reloaded.activeProfileId)
        assertEquals(listOf("anchor"), live.profiles.map { it.id })
    }

    /** Saved settings file is restricted to owner read/write on POSIX filesystems. */
    @Test
    fun `saveUserSettings restricts file permissions to owner on posix`() {
        if (Files.getFileAttributeView(tempDir, PosixFileAttributeView::class.java) == null) return

        ConfigService.saveUserSettings()

        val permissions = Files.getPosixFilePermissions(ConfigService.settingsFile.toPath())
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            permissions,
        )
    }

    /** String formatting redacts a non-empty Google Cloud API key. */
    @Test
    fun `UserSettings toString redacts googleApiKey`() {
        val withKey =
            ConfigService.UserSettings(
                activeProfileId = "p1",
                profiles = mutableListOf(profile()),
                googleApiKey = "secret-key-value",
            )
        assertFalse(withKey.toString().contains("secret-key-value"))
        assertTrue(withKey.toString().contains("<redacted>"))
    }

    // ------------------------------------------------------------------
    // Profile CRUD operations
    // ------------------------------------------------------------------

    /** `createProfile` trims name, deep-copies `backendVoices`, activates by default, and persists. */
    @Test
    fun `createProfile deep copies backendVoices and activates by default`() {
        val live = ConfigService.userSettings
        val source =
            profile(
                id = "src",
                name = "Source",
                pitch = 10.0,
                speed = 1.1,
                volume = 1.5f,
                backendVoices = mutableMapOf("GOOGLE" to VoiceSelection("id-ID", "id-ID-Wavenet-D")),
            )
        live.profiles.clear()
        live.profiles.add(source)
        live.activeProfileId = source.id

        val created = ConfigService.createProfile("  Second  ")
        assertEquals("Second", created.name)
        assertEquals(created.id, live.activeProfileId)
        assertEquals(10.0, created.pitch)
        assertEquals(1.1, created.speed)
        assertEquals(1.5f, created.volume)
        assertEquals(source.backendVoices, created.backendVoices)

        // Mutating created's backendVoices must not affect source.
        created.backendVoices["GOOGLE"] = VoiceSelection("en-US", "en-US-Wavenet-D")
        assertEquals(VoiceSelection("id-ID", "id-ID-Wavenet-D"), source.backendVoices["GOOGLE"])

        // Reloading from disk preserves both profiles.
        val reloaded = ConfigService.loadUserSettings()
        assertEquals(2, reloaded.profiles.size)
        assertEquals(created.id, reloaded.activeProfileId)
    }

    /** `createProfile` supports creating an inactive profile and rejects blank or duplicate names. */
    @Test
    fun `createProfile validates names and respects activate false`() {
        val live = ConfigService.userSettings
        val first = profile(id = "first", name = "Default")
        live.profiles.clear()
        live.profiles.add(first)
        live.activeProfileId = first.id

        val inactive = ConfigService.createProfile("Alt", activate = false)
        assertEquals(first.id, live.activeProfileId)
        assertEquals(inactive.id, live.profiles.last().id)

        assertFailsWith<IllegalArgumentException> { ConfigService.createProfile("   ") }
        assertFailsWith<IllegalArgumentException> { ConfigService.createProfile("default") }
    }

    /** `renameProfile` keeps id, trims name, allows same-profile case change, and rejects conflicts. */
    @Test
    fun `renameProfile validates and preserves id`() {
        val live = ConfigService.userSettings
        val first = profile(id = "first", name = "Default")
        val second = profile(id = "second", name = "Streaming")
        live.profiles.clear()
        live.profiles.addAll(listOf(first, second))
        live.activeProfileId = first.id

        val renamed = ConfigService.renameProfile("first", "  default  ")
        assertEquals("first", renamed.id)
        assertEquals("default", renamed.name)

        assertFailsWith<IllegalArgumentException> { ConfigService.renameProfile("missing", "New") }
        assertFailsWith<IllegalArgumentException> { ConfigService.renameProfile("first", "   ") }
        assertFailsWith<IllegalArgumentException> { ConfigService.renameProfile("first", "STREAMING") }
        assertEquals("default", ConfigService.loadUserSettings().profiles.first().name)
    }

    /** `deleteProfile` enforces at least one remaining profile and updates active profile cleanly. */
    @Test
    fun `deleteProfile handles active inactive unknown and last remaining profile`() {
        val live = ConfigService.userSettings
        val first = profile(id = "p1", name = "One")
        val second = profile(id = "p2", name = "Two")
        val third = profile(id = "p3", name = "Three")
        live.profiles.clear()
        live.profiles.addAll(listOf(first, second, third))
        live.activeProfileId = "p2"

        // Deleting inactive keeps current active profile.
        val afterInactive = ConfigService.deleteProfile("p3")
        assertEquals("p2", afterInactive.id)
        assertEquals(listOf("p1", "p2"), live.profiles.map { it.id })

        // Deleting active switches to first remaining profile.
        val afterActive = ConfigService.deleteProfile("p2")
        assertEquals("p1", afterActive.id)
        assertEquals("p1", live.activeProfileId)

        // Unknown id and last remaining profile are rejected.
        assertFailsWith<IllegalArgumentException> { ConfigService.deleteProfile("missing") }
        assertFailsWith<IllegalArgumentException> { ConfigService.deleteProfile("p1") }
    }

    /** `setActiveProfile` switches active profile and rejects unknown ids. */
    @Test
    fun `setActiveProfile switches and rejects unknown id`() {
        val live = ConfigService.userSettings
        val first = profile(id = "p1", name = "One")
        val second = profile(id = "p2", name = "Two")
        live.profiles.clear()
        live.profiles.addAll(listOf(first, second))
        live.activeProfileId = "p1"

        val active = ConfigService.setActiveProfile("p2")
        assertEquals("p2", active.id)
        assertEquals("p2", live.activeProfileId)
        assertEquals("p2", ConfigService.loadUserSettings().activeProfileId)

        assertFailsWith<IllegalArgumentException> { ConfigService.setActiveProfile("unknown") }
    }
}
