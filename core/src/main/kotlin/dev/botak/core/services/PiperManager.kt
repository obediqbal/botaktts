package dev.botak.core.services

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Metadata for a voice model listed in the remote Piper `voices.json` catalog.
 *
 * @property key Unique voice key (e.g. `"id_ID-news_tts-medium"`).
 * @property name Short voice speaker/dataset name (e.g. `"news_tts"`).
 * @property languageCode Normalized BCP-47 language code with hyphens (e.g. `"id-ID"`).
 * @property languageDisplay Human-readable language and region label from the catalog.
 * @property quality Model quality tier (e.g. `"low"`, `"medium"`, `"high"`).
 * @property sampleRateHz Output audio sample rate in hertz (e.g. `22050`).
 * @property onnxPath Repository-relative path to the `.onnx` model weights file.
 * @property configPath Repository-relative path to the `.onnx.json` model config file.
 * @property sizeBytes Combined download size of the `.onnx` and `.onnx.json` files in bytes.
 */
data class PiperVoiceInfo(
    val key: String,
    val name: String,
    val languageCode: String,
    val languageDisplay: String,
    val quality: String,
    val sampleRateHz: Int,
    val onnxPath: String,
    val configPath: String,
    val sizeBytes: Long,
)

/**
 * A Piper voice model currently installed on local disk.
 *
 * @property key Unique voice key (e.g. `"id_ID-news_tts-medium"`).
 * @property languageCode Normalized BCP-47 language code (e.g. `"id-ID"`).
 * @property sampleRateHz Output audio sample rate read from the model's `.onnx.json`.
 * @property modelFile Local path to the `.onnx` model file.
 * @property configFile Local path to the `.onnx.json` config file.
 */
data class InstalledPiperVoice(
    val key: String,
    val languageCode: String,
    val sampleRateHz: Int,
    val modelFile: File,
    val configFile: File,
)

/**
 * Manages the on-demand local `OHF-Voice/piper1-gpl` (`piper-tts`) runtime and voice models under
 * [rootDir].
 *
 * `OHF-Voice/piper1-gpl` distributes releases as Python wheels (`piper-tts`) rather than standalone
 * C++ executables. The legacy `rhasspy/piper` 2023.11.14-2 binary rejects newer voice configs that
 * contain multi-codepoint `vowel_clusters` (such as `id_ID-news_tts-medium`). This manager installs
 * `piper-tts` into an isolated virtual environment at `<rootDir>/venv/` and downloads voice models
 * (`.onnx` and `.onnx.json`) from `rhasspy/piper-voices` into `<rootDir>/voices/`.
 *
 * @param rootDir Base directory holding `venv/` and `voices/`; defaults to [ConfigService.piperDir].
 * @param httpClient OkHttp client used for voice downloads and catalog fetches.
 * @param packageSpec Pip requirement specifier for `piper-tts` (defaults to `piper.packageSpec`).
 * @param voicesBaseUrl Base URL for voice file downloads without trailing slash.
 * @param voicesCatalogUrl Full URL of the remote `voices.json` catalog.
 */
