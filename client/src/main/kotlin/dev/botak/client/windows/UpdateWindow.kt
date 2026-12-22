package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import dev.botak.client.SpeakerIcon
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.WindowConstants
import kotlin.math.roundToInt

/** Width of the update dialog content in pixels. */
private const val DIALOG_WIDTH = 420

/** Maximum height of the scrollable changelog in pixels. */
private const val CHANGELOG_MAX_HEIGHT = 240

/** UI state for the update dialog. */
sealed interface UpdateUiState {
    /** The dialog is not shown. */
    object Hidden : UpdateUiState

    /** A check is in progress. */
    object Checking : UpdateUiState

    /**
     * The running version is the latest.
     *
     * @property version The current version string (e.g. `"1.1.0"`).
     */
    data class UpToDate(
        val version: String,
    ) : UpdateUiState

    /**
     * A newer release is available.
     *
     * @property latest The newer version string.
     * @property changelog Release notes (may be blank).
     * @property setupAssetUrl Installer download URL, or `null` if absent.
     * @property htmlUrl Release page URL (fallback link).
     */
    data class Available(
        val latest: String,
        val changelog: String,
        val setupAssetUrl: String?,
        val htmlUrl: String,
    ) : UpdateUiState

    /**
     * The installer is downloading.
     *
     * @property progress Fraction in `0.0..1.0`, or `null` if total size is unknown.
     */
    data class Downloading(
        val progress: Float?,
    ) : UpdateUiState

    /**
     * The check or download failed.
     *
     * @property message A friendly, non-technical summary.
     * @property title Heading shown above [message]. Defaults to `"Couldn't check for updates"`.
     */
    data class Error(
        val message: String,
        val title: String = "Couldn't check for updates",
    ) : UpdateUiState
}

/**
 * The update dialog. Shows the content for the state passed to [render] and is hidden while the
 * state is [UpdateUiState.Hidden].
 *
 * All members must be used on the event dispatch thread.
 *
 * @param onClose Called when the user dismisses the dialog.
 * @param onUpdate Called with the installer URL when the user chooses to update.
 * @param onOpenReleasePage Called with the release page URL when no installer asset is available.
 */
