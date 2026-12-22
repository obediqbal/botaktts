package dev.botak.client.windows

import dev.botak.client.SpeakerIcon
import org.slf4j.LoggerFactory
import java.awt.CheckboxMenuItem
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon

private val LOGGER = LoggerFactory.getLogger("dev.botak.client.windows.Tray")

/**
 * The BotakTTS system tray icon and its menu.
 *
 * The menu offers Settings, Check for updates, an Enabled toggle that hides or shows the input
 * window, an OBS Subtitles toggle, and Exit. Nothing is shown until [install] is called.
 *
 * @param onSettings Called when the Settings item is selected.
 * @param onCheckForUpdates Called when the "Check for updates…" item is selected.
 * @param onEnabledChanged Called with the new state when the Enabled toggle changes.
 * @param subtitlesEnabled Initial checked state of the OBS Subtitles toggle.
 * @param onSubtitlesChanged Called with the new state when the OBS Subtitles toggle changes.
 * @param onExit Called when the Exit item is selected.
 */
class Tray(
    private val onSettings: () -> Unit,
    private val onCheckForUpdates: () -> Unit,
    private val onEnabledChanged: (Boolean) -> Unit,
    subtitlesEnabled: Boolean,
    private val onSubtitlesChanged: (Boolean) -> Unit,
    private val onExit: () -> Unit,
) {
    private val subtitlesItem = CheckboxMenuItem("OBS Subtitles", subtitlesEnabled)
    private var trayIcon: TrayIcon? = null

    /**
     * Adds the icon to the system tray.
     *
     * @return `true` if the icon was added; `false` if this platform has no system tray or the
     *   icon could not be added.
     */
    fun install(): Boolean {
        if (!SystemTray.isSupported()) {
            LOGGER.debug("System tray not supported")
            return false
        }

        val popup = PopupMenu()

        val settingsItem = MenuItem("Settings")
        settingsItem.addActionListener { onSettings() }
        popup.add(settingsItem)

        val updatesItem = MenuItem("Check for updates…")
        updatesItem.addActionListener { onCheckForUpdates() }
        popup.add(updatesItem)

        val enabledItem = CheckboxMenuItem("Enabled", true)
        enabledItem.addItemListener {
            LOGGER.debug("Enabled toggle: ${enabledItem.state}")
            onEnabledChanged(enabledItem.state)
        }
        popup.add(enabledItem)

        subtitlesItem.addItemListener {
            LOGGER.debug("OBS Subtitles toggle: ${subtitlesItem.state}")
            onSubtitlesChanged(subtitlesItem.state)
        }
        popup.add(subtitlesItem)

        val exitItem = MenuItem("Exit")
        exitItem.addActionListener { onExit() }
        popup.add(exitItem)

        val icon =
            TrayIcon(SpeakerIcon.image(64), "Botak TTS", popup).apply {
                isImageAutoSize = true
            }
        return try {
            SystemTray.getSystemTray().add(icon)
            trayIcon = icon
            true
        } catch (e: Exception) {
            LOGGER.error("Error while adding system tray icon: ${e.message}")
            false
        }
    }

    /**
     * Updates the checked state of the OBS Subtitles toggle without invoking its callback, e.g.
     * after the setting was changed in the settings window.
     *
     * @param enabled The state to show.
     */
    fun setSubtitlesChecked(enabled: Boolean) {
        subtitlesItem.state = enabled
    }

    /** Removes the icon from the system tray. Does nothing if it was never installed. */
    fun remove() {
        trayIcon?.let { SystemTray.getSystemTray().remove(it) }
        trayIcon = null
    }
}
