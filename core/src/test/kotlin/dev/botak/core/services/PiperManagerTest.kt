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
            packageSpec = "piper-tts>=1.5,<2",
            voicesBaseUrl = server.url("/voices").toString().trimEnd('/'),
            voicesCatalogUrl = server.url("/voices.json").toString(),
        )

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
    fun `runtimePython returns executable only when marker and binary both exist`() {
        val mgr = manager()
        assertFalse(mgr.isRuntimeInstalled())
        assertNull(mgr.runtimePython("Linux"))

        val binPython = File(mgr.venvDir, "bin/python")
        binPython.parentFile.mkdirs()
        binPython.writeText("#!/bin/sh\n")
        assertNull(mgr.runtimePython("Linux"))

        File(mgr.venvDir, ".piper-tts-installed").writeText("piper-tts>=1.5,<2\n")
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
}
