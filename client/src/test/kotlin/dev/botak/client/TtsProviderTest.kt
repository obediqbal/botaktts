package dev.botak.client

import dev.botak.core.services.TTSService
import dev.botak.core.services.TtsBackendId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * Unit tests for [TtsProvider]. Backend lookup, persistence, and creation are replaced so tests
 * never touch the network or the real settings file.
 */
class TtsProviderTest {
    @Test
    fun `get creates the service once and returns the same instance afterwards`() =
        runBlocking {
            val service = mockk<TTSService>()
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                ) {
                    calls.incrementAndGet()
                    service
                }

            assertSame(service, provider.get())
            assertSame(service, provider.get())
            assertEquals(1, calls.get())
        }

    @Test
    fun `concurrent callers share a single creation`() =
        runBlocking {
            val service = mockk<TTSService>()
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                ) {
                    calls.incrementAndGet()
                    Thread.sleep(100)
                    service
                }

            val results = (1..8).map { async { provider.get() } }.awaitAll()

            results.forEach { assertSame(service, it) }
            assertEquals(1, calls.get())
        }

    @Test
    fun `a failed creation is not cached and the next call retries`() =
        runBlocking {
            val service = mockk<TTSService>()
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                ) {
                    if (calls.incrementAndGet() == 1) throw RuntimeException("token issuer down")
                    service
                }

            val ex = assertFailsWith<RuntimeException> { provider.get() }
            assertEquals("token issuer down", ex.message)
            assertSame(service, provider.get())
            assertEquals(2, calls.get())
        }

    @Test
    fun `switchBackend persists selection and replaces cached service`() =
        runBlocking {
            val googleService = mockk<TTSService>()
            val piperService = mockk<TTSService>()
            var storedBackend = TtsBackendId.GOOGLE
            val requested = mutableListOf<TtsBackendId>()
            val provider =
                TtsProvider(
                    readActiveBackend = { storedBackend },
                    persistActiveBackend = { storedBackend = it },
                ) { id ->
                    requested.add(id)
                    if (id == TtsBackendId.GOOGLE) googleService else piperService
                }

            assertSame(googleService, provider.get())
            assertSame(piperService, provider.switchBackend(TtsBackendId.PIPER))
            assertSame(piperService, provider.get())
            assertEquals(listOf(TtsBackendId.GOOGLE, TtsBackendId.PIPER), requested)
            assertEquals(TtsBackendId.PIPER, storedBackend)
        }

    @Test
    fun `invalidate clears cached service so next get recreates it`() =
        runBlocking {
            val first = mockk<TTSService>()
            val second = mockk<TTSService>()
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                ) {
                    if (calls.incrementAndGet() == 1) first else second
                }

            assertSame(first, provider.get())
            provider.invalidate()
            assertSame(second, provider.get())
            assertEquals(2, calls.get())
        }

    @Test
    fun `invalidate during in-flight get prevents caching stale service`() =
        runBlocking {
            val stale = mockk<TTSService>()
            val fresh = mockk<TTSService>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                ) {
                    if (calls.incrementAndGet() == 1) {
                        started.countDown()
                        assertEquals(true, release.await(5, TimeUnit.SECONDS))
                        stale
                    } else {
                        fresh
                    }
                }

            val inFlight = async(Dispatchers.Default) { provider.get() }
            assertEquals(true, started.await(5, TimeUnit.SECONDS))
            provider.invalidate()
            release.countDown()

            assertSame(stale, inFlight.await())
            assertSame(fresh, provider.get())
            assertEquals(2, calls.get())
        }

    @Test
    fun `syncWithActiveProfile reuses cached service on same backend and syncs it`() =
        runBlocking {
            val googleService = mockk<TTSService>(relaxed = true)
            every { googleService.backendId } returns TtsBackendId.GOOGLE
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                ) {
                    calls.incrementAndGet()
                    googleService
                }

            assertSame(googleService, provider.get())
            assertSame(googleService, provider.syncWithActiveProfile())
            assertEquals(1, calls.get())
            verify(exactly = 1) { googleService.syncFromActiveProfile() }
        }

    @Test
    fun `syncWithActiveProfile replaces cached service when active backend changes`() =
        runBlocking {
            val googleService = mockk<TTSService>(relaxed = true)
            every { googleService.backendId } returns TtsBackendId.GOOGLE
            val piperService = mockk<TTSService>(relaxed = true)
            every { piperService.backendId } returns TtsBackendId.PIPER
            var activeBackend = TtsBackendId.GOOGLE
            val requested = mutableListOf<TtsBackendId>()
            val provider =
                TtsProvider(
                    readActiveBackend = { activeBackend },
                    persistActiveBackend = {},
                ) { id ->
                    requested.add(id)
                    if (id == TtsBackendId.GOOGLE) googleService else piperService
                }

            assertSame(googleService, provider.get())
            activeBackend = TtsBackendId.PIPER
            assertSame(piperService, provider.syncWithActiveProfile())
            assertSame(piperService, provider.get())
            assertEquals(listOf(TtsBackendId.GOOGLE, TtsBackendId.PIPER), requested)
            verify(exactly = 0) { googleService.syncFromActiveProfile() }
        }

    @Test
    fun `get waits for in-flight sync and returns service for newly active backend`() =
        runBlocking {
            val googleService = mockk<TTSService>(relaxed = true)
            every { googleService.backendId } returns TtsBackendId.GOOGLE
            val piperService = mockk<TTSService>(relaxed = true)
            every { piperService.backendId } returns TtsBackendId.PIPER

            val syncEntered = CountDownLatch(1)
            val releaseSync = CountDownLatch(1)
            every { googleService.syncFromActiveProfile() } answers {
                syncEntered.countDown()
                assertEquals(true, releaseSync.await(5, TimeUnit.SECONDS))
            }

            var activeBackend = TtsBackendId.GOOGLE
            var activeProfileId = "google-1"
            val provider =
                TtsProvider(
                    readActiveBackend = { activeBackend },
                    persistActiveBackend = { activeBackend = it },
                    readActiveProfileId = { activeProfileId },
                ) { id ->
                    if (id == TtsBackendId.GOOGLE) googleService else piperService
                }

            // Warm cache with Google.
            assertSame(googleService, provider.get())

            // Start an in-flight sync holding the mutex on Google.
            val inFlightSync = async(Dispatchers.Default) { provider.syncWithActiveProfile() }
            assertEquals(true, syncEntered.await(5, TimeUnit.SECONDS))

            // User switches to Piper while sync holds the mutex.
            activeBackend = TtsBackendId.PIPER
            activeProfileId = "piper-1"

            val pendingGet = async(Dispatchers.Default) { provider.get() }
            // Release the Google sync so pendingGet can proceed.
            releaseSync.countDown()

            assertSame(piperService, inFlightSync.await())
            assertSame(piperService, pendingGet.await())
        }

    @Test
    fun `get syncs cached service when active profile id changes on same backend`() =
        runBlocking {
            val googleService = mockk<TTSService>(relaxed = true)
            every { googleService.backendId } returns TtsBackendId.GOOGLE
            var activeProfileId = "google-a"
            val calls = AtomicInteger()
            val provider =
                TtsProvider(
                    readActiveBackend = { TtsBackendId.GOOGLE },
                    persistActiveBackend = {},
                    readActiveProfileId = { activeProfileId },
                ) {
                    calls.incrementAndGet()
                    googleService
                }

            assertSame(googleService, provider.get())
            verify(exactly = 0) { googleService.syncFromActiveProfile() }

            activeProfileId = "google-b"
            assertSame(googleService, provider.get())
            assertEquals(1, calls.get())
            verify(exactly = 1) { googleService.syncFromActiveProfile() }
        }

    @Test
    fun `get retries when backend switches to Piper during its own Google sync`() =
        runBlocking {
            val googleService = mockk<TTSService>(relaxed = true)
            every { googleService.backendId } returns TtsBackendId.GOOGLE
            val piperService = mockk<TTSService>(relaxed = true)
            every { piperService.backendId } returns TtsBackendId.PIPER

            var activeBackend = TtsBackendId.GOOGLE
            var activeProfileId = "google-a"
            every { googleService.syncFromActiveProfile() } answers {
                // Simulate profile switching to Piper while get()'s own Google sync is running.
                activeBackend = TtsBackendId.PIPER
                activeProfileId = "piper-b"
            }

            val requested = mutableListOf<TtsBackendId>()
            val provider =
                TtsProvider(
                    readActiveBackend = { activeBackend },
                    persistActiveBackend = { activeBackend = it },
                    readActiveProfileId = { activeProfileId },
                ) { id ->
                    requested.add(id)
                    if (id == TtsBackendId.GOOGLE) googleService else piperService
                }

            assertSame(googleService, provider.get())
            // Change profile id on Google so get() must run syncFromActiveProfile().
            activeProfileId = "google-b"
            assertSame(piperService, provider.get())
            assertEquals(listOf(TtsBackendId.GOOGLE, TtsBackendId.PIPER), requested)
        }
}
