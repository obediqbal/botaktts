package dev.botak.client.windows

import dev.botak.client.SpeakerIcon
import dev.botak.core.services.ConfigService
import org.slf4j.LoggerFactory
import java.awt.CheckboxMenuItem
import java.awt.Menu
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon

private val LOGGER = LoggerFactory.getLogger("dev.botak.client.windows.Tray")

/**
 * The BotakTTS system tray icon and its menu.
 *
 * The menu offers Settings, a Profile submenu for quick switching, Check for updates, an Enabled
 * toggle that hides or shows the input window, an OBS Subtitles toggle, and Exit. Nothing is shown
 * until [install] is called.
 *
 * @param onSettings Called when the Settings item is selected.
 * @param onCheckForUpdates Called when the "Check for updates…" item is selected.
 * @param onEnabledChanged Called with the new state when the Enabled toggle changes.
 * @param subtitlesEnabled Initial checked state of the OBS Subtitles toggle.
 * @param onSubtitlesChanged Called with the new state when the OBS Subtitles toggle changes.
 * @param onExit Called when the Exit item is selected.
 * @param profiles Initial voice profiles shown in the Profile submenu.
 * @param activeProfileId Identifier of the initially checked profile.
 * @param onSelectProfile Called with the selected profile id when the user picks a profile.
 */
class Tray(
    private val onSettings: () -> Unit,
    private val onCheckForUpdates: () -> Unit,
    private val onEnabledChanged: (Boolean) -> Unit,
    subtitlesEnabled: Boolean,
    private val onSubtitlesChanged: (Boolean) -> Unit,
    private val onExit: () -> Unit,
    profiles: List<ConfigService.Profile> = emptyList(),
    activeProfileId: String = "",
    private val onSelectProfile: (String) -> Unit = {},
) {
    private val profileMenu = Menu("Profile")
    private val subtitlesItem = CheckboxMenuItem("OBS Subtitles", subtitlesEnabled)
    private var trayIcon: TrayIcon? = null

    init {
        updateProfiles(profiles, activeProfileId)
    }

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

        popup.add(profileMenu)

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
     * Rebuilds the Profile submenu with [profiles], checking [activeProfileId] without invoking
     * [onSelectProfile].
     *
     * @param profiles Current list of voice profiles to display.
     * @param activeProfileId Identifier of the profile to mark as checked.
     */
    fun updateProfiles(
        profiles: List<ConfigService.Profile>,
        activeProfileId: String,
    ) {
        profileMenu.removeAll()
        profiles.forEach { profile ->
            val item = CheckboxMenuItem(profile.name, profile.id == activeProfileId)
            item.addItemListener {
                if (item.state) {
                    LOGGER.debug("Profile selected from tray: ${profile.name} (${profile.id})")
                    onSelectProfile(profile.id)
                } else {
                    // Prevent unchecking the active profile from leaving no selection checked.
                    item.state = true
                }
            }
            profileMenu.add(item)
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
