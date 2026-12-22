package dev.botak.client.subtitle

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.botak.core.services.ConfigService
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Serves the now-playing text as a web page for an OBS browser source.
 *
 * The server listens on the loopback interface only, so the page is reachable from this computer
 * but not from the network. It exposes two endpoints:
 * - `/` — a transparent page showing the current text as white, black-outlined subtitles.
 * - `/events` — a [server-sent events](https://html.spec.whatwg.org/multipage/server-sent-events.html)
 *   stream the page listens to. Each event carries `{"text": "..."}`; an empty text clears the
 *   subtitle.
 *
 * Text is pushed to connected pages by [publish]. The server does nothing until [start] is called
 * and can be started and stopped repeatedly.
 *
 * @param port TCP port to listen on, in `1..65535`, or `0` to let the system pick a free port.
 *   Defaults to `subtitles.port` from the configuration.
 */
class SubtitleServer(
    private val port: Int = ConfigService.getInt("subtitles.port"),
) {
    companion object {
        private val LOGGER = LoggerFactory.getLogger(SubtitleServer::class.java)
        private val MAPPER = ObjectMapper()

        /** How often a keep-alive comment is sent so closed connections are noticed and dropped. */
        private const val HEARTBEAT_SECONDS = 15L

        /**
         * The subtitle page. The text sits at the bottom centre and wraps to the page width; the
         * outline is built from text shadows so it also renders on the older browser engines
         * bundled with OBS. The text is cleared when the connection to the app is lost.
         */
        internal val PAGE =
            """
            <!doctype html>
            <html>
            <head>
            <meta charset="utf-8">
            <title>Botak TTS Subtitles</title>
            <style>
              html, body { margin: 0; height: 100%; background: transparent; overflow: hidden; }
              body { display: flex; align-items: flex-end; justify-content: center; }
              #text {
                box-sizing: border-box; width: 100%; padding: 0 4vw 6vh;
                text-align: center; overflow-wrap: anywhere;
                color: #fff; font: 700 48px/1.25 "Segoe UI", system-ui, sans-serif;
                text-shadow:
                  -3px -3px 0 #000, 0 -3px 0 #000, 3px -3px 0 #000,
                  -3px 0 0 #000, 3px 0 0 #000,
                  -3px 3px 0 #000, 0 3px 0 #000, 3px 3px 0 #000;
              }
            </style>
            </head>
            <body>
            <div id="text"></div>
            <script>
              var el = document.getElementById('text');
              var source = new EventSource('events');
              source.onmessage = function (e) { el.textContent = JSON.parse(e.data).text; };
              source.onerror = function () { el.textContent = ''; };
            </script>
            </body>
            </html>
            """.trimIndent()
    }

    private val lock = Any()
    private val clients = CopyOnWriteArrayList<HttpExchange>()
    private var server: HttpServer? = null
    private var requestExecutor: ExecutorService? = null
    private var heartbeat: ScheduledExecutorService? = null

    @Volatile
    private var currentText = ""

    /** Whether the server is currently listening. */
    val isRunning: Boolean
        get() = synchronized(lock) { server != null }

    /**
     * The address of the subtitle page, to paste into an OBS browser source.
     *
     * While the server is running this reflects the port actually bound; otherwise it reflects the
     * configured port.
     */
    val url: String
        get() = "http://127.0.0.1:${synchronized(lock) { server?.address?.port } ?: port}/"

    /**
     * Starts listening. Does nothing if the server is already running.
     *
     * @throws IOException if the port cannot be bound, typically because another program uses it.
     */
    fun start() {
        synchronized(lock) {
            if (server != null) return
            val httpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)
            val executor = Executors.newCachedThreadPool(daemonThreads("subtitle-http"))
            httpServer.executor = executor
            httpServer.createContext("/") { exchange -> handlePage(exchange) }
            httpServer.createContext("/events") { exchange -> handleEvents(exchange) }
            httpServer.start()

            val scheduler = Executors.newSingleThreadScheduledExecutor(daemonThreads("subtitle-heartbeat"))
            scheduler.scheduleAtFixedRate({ broadcast(": keep-alive\n\n") }, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS)

            server = httpServer
            requestExecutor = executor
            heartbeat = scheduler
            LOGGER.info("Subtitle server listening on $url")
        }
    }

    /** Stops listening and disconnects every connected page. Does nothing if not running. */
    fun stop() {
        synchronized(lock) {
            val httpServer = server ?: return
            heartbeat?.shutdownNow()
            clients.forEach { it.close() }
            clients.clear()
            httpServer.stop(0)
            requestExecutor?.shutdownNow()
            server = null
            requestExecutor = null
            heartbeat = null
            LOGGER.info("Subtitle server stopped")
        }
    }

    /**
     * Sets the text shown by the subtitle page and pushes it to every connected page.
     *
     * The latest text is remembered while the server is stopped or no page is connected, so a
     * page that connects later starts with the current text.
     *
     * @param text The text to show; empty to clear the subtitle.
     */
    fun publish(text: String) {
        currentText = text
        broadcast(event(text))
    }

    /** Serves the subtitle page at exactly `/`; any other path under it is a 404. */
    private fun handlePage(exchange: HttpExchange) {
        exchange.use {
            if (exchange.requestURI.path != "/") {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            val body = PAGE.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.write(body)
        }
    }

    /**
     * Opens an event stream, sends the current text as its first event, and keeps the exchange
     * open so later [publish] calls can write to it.
     */
    private fun handleEvents(exchange: HttpExchange) {
        try {
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-cache")
            exchange.sendResponseHeaders(200, 0)
            synchronized(lock) {
                // Sent under the lock so the first event cannot interleave with, or be overtaken
                // by, a broadcast that carries newer text.
                write(exchange, event(currentText))
                clients.add(exchange)
            }
        } catch (e: IOException) {
            exchange.close()
        }
    }

    /** Writes [message] to every connected page, dropping the ones whose connection has closed. */
    private fun broadcast(message: String) {
        synchronized(lock) {
            clients.forEach { client ->
                try {
                    write(client, message)
                } catch (e: IOException) {
                    clients.remove(client)
                    client.close()
                }
            }
        }
    }

    /** Writes [message] to [exchange] and flushes it so the page receives it immediately. */
    private fun write(
        exchange: HttpExchange,
        message: String,
    ) {
        exchange.responseBody.write(message.toByteArray(Charsets.UTF_8))
        exchange.responseBody.flush()
    }

    /** Formats [text] as one server-sent event whose data is the JSON object `{"text": text}`. */
    private fun event(text: String): String = "data: ${MAPPER.writeValueAsString(mapOf("text" to text))}\n\n"

    /** Returns a factory for daemon threads named [name], so the server never keeps the app alive. */
    private fun daemonThreads(name: String) =
        java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }
}