class PiperManager(
    private val rootDir: File = ConfigService.piperDir,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val packageSpec: String = ConfigService.getString("piper.packageSpec"),
    private val voicesBaseUrl: String = ConfigService.getString("piper.voicesBaseUrl").trimEnd('/'),
    private val voicesCatalogUrl: String = ConfigService.getString("piper.voicesCatalogUrl"),
) {
    /** Isolated Python virtual environment holding `piper-tts`. */
    val venvDir: File
        get() = File(rootDir, "venv")

    /** Directory where downloaded `.onnx` and `.onnx.json` voice files live. */
    val voicesDir: File
        get() = File(rootDir, "voices")

    /** Marker written after `piper-tts` finishes installing so [isRuntimeInstalled] stays fast. */
    private val installedMarkerFile: File
        get() = File(venvDir, ".piper-tts-installed")

    /** Legacy `rhasspy/piper` binary directory cleaned up during [installRuntime]. */
    private val legacyRuntimeDir: File
        get() = File(rootDir, "runtime")

    @Volatile
    private var catalogCache: List<PiperVoiceInfo>? = null

    /**
     * Returns the Python executable inside [venvDir] when [packageSpec] is installed, or `null`
     * otherwise.
     */
    fun runtimePython(osName: String = System.getProperty("os.name")): File? {
        if (!installedMarkerFile.isFile) return null
        val installedSpec =
            try {
                installedMarkerFile.readText(Charsets.UTF_8).trim()
            } catch (_: IOException) {
                return null
            }
        if (installedSpec != packageSpec) return null
        return venvPythonCandidates(venvDir, osName).firstOrNull { it.isFile }
    }

    /** Returns `true` when the `piper-tts` virtual environment is installed locally. */
    fun isRuntimeInstalled(): Boolean = runtimePython() != null

    /**
     * Returns all locally installed voices that have both a `.onnx` file and a matching
     * `.onnx.json` config file in [voicesDir], sorted by voice key.
     */
    fun listInstalledVoices(): List<InstalledPiperVoice> {
        val dir = voicesDir
        if (!dir.isDirectory) return emptyList()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".onnx") } ?: return emptyList()
        return files
            .mapNotNull { modelFile ->
                val key = modelFile.name.removeSuffix(".onnx")
                val configFile = File(dir, "$key.onnx.json")
                if (!configFile.isFile) return@mapNotNull null
                val (languageCode, sampleRateHz) = readModelMetadata(configFile, key)
                InstalledPiperVoice(
                    key = key,
                    languageCode = languageCode,
                    sampleRateHz = sampleRateHz,
                    modelFile = modelFile,
                    configFile = configFile,
                )
            }.sortedBy { it.key }
    }

    /**
     * Looks up a locally installed voice by [key].
     *
     * @return the matching [InstalledPiperVoice], or `null` if not installed.
     */
    fun findInstalledVoice(key: String): InstalledPiperVoice? {
        if (!isSafeVoiceKey(key)) return null
        val modelFile = File(voicesDir, "$key.onnx")
        val configFile = File(voicesDir, "$key.onnx.json")
        if (!modelFile.isFile || !configFile.isFile) return null
        val (languageCode, sampleRateHz) = readModelMetadata(configFile, key)
        return InstalledPiperVoice(
            key = key,
            languageCode = languageCode,
            sampleRateHz = sampleRateHz,
            modelFile = modelFile,
            configFile = configFile,
        )
    }

    /**
     * Deletes the `.onnx` and `.onnx.json` files for [key] if present.
     *
     * @return `true` if at least one file was deleted.
     */
    fun deleteVoice(key: String): Boolean {
        if (!isSafeVoiceKey(key)) return false
        val modelDeleted = File(voicesDir, "$key.onnx").let { it.exists() && it.delete() }
        val configDeleted = File(voicesDir, "$key.onnx.json").let { it.exists() && it.delete() }
        return modelDeleted || configDeleted
    }

    /**
     * Fetches and caches the remote Piper voice catalog from [voicesCatalogUrl].
     *
     * @param forceRefresh When `true`, bypasses the in-memory cache and refetches from the network.
     * @return available voice entries sorted by language, name, and quality.
     * @throws IOException if the HTTP request or JSON read fails.
     * @throws RuntimeException if the server returns a non-2xx status.
     */
    suspend fun fetchVoiceCatalog(forceRefresh: Boolean = false): List<PiperVoiceInfo> =
        withContext(Dispatchers.IO) {
            if (!forceRefresh) {
                catalogCache?.let { return@withContext it }
            }
            val request = Request.Builder().url(voicesCatalogUrl).get().build()
            val call = httpClient.newCall(request)
            val registration =
                coroutineContext.job.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw RuntimeException("Failed to fetch Piper voice catalog: HTTP ${response.code}")
                    }
                    val body = response.body?.string() ?: throw RuntimeException("Empty Piper voice catalog response")
                    parseVoicesCatalog(body).also { catalogCache = it }
                }
            } catch (e: IOException) {
                ensureActive()
                throw e
            } finally {
                registration.dispose()
            }
        }

    /**
     * Creates (or refreshes) the isolated Python virtual environment at [venvDir] and installs
     * [packageSpec] from PyPI (the official `OHF-Voice/piper1-gpl` distribution).
     *
     * @param onStatus Receives human-readable progress messages as installation advances.
     * @throws RuntimeException if Python 3 is not installed or venv/pip installation fails.
     */
    suspend fun installRuntime(onStatus: (String) -> Unit = {}) =
        withContext(Dispatchers.IO) {
            val pythonCmd =
                findSystemPython()
                    ?: throw RuntimeException(
                        "Python 3 was not found on PATH. Install Python 3.9+ and try again.",
                    )
            ensureDir(rootDir)
            if (legacyRuntimeDir.exists()) {
                legacyRuntimeDir.deleteRecursively()
            }

            ensureActive()
            val venvPython = venvPythonCandidates(venvDir).firstOrNull { it.isFile }
            if (venvPython == null) {
                onStatus("Creating Piper Python environment…")
                runChecked(
                    command = pythonCmd + listOf("-m", "venv", venvDir.absolutePath),
                    errorPrefix = "Failed to create Python virtual environment",
                )
            }

            ensureActive()
            val resolvedVenvPython =
                venvPythonCandidates(venvDir).firstOrNull { it.isFile }
                    ?: throw RuntimeException("Virtual environment Python not found in ${venvDir.absolutePath}")

            onStatus("Installing $packageSpec…")
            installedMarkerFile.delete()
            runChecked(
                command =
                    listOf(
                        resolvedVenvPython.absolutePath,
                        "-m",
                        "pip",
                        "install",
                        "--disable-pip-version-check",
                        "--upgrade",
                        packageSpec,
                    ),
                errorPrefix = "Failed to install $packageSpec",
            )

            ensureActive()
            installedMarkerFile.writeText("$packageSpec\n")
            LOGGER.info("Installed $packageSpec into ${venvDir.absolutePath}")
        }

    /**
     * Downloads the `.onnx` weights and `.onnx.json` config for [voice] into [voicesDir].
     *
     * @param voice Catalog entry describing the remote paths and expected size.
     * @param onProgress Receives `(bytesDownloaded, totalBytes)` across both files.
     * @throws IllegalArgumentException if [voice.key] contains unsafe path characters.
     * @throws RuntimeException if either download fails or produces an empty file.
     */
    suspend fun downloadVoice(
        voice: PiperVoiceInfo,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        require(isSafeVoiceKey(voice.key)) { "Invalid Piper voice key: ${voice.key}" }
        ensureDir(voicesDir)

        val modelTarget = File(voicesDir, "${voice.key}.onnx")
        val configTarget = File(voicesDir, "${voice.key}.onnx.json")
        val modelPart = File(voicesDir, "${voice.key}.onnx.part")
        val configPart = File(voicesDir, "${voice.key}.onnx.json.part")
        val modelBackup = File(voicesDir, "${voice.key}.onnx.bak")
        val totalExpected = voice.sizeBytes.takeIf { it > 0 } ?: -1L

        try {
            val modelUrl = "$voicesBaseUrl/${voice.onnxPath.trimStart('/')}"
            val configUrl = "$voicesBaseUrl/${voice.configPath.trimStart('/')}"
            var downloadedBeforeConfig = 0L

            downloadToFile(modelUrl, modelPart) { bytes, fileTotal ->
                downloadedBeforeConfig = bytes
                val total = if (totalExpected > 0) totalExpected else fileTotal
                onProgress(bytes, total)
            }
            ensureActive()

            downloadToFile(configUrl, configPart) { bytes, _ ->
                onProgress(downloadedBeforeConfig + bytes, totalExpected)
            }
            ensureActive()

            if (modelPart.length() == 0L || configPart.length() == 0L) {
                throw RuntimeException("Downloaded Piper voice files were empty for ${voice.key}")
            }

            val hadExistingModel = modelTarget.exists()
            if (hadExistingModel) {
                moveReplacing(modelTarget, modelBackup)
            }
            try {
                moveReplacing(modelPart, modelTarget)
                moveReplacing(configPart, configTarget)
            } catch (e: Exception) {
                if (hadExistingModel && modelBackup.exists()) {
                    try {
                        moveReplacing(modelBackup, modelTarget)
                    } catch (rollbackError: Exception) {
                        LOGGER.warn("Failed to restore previous Piper model ${modelTarget.absolutePath}", rollbackError)
                    }
                } else {
                    modelTarget.delete()
                }
                throw e
            }
            LOGGER.info("Installed Piper voice ${voice.key} at ${modelTarget.absolutePath}")
        } finally {
            modelPart.delete()
            configPart.delete()
            modelBackup.delete()
        }
    }

    /** Streams [url] into [target], wiring coroutine cancellation to OkHttp and throttling progress. */
    private suspend fun downloadToFile(
        url: String,
        target: File,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit,
    ) {
        val request = Request.Builder().url(url).get().build()
        val call = httpClient.newCall(request)
        val registration =
            coroutineContext.job.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw RuntimeException("Download failed (HTTP ${response.code}) for $url")
                }
                val body = response.body ?: throw RuntimeException("Empty download body for $url")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var downloaded = 0L
                        var lastReport = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                                onProgress(downloaded, total)
                                lastReport = now
                            }
                        }
                        onProgress(downloaded, total)
                    }
                }
            }
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            throw e
        } finally {
            registration.dispose()
        }
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger(PiperManager::class.java)
        private val MAPPER = ObjectMapper()
        private const val BUFFER_SIZE = 8192
        private const val PROGRESS_INTERVAL_MS = 100L
        private const val COMMAND_TIMEOUT_MINUTES = 10L
        private const val TAIL_LINES = 6
        private val SAFE_VOICE_KEY_REGEX = Regex("^[A-Za-z0-9._-]+$")
        internal const val DEFAULT_SAMPLE_RATE_HZ = 22050

        /** Builds the default OkHttp client with a raised read timeout for large model downloads. */
        private fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .readTimeout(60, TimeUnit.SECONDS)
                .build()

        /**
         * Returns candidate Python executable paths inside [venvDir] for [osName].
         */
        internal fun venvPythonCandidates(
            venvDir: File,
            osName: String = System.getProperty("os.name"),
        ): List<File> =
            if (osName.lowercase(Locale.ROOT).contains("win")) {
                listOf(File(venvDir, "Scripts/python.exe"))
            } else {
                listOf(File(venvDir, "bin/python"), File(venvDir, "bin/python3"))
            }

        /**
         * Returns the platform-ordered command prefixes tried when locating a system Python 3
         * interpreter.
         */
        internal fun systemPythonCandidates(osName: String = System.getProperty("os.name")): List<List<String>> =
            if (osName.lowercase(Locale.ROOT).contains("win")) {
                listOf(listOf("py", "-3"), listOf("python"), listOf("python3"))
            } else {
                listOf(listOf("python3"), listOf("python"))
            }

        /** Probes PATH for a working Python 3 interpreter (ignoring Windows Store stub aliases). */
        private fun findSystemPython(): List<String>? {
            for (candidate in systemPythonCandidates()) {
                val ok =
                    try {
                        val process =
                            ProcessBuilder(candidate + listOf("-c", "import sys; assert sys.version_info >= (3, 9)"))
                                .redirectErrorStream(true)
                                .start()
                        val finished = process.waitFor(10, TimeUnit.SECONDS)
                        if (!finished) {
                            process.destroyForcibly()
                            false
                        } else {
                            process.exitValue() == 0
                        }
                    } catch (_: Exception) {
                        false
                    }
                if (ok) return candidate
            }
            return null
        }

        /** Runs [command] interruptibly with a timeout, throwing a [RuntimeException] with trailing output on failure. */
        private suspend fun runChecked(
            command: List<String>,
            errorPrefix: String,
        ) = runInterruptible(Dispatchers.IO) {
            val process =
                ProcessBuilder(command)
                    .apply {
                        environment()["PYTHONUTF8"] = "1"
                        environment()["PYTHONIOENCODING"] = "utf-8"
                    }.redirectErrorStream(true)
                    .start()
            val tailLines = ArrayDeque<String>()
            val readerThread =
                Thread {
                    try {
                        process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            lines.forEach { line ->
                                synchronized(tailLines) {
                                    if (tailLines.size == TAIL_LINES) tailLines.removeFirst()
                                    tailLines.addLast(line)
                                }
                            }
                        }
                    } catch (_: IOException) {
                        // Stream closed when the process exits or is destroyed.
                    }
                }.apply {
                    isDaemon = true
                    name = "piper-cmd-output"
                    start()
                }
            try {
                val finished = process.waitFor(COMMAND_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                if (!finished) {
                    process.destroyForcibly()
                    throw RuntimeException("$errorPrefix: timed out after $COMMAND_TIMEOUT_MINUTES minutes")
                }
                readerThread.join(1000)
                val exitCode = process.exitValue()
                if (exitCode != 0) {
                    val tail = synchronized(tailLines) { tailLines.joinToString(" | ") }.trim()
                    val detail = tail.ifBlank { "exit code $exitCode" }
                    throw RuntimeException("$errorPrefix: $detail")
                }
            } catch (e: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw e
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
        }

        /**
         * Parses a Piper `voices.json` catalog payload into typed [PiperVoiceInfo] entries.
         *
         * Normalizes underscore language codes (e.g. `id_ID`) to BCP-47 hyphenated form (`id-ID`)
         * and skips entries missing either an `.onnx` or `.onnx.json` path.
         *
         * @param json Raw JSON string from `voices.json`.
         * @return parsed voice entries sorted by language code, name, and quality.
         */
        internal fun parseVoicesCatalog(json: String): List<PiperVoiceInfo> {
            val root = MAPPER.readTree(json)
            if (!root.isObject) return emptyList()

            val result = mutableListOf<PiperVoiceInfo>()
            root.properties().forEach { (fallbackKey, node) ->
                val key = node.path("key").takeIf { it.isTextual }?.asText() ?: fallbackKey
                if (!isSafeVoiceKey(key)) return@forEach

                val name = node.path("name").takeIf { it.isTextual }?.asText() ?: key
                val languageNode = node.path("language")
                val rawCode = languageNode.path("code").takeIf { it.isTextual }?.asText() ?: return@forEach
                val languageCode = normalizeLanguageCode(rawCode)
                val langEnglish = languageNode.path("name_english").takeIf { it.isTextual }?.asText().orEmpty()
                val countryEnglish = languageNode.path("country_english").takeIf { it.isTextual }?.asText().orEmpty()
                val languageDisplay =
                    listOf(langEnglish, countryEnglish)
                        .filter { it.isNotBlank() }
                        .joinToString(" - ")
                        .ifBlank { languageCode }

                val audioNode = node.path("audio")
                val quality = audioNode.path("quality").takeIf { it.isTextual }?.asText() ?: "unknown"
                val sampleRate =
                    audioNode.path("sample_rate").takeIf { it.isIntegralNumber }?.asInt()
                        ?: DEFAULT_SAMPLE_RATE_HZ

                val filesNode = node.path("files")
                if (!filesNode.isObject) return@forEach
                var onnxPath: String? = null
                var onnxSize = 0L
                var configPath: String? = null
                var configSize = 0L

                filesNode.properties().forEach { (path, meta) ->
                    when {
                        onnxPath == null && path.endsWith(".onnx") -> {
                            onnxPath = path
                            onnxSize = meta.path("size_bytes").asLong(0L)
                        }
                        configPath == null && path.endsWith(".onnx.json") -> {
                            configPath = path
                            configSize = meta.path("size_bytes").asLong(0L)
                        }
                    }
                }

                val selectedOnnx = onnxPath
                val selectedConfig = configPath
                if (selectedOnnx != null && selectedConfig != null) {
                    result.add(
                        PiperVoiceInfo(
                            key = key,
                            name = name,
                            languageCode = languageCode,
                            languageDisplay = languageDisplay,
                            quality = quality,
                            sampleRateHz = sampleRate,
                            onnxPath = selectedOnnx,
                            configPath = selectedConfig,
                            sizeBytes = onnxSize + configSize,
                        ),
                    )
                }
            }

            return result.sortedWith(compareBy({ it.languageCode }, { it.name }, { it.quality }))
        }

        /**
         * Reads `(languageCode, sampleRateHz)` from a downloaded voice's `.onnx.json` config file,
         * falling back to the prefix of [fallbackKey] and [DEFAULT_SAMPLE_RATE_HZ] if absent.
         */
        internal fun readModelMetadata(
            configFile: File,
            fallbackKey: String,
        ): Pair<String, Int> {
            val fallbackLang = normalizeLanguageCode(fallbackKey.substringBefore('-', fallbackKey))
            return try {
                val root = MAPPER.readTree(configFile)
                val rawCode = root.path("language").path("code").takeIf { it.isTextual }?.asText()
                val lang = if (!rawCode.isNullOrBlank()) normalizeLanguageCode(rawCode) else fallbackLang
                val rate =
                    root.path("audio").path("sample_rate").takeIf { it.isIntegralNumber }?.asInt()
                        ?: DEFAULT_SAMPLE_RATE_HZ
                lang to rate
            } catch (e: Exception) {
                LOGGER.warn("Failed to parse Piper voice metadata from ${configFile.absolutePath}", e)
                fallbackLang to DEFAULT_SAMPLE_RATE_HZ
            }
        }

        /** Normalizes underscore-separated locale codes (e.g. `id_ID`) to BCP-47 form (`id-ID`). */
        internal fun normalizeLanguageCode(rawCode: String): String = rawCode.trim().replace('_', '-')

        /** Returns `true` when [key] contains only safe filename characters and is not `.` or `..`. */
        internal fun isSafeVoiceKey(key: String): Boolean =
            key != "." &&
                key != ".." &&
                SAFE_VOICE_KEY_REGEX.matches(key)

        /** Creates [dir] (and any missing parents), throwing if the directory cannot be created. */
        private fun ensureDir(dir: File) {
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                throw IOException("Failed to create directory: ${dir.absolutePath}")
            }
        }

        /** Moves [source] to [target], replacing [target] when it already exists. */
        private fun moveReplacing(
            source: File,
            target: File,
        ) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
