package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import dev.botak.client.AppState
import dev.botak.client.SpeakerIcon
import dev.botak.client.Theme
import dev.botak.client.TtsProvider
import dev.botak.client.forceFocusToWindow
import dev.botak.core.services.AudioStreamService
import dev.botak.core.services.ConfigService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.slf4j.LoggerFactory
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import javax.swing.BorderFactory
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTextField
import javax.swing.UIManager
import javax.swing.WindowConstants

private val LOGGER = LoggerFactory.getLogger("dev.botak.client.AppWindow")

/** Width of the input window in pixels; the height follows from its content. */
private const val WINDOW_WIDTH = 500

/** Corner radius of the input card in pixels. */
private const val CARD_ARC = 16

/**
 * The main floating input window of the BotakTTS application.
 *
 * An undecorated, always-on-top window holding a rounded card with the text field that drives TTS
 * playback, a status icon that doubles as the stop button, and a status line showing what is
 * playing or why the last request failed. Where the display supports it the window is per-pixel
 * translucent, so the card overlays other applications without fully occluding them.
 *
 * Pressing Enter speaks the typed text: it is synthesized, then streamed to the virtual
 * microphone (and optionally the default speakers when enabled in settings) while [appState]
 * carries it as the now-playing text. The card can be dragged anywhere
 * on screen by its padding, and right-clicking it opens the menu supplied by [contextMenu].
 *
 * The window is shown when it is both [enabled] and not hidden by [toggleVisibility]. Whenever it
 * gains focus the text field is focused so the user can type immediately.
 *
 * All members must be used on the event dispatch thread.
 *
 * @param scope Scope for the playback coroutines; its dispatcher must be the event dispatch thread.
 * @param ttsProvider Supplies the service used to synthesize speech.
 * @param audioStreamService Service used to stream audio to the virtual microphone and optionally
 *   the default speakers.
 * @param appState Shared UI state updated with the now-playing text for the subtitle page.
 * @param contextMenu Builds the menu shown when the card is right-clicked.
 * @param onClose Called when the user closes the window (for example with Alt+F4).
 */
