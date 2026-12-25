package dev.botak.core.services

import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [TtsBackend] implementation that invokes `OHF-Voice/piper1-gpl` (`python -m piper_tts`) inside
 * the isolated virtual environment managed by [PiperManager].
 *
 * `piper_tts --output-raw` writes raw 16-bit signed little-endian mono PCM directly to stdout, so
 * output streams straight into [AudioStreamService] at the model's native sample rate (read from
 * its `.onnx.json` file). `PYTHONUTF8=1` is set so non-ASCII text passes intact on Windows.
 *
 * Stdin, stdout, and stderr are pumped on dedicated threads while waiting with a timeout so large
 * inputs cannot deadlock pipes and blocking calls remain cancellable via thread interruption.
 *
 * @param piperManager Manages locating the virtual environment Python and installed voice models.
 * @param timeoutSeconds Maximum seconds to wait for a single synthesis subprocess before killing it.
 */
class PiperTtsBackend(
    private val piperManager: PiperManager = PiperManager(),
    private val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
) : TtsBackend {
    override val id: TtsBackendId = TtsBackendId.PIPER

    /** Piper's CLI exposes speaking rate (`--length-scale`) but no pitch shift parameter. */
    override fun voiceCapabilities(voiceName: String): VoiceCapabilities = VoiceCapabilities(supportsSpeed = true, supportsPitch = false)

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

        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()

        val stdinThread =
            thread(start = true, isDaemon = true, name = "piper-stdin") {
                try {
                    process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(request.text)
                        writer.newLine()
                        writer.flush()
                    }
                } catch (_: IOException) {
                    // Pipe closed if the process exited early or was destroyed.
                }
            }
        val stdoutThread =
            thread(start = true, isDaemon = true, name = "piper-stdout") {
                try {
                    process.inputStream.use { it.copyTo(stdoutBuffer) }
                } catch (_: IOException) {
                    // Stream closed when the process exits or is destroyed.
                }
            }
        val stderrThread =
            thread(start = true, isDaemon = true, name = "piper-stderr") {
                try {
                    process.errorStream.use { copyCapped(it, stderrBuffer, MAX_STDERR_BYTES) }
                } catch (_: IOException) {
                    // Stream closed when the process exits or is destroyed.
                }
            }

        val exitCode =
            try {
                val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    throw TtsApiException(
                        httpCode = 0,
                        status = "TIMEOUT",
                        message = "Piper synthesis timed out after ${timeoutSeconds}s.",
                    )
                }
                stdoutThread.join(STREAM_JOIN_TIMEOUT_MS)
                stderrThread.join(STREAM_JOIN_TIMEOUT_MS)
                stdinThread.join(STREAM_JOIN_TIMEOUT_MS)
                process.exitValue()
            } catch (e: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw e
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }

        if (exitCode != 0) {
            val stderrText = stderrBuffer.toString(Charsets.UTF_8).trim()
            val detail = stderrText.ifBlank { "exit code $exitCode" }
            throw TtsApiException(0, "PROCESS_ERROR", "Piper synthesis failed: $detail")
        }

        val pcmBytes = stdoutBuffer.toByteArray()
        if (pcmBytes.isEmpty()) {
            val stderrText = stderrBuffer.toString(Charsets.UTF_8).trim()
            val detail = stderrText.ifBlank { "no audio output" }
            throw TtsApiException(0, "EMPTY_AUDIO", "Piper produced no audio: $detail")
        }

        return SynthesizedAudio(pcmBytes = pcmBytes, sampleRateHz = voice.sampleRateHz)
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger(PiperTtsBackend::class.java)
        private const val DEFAULT_TIMEOUT_SECONDS = 60L
        private const val STREAM_JOIN_TIMEOUT_MS = 2000L
        private const val MAX_STDERR_BYTES = 64 * 1024

        /**
         * Copies at most [maxBytes] from [input] into [output] and discards the remainder so a
         * noisy subprocess cannot grow stderr memory without bound.
         */
        private fun copyCapped(
            input: InputStream,
            output: ByteArrayOutputStream,
            maxBytes: Int,
        ) {
            val buffer = ByteArray(4096)
            var remaining = maxBytes
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (remaining > 0) {
                    val toWrite = minOf(read, remaining)
                    output.write(buffer, 0, toWrite)
                    remaining -= toWrite
                }
            }
        }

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
