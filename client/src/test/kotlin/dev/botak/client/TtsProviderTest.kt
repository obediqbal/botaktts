package dev.botak.client

import dev.botak.core.services.TTSService
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * Unit tests for [TtsProvider]. The factory is replaced so no [TTSService] is really constructed
 * (which would need the network).
 */
class TtsProviderTest {
    @Test
    fun `get creates the service once and returns the same instance afterwards`() =
        runBlocking {
            val service = mockk<TTSService>()
            val calls = AtomicInteger()
            val provider =
                TtsProvider {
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
                TtsProvider {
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
                TtsProvider {
                    if (calls.incrementAndGet() == 1) throw RuntimeException("token issuer down")
                    service
                }

            val ex = assertFailsWith<RuntimeException> { provider.get() }
            assertEquals("token issuer down", ex.message)
            assertSame(service, provider.get())
            assertEquals(2, calls.get())
        }
}
