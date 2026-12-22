package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import dev.botak.client.SpeakerIcon
import dev.botak.client.Theme
import dev.botak.client.TtsProvider
import dev.botak.core.services.AudioStreamService
import dev.botak.core.services.ConfigService
import dev.botak.core.services.TTSService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JSlider
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.WindowConstants
import kotlin.math.roundToInt

private val LOGGER = LoggerFactory.getLogger("dev.botak.client.windows.SettingsWindow")

/** Size of one speed slider step; the slider covers `0.25..4.0`. */
private const val SPEED_STEP = 0.05

/** Size of one pitch slider step; the slider covers `-20.0..20.0`. */
private const val PITCH_STEP = 0.5

/** Size of one volume slider step; the slider covers `0.0..2.0` (0%..200%). */
private const val VOLUME_STEP = 0.05f

/** Width of the settings content in pixels, including its padding. */
private const val CONTENT_WIDTH = 432

/**
 * What the settings window needs to show and control the OBS subtitle page.
 *
 * Implemented by the application so the settings window stays independent of the server itself.
 */
interface SubtitleControl {
    /** Whether the subtitle page is switched on. */
    val enabled: Boolean

    /** The address of the subtitle page, to paste into an OBS browser source. */
    val url: String

    /** Why the subtitle page could not be started, or `null` when there is no problem. */
    val error: String?

    /**
     * Switches the subtitle page on or off and persists the choice.
     *
     * @param enabled `true` to start serving the page, `false` to stop.
     */
    fun setEnabled(enabled: Boolean)
}

/**
 * Settings window for the BotakTTS application.
 *
 * Lets the user choose a language and voice (fetched from the TTS service) and adjust speed, pitch
 * and volume via sliders. Each control updates the underlying service and persists the change to
 * user settings. A preview section synthesizes and plays back arbitrary text through the system
 * speakers, and a subtitles section switches the OBS browser-source page on or off and shows its
 * address.
 *
 * The voice controls are disabled until the TTS service is available; if it cannot be reached the
 * reason is shown and loading is retried the next time the window is opened.
 *
 * All members must be used on the event dispatch thread.
 *
 * @param scope Scope for the loading and preview coroutines; its dispatcher must be the event
 *   dispatch thread.
 * @param ttsProvider Supplies the service used for voice listing, selection and preview synthesis.
 * @param audioStreamService Service used to play preview audio and adjust volume.
 * @param subtitles Control over the OBS subtitle page.
 */
