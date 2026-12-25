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
 * @param factory Builds the service for a given [TtsBackendId]; overridable so tests can supply a
 *   fake or failing factory.
 * @param readActiveBackend Supplies the currently persisted [TtsBackendId] for the active profile.
 * @param persistActiveBackend Saves a newly selected [TtsBackendId] for the active profile.
 */
class TtsProvider(
    private val readActiveBackend: () -> TtsBackendId = { ConfigService.userSettings.activeProfile.backend },
    private val persistActiveBackend: (TtsBackendId) -> Unit = { id ->
        ConfigService.userSettings.activeProfile.backend = id
        ConfigService.saveUserSettings()
    },
    private val factory: (TtsBackendId) -> TTSService = { id -> TTSService(createTtsBackend(id)) },
) {
    private val mutex = Mutex()
    private val cacheLock = Any()
    private var generation = 0L

    @Volatile
    private var service: TTSService? = null

    /**
     * Returns the shared service, creating it on [Dispatchers.IO] if this is the first successful
     * call. Concurrent callers share a single creation attempt.
     *
     * @return the ready-to-use service.
     * @throws Exception whatever the backend factory throws when initialization fails.
     */
    suspend fun get(): TTSService =
        service ?: mutex.withLock {
            val startGen = synchronized(cacheLock) { generation }
            service ?: createAndCache(readActiveBackend(), startGen)
        }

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
            val startGen =
                synchronized(cacheLock) {
                    service = null
                    ++generation
                }
            createAndCache(backendId, startGen)
        }

    /**
     * Synchronizes the cached [TTSService] with the currently active profile.
     *
     * When a service is already cached for the active profile's backend, calls
     * [TTSService.syncFromActiveProfile] and returns it without recreating the backend or
     * refetching voices. Otherwise discards any cached service, advances the generation counter,
     * and creates a fresh service for the active backend.
     *
     * @return the ready-to-use [TTSService] aligned with the active profile.
     * @throws Exception whatever the backend factory throws when initialization fails.
     */
    suspend fun syncWithActiveProfile(): TTSService =
        mutex.withLock {
            val activeBackend = readActiveBackend()
            val current = service
            if (current != null && current.backendId == activeBackend) {
                withContext(Dispatchers.IO) { current.syncFromActiveProfile() }
                return@withLock current
            }
            val startGen =
                synchronized(cacheLock) {
                    service = null
                    ++generation
                }
            createAndCache(activeBackend, startGen)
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
        }
    }

    /** Runs [factory] on [Dispatchers.IO] and caches the result if [generation] still matches [startGen]. */
    private suspend fun createAndCache(
        backendId: TtsBackendId,
        startGen: Long,
    ): TTSService {
        val created = withContext(Dispatchers.IO) { factory(backendId) }
        synchronized(cacheLock) {
            if (generation == startGen) {
                service = created
            }
        }
        return created
    }
}
