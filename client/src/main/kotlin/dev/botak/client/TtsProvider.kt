package dev.botak.client

import dev.botak.core.services.ConfigService
import dev.botak.core.services.TTSService
import dev.botak.core.services.TtsBackendId
import dev.botak.core.services.createTtsBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Creates and caches the shared [TTSService] on first use, off the UI thread.
 *
 * Constructing a [TTSService] can hit the network (for Google Cloud) or read local model metadata
 * (for Piper). The windows therefore ask for the service through [get] from a coroutine instead of
 * constructing it while building the UI. A failed attempt is not cached: the next call tries
 * again. Calling [switchBackend] persists the new choice, discards the cached service, and creates
 * one for the requested [TtsBackendId]. Calling [syncWithActiveProfile] refreshes the cached
 * service in place when the active profile uses the same backend, or replaces it when the backend
 * differs. Calling [invalidate] discards the cached service without changing the active backend.
 *
 * @param readActiveBackend Supplies the currently persisted [TtsBackendId] for the active profile.
 * @param persistActiveBackend Saves a newly selected [TtsBackendId] for the active profile.
 * @param readActiveProfileId Supplies the identifier of the currently active profile.
 * @param factory Builds the service for a given [TtsBackendId]; overridable so tests can supply a
 *   fake or failing factory.
 */
class TtsProvider(
    private val readActiveBackend: () -> TtsBackendId = { ConfigService.userSettings.activeProfile.backend },
    private val persistActiveBackend: (TtsBackendId) -> Unit = { id ->
        ConfigService.setActiveProfileBackend(id)
    },
    private val readActiveProfileId: () -> String = { ConfigService.userSettings.activeProfileId },
    private val factory: (TtsBackendId) -> TTSService = { id -> TTSService(createTtsBackend(id)) },
) {
    private val mutex = Mutex()
    private val cacheLock = Any()
    private var generation = 0L

    @Volatile
    private var service: TTSService? = null

    @Volatile
    private var cachedBackendId: TtsBackendId? = null

    @Volatile
    private var cachedProfileId: String? = null

    /**
     * Returns the shared service for the active profile, creating or synchronizing it on
     * [Dispatchers.IO] when needed.
     *
     * Always acquires [mutex] and re-checks the active backend and profile after any suspending
     * sync or creation so a concurrent switch never causes a stale service to be returned.
     *
     * @return the ready-to-use service matching the active profile.
     * @throws Exception whatever the backend factory throws when initialization fails.
     */
    suspend fun get(): TTSService = getOrSync(forceSync = false)

    /**
     * Switches the active backend to [backendId], persists the selection, replaces the cached
     * service, and returns the new instance.
     *
     * @param backendId The backend to activate.
     * @return the newly created [TTSService] for [backendId].
     * @throws Exception whatever the backend factory throws when initialization fails.
     */
    suspend fun switchBackend(backendId: TtsBackendId): TTSService =
        mutex.withLock {
            persistActiveBackend(backendId)
            val activeProfileId = readActiveProfileId()
            val startGen =
                synchronized(cacheLock) {
                    service = null
                    cachedBackendId = null
                    cachedProfileId = null
                    ++generation
                }
            createAndCache(backendId, activeProfileId, startGen)
        }

    /**
     * Synchronizes the cached [TTSService] with the currently active profile.
     *
     * When a service is already cached for the active profile's backend, calls
     * [TTSService.syncFromActiveProfile] and returns it without recreating the backend or
     * refetching voices. Otherwise discards any cached service, advances the generation counter,
     * and creates a fresh service for the active backend. Re-checks the active backend and profile
     * after any suspending operation so concurrent switches converge to the latest profile.
     *
     * @return the ready-to-use [TTSService] aligned with the active profile.
     * @throws Exception whatever the backend factory throws when initialization fails.
     */
    suspend fun syncWithActiveProfile(): TTSService = getOrSync(forceSync = true)

    /**
     * Resolves a service matching the active backend and profile under [mutex], looping if either
     * changes while syncing or constructing the service.
     */
    private suspend fun getOrSync(forceSync: Boolean): TTSService {
        mutex.withLock {
            var syncedOnce = false
            while (true) {
                val activeBackend = readActiveBackend()
                val activeProfileId = readActiveProfileId()
                val cached = synchronized(cacheLock) { service?.takeIf { cachedBackendId == activeBackend } }
                if (cached != null) {
                    val needsSync =
                        (forceSync && !syncedOnce) ||
                            synchronized(cacheLock) { cachedProfileId != activeProfileId }
                    if (!needsSync) {
                        return cached
                    }
                    withContext(Dispatchers.IO) { cached.syncFromActiveProfile() }
                    syncedOnce = true
                    if (readActiveBackend() == activeBackend && readActiveProfileId() == activeProfileId) {
                        synchronized(cacheLock) {
                            if (service === cached) {
                                cachedProfileId = activeProfileId
                            }
                        }
                        return cached
                    }
                    continue
                }
                val startGen =
                    synchronized(cacheLock) {
                        service = null
                        cachedBackendId = null
                        cachedProfileId = null
                        ++generation
                    }
                val created = createAndCache(activeBackend, activeProfileId, startGen)
                if (readActiveBackend() == activeBackend && readActiveProfileId() == activeProfileId) {
                    return created
                }
                syncedOnce = false
            }
        }
    }

    /**
     * Discards any cached service so the next [get] creates a fresh instance.
     *
     * Also advances the generation counter so an in-flight creation started before invalidation
     * cannot repopulate the cache with a stale service.
     */
    fun invalidate() {
        synchronized(cacheLock) {
            generation++
            service = null
            cachedBackendId = null
            cachedProfileId = null
        }
    }

    /** Runs [factory] on [Dispatchers.IO] and caches the result if [generation] still matches [startGen]. */
    private suspend fun createAndCache(
        backendId: TtsBackendId,
        profileId: String,
        startGen: Long,
    ): TTSService {
        val created = withContext(Dispatchers.IO) { factory(backendId) }
        synchronized(cacheLock) {
            if (generation == startGen) {
                service = created
                cachedBackendId = backendId
                cachedProfileId = profileId
            }
        }
        return created
    }
}
