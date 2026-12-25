package dev.botak.client

import com.formdev.flatlaf.FlatDarkLaf
import dev.botak.client.subtitle.SubtitleServer
import dev.botak.client.update.UpdateInstaller
import dev.botak.client.windows.AppWindow
import dev.botak.client.windows.SettingsWindow
import dev.botak.client.windows.SubtitleControl
import dev.botak.client.windows.Tray
import dev.botak.client.windows.UpdateUiState
import dev.botak.client.windows.UpdateWindow
import dev.botak.core.services.AudioStreamService
import dev.botak.core.services.ConfigService
import dev.botak.core.update.GitHubReleaseClient
import dev.botak.core.update.UpdateCheckResult
import dev.botak.core.update.UpdateService
import dev.botak.core.update.VersionProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.awt.Desktop
import java.io.IOException
import java.net.URI
import javax.swing.ButtonGroup
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/** Logger for the application bootstrap. */
private val LOGGER = LoggerFactory.getLogger("dev.botak.client.App")

/**
 * Launches the desktop application.
 *
 * Installs the FlatLaf dark look and feel and builds the [App] on the event dispatch thread.
 */
fun start() {
    FlatDarkLaf.setup()
    SwingUtilities.invokeLater { App().launch() }
}

/**
 * The running application: owns the shared services and windows and wires them together.
 *
 * It shows the input window ([AppWindow]), installs the tray icon ([Tray]) and the global hotkey,
 * opens the settings ([SettingsWindow]) and update ([UpdateWindow]) windows on demand, and feeds
 * the now-playing text to the OBS subtitle page ([SubtitleServer]).
 *
 * Must be created and used on the event dispatch thread.
 */
private class App : SubtitleControl {
    /** Scope for all UI coroutines; its default dispatcher is the event dispatch thread. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val appState = AppState()
    private val ttsProvider = TtsProvider()
    private val audioStreamService = AudioStreamService()
    private val subtitleServer = SubtitleServer()
    private val updateService by lazy { UpdateService(VersionProvider(), GitHubReleaseClient()) }
    private val updateInstaller by lazy { UpdateInstaller() }

    private val appWindow =
        AppWindow(
            scope = scope,
            ttsProvider = ttsProvider,
            audioStreamService = audioStreamService,
            appState = appState,
            contextMenu = ::buildContextMenu,
            onClose = ::exit,
        )
    private val settingsWindow =
        SettingsWindow(
            scope = scope,
            ttsProvider = ttsProvider,
            audioStreamService = audioStreamService,
            subtitles = this,
            onSelectProfile = ::activateProfile,
            onProfilesChanged = ::onProfilesChanged,
        )
    private val updateWindow =
        UpdateWindow(
            onClose = ::closeUpdateWindow,
            onUpdate = ::downloadUpdate,
            onOpenReleasePage = ::openReleasePage,
        )
    private val tray =
        Tray(
            onSettings = { SwingUtilities.invokeLater { settingsWindow.show() } },
            onCheckForUpdates = { SwingUtilities.invokeLater { checkForUpdates() } },
            onEnabledChanged = { enabled -> SwingUtilities.invokeLater { appWindow.enabled = enabled } },
            subtitlesEnabled = ConfigService.userSettings.subtitlesEnabled,
            onSubtitlesChanged = { enabled -> SwingUtilities.invokeLater { setEnabled(enabled) } },
            onExit = { SwingUtilities.invokeLater { exit() } },
            profiles = ConfigService.userSettings.profiles,
            activeProfileId = ConfigService.userSettings.activeProfileId,
            onSelectProfile = { id -> SwingUtilities.invokeLater { activateProfile(id) } },
        )

    private var updateJob: Job? = null
    private var updateState: UpdateUiState = UpdateUiState.Hidden
        set(value) {
            field = value
            updateWindow.render(value)
        }

    override val enabled: Boolean
        get() = ConfigService.userSettings.subtitlesEnabled

    override val url: String
        get() = subtitleServer.url

    override var error: String? = null
        private set

    /**
     * Shows the input window and starts the background pieces: the tray icon, the global hotkey,
     * the subtitle page (if the user had it switched on) and warming up the TTS service so the
     * first message is spoken without the connection delay.
     */
    fun launch() {
        appWindow.show()
        tray.install()
        registerGlobalHotkey { SwingUtilities.invokeLater { appWindow.toggleVisibility() } }

        if (enabled) {
            startSubtitleServer()
        }
        scope.launch(Dispatchers.IO) {
            appState.nowPlayingText.collect { subtitleServer.publish(it) }
        }
        scope.launch {
            try {
                ttsProvider.get()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not fatal: the next request retries and reports the failure in the window.
                LOGGER.warn("Couldn't connect to the TTS service at startup", e)
            }
        }
    }

    /**
     * Switches the OBS subtitle page on or off, persists the choice, and reflects the result in
     * the tray toggle and the settings window. If the page cannot be started, [error] says why.
     */
    override fun setEnabled(enabled: Boolean) {
        ConfigService.userSettings.subtitlesEnabled = enabled
        ConfigService.saveUserSettings()
        if (enabled) {
            startSubtitleServer()
        } else {
            subtitleServer.stop()
            error = null
        }
        tray.setSubtitlesChecked(enabled)
        settingsWindow.refreshSubtitles()
    }

