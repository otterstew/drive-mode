package com.thewishingstream.drive

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// Holding lines ("Oh. Very well.", "One moment.") played the moment he stops
// talking, while the real answer is worked out (1.30; Stewart, 11 Dec 2026:
// "stock phrases … that just get said immediately"). The lists live on the
// server (GET /fillers), so they can grow without a new app; each line is
// voiced once in the current voice and the audio kept on the phone.
object Filler {
    private val recent = ArrayDeque<String>()
    @Volatile private var preparing = false
    private var lists: JSONObject? = null

    private fun dir(ctx: Context, voice: String) = File(ctx.filesDir, "fillers/$voice").apply { mkdirs() }
    private fun name(line: String) = MessageDigest.getInstance("SHA-1").digest(line.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    private fun listsFile(ctx: Context) = File(ctx.filesDir, "fillers/lists.json")

    private fun lines(ctx: Context, set: String): List<String> {
        val l = lists ?: runCatching { JSONObject(listsFile(ctx).readText()) }.getOrNull()?.also { lists = it } ?: return emptyList()
        val a = l.optJSONArray(set) ?: return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }

    fun audio(ctx: Context, voice: String, line: String): File? =
        dir(ctx, voice).listFiles()?.firstOrNull { it.nameWithoutExtension == name(line) && it.length() > 0 }

    // Voices any lines not yet on the phone, in the background. Cheap after
    // the first time: only new lines, or a new voice, are fetched.
    private var preparedFor = ""
    private var preparedAt = 0L
    fun prepare(ctx: Context, key: String, voice: String) {
        if (preparing || (voice == preparedFor && System.currentTimeMillis() - preparedAt < 6 * 3600_000L)) return
        preparing = true; preparedFor = voice; preparedAt = System.currentTimeMillis()
        Thread {
            try {
                runCatching { Api.call(key, "/fillers", timeoutMs = 15000) }.onSuccess {
                    lists = it; listsFile(ctx).apply { parentFile?.mkdirs() }.writeText(it.toString())
                }
                for (set in listOf("marvin", "plain")) for (line in lines(ctx, set)) {
                    if (audio(ctx, voice, line) != null) continue
                    val url = runCatching { Api.call(key, "/speak", JSONObject().put("text", line).put("voice", voice), 20000).optString("audio") }.getOrDefault("")
                    if (!url.startsWith("data:")) continue
                    val ext = if (url.startsWith("data:audio/wav")) "wav" else "mp3"
                    File(dir(ctx, voice), "${name(line)}.$ext").writeBytes(Base64.decode(url.substringAfter(","), Base64.DEFAULT))
                }
            } finally { preparing = false }
        }.start()
    }

    // A line that has audio ready, not one of the last few used.
    fun pick(ctx: Context, voice: String, marvin: Boolean): Pair<String, File>? {
        val ready = lines(ctx, if (marvin) "marvin" else "plain").mapNotNull { l -> audio(ctx, voice, l)?.let { l to it } }
        if (ready.isEmpty()) return null
        val fresh = ready.filter { it.first !in recent }.ifEmpty { ready }
        val choice = fresh.random()
        recent.addLast(choice.first)
        while (recent.size > minOf(10, ready.size / 2)) recent.removeFirst()
        return choice
    }
}
