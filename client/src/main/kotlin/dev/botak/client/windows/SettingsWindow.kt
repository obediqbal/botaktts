package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import dev.botak.client.SpeakerIcon
import dev.botak.client.Theme
import dev.botak.client.TtsProvider
import dev.botak.core.services.AudioStreamService
import dev.botak.core.services.ConfigService
import dev.botak.core.services.PiperManager
import dev.botak.core.services.PiperVoiceInfo
import dev.botak.core.services.TTSService
import dev.botak.core.services.TtsBackendId
import dev.botak.core.services.VoiceCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.beans.PropertyChangeListener
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.WindowConstants

private val LOGGER = LoggerFactory.getLogger("dev.botak.client.windows.SettingsWindow")

/** Speaking rate multiplier: `0.25..4.0`, typed to two decimals, slider in steps of `0.05`. */
private val SPEED_RANGE = NumberRange(min = 0.25, max = 4.0, decimals = 2, sliderStep = 0.05)

/** Pitch in semitones: `-20.0..20.0`, typed to one decimal, slider in steps of `0.5`. */
private val PITCH_RANGE = NumberRange(min = -20.0, max = 20.0, decimals = 1, sliderStep = 0.5)

/**
 * Volume in percent: `0..200` (a gain of `0.0..2.0`), typed as whole percent, slider in steps
 * of `5`.
 */
private val VOLUME_PERCENT_RANGE = NumberRange(min = 0.0, max = 200.0, decimals = 0, sliderStep = 5.0)

/** Width of the settings tab content viewport in pixels, including padding and scrollbar room. */
private const val CONTENT_WIDTH = 448

/** Maximum total window height in pixels for the settings frame. */
internal const val MAX_WINDOW_HEIGHT = 600

/** Maximum fraction of the usable screen height that the settings frame may occupy. */
internal const val MAX_SCREEN_HEIGHT_RATIO = 0.85

/** Minimum viewport height in pixels reserved for the scrollable tab content. */
internal const val MIN_VIEWPORT_HEIGHT = 200

/** Sentinel value in the Piper catalog language filter meaning "show all languages". */
private const val ALL_LANGUAGES = "ALL"

/**
 * Computes the viewport height for the settings tab scroll panes, capped by both [maxWindowHeight]
 * and [usableScreenHeight] * [MAX_SCREEN_HEIGHT_RATIO] after accounting for window chrome.
 *
 * The available viewport height is floored at [MIN_VIEWPORT_HEIGHT] so extremely short displays
 * remain usable.
 *
 * @param contentHeight Natural preferred height of the tallest tab panel in pixels.
 * @param chromeHeight Height of the window chrome (title bar, tab strip, borders) in pixels.
 * @param usableScreenHeight Screen height excluding OS insets such as taskbars, in pixels.
 * @param maxWindowHeight Hard ceiling on the total window height in pixels.
 * @return Viewport height in pixels, at most the effective maximum viewport height.
 */
internal fun computeCappedViewportHeight(
    contentHeight: Int,
    chromeHeight: Int,
    usableScreenHeight: Int,
    maxWindowHeight: Int = MAX_WINDOW_HEIGHT,
): Int {
    val screenCap = (usableScreenHeight * MAX_SCREEN_HEIGHT_RATIO).toInt()
    val effectiveMaxWindowHeight = minOf(maxWindowHeight, screenCap)
    val maxViewportHeight = (effectiveMaxWindowHeight - chromeHeight).coerceAtLeast(MIN_VIEWPORT_HEIGHT)
    return minOf(contentHeight, maxViewportHeight)
}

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
 * Organized into two scrollable tabs inside a height-capped window so every control remains
 * reachable on smaller or scaled screens:
 * - **Profile**: profile management, backend/language/voice selection, speed/pitch/volume controls,
 *   status line, and preview synthesis.
 * - **General**: Google Cloud API key configuration, on-demand Piper runtime and voice model
 *   downloads, speaker playback toggle, and OBS browser-source subtitles.
 *
 * The backend selector stays enabled even if the active backend fails to connect, so the user can
 * always switch away from an unreachable service.
 *
 * All members must be used on the event dispatch thread.
 *
 * @param scope Scope for loading, download and preview coroutines; its dispatcher must be the event
 *   dispatch thread.
 * @param ttsProvider Supplies and switches the service used for voice listing, selection and
 *   preview synthesis.
 * @param audioStreamService Service used to play preview audio and adjust volume.
 * @param subtitles Control over the OBS subtitle page.
 * @param piperManager Manages local Piper runtime and voice model downloads.
 * @param onSelectProfile Called with the chosen profile id when the user switches profiles from the
 *   profile selector.
 * @param onProfilesChanged Called after profiles are created, renamed, or deleted so other menus
 *   (e.g. the tray) can refresh.
 */