    /** Starts the subtitle server, recording a user-facing [error] if its port is unavailable. */
    private fun startSubtitleServer() {
        error =
            try {
                subtitleServer.start()
                null
            } catch (e: IOException) {
                LOGGER.warn("Failed to start the subtitle server", e)
                "Couldn't start the subtitle page: ${e.message ?: "the port is unavailable"}"
            }
    }

    /**
     * Activates the voice profile identified by [profileId], updating playback volume, the tray
     * submenu, and the settings window (which also syncs the shared [TtsProvider]).
     */
    private fun activateProfile(profileId: String) {
        val profile = ConfigService.setActiveProfile(profileId)
        audioStreamService.volumeFactor = profile.volume
        tray.updateProfiles(ConfigService.userSettings.profiles, profile.id)
        settingsWindow.refreshForActiveProfile(profile)
    }

    /** Refreshes the tray Profile submenu after profiles are created, renamed, or deleted. */
    private fun onProfilesChanged() {
        val settings = ConfigService.userSettings
        tray.updateProfiles(settings.profiles, settings.activeProfileId)
    }

    /**
     * Builds the menu shown when the input window is right-clicked. It reaches the same windows as
     * the tray menu, so the app stays usable on systems without a system tray.
     */
    private fun buildContextMenu(): JPopupMenu {
        val menu = JPopupMenu()
        menu.add(JMenuItem("Settings").apply { addActionListener { settingsWindow.show() } })
        val profileMenu = JMenu("Profile")
        val profileGroup = ButtonGroup()
        val settings = ConfigService.userSettings
        settings.profiles.forEach { profile ->
            val item = JRadioButtonMenuItem(profile.name, profile.id == settings.activeProfileId)
            item.addActionListener { activateProfile(profile.id) }
            profileGroup.add(item)
            profileMenu.add(item)
        }
        menu.add(profileMenu)
        menu.add(JMenuItem("Check for updates…").apply { addActionListener { checkForUpdates() } })
        menu.addSeparator()
        menu.add(JMenuItem("Exit").apply { addActionListener { exit() } })
        return menu
    }

    /**
     * Checks GitHub for a newer release and shows the result in the update dialog. Does nothing
     * if a check or a download is already in progress.
     */
    private fun checkForUpdates() {
        if (updateState is UpdateUiState.Checking || updateState is UpdateUiState.Downloading) return
        updateJob?.cancel()
        updateState = UpdateUiState.Checking
        updateJob =
            scope.launch {
                val result = withContext(Dispatchers.IO) { updateService.checkForUpdate() }
                updateState =
                    when (result) {
                        is UpdateCheckResult.UpToDate ->
                            UpdateUiState.UpToDate(result.current.toString())
                        is UpdateCheckResult.UpdateAvailable ->
                            UpdateUiState.Available(
                                latest = result.latest.toString(),
                                changelog = result.changelog,
                                setupAssetUrl = result.setupAssetUrl,
                                htmlUrl = result.htmlUrl,
                            )
                        is UpdateCheckResult.Failed -> {
                            LOGGER.warn(result.reason, result.cause)
                            UpdateUiState.Error("Couldn't check for updates.")
                        }
                    }
            }
    }

    /**
     * Downloads the installer at [setupAssetUrl] while showing its progress, launches it, and
     * exits the app so the installer can replace it. A failed download is shown as an error.
     */
    private fun downloadUpdate(setupAssetUrl: String) {
        updateJob?.cancel()
        updateState = UpdateUiState.Downloading(null)
        updateJob =
            scope.launch {
                try {
                    updateInstaller.downloadAndRun(
                        setupAssetUrl = setupAssetUrl,
                        onProgress = { downloaded, total ->
                            val progress = if (total > 0) downloaded.toFloat() / total else null
                            SwingUtilities.invokeLater {
                                if (updateState is UpdateUiState.Downloading) {
                                    updateState = UpdateUiState.Downloading(progress)
                                }
                            }
                        },
                        onReadyToExit = { SwingUtilities.invokeLater { exit() } },
                    )
                } catch (e: CancellationException) {
                    // The user closed the dialog; propagate the cancellation without an error.
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("Update download failed", e)
                    updateState =
                        UpdateUiState.Error(
                            message = "Couldn't download the update.",
                            title = "Couldn't download the update",
                        )
                }
            }
    }

    /** Opens the release page at [htmlUrl] in the default browser and closes the update dialog. */
    private fun openReleasePage(htmlUrl: String) {
        try {
            Desktop.getDesktop().browse(URI(htmlUrl))
        } catch (e: Exception) {
            LOGGER.warn("Failed to open release page", e)
        }
        updateState = UpdateUiState.Hidden
    }

    /** Cancels any update check or download in progress and closes the update dialog. */
    private fun closeUpdateWindow() {
        updateJob?.cancel()
        updateState = UpdateUiState.Hidden
    }

    /** Releases the hotkey, tray icon, subtitle server and windows, then ends the process. */
    private fun exit() {
        unregisterGlobalHotkey()
        tray.remove()
        subtitleServer.stop()
        scope.cancel()
        appWindow.dispose()
        settingsWindow.dispose()
        updateWindow.dispose()
        exitProcess(0)
    }
}
