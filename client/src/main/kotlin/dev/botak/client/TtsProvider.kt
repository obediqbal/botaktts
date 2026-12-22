package dev.botak.client

import dev.botak.core.services.TTSService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Creates the shared [TTSService] on first use, off the UI thread.
 *
 * Constructing a [TTSService] fetches an access token and the voice list over the network, so it
 * can be slow and can fail. The windows therefore ask for the service through [get] from a
 * coroutine instead of constructing it while building the UI. A failed attempt is not cached: the
 * next call tries again, so the app recovers once the network or the token issuer is back.
 *
 * @param factory Builds the service; overridable so tests can supply a fake or a failing factory.
 */
class TtsProvider(
    private val factory: () -> TTSService = ::TTSService,
) {
    private val mutex = Mutex()

    @Volatile
    private var service: TTSService? = null

    /**
     * Returns the shared service, creating it on [Dispatchers.IO] if this is the first successful
     * call. Concurrent callers share a single creation attempt.
     *
     * @return the ready-to-use service.
     * @throws Exception whatever the service constructor throws when it cannot reach the API.
     */
    suspend fun get(): TTSService =
        service ?: mutex.withLock {
            service ?: withContext(Dispatchers.IO) { factory() }.also { service = it }
        }
}
