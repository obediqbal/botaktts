package dev.botak.core.services

import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.concurrent.thread

/**
 * [TtsBackend] implementation that invokes `OHF-Voice/piper1-gpl` (`python -m piper_tts`) inside
 * the isolated virtual environment managed by [PiperManager].
 *
 * `piper_tts --output-raw` writes raw 16-bit signed little-endian mono PCM directly to stdout, so
 * output streams straight into [AudioStreamService] at the model's native sample rate (read from
 * its `.onnx.json` file). `PYTHONUTF8=1` is set so non-ASCII text passes intact on Windows.
 *
 * @param piperManager Manages locating the virtual environment Python and installed voice models.
 */
class PiperTtsBackend(
    private val piperManager: PiperManager = PiperManager(),
) : TtsBackend {
    override val id: TtsBackendId = TtsBackendId.PIPER

    /** Piper's CLI exposes speaking rate (`--length-scale`) but no pitch shift parameter. */
    override val supportsPitch: Boolean = false

    override fun listVoices(): List<Voice> =
        piperManager.listInstalledVoices().map { installed ->
            Voice(name = installed.key, languageCodes = listOf(installed.languageCode))
        }

    override fun synthesize(request: SynthesisRequest): SynthesizedAudio {
        val pythonExe =
            piperManager.runtimePython()
                ?: throw TtsApiException(
                    httpCode = 0,
                    status = "RUNTIME_MISSING",
                    message = "Piper runtime (piper-tts) is not installed. Click Install runtime in Settings.",
                )
        val voice =
            piperManager.findInstalledVoice(request.voiceName)
                ?: throw TtsApiException(
                    httpCode = 0,
                    status = "VOICE_MISSING",
                    message = "Piper voice '${request.voiceName}' is not installed. Download it in Settings.",
                )

        val lengthScale = formatLengthScale(request.speed)
        LOGGER.debug("Running piper_tts voice=${voice.key}, lengthScale=$lengthScale, sampleRate=${voice.sampleRateHz}")

        val process =
            ProcessBuilder(
                pythonExe.absolutePath,
                "-m",
                "piper_tts",
                "--model",
                voice.modelFile.absolutePath,
                "--config",
                voice.configFile.absolutePath,
                "--length-scale",
                lengthScale,
                "--output-raw",
            ).apply {
                environment()["PYTHONUTF8"] = "1"
                environment()["PYTHONIOENCODING"] = "utf-8"
            }.start()

        val stderrBuffer = ByteArrayOutputStream()
        val stderrThread =
            thread(start = true, isDaemon = true, name = "piper-stderr") {
                try {
                    process.errorStream.copyTo(stderrBuffer)
                } catch (_: Exception) {
                    // Stream closed when the process exits or is destroyed.
                }
            }

        val pcmBytes =
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(request.text)
                    writer.newLine()
                    writer.flush()
                }
                val bytes = process.inputStream.use { it.readBytes() }
                val exitCode = process.waitFor()
                stderrThread.join(1000)
                if (exitCode != 0) {
                    val stderrText = stderrBuffer.toString(Charsets.UTF_8).trim()
                    val detail = stderrText.ifBlank { "exit code $exitCode" }
                    throw TtsApiException(0, "PROCESS_ERROR", "Piper synthesis failed: $detail")
                }
                bytes
            } catch (e: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw e
            }

        if (pcmBytes.isEmpty()) {
            val stderrText = stderrBuffer.toString(Charsets.UTF_8).trim()
            val detail = stderrText.ifBlank { "no audio output" }
            throw TtsApiException(0, "EMPTY_AUDIO", "Piper produced no audio: $detail")
        }

        return SynthesizedAudio(pcmBytes = pcmBytes, sampleRateHz = voice.sampleRateHz)
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger(PiperTtsBackend::class.java)

        /**
         * Converts a speaking-rate multiplier (`speed` in `0.25..4.0`) to Piper's `--length-scale`
         * argument (`1.0 / speed`), formatted with a decimal dot regardless of the system locale.
         *
         * @param speed Speaking rate multiplier (`> 1.0` speaks faster, `< 1.0` speaks slower).
         * @return formatted `--length-scale` value.
         */
        internal fun formatLengthScale(speed: Double): String {
            val clamped = speed.coerceIn(0.25, 4.0)
            return "%.4f".format(Locale.ROOT, 1.0 / clamped)
        }
    }
}