class AppWindow(
    private val scope: CoroutineScope,
    private val ttsProvider: TtsProvider,
    private val audioStreamService: AudioStreamService,
    private val appState: AppState,
    private val contextMenu: () -> JPopupMenu,
    private val onClose: () -> Unit,
) {
    private val frame = JFrame("Botak TTS")
    private val input = JTextField()
    private val statusIcon = StatusIconButton(::stopTts)
    private val statusLabel = JLabel()
    private var playbackJob: Job? = null
    private var hiddenByHotkey = false

    /**
     * Whether the app is enabled. A disabled app keeps its window hidden regardless of the hotkey.
     */
    var enabled: Boolean = true
        set(value) {
            field = value
            LOGGER.debug("${if (value) "Enabling" else "Disabling"} AppWindow")
            updateVisibility()
        }

    init {
        val translucent =
            GraphicsEnvironment
                .getLocalGraphicsEnvironment()
                .defaultScreenDevice
                .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT)

        frame.isUndecorated = true
        frame.isAlwaysOnTop = true
        frame.iconImages = listOf(SpeakerIcon.image(16), SpeakerIcon.image(32), SpeakerIcon.image(64))
        frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        if (translucent) {
            frame.background = Color(0, 0, 0, 0)
        }
        frame.contentPane = buildCard(translucent)
        // The status line must have its text before packing, or it would be laid out with no height.
        showIdleStatus()
        frame.pack()
        frame.setSize(WINDOW_WIDTH, frame.height)
        frame.setLocationRelativeTo(null)

        frame.addWindowListener(
            object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent) = onClose()
            },
        )
        frame.addWindowFocusListener(
            object : WindowFocusListener {
                override fun windowGainedFocus(e: WindowEvent) {
                    LOGGER.debug("AppWindow gained focus")
                    input.requestFocusInWindow()
                }

                override fun windowLostFocus(e: WindowEvent) {
                    LOGGER.debug("AppWindow lost focus")
                }
            },
        )
    }

    /** Shows the window (unless the app is disabled) and focuses the text field. */
    fun show() {
        hiddenByHotkey = false
        updateVisibility()
    }

    /**
     * Hides the window if it is showing and shows it otherwise, as driven by the global hotkey.
     * When it becomes visible it is forced to the foreground so the user can type immediately.
     */
    fun toggleVisibility() {
        hiddenByHotkey = !hiddenByHotkey
        updateVisibility()
        if (frame.isVisible) {
            LOGGER.debug("Requesting focus")
            forceFocusToWindow(frame)
        }
    }

    /** Releases the window. The instance must not be used afterwards. */
    fun dispose() {
        frame.dispose()
    }

    /** Applies the combination of [enabled] and the hotkey toggle to the window. */
    private fun updateVisibility() {
        frame.isVisible = enabled && !hiddenByHotkey
    }

    /**
     * Builds the rounded card with the text field and the status line.
     *
     * @param translucent Whether the window is per-pixel translucent. If not, the card fills the
     *   whole window with an opaque color instead of painting rounded, see-through corners.
     */
    private fun buildCard(translucent: Boolean): JPanel {
        val card =
            object : JPanel(BorderLayout(0, 6)) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        if (translucent) {
                            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                            g2.color = Theme.cardBackground
                            g2.fillRoundRect(0, 0, width, height, CARD_ARC, CARD_ARC)
                        } else {
                            g2.color = Theme.cardBackgroundOpaque
                            g2.fillRect(0, 0, width, height)
                        }
                    } finally {
                        g2.dispose()
                    }
                }
            }
        card.isOpaque = !translucent
        card.border = BorderFactory.createEmptyBorder(14, 14, 10, 14)

        input.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "What should I say?")
        input.putClientProperty(FlatClientProperties.TEXT_FIELD_LEADING_COMPONENT, statusIcon)
        input.putClientProperty(FlatClientProperties.STYLE, "arc: 12; margin: 6,4,6,8")
        input.font = input.font.deriveFont(15f)
        input.addActionListener { startTts() }

        statusLabel.font = statusLabel.font.deriveFont(12f)
        statusLabel.border = BorderFactory.createEmptyBorder(0, 2, 0, 2)

        card.add(input, BorderLayout.CENTER)
        card.add(statusLabel, BorderLayout.SOUTH)

        val mouseHandler = DragAndMenuHandler()
        listOf(card, statusLabel).forEach {
            it.addMouseListener(mouseHandler)
            it.addMouseMotionListener(mouseHandler)
        }
        return card
    }

    /**
     * Synthesizes and plays back the typed text.
     *
     * Does nothing if a request is already in progress or the input is blank. The input is cleared
     * on submission; synthesis and streaming then run in a coroutine that [stopTts] can cancel.
     * A failure is shown on the status line and leaves the window ready for the next request.
     */
    private fun startTts() {
        if (playbackJob?.isActive == true) return
        val text = input.text
        if (text.isBlank()) return
        input.text = ""

        playbackJob =
            scope.launch {
                setBusy(StatusIconButton.State.LOADING)
                showStatus("Synthesizing…", Theme.muted)
                try {
                    val ttsService = ttsProvider.get()
                    val speech = runInterruptible(Dispatchers.IO) { ttsService.synthesize(text) }

                    setBusy(StatusIconButton.State.PLAYING)
                    showStatus("Now playing: $text", Theme.muted)
                    appState.updateNowPlaying(text)
                    audioStreamService.streamToVirtualAudio(
                        speech.pcmBytes,
                        speech.sampleRateHz.toFloat(),
                        alsoPlayToSpeakers = ConfigService.userSettings.speakerPlaybackEnabled,
                    )
                    showIdleStatus()
                } catch (e: CancellationException) {
                    showIdleStatus()
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Failed to speak", e)
                    showStatus("Couldn't speak: ${e.message ?: e.javaClass.simpleName}", Theme.error)
                } finally {
                    // Runs on normal completion, on failure and on cancellation mid-stream.
                    appState.clearNowPlaying()
                    setBusy(StatusIconButton.State.IDLE)
                }
            }
    }

    /**
     * Stops the audio that is currently playing. Does nothing while idle or while speech is still
     * being synthesized.
     */
    private fun stopTts() {
        if (statusIcon.state == StatusIconButton.State.PLAYING) {
            playbackJob?.cancel()
        }
    }

    /** Reflects the playback [state] in the status icon and dims the input text while busy. */
    private fun setBusy(state: StatusIconButton.State) {
        statusIcon.state = state
        input.foreground =
            if (state == StatusIconButton.State.IDLE) UIManager.getColor("TextField.foreground") else Theme.muted
    }

    /** Shows the idle status line. */
    private fun showIdleStatus() = showStatus("Now playing: Nothing", Theme.muted)

    /** Shows [text] on the status line in [color]; the full text is available as a tooltip. */
    private fun showStatus(
        text: String,
        color: Color,
    ) {
        statusLabel.text = text
        statusLabel.foreground = color
        statusLabel.toolTipText = text
    }

    /** Moves the window while the card is dragged and opens the context menu on right-click. */
    private inner class DragAndMenuHandler : MouseAdapter() {
        private var dragOffset: Point? = null

        override fun mousePressed(e: MouseEvent) {
            if (maybeShowMenu(e)) return
            val pointer = e.locationOnScreen
            dragOffset = Point(pointer.x - frame.x, pointer.y - frame.y)
        }

        override fun mouseDragged(e: MouseEvent) {
            val offset = dragOffset ?: return
            val pointer = e.locationOnScreen
            frame.setLocation(pointer.x - offset.x, pointer.y - offset.y)
        }

        override fun mouseReleased(e: MouseEvent) {
            dragOffset = null
            maybeShowMenu(e)
        }

        /** Opens the context menu if [e] is the platform's popup trigger; returns whether it did. */
        private fun maybeShowMenu(e: MouseEvent): Boolean {
            if (!e.isPopupTrigger) return false
            contextMenu().show(e.component, e.x, e.y)
            return true
        }
    }
}
