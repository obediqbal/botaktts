package dev.botak.client.subtitle

import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Unit tests for [SubtitleServer], exercised over real loopback HTTP connections. Each test binds
 * port `0` so the system picks a free port and tests never collide with a running app.
 */
class SubtitleServerTest {
    /** Starts a server on a free port, runs [block], and always stops the server afterwards. */
    private fun withServer(block: (SubtitleServer) -> Unit) {
        val server = SubtitleServer(port = 0)
        server.start()
        try {
            block(server)
        } finally {
            server.stop()
        }
    }

    /** Opens a GET connection to [path] on [server] with short timeouts. */
    private fun open(
        server: SubtitleServer,
        path: String,
    ): HttpURLConnection {
        val connection = URI(server.url).resolve(path).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        return connection
    }

    /**
     * Reads the next server-sent event from [reader] and returns its `data:` payload, skipping
     * keep-alive comments.
     */
    private fun nextEventData(reader: BufferedReader): String {
        while (true) {
            val line = reader.readLine() ?: error("event stream closed")
            if (line.startsWith("data: ")) return line.removePrefix("data: ")
        }
    }

    @Test
    fun `url reflects the bound port and is loopback only`() {
        withServer { server ->
            assertTrue(server.isRunning)
            assertTrue(Regex("http://127\\.0\\.0\\.1:[1-9]\\d*/").matches(server.url), "unexpected url ${server.url}")
        }
    }

    @Test
    fun `root serves the subtitle page as html`() {
        withServer { server ->
            val connection = open(server, "/")

            assertEquals(200, connection.responseCode)
            assertEquals("text/html; charset=utf-8", connection.contentType)
            val body = connection.inputStream.bufferedReader().readText()
            assertTrue(body.contains("new EventSource('events')"))
            assertTrue(body.contains("background: transparent"))
        }
    }

    @Test
    fun `unknown paths return 404`() {
        withServer { server ->
            assertEquals(404, open(server, "/other").responseCode)
        }
    }

    @Test
    fun `event stream starts with the current text and then follows published text`() {
        withServer { server ->
            server.publish("already playing")
            val connection = open(server, "/events")

            assertEquals(200, connection.responseCode)
            assertEquals("text/event-stream; charset=utf-8", connection.contentType)
            connection.inputStream.bufferedReader().use { reader ->
                assertEquals("""{"text":"already playing"}""", nextEventData(reader))

                server.publish("next line")
                assertEquals("""{"text":"next line"}""", nextEventData(reader))

                server.publish("")
                assertEquals("""{"text":""}""", nextEventData(reader))
            }
        }
    }

    @Test
    fun `published text is json escaped onto a single event line`() {
        withServer { server ->
            val connection = open(server, "/events")
            connection.inputStream.bufferedReader().use { reader ->
                nextEventData(reader)

                server.publish("line one\nsaid \"hi\" </script>")
                assertEquals("""{"text":"line one\nsaid \"hi\" </script>"}""", nextEventData(reader))
            }
        }
    }

    @Test
    fun `every connected page receives published text`() {
        withServer { server ->
            val first = open(server, "/events").inputStream.bufferedReader()
            val second = open(server, "/events").inputStream.bufferedReader()
            try {
                nextEventData(first)
                nextEventData(second)

                server.publish("to everyone")
                assertEquals("""{"text":"to everyone"}""", nextEventData(first))
                assertEquals("""{"text":"to everyone"}""", nextEventData(second))
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun `stop ends the event stream and the server can be started again`() {
        val server = SubtitleServer(port = 0)
        server.start()
        val reader = open(server, "/events").inputStream.bufferedReader()
        nextEventData(reader)

        server.stop()

        assertFalse(server.isRunning)
        // Once the server is stopped the stream ends (or the connection is reset) instead of
        // staying open until the read timeout, and no further events arrive.
        val remaining =
            try {
                reader.readLines()
            } catch (e: SocketTimeoutException) {
                fail("the event stream was left open after stop()")
            } catch (e: IOException) {
                emptyList()
            }
        assertTrue(remaining.none { it.startsWith("data: ") })

        server.start()
        try {
            assertTrue(server.isRunning)
            assertEquals(200, open(server, "/").responseCode)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `start and stop are idempotent`() {
        val server = SubtitleServer(port = 0)
        server.stop()
        server.start()
        val url = server.url
        server.start()
        assertEquals(url, server.url)
        server.stop()
        server.stop()
        assertFalse(server.isRunning)
    }

    @Test
    fun `non-GET requests return 405 on page and event endpoints`() {
        withServer { server ->
            for (method in listOf("HEAD", "POST")) {
                for (path in listOf("/", "/events")) {
                    val connection = open(server, path)
                    connection.requestMethod = method
                    assertEquals(405, connection.responseCode, "$method $path should return 405")
                }
            }
        }
    }

    @Test
    fun `start throws when the port is already in use`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { occupied ->
            val server = SubtitleServer(port = occupied.localPort)

            assertFailsWith<IOException> { server.start() }
            assertFalse(server.isRunning)
        }
    }
}