class SettingsWindow(
    private val scope: CoroutineScope,
    private val ttsProvider: TtsProvider,
    private val audioStreamService: AudioStreamService,
    private val subtitles: SubtitleControl,
    private val piperManager: PiperManager = PiperManager(),
    private val onSelectProfile: (String) -> Unit = {},
    private val onProfilesChanged: () -> Unit = {},
) {
    private val frame = JFrame("Botak TTS Settings")
    private val tabbedPane = JTabbedPane()
    private val profilePanel = ScrollablePanel()
    private val profileScrollPane = createScrollPane(profilePanel)
    private val generalPanel = ScrollablePanel()
    private val generalScrollPane = createScrollPane(generalPanel)
    private val profileBox = JComboBox<ConfigService.Profile>()
    private val newProfileButton = JButton("New")
    private val renameProfileButton = JButton("Rename")
    private val deleteProfileButton = JButton("Delete")
    private val backendBox = JComboBox(TtsBackendId.entries.toTypedArray())
    private val languageBox = JComboBox<String>()
    private val voiceBox = JComboBox<String>()
    private val speedControl =
        SliderNumberField(SPEED_RANGE, unit = "x") { speed, committed ->
            if (committed) {
                ttsService?.speed = speed
            }
        }
    private val pitchControl =
        SliderNumberField(PITCH_RANGE, unit = "st") { pitch, committed ->
            if (committed) {
                ttsService?.pitch = pitch
            }
        }
    private val volumeControl =
        SliderNumberField(VOLUME_PERCENT_RANGE, unit = "%") { percent, committed ->
            // Volume is applied live while dragging, but only saved once the change is final.
            audioStreamService.volumeFactor = (percent / 100.0).toFloat()
            if (committed) {
                audioStreamService.persistVolumeFactor()
            }
        }

    // Google Cloud BYOK API key controls (always shown in the General tab).
    private val googlePanel = JPanel(GridBagLayout())
    private val googleApiKeyField = JPasswordField()
    private val googleApiKeyEchoChar = googleApiKeyField.echoChar
    private val googleShowKeyToggle = JToggleButton("Show")
    private val googleApplyKeyButton = JButton("Apply")
    private val googleHintLabel =
        JTextArea().apply {
            isEditable = false
            isFocusable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = BorderFactory.createEmptyBorder()
        }

    // Piper on-demand download controls (always shown in the General tab).
    private val piperPanel = JPanel(GridBagLayout())
    private val piperRuntimeLabel = JLabel()
    private val piperRuntimeButton = JButton("Install runtime")
    private val piperLanguageFilterBox = JComboBox<String>()
    private val piperCatalogBox = JComboBox<PiperVoiceInfo>()
    private val piperDownloadVoiceButton = JButton("Download")
    private val piperDeleteVoiceButton = JButton("Delete")
    private val piperRefreshCatalogButton = JButton("Refresh")
    private val piperProgressBar = JProgressBar(0, 100)
    private val piperHintLabel = JLabel(" ")

    private val previewArea =
        JTextArea(
            "Movies, oh my gosh, I just just absolutely love them. They're like time machines taking you to " +
                "different worlds and landscapes, and um, and I just can't get enough of it.",
            3,
            0,
        )
    private val previewButton = JButton("Play preview")
    private val statusLabel = JLabel(" ")
    private val speakerPlaybackCheckBox = JCheckBox("Also play through speakers")
    private val subtitlesCheckBox = JCheckBox("Show subtitles in OBS")
    private val subtitleUrlField = JTextField()
    private val copyUrlButton = JButton("Copy")
    private val subtitleHintLabel = JLabel(" ")

    /** The TTS service once it has been loaded; `null` while the voice controls are disabled. */
    private var ttsService: TTSService? = null

    /** `true` while controls are being populated, so their listeners ignore the changes. */
    private var populating = false
    private var loadJob: Job? = null
    private var piperJob: Job? = null
    private var installedKeysJob: Job? = null
    private var piperCatalog: List<PiperVoiceInfo> = emptyList()
    private var installedPiperKeys: Set<String> = emptySet()
    private val focusScrollListener =
        PropertyChangeListener { evt ->
            val owner = evt.newValue as? Component ?: return@PropertyChangeListener
            if (!frame.isVisible) return@PropertyChangeListener
            val targetPanel =
                when {
                    SwingUtilities.isDescendingFrom(owner, profilePanel) -> profilePanel
                    SwingUtilities.isDescendingFrom(owner, generalPanel) -> generalPanel
                    else -> return@PropertyChangeListener
                }
            val parent = owner.parent ?: return@PropertyChangeListener
            val bounds = SwingUtilities.convertRectangle(parent, owner.bounds, targetPanel)
            targetPanel.scrollRectToVisible(
                Rectangle(bounds.x, (bounds.y - 8).coerceAtLeast(0), bounds.width, bounds.height + 16),
            )
        }

    init {
        frame.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
        frame.iconImages = listOf(SpeakerIcon.image(16), SpeakerIcon.image(32), SpeakerIcon.image(64))
        frame.isResizable = false
        ToolTipManager.sharedInstance().initialDelay = 200
        frame.addPropertyChangeListener("graphicsConfiguration") {
            if (frame.isDisplayable) {
                resizeFrame()
            }
        }
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("focusOwner", focusScrollListener)
        buildContent()
        wireControls()
        showInitialValues()
        frame.contentPane = tabbedPane
        updateBackendPanels(ConfigService.userSettings.activeProfile.backend)
        frame.setLocationRelativeTo(null)
    }

    /**
     * Shows the window and brings it to the front. Loads the voice list if it is not loaded yet,
     * refreshes the active profile, backend hints and status, playback, and subtitles sections.
     */
    fun show() {
        refreshSpeakerPlayback()
        refreshSubtitles()
        val settings = ConfigService.userSettings
        val activeProfile = settings.activeProfile
        val activeBackend = activeProfile.backend
        refreshProfileControls(activeProfile.id)
        populating = true
        try {
            backendBox.selectedItem = activeBackend
            googleApiKeyField.text = settings.googleApiKey
            googleShowKeyToggle.isSelected = false
            googleApiKeyField.echoChar = googleApiKeyEchoChar
            googleShowKeyToggle.text = "Show"
        } finally {
            populating = false
        }
        clearGoogleHint()
        updateBackendPanels(activeBackend)
        if (ttsService == null && loadJob?.isActive != true) {
            loadVoices()
        }
        if (activeBackend == TtsBackendId.PIPER && piperCatalog.isEmpty() && piperJob?.isActive != true) {
            loadPiperCatalog()
        }
        frame.isVisible = true
        frame.toFront()
    }

    /**
     * Updates playback volume and settings controls for the newly active [profile] and
     * synchronizes the shared [ttsProvider] off the event dispatch thread.
     *
     * Cancels any in-flight load job so rapid profile switches cannot race. When the window is
     * visible and the profile uses Piper, also loads the Piper catalog if not yet fetched.
     *
     * @param profile The profile that is now active.
     */
    fun refreshForActiveProfile(profile: ConfigService.Profile) {
        audioStreamService.volumeFactor = profile.volume
        refreshProfileControls(profile.id)
        speedControl.value = profile.speed
        pitchControl.value = profile.pitch
        volumeControl.value = profile.volume * 100.0
        populating = true
        try {
            backendBox.selectedItem = profile.backend
        } finally {
            populating = false
        }
        clearGoogleHint()
        updateBackendPanels(profile.backend)
        loadJob?.cancel()
        ttsService = null
        setVoiceControlsEnabled(
            enabled = false,
            capabilities = VoiceCapabilities(supportsPitch = profile.backend == TtsBackendId.GOOGLE),
            pitchTooltip =
                if (profile.backend == TtsBackendId.GOOGLE) {
                    null
                } else {
                    "Pitch adjustment is not supported by the selected backend."
                },
        )
        loadJob =
            scope.launch {
                statusLabel.foreground = Theme.muted
                statusLabel.text = "Switching to ${profile.name}…"
                try {
                    val service = ttsProvider.syncWithActiveProfile()
                    applyLoadedService(service)
                    if (frame.isVisible &&
                        profile.backend == TtsBackendId.PIPER &&
                        piperCatalog.isEmpty() &&
                        piperJob?.isActive != true
                    ) {
                        loadPiperCatalog()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to switch to profile '${profile.name}'", e)
                    showError("Couldn't load profile '${profile.name}': ${e.message ?: e.javaClass.simpleName}")
                }
            }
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
        val wasVisible = subtitleHintLabel.isVisible
        if (error != null) {
            subtitleHintLabel.text = error
            subtitleHintLabel.foreground = Theme.error
            subtitleHintLabel.isVisible = true
        } else {
            subtitleHintLabel.text = " "
            subtitleHintLabel.isVisible = false
        }
        if (wasVisible != subtitleHintLabel.isVisible && frame.isDisplayable) {
            resizeFrame()
        }
    }

    /** Releases the window. The instance must not be used afterwards. */
    fun dispose() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("focusOwner", focusScrollListener)
        installedKeysJob?.cancel()
        piperJob?.cancel()
        loadJob?.cancel()
        frame.dispose()
    }

    /** Builds the `"Profile"` and `"General"` tabs inside [tabbedPane] and configures renderers. */
    private fun buildContent() {
        buildProfileTab()
        buildGeneralTab()
        tabbedPane.putClientProperty(
            FlatClientProperties.TABBED_PANE_TAB_TYPE,
            FlatClientProperties.TABBED_PANE_TAB_TYPE_CARD,
        )
        tabbedPane.putClientProperty(
            FlatClientProperties.STYLE,
            "cardTabSelectionHeight: 0; cardTabArc: 0; tabHeight: 26; " +
                "tabInsets: 2,12,2,12; tabAreaInsets: 8,16,0,16; " +
                "selectedBackground: \$Panel.background; foreground: #9e9e9e; " +
                "selectedForeground: \$Label.foreground; hoverForeground: \$Label.foreground; " +
                "focusColor: #52565a; showTabSeparators: false",
        )
        tabbedPane.addTab("Profile", profileScrollPane)
        tabbedPane.addTab("General", generalScrollPane)

        profileBox.renderer = ProfileRenderer()
        languageBox.renderer = LanguageRenderer()
        piperLanguageFilterBox.renderer = PiperLanguageFilterRenderer()
        piperCatalogBox.renderer = PiperVoiceRenderer()
        statusLabel.font = statusLabel.font.deriveFont(12f)
        statusLabel.foreground = Theme.muted
    }

    /** Populates the `"Profile"` tab with profile, voice, and preview controls. */
    private fun buildProfileTab() {
        profilePanel.border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
        val add = sectionAdder(profilePanel)

        add(heading("Profile"), 0)
        add(profileBox, 8)
        val profileActions = JPanel(FlowLayout(FlowLayout.TRAILING, 6, 0))
        profileActions.add(newProfileButton)
        profileActions.add(renameProfileButton)
        profileActions.add(deleteProfileButton)
        add(profileActions, 6)

        add(JSeparator(), 10)
        add(heading("Voice"), 12)
        add(JLabel("Backend"), 10)
        add(backendBox, 4)
        add(JLabel("Language"), 10)
        add(languageBox, 4)
        add(JLabel("Voice"), 10)
        add(voiceBox, 4)
        add(JLabel("Speed"), 14)
        add(speedControl.component, 2)
        add(JLabel("Pitch (semitones)"), 10)
        add(pitchControl.component, 2)
        add(JLabel("Volume"), 10)
        add(volumeControl.component, 2)
        add(statusLabel, 6)

        add(JSeparator(), 10)
        add(heading("Preview"), 12)
        previewArea.lineWrap = true
        previewArea.wrapStyleWord = true
        add(JScrollPane(previewArea), 8)
        add(trailing(previewButton), 8)

        addVerticalFiller(profilePanel)
    }

    /** Populates the `"General"` tab with Google Cloud, Piper downloads, playback, and subtitles. */
    private fun buildGeneralTab() {
        generalPanel.border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
        val add = sectionAdder(generalPanel)

        buildGooglePanel()
        add(googlePanel, 0)

        buildPiperPanel()
        add(piperPanel, 10)

        add(JSeparator(), 12)
        add(heading("Playback"), 12)
        add(speakerPlaybackCheckBox, 8)

        add(JSeparator(), 12)
        add(heading("OBS subtitles"), 12)
        add(
            labelWithHelp(
                subtitlesCheckBox,
                "Add a Browser source in OBS and paste this URL.",
            ),
            8,
        )
        subtitleUrlField.isEditable = false
        val urlRow = JPanel(BorderLayout(8, 0))
        urlRow.add(subtitleUrlField, BorderLayout.CENTER)
        urlRow.add(copyUrlButton, BorderLayout.EAST)
        add(urlRow, 6)
        subtitleHintLabel.font = subtitleHintLabel.font.deriveFont(12f)
        subtitleHintLabel.isVisible = false
        add(subtitleHintLabel, 6)

        addVerticalFiller(generalPanel)
    }

    /**
     * Returns a helper that appends full-width rows top to bottom inside [panel].
     *
     * @param panel Panel using [GridBagLayout] that receives the stacked components.
     * @return Function taking the component and its top inset in pixels.
     */
    private fun sectionAdder(panel: JPanel): (Component, Int) -> Unit {
        val constraints =
            GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
            }
        return { component, top ->
            constraints.insets = Insets(top, 0, 0, 0)
            panel.add(component, constraints)
        }
    }

    /**
     * Adds an invisible expanding filler at the bottom of [panel] so rows stay top-aligned when
     * the tab content is shorter than the scroll viewport.
     *
     * @param panel Tab panel using [GridBagLayout].
     */
    private fun addVerticalFiller(panel: JPanel) {
        val filler = JPanel().apply { isOpaque = false }
        val constraints =
            GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                weighty = 1.0
                fill = GridBagConstraints.VERTICAL
                anchor = GridBagConstraints.NORTHWEST
            }
        panel.add(filler, constraints)
    }

    /**
     * Wraps [panel] in a borderless vertical-only [JScrollPane] suitable for a settings tab.
     *
     * @param panel Content panel to scroll.
     * @return Configured scroll pane with smooth unit scrolling and no horizontal scrollbar.
     */
    private fun createScrollPane(panel: JPanel): JScrollPane =
        JScrollPane(panel).apply {
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
            border = BorderFactory.createEmptyBorder()
            verticalScrollBar.unitIncrement = 16
        }

    /** Builds the Google Cloud BYOK API key panel shown in the General tab. */
    private fun buildGooglePanel() {
        googlePanel.border =
            BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Google Cloud"),
                BorderFactory.createEmptyBorder(6, 8, 8, 8),
            )
        val c =
            GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
            }

        fun addRow(
            component: Component,
            top: Int,
        ) {
            c.insets = Insets(top, 0, 0, 0)
            googlePanel.add(component, c)
        }

        addRow(
            labelWithHelp(
                JLabel("API key"),
                "Saved locally in settings.json. Restrict this key to Cloud Text-to-Speech API.",
            ),
            0,
        )

        val actions = JPanel(FlowLayout(FlowLayout.TRAILING, 6, 0))
        actions.add(googleShowKeyToggle)
        actions.add(googleApplyKeyButton)

        val keyRow = JPanel(BorderLayout(8, 0))
        keyRow.add(googleApiKeyField, BorderLayout.CENTER)
        keyRow.add(actions, BorderLayout.EAST)
        addRow(keyRow, 4)

        googleHintLabel.font = googleHintLabel.font.deriveFont(12f)
        googleHintLabel.foreground = Theme.error
        googleHintLabel.isVisible = false
        addRow(googleHintLabel, 4)
    }

    /** Builds the Piper download and model management panel shown in the General tab. */
    private fun buildPiperPanel() {
        piperPanel.border =
            BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Piper downloads"),
                BorderFactory.createEmptyBorder(6, 8, 8, 8),
            )
        val c =
            GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
            }

        fun addRow(
            component: Component,
            top: Int,
        ) {
            c.insets = Insets(top, 0, 0, 0)
            piperPanel.add(component, c)
        }

        val runtimeRow = JPanel(BorderLayout(8, 0))
        runtimeRow.add(piperRuntimeLabel, BorderLayout.CENTER)
        runtimeRow.add(piperRuntimeButton, BorderLayout.EAST)
        addRow(runtimeRow, 0)

        addRow(JLabel("Model language"), 8)
        addRow(piperLanguageFilterBox, 4)
        addRow(JLabel("Voice model"), 8)
        addRow(piperCatalogBox, 4)

        val voiceActions = JPanel(FlowLayout(FlowLayout.TRAILING, 6, 0))
        voiceActions.add(piperRefreshCatalogButton)
        voiceActions.add(piperDeleteVoiceButton)
        voiceActions.add(piperDownloadVoiceButton)
        addRow(voiceActions, 6)

        piperProgressBar.isStringPainted = true
        piperProgressBar.isVisible = false
        addRow(piperProgressBar, 6)

        piperHintLabel.font = piperHintLabel.font.deriveFont(12f)
        piperHintLabel.foreground = Theme.muted
        piperHintLabel.text = "No models loaded. Click Refresh."
        addRow(piperHintLabel, 4)

        refreshPiperRuntimeStatus()
        updatePiperVoiceButtons()
    }

    /** Creates a section heading label. */
    private fun heading(text: String): JLabel =
        JLabel(text).apply {
            putClientProperty(FlatClientProperties.STYLE_CLASS, "h3")
        }

    /**
     * Pairs [control] with a focusable `i` info button that shows [tooltip] on hover and opens a
     * popup on click, Enter, or Space.
     *
     * @param control Label or checkbox that the info icon describes.
     * @param tooltip Short help text shown on hover or keyboard activation.
     * @return Row panel aligned to the leading edge with no extra outer padding.
     */
    private fun labelWithHelp(
        control: JComponent,
        tooltip: String,
    ): JPanel =
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(control)
            add(Box.createHorizontalStrut(4))
            add(
                JButton(InfoIcon).apply {
                    toolTipText = tooltip
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    margin = Insets(0, 0, 0, 0)
                    putClientProperty(
                        FlatClientProperties.STYLE,
                        "background: #00000000; hoverBackground: #00000000; pressedBackground: #00000000; " +
                            "borderColor: #00000000; hoverBorderColor: #00000000; focusedBorderColor: #7a7e85; " +
                            "borderWidth: 1; innerFocusWidth: 0; focusWidth: 0; arc: 4; margin: 2,2,2,2; " +
                            "minimumWidth: 0; minimumHeight: 0",
                    )
                    accessibleContext.accessibleName = "Info"
                    accessibleContext.accessibleDescription = tooltip
                    addActionListener { showHelpPopup(this, tooltip) }
                },
            )
            add(Box.createHorizontalGlue())
        }

    /**
     * Opens a lightweight popup anchored below [anchor] containing wrapped [text] for keyboard
     * and click access to inline help.
     *
     * @param anchor Component the popup is aligned beneath.
     * @param text Help text to display.
     */
    private fun showHelpPopup(
        anchor: Component,
        text: String,
    ) {
        val area =
            JTextArea(text).apply {
                isEditable = false
                isFocusable = false
                lineWrap = true
                wrapStyleWord = true
                isOpaque = false
                font = font.deriveFont(12f)
                border = BorderFactory.createEmptyBorder(6, 8, 6, 8)
                setSize(260, Short.MAX_VALUE.toInt())
                preferredSize = Dimension(260, preferredSize.height)
            }
        JPopupMenu().apply {
            add(area)
            show(anchor, 0, anchor.height + 2)
        }
    }

    /** Wraps [component] in a row that aligns it to the trailing edge. */
    private fun trailing(component: JComponent): JPanel =
        JPanel(FlowLayout(FlowLayout.TRAILING, 0, 0)).apply {
            add(component)
        }

    /** Attaches the listeners that apply and persist each control's value. */
    private fun wireControls() {
        profileBox.addActionListener {
            val selected = profileBox.selectedItem as? ConfigService.Profile
            if (!populating && selected != null && selected.id != ConfigService.userSettings.activeProfileId) {
                onSelectProfile(selected.id)
            }
        }
        newProfileButton.addActionListener { createProfile() }
        renameProfileButton.addActionListener { renameActiveProfile() }
        deleteProfileButton.addActionListener { deleteActiveProfile() }
        backendBox.addActionListener {
            val selected = backendBox.selectedItem as? TtsBackendId
            if (!populating && selected != null) {
                switchBackend(selected)
            }
        }
        languageBox.addActionListener {
            val service = ttsService
            val language = languageBox.selectedItem as String?
            if (!populating && service != null && language != null) {
                val voices = service.fetchListVoiceNames(language)
                setItems(voiceBox, voices, voices.firstOrNull())
                val firstVoice = voices.firstOrNull()
                if (firstVoice != null) {
                    selectVoice(service, language, firstVoice)
                } else {
                    applyVoiceCapabilities(service, hasVoices = false)
                }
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
        googleShowKeyToggle.addActionListener {
            val reveal = googleShowKeyToggle.isSelected
            googleApiKeyField.echoChar = if (reveal) 0.toChar() else googleApiKeyEchoChar
            googleShowKeyToggle.text = if (reveal) "Hide" else "Show"
        }
        googleApiKeyField.addActionListener { applyGoogleApiKey() }
        googleApplyKeyButton.addActionListener { applyGoogleApiKey() }

        piperRuntimeButton.addActionListener { downloadPiperRuntime() }
        piperLanguageFilterBox.addActionListener {
            if (!populating) {
                applyPiperCatalogFilter()
            }
        }
        piperCatalogBox.addActionListener {
            if (!populating) {
                updatePiperVoiceButtons(busy = false)
            }
        }
        piperRefreshCatalogButton.addActionListener { loadPiperCatalog(forceRefresh = true) }
        piperDownloadVoiceButton.addActionListener { downloadSelectedPiperVoice() }
        piperDeleteVoiceButton.addActionListener { deleteSelectedPiperVoice() }

        previewButton.addActionListener { playPreview() }
        speakerPlaybackCheckBox.addActionListener {
            if (!populating) {
                ConfigService.userSettings.speakerPlaybackEnabled = speakerPlaybackCheckBox.isSelected
                ConfigService.saveUserSettings()
            }
        }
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
     * Shows the persisted profile, backend, speed, pitch and volume before the TTS service is
     * available, and disables the controls that need the service.
     */
    private fun showInitialValues() {
        val settings = ConfigService.userSettings
        val profile = settings.activeProfile
        refreshProfileControls(profile.id)
        speedControl.value = profile.speed
        pitchControl.value = profile.pitch
        volumeControl.value = audioStreamService.volumeFactor * 100.0
        populating = true
        try {
            backendBox.selectedItem = profile.backend
            googleApiKeyField.text = settings.googleApiKey
            speakerPlaybackCheckBox.isSelected = settings.speakerPlaybackEnabled
        } finally {
            populating = false
        }
        setVoiceControlsEnabled(false, capabilities = VoiceCapabilities())
    }

    /** Updates the speaker playback checkbox from persisted user settings. */
    private fun refreshSpeakerPlayback() {
        val enabled = ConfigService.userSettings.speakerPlaybackEnabled
        populating = true
        try {
            speakerPlaybackCheckBox.isSelected = enabled
        } finally {
            populating = false
        }
    }

    /** Rebuilds the profile selector model and Delete button state without firing listeners. */
    private fun refreshProfileControls(activeProfileId: String) {
        val profiles = ConfigService.userSettings.profiles
        val wasPopulating = populating
        populating = true
        try {
            profileBox.model = DefaultComboBoxModel(profiles.toTypedArray())
            profileBox.selectedItem = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull()
            deleteProfileButton.isEnabled = profiles.size > 1
        } finally {
            populating = wasPopulating
        }
    }

    /** Prompts for a new profile name, copies the active profile, activates it, and notifies listeners. */
    private fun createProfile() {
        val name = JOptionPane.showInputDialog(frame, "Profile name:", "New profile", JOptionPane.PLAIN_MESSAGE) ?: return
        try {
            val created = ConfigService.createProfile(name)
            refreshForActiveProfile(created)
            onProfilesChanged()
        } catch (e: IllegalArgumentException) {
            JOptionPane.showMessageDialog(frame, e.message ?: "Invalid profile name.", "New profile", JOptionPane.ERROR_MESSAGE)
        }
    }

    /** Prompts for a new name for the active profile, saves it, and notifies listeners. */
    private fun renameActiveProfile() {
        val current = ConfigService.userSettings.activeProfile
        val input =
            JOptionPane.showInputDialog(
                frame,
                "Profile name:",
                "Rename profile",
                JOptionPane.PLAIN_MESSAGE,
                null,
                null,
                current.name,
            ) as? String ?: return
        try {
            val renamed = ConfigService.renameProfile(current.id, input)
            refreshProfileControls(renamed.id)
            onProfilesChanged()
        } catch (e: IllegalArgumentException) {
            JOptionPane.showMessageDialog(frame, e.message ?: "Invalid profile name.", "Rename profile", JOptionPane.ERROR_MESSAGE)
        }
    }

    /** Confirms deletion of the active profile, deletes it, and switches to the next active profile. */
    private fun deleteActiveProfile() {
        val current = ConfigService.userSettings.activeProfile
        val choice =
            JOptionPane.showConfirmDialog(
                frame,
                "Delete profile \"${current.name}\"?",
                "Delete profile",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE,
            )
        if (choice != JOptionPane.YES_OPTION) return
        try {
            val nextActive = ConfigService.deleteProfile(current.id)
            onProfilesChanged()
            refreshForActiveProfile(nextActive)
        } catch (e: IllegalArgumentException) {
            JOptionPane.showMessageDialog(frame, e.message ?: "Couldn't delete profile.", "Delete profile", JOptionPane.ERROR_MESSAGE)
        }
    }

    /**
     * Refreshes backend hints and runtime status in the General tab for [backendId] without hiding
     * either backend panel, and recalculates the capped window height.
     *
     * @param backendId The currently active TTS backend.
     */
    private fun updateBackendPanels(backendId: TtsBackendId) {
        refreshPiperRuntimeStatus()
        if (backendId == TtsBackendId.PIPER) {
            refreshInstalledPiperKeysAsync()
        }
        resizeFrame()
    }

    /**
     * Persists the trimmed Google Cloud API key and shows inline feedback only when the key is
     * cleared.
     *
     * Only clears active voice controls or reconnects the Google backend when the active profile
     * uses [TtsBackendId.GOOGLE], so saving or clearing a key never switches a Piper profile.
     */
    private fun applyGoogleApiKey() {
        val apiKey = String(googleApiKeyField.password).trim()
        googleApiKeyField.text = apiKey
        ConfigService.userSettings.googleApiKey = apiKey
        ConfigService.saveUserSettings()
        val isGoogleActive = ConfigService.userSettings.activeProfile.backend == TtsBackendId.GOOGLE
        if (apiKey.isEmpty()) {
            showGoogleHint("API key cleared.${if (isGoogleActive) " Paste a key to load voices." else ""}", Theme.error)
            if (isGoogleActive) {
                loadJob?.cancel()
                ttsProvider.invalidate()
                ttsService = null
                setVoiceControlsEnabled(false, capabilities = VoiceCapabilities())
                showError("Google Cloud API key cleared. Paste a key to load voices.")
            }
            return
        }
        if (isGoogleActive) {
            showGoogleHint("Connecting…", Theme.muted)
            switchBackend(TtsBackendId.GOOGLE) { error ->
                if (error != null) {
                    showGoogleHint(error, Theme.error)
                } else {
                    showGoogleHint("Connected.", Theme.muted)
                }
            }
        } else if (googleHintLabel.isVisible) {
            clearGoogleHint()
            resizeFrame()
        }
    }

    /** Shows wrapped [message] beside the Google Cloud API key controls using [color]. */
    private fun showGoogleHint(
        message: String,
        color: java.awt.Color,
    ) {
        googleHintLabel.foreground = color
        googleHintLabel.text = message
        googleHintLabel.toolTipText = message
        googleHintLabel.isVisible = true
        resizeFrame()
    }

    /** Hides the Google Cloud API key status message and clears its tooltip. */
    private fun clearGoogleHint() {
        googleHintLabel.text = ""
        googleHintLabel.toolTipText = null
        googleHintLabel.isVisible = false
    }

    /**
     * Sizes both tab scroll panes to the tallest tab's preferred height, capped via
     * [computeCappedViewportHeight] so the window fits on smaller/scaled screens and never jumps
     * when switching tabs.
     */
    private fun resizeFrame() {
        if (googleHintLabel.isVisible) {
            val hintWidth = (googlePanel.width - 20).coerceAtLeast(CONTENT_WIDTH - 64)
            googleHintLabel.preferredSize = null
            googleHintLabel.setSize(hintWidth, Short.MAX_VALUE.toInt())
        }
        profilePanel.preferredSize = null
        generalPanel.preferredSize = null
        val contentHeight = maxOf(profilePanel.preferredSize.height, generalPanel.preferredSize.height)

        val toolkit = Toolkit.getDefaultToolkit()
        val gc = frame.graphicsConfiguration
        val usableScreenHeight =
            if (gc != null) {
                val insets = toolkit.getScreenInsets(gc)
                gc.bounds.height - insets.top - insets.bottom
            } else {
                toolkit.screenSize.height
            }

        val selectedScrollPane = (tabbedPane.selectedComponent as? JScrollPane) ?: profileScrollPane
        if (selectedScrollPane.height == 0) {
            profileScrollPane.preferredSize = Dimension(CONTENT_WIDTH, MIN_VIEWPORT_HEIGHT)
            generalScrollPane.preferredSize = Dimension(CONTENT_WIDTH, MIN_VIEWPORT_HEIGHT)
            frame.pack()
        }

        val chromeHeight = (frame.height - selectedScrollPane.height).coerceAtLeast(0)
        val viewportHeight =
            computeCappedViewportHeight(
                contentHeight = contentHeight,
                chromeHeight = chromeHeight,
                usableScreenHeight = usableScreenHeight,
            )
        val targetSize = Dimension(CONTENT_WIDTH, viewportHeight)
        val sizeChanged =
            profileScrollPane.preferredSize != targetSize || generalScrollPane.preferredSize != targetSize
        profileScrollPane.preferredSize = Dimension(targetSize)
        generalScrollPane.preferredSize = Dimension(targetSize)
        if (sizeChanged) {
            frame.pack()
        }
        profilePanel.revalidate()
        profilePanel.repaint()
        generalPanel.revalidate()
        generalPanel.repaint()
    }

    /**
     * Switches the active backend via [ttsProvider] and reloads voice controls.
     *
     * @param backendId Backend to activate.
     * @param onResult Optional callback invoked with `null` on success or the error message on
     *   failure (not called if superseded/cancelled).
     */
    private fun switchBackend(
        backendId: TtsBackendId,
        onResult: ((error: String?) -> Unit)? = null,
    ) {
        loadJob?.cancel()
        ttsService = null
        setVoiceControlsEnabled(
            enabled = false,
            capabilities = VoiceCapabilities(supportsPitch = backendId == TtsBackendId.GOOGLE),
            pitchTooltip =
                if (backendId == TtsBackendId.GOOGLE) {
                    null
                } else {
                    "Pitch adjustment is not supported by the selected backend."
                },
        )
        if (onResult == null) {
            clearGoogleHint()
        }
        updateBackendPanels(backendId)

        loadJob =
            scope.launch {
                statusLabel.foreground = Theme.muted
                statusLabel.text = "Switching to ${backendId.displayName}…"
                try {
                    val service = ttsProvider.switchBackend(backendId)
                    if (!isActive) return@launch
                    applyLoadedService(service)
                    if (!isActive) return@launch
                    onResult?.invoke(null)
                    if (backendId == TtsBackendId.PIPER && piperCatalog.isEmpty() && piperJob?.isActive != true) {
                        loadPiperCatalog()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) return@launch
                    LOGGER.warn("Failed to switch backend to $backendId", e)
                    val message = "Couldn't switch to ${backendId.displayName}: ${e.message ?: e.javaClass.simpleName}"
                    showError(message)
                    onResult?.invoke(message)
                }
            }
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
                    applyLoadedService(service)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to load voices", e)
                    showError("Couldn't load voices: ${e.message ?: e.javaClass.simpleName}")
                }
            }
    }

    /** Populates language, voice, and capability state from [service]. */
    private suspend fun applyLoadedService(service: TTSService) {
        val languages =
            withContext(Dispatchers.IO) {
                service.getLanguages().sortedBy { displayName(it) }
            }
        val voices =
            withContext(Dispatchers.IO) {
                if (service.languageCode.isNotBlank()) service.fetchListVoiceNames(service.languageCode) else emptyList()
            }
        populating = true
        try {
            backendBox.selectedItem = service.backendId
            setItems(languageBox, languages, service.languageCode.takeIf { it.isNotBlank() })
            setItems(voiceBox, voices, service.voiceName.takeIf { it.isNotBlank() })
        } finally {
            populating = false
        }
        ttsService = service
        val hasVoices = languages.isNotEmpty()
        applyVoiceCapabilities(service, hasVoices)
        if (!hasVoices && service.backendId == TtsBackendId.PIPER) {
            statusLabel.foreground = Theme.muted
            statusLabel.text = "Download the Piper runtime and a voice model in the General tab."
        } else {
            clearStatus()
        }
    }

    /** Refreshes the runtime status label and button text from local disk. */
    private fun refreshPiperRuntimeStatus() {
        val installed = piperManager.isRuntimeInstalled()
        piperRuntimeLabel.text = if (installed) "Runtime installed" else "Runtime missing. Requires Python 3."
        piperRuntimeLabel.foreground = if (installed) Theme.muted else Theme.error
        piperRuntimeButton.text = if (installed) "Update runtime" else "Install runtime"
    }

    /** Refreshes the set of locally installed Piper voice keys on [Dispatchers.IO]. */
    private fun refreshInstalledPiperKeysAsync() {
        installedKeysJob?.cancel()
        installedKeysJob =
            scope.launch {
                val keys =
                    withContext(Dispatchers.IO) {
                        piperManager.listInstalledVoices().map { it.key }.toSet()
                    }
                installedPiperKeys = keys
                piperCatalogBox.repaint()
                updatePiperVoiceButtons(busy = piperJob?.isActive == true)
            }
    }

    /** Refreshes the set of locally installed Piper voice keys off the EDT and updates buttons. */
    private suspend fun refreshInstalledPiperKeys() {
        installedPiperKeys = withContext(Dispatchers.IO) { piperManager.listInstalledVoices().map { it.key }.toSet() }
        piperCatalogBox.repaint()
        updatePiperVoiceButtons(busy = piperJob?.isActive == true)
    }

    /** Fetches the remote Piper voice catalog and populates the language/voice selectors. */
    private fun loadPiperCatalog(forceRefresh: Boolean = false) {
        piperJob?.cancel()
        piperJob =
            scope.launch {
                setPiperBusy(true, indeterminate = true, message = "Loading Piper voice catalog…")
                try {
                    val catalog = piperManager.fetchVoiceCatalog(forceRefresh = forceRefresh)
                    installedPiperKeys = withContext(Dispatchers.IO) { piperManager.listInstalledVoices().map { it.key }.toSet() }
                    piperCatalog = catalog
                    val languages =
                        listOf(ALL_LANGUAGES) + catalog.map { it.languageCode }.distinct().sortedBy { displayName(it) }
                    val activeProfile = ConfigService.userSettings.activeProfile
                    val preferredLanguage =
                        activeProfile.backendVoices[TtsBackendId.PIPER.name]?.languageCode
                            ?: activeProfile.languageCode
                    val preferredFilter =
                        if (languages.contains(preferredLanguage)) {
                            preferredLanguage
                        } else {
                            ALL_LANGUAGES
                        }
                    setItems(piperLanguageFilterBox, languages, preferredFilter)
                    applyPiperCatalogFilter()
                    clearPiperHint()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to load Piper voice catalog", e)
                    setPiperHint("Couldn't load catalog: ${e.message ?: e.javaClass.simpleName}", Theme.error)
                } finally {
                    setPiperBusy(false)
                }
            }
    }

    /** Filters [piperCatalog] by the currently selected language filter. */
    private fun applyPiperCatalogFilter() {
        val filter = piperLanguageFilterBox.selectedItem as? String ?: ALL_LANGUAGES
        val filtered =
            if (filter == ALL_LANGUAGES) {
                piperCatalog
            } else {
                piperCatalog.filter { it.languageCode == filter }
            }
        val wasPopulating = populating
        populating = true
        try {
            piperCatalogBox.model = DefaultComboBoxModel(filtered.toTypedArray())
            val selected =
                filtered.firstOrNull { it.key == ttsService?.voiceName }
                    ?: filtered.firstOrNull { it.key in installedPiperKeys }
                    ?: filtered.firstOrNull()
            piperCatalogBox.selectedItem = selected
        } finally {
            populating = wasPopulating
        }
        updatePiperVoiceButtons(busy = piperJob?.isActive == true)
    }

    /** Enables/disables the download and delete buttons for the selected Piper catalog entry. */
    private fun updatePiperVoiceButtons(busy: Boolean = false) {
        val selected = piperCatalogBox.selectedItem as? PiperVoiceInfo
        val installed = selected != null && selected.key in installedPiperKeys
        piperDownloadVoiceButton.isEnabled = !busy && selected != null && !installed
        piperDownloadVoiceButton.text = if (installed) "Installed" else "Download"
        piperDeleteVoiceButton.isEnabled = !busy && installed
    }

    /** Installs or updates `piper-tts` (`OHF-Voice/piper1-gpl`) in the local venv. */
    private fun downloadPiperRuntime() {
        if (piperJob?.isActive == true) return
        piperJob =
            scope.launch {
                var finished = false
                setPiperBusy(true, indeterminate = true, message = "Installing Piper runtime…")
                try {
                    piperManager.installRuntime { status ->
                        javax.swing.SwingUtilities.invokeLater {
                            if (!finished) {
                                piperProgressBar.isIndeterminate = true
                                piperProgressBar.string = "Working…"
                                setPiperHint(status, Theme.muted)
                            }
                        }
                    }
                    refreshPiperRuntimeStatus()
                    setPiperHint("Piper runtime (piper1-gpl) installed.", Theme.muted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to install Piper runtime", e)
                    setPiperHint("Runtime install failed: ${e.message ?: e.javaClass.simpleName}", Theme.error)
                } finally {
                    finished = true
                    setPiperBusy(false)
                }
            }
    }

    /** Downloads the currently selected Piper voice model and refreshes the active service. */
    private fun downloadSelectedPiperVoice() {
        val selected = piperCatalogBox.selectedItem as? PiperVoiceInfo ?: return
        if (piperJob?.isActive == true) return
        val initiatingProfileId = ConfigService.userSettings.activeProfileId
        piperJob =
            scope.launch {
                var finished = false
                setPiperBusy(true, indeterminate = selected.sizeBytes <= 0L, message = "Downloading ${selected.key}…")
                try {
                    piperManager.downloadVoice(selected) { downloaded, total ->
                        javax.swing.SwingUtilities.invokeLater {
                            if (!finished) {
                                updatePiperProgress(downloaded, total, "Downloading ${selected.key}…")
                            }
                        }
                    }
                    refreshInstalledPiperKeys()
                    reloadActivePiperService(
                        selectVoiceKey = selected.key,
                        languageCode = selected.languageCode,
                        expectedProfileId = initiatingProfileId,
                    )
                    setPiperHint("Downloaded ${selected.key}.", Theme.muted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to download Piper voice ${selected.key}", e)
                    setPiperHint("Download failed: ${e.message ?: e.javaClass.simpleName}", Theme.error)
                } finally {
                    finished = true
                    setPiperBusy(false)
                }
            }
    }

    /** Deletes the currently selected Piper voice model from local disk. */
    private fun deleteSelectedPiperVoice() {
        val selected = piperCatalogBox.selectedItem as? PiperVoiceInfo ?: return
        if (piperJob?.isActive == true) return
        val initiatingProfileId = ConfigService.userSettings.activeProfileId
        piperJob =
            scope.launch {
                setPiperBusy(true, indeterminate = true, message = "Deleting ${selected.key}…")
                try {
                    withContext(Dispatchers.IO) { piperManager.deleteVoice(selected.key) }
                    refreshInstalledPiperKeys()
                    reloadActivePiperService(
                        selectVoiceKey = null,
                        languageCode = null,
                        expectedProfileId = initiatingProfileId,
                        reconcileActiveIfMissing = true,
                    )
                    setPiperHint("Deleted ${selected.key}.", Theme.muted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to delete Piper voice ${selected.key}", e)
                    setPiperHint("Delete failed: ${e.message ?: e.javaClass.simpleName}", Theme.error)
                } finally {
                    setPiperBusy(false)
                }
            }
    }

    /**
     * Reloads the active [TTSService] voice cache when Piper is selected.
     *
     * Auto-selects [selectVoiceKey] only if [expectedProfileId] is still active when selection
     * runs (after [TTSService.refreshVoices] finishes), so a profile switch during download or
     * voice refresh cannot overwrite the newly active profile's voice. When
     * [reconcileActiveIfMissing] is `true`, a newly active Piper profile whose saved model was
     * just deleted is reconciled onto an installed voice.
     */
    private suspend fun reloadActivePiperService(
        selectVoiceKey: String?,
        languageCode: String?,
        expectedProfileId: String? = null,
        reconcileActiveIfMissing: Boolean = false,
    ) {
        if (ConfigService.userSettings.activeProfile.backend != TtsBackendId.PIPER) return
        val service = ttsService ?: ttsProvider.get()
        if (service.backendId != TtsBackendId.PIPER) return
        withContext(Dispatchers.IO) {
            service.refreshVoices(
                expectedProfileId = expectedProfileId,
                reconcileActiveIfMissing = reconcileActiveIfMissing,
            )
            if (selectVoiceKey != null && languageCode != null) {
                service.selectVoice(languageCode, selectVoiceKey, expectedProfileId = expectedProfileId)
            }
        }
        val activeProfile = ConfigService.userSettings.activeProfile
        if (loadJob?.isActive != true &&
            service.backendId == activeProfile.backend &&
            (expectedProfileId == null || reconcileActiveIfMissing || activeProfile.id == expectedProfileId)
        ) {
            applyLoadedService(service)
        }
    }

    /** Updates the progress bar during a Piper runtime or voice download. */
    private fun updatePiperProgress(
        downloaded: Long,
        total: Long,
        prefix: String,
    ) {
        if (total > 0L) {
            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
            piperProgressBar.isIndeterminate = false
            piperProgressBar.value = pct
            piperProgressBar.string = "$pct% (${formatSize(downloaded)} / ${formatSize(total)})"
        } else {
            piperProgressBar.isIndeterminate = true
            piperProgressBar.string = formatSize(downloaded)
        }
        piperHintLabel.foreground = Theme.muted
        piperHintLabel.text = prefix
        piperHintLabel.toolTipText = prefix
        piperHintLabel.isVisible = true
    }

    /** Enables or disables Piper download controls and toggles progress bar visibility. */
    private fun setPiperBusy(
        busy: Boolean,
        indeterminate: Boolean = false,
        message: String? = null,
    ) {
        piperRuntimeButton.isEnabled = !busy
        piperLanguageFilterBox.isEnabled = !busy
        piperCatalogBox.isEnabled = !busy
        piperRefreshCatalogButton.isEnabled = !busy
        piperProgressBar.isVisible = busy
        piperProgressBar.isIndeterminate = busy && indeterminate
        if (busy) {
            piperProgressBar.value = 0
            piperProgressBar.string = if (indeterminate) "Working…" else "0%"
            piperDownloadVoiceButton.isEnabled = false
            piperDeleteVoiceButton.isEnabled = false
            if (message != null) {
                setPiperHint(message, Theme.muted)
            }
        } else {
            updatePiperVoiceButtons(busy = false)
        }
        resizeFrame()
    }

    /** Updates the status hint inside the Piper downloads panel and ensures it is visible. */
    private fun setPiperHint(
        text: String,
        color: java.awt.Color,
    ) {
        piperHintLabel.foreground = color
        piperHintLabel.text = text
        piperHintLabel.toolTipText = text
        piperHintLabel.isVisible = true
    }

    /** Hides the Piper downloads status line when there is no active message to report. */
    private fun clearPiperHint() {
        piperHintLabel.text = " "
        piperHintLabel.toolTipText = null
        piperHintLabel.isVisible = false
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
            applyVoiceCapabilities(service, hasVoices = true)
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
                if (service.voiceName.isBlank()) {
                    showError("Select or download a voice before playing a preview.")
                    return@launch
                }
                val audio = runInterruptible(Dispatchers.IO) { service.synthesize(text) }
                previewButton.text = "Playing…"
                audioStreamService.streamToSpeakers(audio.pcmBytes, audio.sampleRateHz.toFloat())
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

    /** Applies the active voice's speed and pitch capabilities to the settings controls. */
    private fun applyVoiceCapabilities(
        service: TTSService,
        hasVoices: Boolean,
    ) {
        val capabilities = service.voiceCapabilities()
        val subject = if (service.backendId == TtsBackendId.PIPER) "the selected backend" else "the selected voice"
        setVoiceControlsEnabled(
            enabled = hasVoices,
            capabilities = capabilities,
            speedEnabledWithoutVoices = !hasVoices && service.backendId == TtsBackendId.PIPER,
            speedTooltip = "Speed adjustment is not supported by $subject.",
            pitchTooltip = "Pitch adjustment is not supported by $subject.",
        )
    }

    /** Enables or disables the controls that need an active TTS service and voice list. */
    private fun setVoiceControlsEnabled(
        enabled: Boolean,
        capabilities: VoiceCapabilities = VoiceCapabilities(),
        speedEnabledWithoutVoices: Boolean = false,
        speedTooltip: String? = null,
        pitchTooltip: String? = null,
    ) {
        listOf(languageBox, voiceBox).forEach { it.isEnabled = enabled }
        speedControl.isEnabled = (enabled || speedEnabledWithoutVoices) && capabilities.supportsSpeed
        pitchControl.isEnabled = enabled && capabilities.supportsPitch
        speedControl.toolTipText = if (!capabilities.supportsSpeed) speedTooltip else null
        pitchControl.toolTipText = if (!capabilities.supportsPitch) pitchTooltip else null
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

    /** Formats a byte count as a compact MB string for download labels. */
    private fun formatSize(bytes: Long): String = "%.1f MB".format(Locale.ROOT, bytes / (1024.0 * 1024.0))

    /** Minimal 14x14 vector info (`i`) icon painted symmetrically in [Theme.muted]. */
    private object InfoIcon : Icon {
        private const val SIZE = 14

        override fun getIconWidth(): Int = SIZE

        override fun getIconHeight(): Int = SIZE

        override fun paintIcon(
            c: Component?,
            g: Graphics,
            x: Int,
            y: Int,
        ) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                g2.color = Theme.muted
                val stroke = 1.2
                val pad = stroke / 2.0
                val diameter = SIZE - stroke
                g2.stroke = BasicStroke(stroke.toFloat())
                g2.draw(Ellipse2D.Double(x + pad, y + pad, diameter, diameter))

                val centerX = x + SIZE / 2.0
                val dotSize = 1.6
                g2.fill(Ellipse2D.Double(centerX - dotSize / 2.0, y + 3.3, dotSize, dotSize))
                val stemWidth = 1.3
                g2.fill(RoundRectangle2D.Double(centerX - stemWidth / 2.0, y + 6.2, stemWidth, 4.5, 0.8, 0.8))
            } finally {
                g2.dispose()
            }
        }
    }

    /**
     * Vertical [GridBagLayout] panel that tracks the scroll viewport width so horizontal scrolling
     * is never needed and controls expand cleanly whether or not the vertical scrollbar is shown.
     */
    private class ScrollablePanel :
        JPanel(GridBagLayout()),
        Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(
            visibleRect: Rectangle?,
            orientation: Int,
            direction: Int,
        ): Int = 16

        override fun getScrollableBlockIncrement(
            visibleRect: Rectangle?,
            orientation: Int,
            direction: Int,
        ): Int = visibleRect?.height ?: 16

        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    /** Renders profiles in the profile selector by their display name. */
    private inner class ProfileRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>?,
            value: Any?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component =
            super.getListCellRendererComponent(
                list,
                (value as? ConfigService.Profile)?.name ?: value,
                index,
                isSelected,
                cellHasFocus,
            )
    }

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

    /** Renders the Piper catalog language filter with an "All languages" entry. */
    private inner class PiperLanguageFilterRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>?,
            value: Any?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            val label =
                when (val code = value as? String) {
                    null -> ""
                    ALL_LANGUAGES -> "All languages"
                    else -> displayName(code)
                }
            return super.getListCellRendererComponent(list, label, index, isSelected, cellHasFocus)
        }
    }

    /** Renders remote Piper catalog entries with quality, size, and install state. */
    private inner class PiperVoiceRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>?,
            value: Any?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            val label =
                (value as? PiperVoiceInfo)?.let { info ->
                    val installedSuffix = if (info.key in installedPiperKeys) " [Installed]" else ""
                    val size = if (info.sizeBytes > 0) ", ${formatSize(info.sizeBytes)}" else ""
                    "${info.name} (${info.quality}$size)$installedSuffix"
                } ?: ""
            return super.getListCellRendererComponent(list, label, index, isSelected, cellHasFocus)
        }
    }
}
