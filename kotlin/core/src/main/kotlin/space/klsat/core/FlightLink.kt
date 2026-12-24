package space.klsat.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/** FlightSink that writes to the currently open WebSocket, dropping output while disconnected. */
class SocketSink : FlightSink {
    @Volatile var socket: WebSocket? = null
    override fun sendText(json: String) { socket?.send(json) }
    override fun sendBinary(packet: ByteArray) { socket?.send(packet.toByteString()) }
    override fun backlog(): Long = socket?.queueSize() ?: 0L
}

/**
 * Connects [core] to the ground over WebSocket and ticks it every 50 ms on one dedicated thread.
 * Reconnects with backoff (1 s doubling to 30 s). The core keeps running while disconnected.
 * Build the core with the same [sink] passed here. No Android APIs are used.
 */
class FlightLink(
    private val core: FlightCore,
    private val sink: SocketSink,
    private val url: String,
    private val clock: FlightClock = SystemFlightClock(),
    private val log: (String) -> Unit = {},
    /** Called on the tick thread every 50 ms with the monotonic time, after the core tick. */
    private val onTick: (Long) -> Unit = {},
) {
    private val client = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()
    /** Pause between ticks in ms (default 50). A slower loop is only valid when nothing needs sub-second timing. */
    @Volatile var tickMs = 50L
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var connecting = false
    @Volatile private var backoffMs = 1000L
    @Volatile private var nextConnectAt = 0L
    private val closed = java.util.concurrent.CountDownLatch(1)

    @Synchronized fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "klsat-flight").also { it.isDaemon = false; it.start() }
    }

    @Synchronized fun stop() {
        running = false
        val ws = sink.socket
        ws?.close(1000, "stop")
        thread?.join(2000)
        // Let queued frames and the close handshake go out before the caller cuts the socket or the radio.
        if (ws != null) { try { closed.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) {}; core.linkClosed(ws) }
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun loop() {
        while (running) {
            val now = clock.monoMs()
            if (sink.socket == null && !connecting && now >= nextConnectAt) connect(now)
            try { core.tick(now) } catch (e: Exception) { log("tick error: $e") }
            // The usual close and retry; the socket sends what waits in it first. Closing it again does nothing.
            core.connectionToClose?.let { (it as? WebSocket)?.close(1000, "space link numbers") }
            try { onTick(now) } catch (e: Exception) { log("tick hook error: $e") }
            try { Thread.sleep(tickMs) } catch (e: InterruptedException) { return }
        }
    }

    private fun connect(now: Long) {
        connecting = true
        log("connecting")
        client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                log("connected"); sink.socket = webSocket; connecting = false; backoffMs = 1000L
                core.sendHello()
                core.linkOpened(webSocket)
            }
            override fun onMessage(webSocket: WebSocket, text: String) = core.onText(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = core.onBinary(bytes.toByteArray())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { lost("closed $code $reason", webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { lost("failure ${t.message}", webSocket) }
        })
    }

    private fun lost(why: String, ws: WebSocket) {
        if (sink.socket === ws || sink.socket == null) sink.socket = null
        core.linkClosed(ws)
        closed.countDown()
        connecting = false
        nextConnectAt = clock.monoMs() + backoffMs
        log("$why; retry in ${backoffMs} ms")
        // In power save the radio has just come back and the pass is short: retry soon.
        backoffMs = minOf(backoffMs * 2, if (core.mode == FlightCore.MODE_POWER_SAVE) 5_000L else 30_000L)
    }
}
