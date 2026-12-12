package com.thewishingstream.drive

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

// Streamed listening (1.33, 12 Dec 2026, after the audit): his voice goes to
// Deepgram Flux live, as he speaks, and Flux decides when he has finished,
// from the words and the pause together. That replaces the fixed 1.2 s pause,
// which cut him off mid-sentence and answered every fragment. One stream per
// listen, opened only once he starts talking, so silence and podcasts aren't
// streamed for hours. The server hands out a short-lived token for each one;
// the real key never touches the phone.
class Stream private constructor(private val ws: WebSocket, val events: LinkedBlockingQueue<JSONObject>) {
    @Volatile var failed: String? = null
    @Volatile var openedAt = 0L

    fun send(frame: ShortArray) {
        val b = ByteBuffer.allocate(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in frame) b.putShort(s)
        ws.send(b.array().toByteString())
    }
    // Ends the turn on what has been heard so far (a tap, or the safety limit).
    fun forceEnd() { ws.send("""{"type":"ForceEndTurn"}""") }
    fun close() { runCatching { ws.send("""{"type":"CloseStream"}""") }; ws.close(1000, null) }

    companion object {
        private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(10, TimeUnit.SECONDS).build()
        @Volatile private var token: Pair<String, Long>? = null

        // A token is only needed to connect, and lasts two minutes; one is
        // fetched ahead so starting a stream doesn't wait on the server.
        fun prefetch(key: String) {
            if ((token?.second ?: 0L) > System.currentTimeMillis() + 30_000) return
            runCatching {
                val r = Api.call(key, "/listen-token", null, 8000)
                token = r.getString("token") to System.currentTimeMillis() + r.optLong("expiresIn", 120) * 1000
            }.onFailure { android.util.Log.w("DriveMode", "listen-token: ${it.message}") }
        }

        // Opens a stream, or null if there's no token (it falls back to the
        // old way for that listen). Thresholds (Deepgram's own advice for
        // people who pause a lot): end of turn at 0.75 confidence, or 6 s
        // after the last word whatever the confidence.
        fun open(key: String, name: String): Stream? {
            val t = token?.takeIf { it.second > System.currentTimeMillis() + 5_000 }?.first
                ?: run { prefetch(key); token?.first } ?: return null
            token = null   // used; fetch a fresh one next time
            Thread { prefetch(key) }.start()
            val url = "wss://api.deepgram.com/v2/listen?model=flux-general-en&encoding=linear16&sample_rate=${Mic.RATE}" +
                "&eot_threshold=0.75&eot_timeout_ms=6000&keyterm=" + java.net.URLEncoder.encode(name, "UTF-8")
            val events = LinkedBlockingQueue<JSONObject>()
            var stream: Stream? = null
            val ws = client.newWebSocket(Request.Builder().url(url).header("Authorization", "Bearer $t").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { stream?.openedAt = System.currentTimeMillis() }
                override fun onMessage(webSocket: WebSocket, text: String) { runCatching { events.offer(JSONObject(text)) } }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {}
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    stream?.failed = "${response?.code ?: ""} ${t.message}".trim()
                    events.offer(JSONObject().put("type", "Error").put("description", stream?.failed))
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { events.offer(JSONObject().put("type", "Closed")) }
            })
            return Stream(ws, events).also { stream = it }
        }
    }
}
