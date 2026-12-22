package dev.botak.core.services

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for [PiperManager] and [PiperTtsBackend].
 */
class PiperManagerTest {
    private lateinit var tempDir: Path
    private lateinit var server: MockWebServer

    @BeforeTest
    fun beforeTest() {
        tempDir = Files.createTempDirectory("piper-manager-test")
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun afterTest() {
        server.shutdown()
        tempDir.toFile().deleteRecursively()
    }

    private fun manager(): PiperManager =
        PiperManager(
            rootDir = tempDir.toFile(),
            httpClient = OkHttpClient(),
            packageSpec = "piper-tts>=1.9,<2",
            voicesBaseUrl = server.url("/voices").toString().trimEnd('/'),
            voicesCatalogUrl = server.url("/voices.json").toString(),
        )

    private fun installFakeVoice(
        mgr: PiperManager,
        key: String = "id_ID-news_tts-medium",
        sampleRateHz: Int = 22050,
    ) {
        mgr.voicesDir.mkdirs()
        File(mgr.voicesDir, "$key.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(mgr.voicesDir, "$key.onnx.json")
            .writeText("""{"audio":{"sample_rate":$sampleRateHz},"language":{"code":"id_ID"}}""")
    }

    private fun installFakePythonScript(
        mgr: PiperManager,
        scriptBody: String,
    ) {
        val binPython = File(mgr.venvDir, "bin/python")
        binPython.parentFile.mkdirs()
        binPython.writeText("#!/bin/sh\n$scriptBody\n")
        binPython.setExecutable(true)
        File(mgr.venvDir, ".piper-tts-installed").writeText("piper-tts>=1.9,<2\n")
    }

    @Test
    fun `venvPythonCandidates and systemPythonCandidates match platform layout`() {
        val venv = File("/tmp/piper-venv")
        assertEquals(
            listOf(File(venv, "Scripts/python.exe")),
            PiperManager.venvPythonCandidates(venv, "Windows 11"),
        )
        assertEquals(
            listOf(File(venv, "bin/python"), File(venv, "bin/python3")),
            PiperManager.venvPythonCandidates(venv, "Linux"),
        )
        assertEquals(listOf("py", "-3"), PiperManager.systemPythonCandidates("Windows 11").first())
        assertEquals(listOf("python3"), PiperManager.systemPythonCandidates("Linux").first())
    }

    @Test
    fun `runtimePython returns executable only when marker matches packageSpec and binary exists`() {
        val mgr = manager()
        assertFalse(mgr.isRuntimeInstalled())
        assertNull(mgr.runtimePython("Linux"))

        val binPython = File(mgr.venvDir, "bin/python")
        binPython.parentFile.mkdirs()
        binPython.writeText("#!/bin/sh\n")
        assertNull(mgr.runtimePython("Linux"))

        File(mgr.venvDir, ".piper-tts-installed").writeText("piper-tts>=1.5,<2\n")
        assertNull(mgr.runtimePython("Linux"))

        File(mgr.venvDir, ".piper-tts-installed").writeText("piper-tts>=1.9,<2\n")
        assertEquals(binPython, mgr.runtimePython("Linux"))
    }

    @Test
    fun `parseVoicesCatalog normalizes language codes and sums onnx and json sizes`() {
        val json =
            """
            {
              "id_ID-news_tts-medium": {
                "key": "id_ID-news_tts-medium",
                "name": "news_tts",
                "language": {
                  "code": "id_ID",
                  "name_english": "Indonesian",
                  "country_english": "Indonesia"
                },
                "audio": { "sample_rate": 22050, "quality": "medium" },
                "files": {
                  "id/id_ID/news_tts/medium/id_ID-news_tts-medium.onnx": { "size_bytes": 63000000 },
                  "id/id_ID/news_tts/medium/id_ID-news_tts-medium.onnx.json": { "size_bytes": 5000 },
                  "id/id_ID/news_tts/medium/MODEL_CARD": { "size_bytes": 300 }
                }
              },
              "incomplete": {
                "key": "incomplete",
                "name": "broken",
                "language": { "code": "en_US" },
                "files": { "en/broken.onnx": { "size_bytes": 100 } }
              }
            }
            """.trimIndent()

        val parsed = PiperManager.parseVoicesCatalog(json)
        assertEquals(1, parsed.size)
        val entry = parsed.single()
        assertEquals("id_ID-news_tts-medium", entry.key)
        assertEquals("id-ID", entry.languageCode)
        assertEquals("Indonesian - Indonesia", entry.languageDisplay)
        assertEquals(22050, entry.sampleRateHz)
        assertEquals(63005000L, entry.sizeBytes)
        assertEquals("id/id_ID/news_tts/medium/id_ID-news_tts-medium.onnx", entry.onnxPath)
        assertEquals("id/id_ID/news_tts/medium/id_ID-news_tts-medium.onnx.json", entry.configPath)
    }

    @Test
    fun `downloadVoice stores onnx and config files, lists them, and deleteVoice removes them`() =
        runBlocking {
            val mgr = manager()
            val configJson = """{"audio":{"sample_rate":22050},"language":{"code":"id_ID"}}"""
            server.enqueue(MockResponse().setBody("fake-onnx-bytes"))
            server.enqueue(MockResponse().setBody(configJson))

            val info =
                PiperVoiceInfo(
                    key = "id_ID-news_tts-medium",
                    name = "news_tts",
                    languageCode = "id-ID",
                    languageDisplay = "Indonesian - Indonesia",
                    quality = "medium",
                    sampleRateHz = 22050,
                    onnxPath = "id/id_ID/news_tts/medium/id_ID-news_tts-medium.onnx",
                    configPath = "id/id_ID/news_tts/medium/id_ID-news_tts-medium.onnx.json",
                    sizeBytes = 15L + configJson.length,
                )

            mgr.downloadVoice(info)

            val installed = mgr.listInstalledVoices()
            assertEquals(1, installed.size)
            assertEquals("id_ID-news_tts-medium", installed.single().key)
            assertEquals("id-ID", installed.single().languageCode)
            assertEquals(22050, installed.single().sampleRateHz)
            assertNotNull(mgr.findInstalledVoice("id_ID-news_tts-medium"))

            assertTrue(mgr.deleteVoice("id_ID-news_tts-medium"))
            assertTrue(mgr.listInstalledVoices().isEmpty())
            assertNull(mgr.findInstalledVoice("id_ID-news_tts-medium"))
        }

    @Test
    fun `downloadVoice rejects unsafe keys and leaves no files on failure`() =
        runBlocking {
            val mgr = manager()
            val unsafe =
                PiperVoiceInfo(
                    key = "../escape",
                    name = "bad",
                    languageCode = "en-US",
                    languageDisplay = "English",
                    quality = "low",
                    sampleRateHz = 16000,
                    onnxPath = "a.onnx",
                    configPath = "a.onnx.json",
                    sizeBytes = 10,
                )
            assertFailsWith<IllegalArgumentException> { mgr.downloadVoice(unsafe) }
            assertFailsWith<IllegalArgumentException> { mgr.downloadVoice(unsafe.copy(key = "en:bad")) }
            assertFailsWith<IllegalArgumentException> { mgr.downloadVoice(unsafe.copy(key = ".")) }

            server.enqueue(MockResponse().setResponseCode(500))
            val valid = unsafe.copy(key = "en_US-test-low")
            assertFailsWith<RuntimeException> { mgr.downloadVoice(valid) }
            assertFalse(File(mgr.voicesDir, "en_US-test-low.onnx").exists())
            assertFalse(File(mgr.voicesDir, "en_US-test-low.onnx.part").exists())
        }

    @Test
    fun `PiperTtsBackend formatLengthScale inverts speed using dot decimal`() {
        assertEquals("1.0000", PiperTtsBackend.formatLengthScale(1.0))
        assertEquals("0.5000", PiperTtsBackend.formatLengthScale(2.0))
        assertEquals("2.0000", PiperTtsBackend.formatLengthScale(0.5))
        assertEquals("4.0000", PiperTtsBackend.formatLengthScale(0.1))
        assertEquals("0.2500", PiperTtsBackend.formatLengthScale(9.0))
    }

    @Test
    fun `PiperTtsBackend reports clear error when runtime is missing`() {
        val backend = PiperTtsBackend(manager())
        val ex =
            assertFailsWith<TtsApiException> {
                backend.synthesize(SynthesisRequest("halo", "id-ID", "id_ID-news_tts-medium", 1.0, 0.0, 22050))
            }
        assertEquals("RUNTIME_MISSING", ex.status)
    }

    @Test
    fun `PiperTtsBackend runs subprocess with expected flags and UTF-8 stdin`() {
        if (System.getProperty("os.name").lowercase().contains("win")) return
        val mgr = manager()
        installFakeVoice(mgr, sampleRateHz = 22050)
        val argsFile = File(tempDir.toFile(), "args.txt")
        val stdinFile = File(tempDir.toFile(), "stdin.txt")
        installFakePythonScript(
            mgr,
            """
            printf '%s\n' "${'$'}@" > "${argsFile.absolutePath}"
            cat > "${stdinFile.absolutePath}"
            printf '\001\002\003\004'
            """.trimIndent(),
        )

        val backend = PiperTtsBackend(mgr)
        val audio = backend.synthesize(SynthesisRequest("halo dunia é", "id-ID", "id_ID-news_tts-medium", 2.0, 0.0, 24000))

        assertEquals(22050, audio.sampleRateHz)
        assertEquals(listOf<Byte>(1, 2, 3, 4), audio.pcmBytes.toList())
        assertEquals("halo dunia é\n", stdinFile.readText(Charsets.UTF_8))
        val args = argsFile.readLines()
        assertTrue(args.contains("piper_tts"))
        assertTrue(args.contains("--length-scale"))
        assertEquals("0.5000", args[args.indexOf("--length-scale") + 1])
        assertTrue(args.contains("--output-raw"))
    }

    @Test
    fun `PiperTtsBackend maps nonzero exit, empty audio, and timeout to TtsApiException`() {
        if (System.getProperty("os.name").lowercase().contains("win")) return
        val mgr = manager()
        installFakeVoice(mgr)

        installFakePythonScript(mgr, "echo 'boom stderr' >&2; exit 2")
        val err =
            assertFailsWith<TtsApiException> {
                PiperTtsBackend(mgr).synthesize(SynthesisRequest("halo", "id-ID", "id_ID-news_tts-medium", 1.0, 0.0, 22050))
            }
        assertEquals("PROCESS_ERROR", err.status)
        assertTrue(err.message!!.contains("boom stderr"))

        installFakePythonScript(mgr, "exit 0")
        val empty =
            assertFailsWith<TtsApiException> {
                PiperTtsBackend(mgr).synthesize(SynthesisRequest("halo", "id-ID", "id_ID-news_tts-medium", 1.0, 0.0, 22050))
            }
        assertEquals("EMPTY_AUDIO", empty.status)

        installFakePythonScript(mgr, "sleep 5")
        val timeout =
            assertFailsWith<TtsApiException> {
                PiperTtsBackend(mgr, timeoutSeconds = 1L)
                    .synthesize(SynthesisRequest("halo", "id-ID", "id_ID-news_tts-medium", 1.0, 0.0, 22050))
            }
        assertEquals("TIMEOUT", timeout.status)
    }

    @Test
    fun `parseVoicesCatalog counts only the selected onnx and json files`() {
        val json =
            """
            {
              "en_US-dup-low": {
                "key": "en_US-dup-low",
                "name": "dup",
                "language": { "code": "en_US" },
                "audio": { "sample_rate": 16000, "quality": "low" },
                "files": {
                  "en/first.onnx": { "size_bytes": 100 },
                  "en/second.onnx": { "size_bytes": 999 },
                  "en/first.onnx.json": { "size_bytes": 25 },
                  "en/second.onnx.json": { "size_bytes": 888 }
                }
              }
            }
            """.trimIndent()
        val entry = PiperManager.parseVoicesCatalog(json).single()
        assertEquals("en/first.onnx", entry.onnxPath)
        assertEquals("en/first.onnx.json", entry.configPath)
        assertEquals(125L, entry.sizeBytes)
    }
}