class SettingsWindow(
    private val scope: CoroutineScope,
    private val ttsProvider: TtsProvider,
    private val audioStreamService: AudioStreamService,
    private val subtitles: SubtitleControl,
) {
    private val frame = JFrame("Botak TTS Settings")
    private val languageBox = JComboBox<String>()
    private val voiceBox = JComboBox<String>()
    private val speedLabel = JLabel()
    private val speedSlider = JSlider((0.25 / SPEED_STEP).roundToInt(), (4.0 / SPEED_STEP).roundToInt())
    private val pitchLabel = JLabel()
    private val pitchSlider = JSlider((-20.0 / PITCH_STEP).roundToInt(), (20.0 / PITCH_STEP).roundToInt())
    private val volumeLabel = JLabel()
    private val volumeSlider = JSlider(0, (2.0f / VOLUME_STEP).roundToInt())
    private val previewArea =
        JTextArea(
            "Movies, oh my gosh, I just just absolutely love them. They're like time machines taking you to " +
                "different worlds and landscapes, and um, and I just can't get enough of it.",
            3,
            0,
        )
    private val previewButton = JButton("Play preview")
    private val statusLabel = JLabel(" ")
    private val subtitlesCheckBox = JCheckBox("Show subtitles in OBS (browser source)")
    private val subtitleUrlField = JTextField()
    private val copyUrlButton = JButton("Copy")
    private val subtitleHintLabel = JLabel(" ")

    /** The TTS service once it has been loaded; `null` while the voice controls are disabled. */
    private var ttsService: TTSService? = null

    /** `true` while controls are being populated, so their listeners ignore the changes. */
    private var populating = false
    private var loadJob: Job? = null

    init {
        frame.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
        frame.iconImages = listOf(SpeakerIcon.image(16), SpeakerIcon.image(32), SpeakerIcon.image(64))
        frame.isResizable = false
        val content = buildContent()
        wireControls()
        showInitialValues()
        // Fix the content width so long voice names or messages cannot stretch the window. This is
        // done once every label has its text, so the measured height accounts for all of them.
        content.preferredSize = Dimension(CONTENT_WIDTH, content.preferredSize.height)
        frame.contentPane = content
        frame.pack()
        frame.setLocationRelativeTo(null)
    }

    /**
     * Shows the window and brings it to the front. Loads the voice list if it is not loaded yet
     * and refreshes the subtitles section.
     */
    fun show() {
        refreshSubtitles()
        if (ttsService == null && loadJob?.isActive != true) {
            loadVoices()
        }
        frame.isVisible = true
        frame.toFront()
    }

    /** Updates the subtitles section from [subtitles], e.g. after the tray toggled the page. */
    fun refreshSubtitles() {
        populating = true
        try {
            subtitlesCheckBox.isSelected = subtitles.enabled
        } finally {
            populating = false
        }
        subtitleUrlField.text = subtitles.url
        copyUrlButton.text = "Copy"
        val error = subtitles.error
        when {
            error != null -> {
                subtitleHintLabel.text = error
                subtitleHintLabel.foreground = Theme.error
            }
            subtitles.enabled -> {
                subtitleHintLabel.text = "Add a Browser source in OBS and paste this address."
                subtitleHintLabel.foreground = Theme.muted
            }
            else -> {
                subtitleHintLabel.text = "Off. Spoken text is not shared with OBS."
                subtitleHintLabel.foreground = Theme.muted
            }
        }
    }

    /** Releases the window. The instance must not be used afterwards. */
    fun dispose() {
        frame.dispose()
    }

    /** Lays out all sections top to bottom in a single column. */
    private fun buildContent(): JPanel {
        val panel = JPanel(GridBagLayout())
        panel.border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
        val constraints =
            GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
            }

        fun add(
            component: Component,
            top: Int,
        ) {
            constraints.insets = Insets(top, 0, 0, 0)
            panel.add(component, constraints)
        }

        add(heading("Voice"), 0)
        add(JLabel("Language"), 10)
        add(languageBox, 4)
        add(JLabel("Voice"), 10)
        add(voiceBox, 4)
        add(speedLabel, 14)
        add(speedSlider, 2)
        add(pitchLabel, 10)
        add(pitchSlider, 2)
        add(volumeLabel, 10)
        add(volumeSlider, 2)
        add(statusLabel, 6)

        add(JSeparator(), 10)
        add(heading("Preview"), 12)
        previewArea.lineWrap = true
        previewArea.wrapStyleWord = true
        add(JScrollPane(previewArea), 8)
        add(trailing(previewButton), 8)

        add(JSeparator(), 12)
        add(heading("OBS subtitles"), 12)
        add(subtitlesCheckBox, 8)
        subtitleUrlField.isEditable = false
        val urlRow = JPanel(BorderLayout(8, 0))
        urlRow.add(subtitleUrlField, BorderLayout.CENTER)
        urlRow.add(copyUrlButton, BorderLayout.EAST)
        add(urlRow, 6)
        subtitleHintLabel.font = subtitleHintLabel.font.deriveFont(12f)
        add(subtitleHintLabel, 6)

        languageBox.renderer = LanguageRenderer()
        statusLabel.font = statusLabel.font.deriveFont(12f)
        statusLabel.foreground = Theme.muted
        return panel
    }

    /** Creates a section heading label. */
    private fun heading(text: String): JLabel =
        JLabel(text).apply {
            putClientProperty(FlatClientProperties.STYLE_CLASS, "h3")
        }

    /** Wraps [component] in a row that aligns it to the trailing edge. */
    private fun trailing(component: JComponent): JPanel =
        JPanel(FlowLayout(FlowLayout.TRAILING, 0, 0)).apply {
            add(component)
        }

    /** Attaches the listeners that apply and persist each control's value. */
    private fun wireControls() {
        languageBox.addActionListener {
            val service = ttsService
            val language = languageBox.selectedItem as String?
            if (!populating && service != null && language != null) {
                val voices = service.fetchListVoiceNames(language)
                setItems(voiceBox, voices, voices.firstOrNull())
                voices.firstOrNull()?.let { selectVoice(service, language, it) }
            }
        }
        voiceBox.addActionListener {
            val service = ttsService
            val language = languageBox.selectedItem as String?
            val voice = voiceBox.selectedItem as String?
            if (!populating && service != null && language != null && voice != null) {
                selectVoice(service, language, voice)
            }
        }
        speedSlider.addChangeListener {
            val speed = ((speedSlider.value * SPEED_STEP * 100).roundToInt() / 100.0).coerceIn(0.25, 4.0)
            updateSpeedLabel(speed)
            if (!populating && !speedSlider.valueIsAdjusting) {
                ttsService?.speed = speed
            }
        }
        pitchSlider.addChangeListener {
            val pitch = (pitchSlider.value * PITCH_STEP).coerceIn(-20.0, 20.0)
            updatePitchLabel(pitch)
            if (!populating && !pitchSlider.valueIsAdjusting) {
                ttsService?.pitch = pitch
            }
        }
        volumeSlider.addChangeListener {
            val volume = ((volumeSlider.value * VOLUME_STEP * 100).roundToInt() / 100f).coerceIn(0f, 2f)
            updateVolumeLabel(volume)
            if (!populating) {
                audioStreamService.volumeFactor = volume
                if (!volumeSlider.valueIsAdjusting) {
                    audioStreamService.persistVolumeFactor()
                }
            }
        }
        previewButton.addActionListener { playPreview() }
        subtitlesCheckBox.addActionListener {
            if (!populating) {
                subtitles.setEnabled(subtitlesCheckBox.isSelected)
            }
        }
        copyUrlButton.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(subtitleUrlField.text), null)
            copyUrlButton.text = "Copied"
        }
    }

    /**
     * Shows the persisted speed, pitch and volume before the TTS service is available, and
     * disables the controls that need the service.
     */
    private fun showInitialValues() {
        val settings = ConfigService.userSettings
        val volume = audioStreamService.volumeFactor
        populating = true
        try {
            speedSlider.value = (settings.speed / SPEED_STEP).roundToInt()
            pitchSlider.value = (settings.pitch / PITCH_STEP).roundToInt()
            volumeSlider.value = (volume / VOLUME_STEP).roundToInt()
        } finally {
            populating = false
        }
        updateSpeedLabel(settings.speed)
        updatePitchLabel(settings.pitch)
        updateVolumeLabel(volume)
        setVoiceControlsEnabled(false)
    }

    /** Formats and displays [speed] on the speed slider label. */
    private fun updateSpeedLabel(speed: Double) {
        speedLabel.text = "Speed: %.2f".format(speed)
    }

    /** Formats and displays [pitch] on the pitch slider label. */
    private fun updatePitchLabel(pitch: Double) {
        pitchLabel.text = "Pitch: %.1f".format(pitch)
    }

    /** Formats and displays [volume] on the volume slider label. */
    private fun updateVolumeLabel(volume: Float) {
        volumeLabel.text = "Volume: ${(volume * 100).roundToInt()}%"
    }

    /**
     * Loads the TTS service and fills the language and voice lists from it. On failure the reason
     * is shown on the status line and the voice controls stay disabled.
     */
    private fun loadVoices() {
        loadJob =
            scope.launch {
                statusLabel.foreground = Theme.muted
                statusLabel.text = "Loading voices…"
                try {
                    val service = ttsProvider.get()
                    val languages =
                        withContext(Dispatchers.IO) {
                            service.getLanguages().sortedBy { displayName(it) }
                        }
                    populating = true
                    try {
                        setItems(languageBox, languages, service.languageCode)
                        setItems(voiceBox, service.fetchListVoiceNames(service.languageCode), service.voiceName)
                    } finally {
                        populating = false
                    }
                    ttsService = service
                    setVoiceControlsEnabled(true)
                    clearStatus()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to load voices", e)
                    showError("Couldn't load voices: ${e.message ?: e.javaClass.simpleName}")
                }
            }
    }

    /**
     * Selects [voice] for [language] on [service], which also persists the choice. A voice the
     * service rejects is reported on the status line.
     */
    private fun selectVoice(
        service: TTSService,
        language: String,
        voice: String,
    ) {
        try {
            service.selectVoice(language, voice)
            clearStatus()
        } catch (e: IllegalArgumentException) {
            LOGGER.warn("Failed to select voice", e)
            showError("Couldn't select voice: ${e.message}")
        }
    }

    /**
     * Synthesizes the preview text and plays it through the system speakers.
     *
     * Does nothing if the text is blank. The button is disabled and shows the progress while the
     * preview is loading and playing; a failure is shown on the status line.
     */
    private fun playPreview() {
        val text = previewArea.text
        if (text.isBlank()) return
        scope.launch {
            previewButton.isEnabled = false
            previewButton.text = "Loading…"
            try {
                val service = ttsProvider.get()
                if (ttsService == null && loadJob?.isActive != true) {
                    loadVoices()
                }
                val audio = withContext(Dispatchers.IO) { service.synthesizeSpeech(text) }
                previewButton.text = "Playing…"
                audioStreamService.streamToSpeakers(audio, service.sampleRateHz.toFloat())
                clearStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOGGER.warn("Preview failed", e)
                showError("Preview failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                previewButton.text = "Play preview"
                previewButton.isEnabled = true
            }
        }
    }

    /** Clears the status line and any previous error tooltip. */
    private fun clearStatus() {
        statusLabel.text = " "
        statusLabel.toolTipText = null
    }

    /** Shows [message] on the status line as an error; the full text is available as a tooltip. */
    private fun showError(message: String) {
        statusLabel.foreground = Theme.error
        statusLabel.text = message
        statusLabel.toolTipText = message
    }

    /** Enables or disables the controls that need the TTS service. */
    private fun setVoiceControlsEnabled(enabled: Boolean) {
        listOf(languageBox, voiceBox, speedSlider, pitchSlider).forEach { it.isEnabled = enabled }
    }

    /** Replaces the items of [box] with [items] and selects [selected]. */
    private fun setItems(
        box: JComboBox<String>,
        items: List<String>,
        selected: String?,
    ) {
        val wasPopulating = populating
        populating = true
        try {
            box.model = DefaultComboBoxModel(items.toTypedArray())
            box.selectedItem = selected
        } finally {
            populating = wasPopulating
        }
    }

    /** Returns the human-readable name of the BCP-47 [languageCode], e.g. `Indonesian (Indonesia)`. */
    private fun displayName(languageCode: String): String = Locale.forLanguageTag(languageCode).displayName

    /** Renders language codes in the language list by their human-readable names. */
    private inner class LanguageRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>?,
            value: Any?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component =
            super.getListCellRendererComponent(
                list,
                (value as? String)?.let { displayName(it) } ?: value,
                index,
                isSelected,
                cellHasFocus,
            )
    }
}
