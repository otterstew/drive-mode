package com.thewishingstream.drive

import android.content.Context
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

// The wake word, heard on the phone itself (app 1.12, 10 Dec 2026).
// Stewart: "I feel like we probably need the command name on the phone", after
// "Hey Jarvis" came through the server's transcriber as "Hey Joel Bis" with
// music on. Vosk's small English model runs offline. It is given only a short
// list of words to choose between: the name, the real words that sound like it
// ("marvellous", "marvelling"...), and "[unk]" for everything else.
// So "marvellous" is recognised as marvellous, not as the name (his rule).
object WakeWord {
    @Volatile var model: Model? = null
        private set
    @Volatile private var loading = false

    // Words that sound like a name but aren't it. Vosk drops any its model
    // doesn't know, so both spellings can go in.
    private val soundAlikes = mapOf(
        // Tested 10 Dec on the Mac (3 voices x 12 phrases, clean and over a
        // sung track): with these, "marvellous"/"marvelling"/"marvel" never
        // came out as Marvin. Adding "Martin" or "marlin" made real "Marvin"
        // over music come out as those, so they're left to the server.
        "marvin" to listOf("marvel", "marvels", "marvelled", "marveled", "marvelling", "marveling", "marvellous", "marvelous"),
        "jarvis" to listOf("jars", "jarred", "travis", "harvest", "service", "nervous"),
    )

    fun load(ctx: Context) {
        if (model != null || loading) return
        loading = true
        runCatching { LibVosk.setLogLevel(LogLevel.WARNINGS) }
        StorageService.unpack(ctx.applicationContext, "model-en-us", "model",
            { m -> model = m; loading = false; android.util.Log.i("DriveMode", "wake word model ready") },
            { e -> loading = false; android.util.Log.w("DriveMode", "wake word model didn't load", e) })
    }

    // A recogniser for one listen, or null if the model isn't ready yet (the
    // server's name check still works without it).
    fun recogniser(name: String): Recognizer? {
        val m = model ?: return null
        val want = name.lowercase().filter { it.isLetter() }
        if (want.isEmpty()) return null
        val words = org.json.JSONArray().put(want)
        soundAlikes[want]?.forEach { words.put(it) }
        words.put("[unk]")
        return runCatching { Recognizer(m, 16000f, words.toString()).apply { setWords(true) } }.getOrNull()
    }

    // Whether a Vosk result (partial or final) has the name in it. A final
    // result must be reasonably sure of it.
    fun hasName(json: String, name: String): Boolean {
        val want = name.lowercase().filter { it.isLetter() }
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return false
        o.optJSONArray("result")?.let { list ->
            for (i in 0 until list.length()) {
                val w = list.getJSONObject(i)
                if (w.optString("word") == want && w.optDouble("conf", 1.0) >= 0.6) return true
            }
            return false
        }
        val text = o.optString("partial").ifEmpty { o.optString("text") }
        return text.split(' ').any { it == want }
    }
}