class UpdateWindow(
    private val onClose: () -> Unit,
    private val onUpdate: (setupAssetUrl: String) -> Unit,
    private val onOpenReleasePage: (htmlUrl: String) -> Unit,
) {
    private val dialog = JDialog(null as java.awt.Frame?, "BotakTTS Updates")

    /** The download progress bar while the dialog shows [UpdateUiState.Downloading]. */
    private var progressBar: JProgressBar? = null

    init {
        dialog.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        dialog.setIconImages(listOf(SpeakerIcon.image(16), SpeakerIcon.image(32)))
        dialog.isResizable = false
        dialog.addWindowListener(
            object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent) = onClose()
            },
        )
    }

    /**
     * Shows the dialog content for [state], or hides the dialog for [UpdateUiState.Hidden].
     *
     * Consecutive [UpdateUiState.Downloading] states only move the progress bar, so frequent
     * progress updates do not rebuild the dialog.
     *
     * @param state The state to show.
     */
    fun render(state: UpdateUiState) {
        if (state is UpdateUiState.Hidden) {
            progressBar = null
            dialog.isVisible = false
            return
        }
        val bar = progressBar
        if (state is UpdateUiState.Downloading && bar != null) {
            applyProgress(bar, state.progress)
            return
        }
        progressBar = null

        val content = JPanel()
        content.layout = BoxLayout(content, BoxLayout.Y_AXIS)
        content.border = BorderFactory.createEmptyBorder(16, 16, 16, 16)

        when (state) {
            is UpdateUiState.Hidden -> Unit

            is UpdateUiState.Checking -> {
                content.add(heading("Checking for updates…"))
                content.add(Box.createVerticalStrut(12))
                content.add(leftAligned(JProgressBar().apply { isIndeterminate = true }))
            }

            is UpdateUiState.UpToDate -> {
                content.add(heading("You're up to date"))
                content.add(Box.createVerticalStrut(12))
                content.add(leftAligned(JLabel("You're on the latest version (v${state.version}).")))
                content.add(Box.createVerticalStrut(12))
                content.add(buttons(button("Close", onClose)))
            }

            is UpdateUiState.Available -> {
                content.add(heading("Update available"))
                content.add(Box.createVerticalStrut(12))
                content.add(leftAligned(JLabel("v${state.latest} is available.")))
                if (state.changelog.isNotBlank()) {
                    content.add(Box.createVerticalStrut(12))
                    content.add(leftAligned(changelog(state.changelog)))
                }
                content.add(Box.createVerticalStrut(12))
                val action =
                    if (state.setupAssetUrl != null) {
                        button("Update & Restart") { onUpdate(state.setupAssetUrl) }
                    } else {
                        button("Open release page") { onOpenReleasePage(state.htmlUrl) }
                    }
                content.add(buttons(button("Later", onClose), action))
                dialog.rootPane.defaultButton = action
            }

            is UpdateUiState.Downloading -> {
                content.add(heading("Downloading update…"))
                content.add(Box.createVerticalStrut(12))
                val newBar = JProgressBar(0, 100)
                applyProgress(newBar, state.progress)
                progressBar = newBar
                content.add(leftAligned(newBar))
            }

            is UpdateUiState.Error -> {
                content.add(heading(state.title))
                content.add(Box.createVerticalStrut(12))
                content.add(leftAligned(JLabel(state.message)))
                content.add(Box.createVerticalStrut(12))
                content.add(buttons(button("Close", onClose)))
            }
        }

        content.preferredSize = Dimension(DIALOG_WIDTH, content.preferredSize.height)
        val wasVisible = dialog.isVisible
        dialog.contentPane = content
        dialog.pack()
        if (!wasVisible) {
            dialog.setLocationRelativeTo(null)
            dialog.isVisible = true
        }
        dialog.toFront()
    }

    /** Releases the dialog. The instance must not be used afterwards. */
    fun dispose() {
        dialog.dispose()
    }

    /**
     * Shows [progress] on [bar].
     *
     * @param progress Fraction in `0.0..1.0`, or `null` to show an indeterminate bar.
     */
    private fun applyProgress(
        bar: JProgressBar,
        progress: Float?,
    ) {
        bar.isIndeterminate = progress == null
        if (progress != null) {
            bar.value = (progress.coerceIn(0f, 1f) * 100).roundToInt()
        }
    }

    /** Creates the dialog heading. */
    private fun heading(text: String): JComponent =
        leftAligned(
            JLabel(text).apply {
                putClientProperty(FlatClientProperties.STYLE_CLASS, "h3")
            },
        )

    /** Creates a button labelled [text] that invokes [action]. */
    private fun button(
        text: String,
        action: () -> Unit,
    ): JButton = JButton(text).apply { addActionListener { action() } }

    /** Lays [buttons] out in a row aligned to the trailing edge. */
    private fun buttons(vararg buttons: JButton): JComponent =
        leftAligned(
            JPanel(FlowLayout(FlowLayout.TRAILING, 8, 0)).apply {
                buttons.forEach { add(it) }
            },
        )

    /** Creates a read-only, wrapping, scrollable view of the release notes. */
    private fun changelog(text: String): JComponent {
        val area = JTextArea(text)
        area.isEditable = false
        area.lineWrap = true
        area.wrapStyleWord = true
        area.caretPosition = 0
        // Size the text to the dialog width first so its preferred height reflects the wrapping.
        area.setSize(DIALOG_WIDTH - 24, Short.MAX_VALUE.toInt())
        val scrollPane = JScrollPane(area)
        val height = minOf(area.preferredSize.height + 8, CHANGELOG_MAX_HEIGHT)
        scrollPane.preferredSize = Dimension(DIALOG_WIDTH, height)
        scrollPane.maximumSize = Dimension(Int.MAX_VALUE, height)
        return scrollPane
    }

    /** Aligns [component] to the left edge of the vertical box and returns it. */
    private fun <T : JComponent> leftAligned(component: T): T {
        component.alignmentX = Component.LEFT_ALIGNMENT
        return component
    }
}
