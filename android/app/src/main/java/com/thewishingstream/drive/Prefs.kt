package com.thewishingstream.drive

import android.content.Context
import org.json.JSONArray

// Everything the app remembers, in one place.
class Prefs(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("drive", Context.MODE_PRIVATE)
    private fun str(k: String, d: String) = p.getString(k, d) ?: d
    private fun put(k: String, v: String) = p.edit().putString(k, v).apply()

    var key: String get() = str("key", ""); set(v) = put("key", v)
    // Marvin since 1.12 (Stewart, 10 Dec 2026); a saved "Jarvis" becomes Marvin once.
    var wakeName: String
        get() {
            if (!p.getBoolean("marvin", false)) { p.edit().putBoolean("marvin", true).apply(); if (str("wakeName", "Jarvis") == "Jarvis") put("wakeName", "Marvin") }
            return str("wakeName", "Marvin")
        }
        set(v) = put("wakeName", v.ifBlank { "Marvin" })
    // name: hands-free only when he says the name; keep: the AI guesses; tap: only after a tap
    var afterAnswer: String get() = str("afterAnswer", "name"); set(v) = put("afterAnswer", v)
    var voice: String get() = str("voice", "eleven"); set(v) = put("voice", v)
    // Marvin, the gloomy robot, only when he asks (1.25, Stewart 11 Dec 2026):
    // "Marvin, be Marvin" turns it on; "normal mode" or the end of the
    // conversation turns it off. The plain voice is the one chosen in Settings.
    // Marvin by default again (1.29, Stewart 11 Dec: "I prefer Marvin as the
    // default, it's just more fun"); "cheer up" / "normal mode" gives plain
    // answers until the conversation ends. His voice: quick (ElevenLabs, ~0.6 s)
    // unless he picks the slower, gloomier Gemini one.
    var marvin: Boolean get() = p.getBoolean("marvinMode2", true); set(v) = p.edit().putBoolean("marvinMode2", v).apply()
    var marvinVoice: String get() = str("marvinVoice", "marvin_deep"); set(v) = put("marvinVoice", v)
    val voiceNow: String get() = if (marvin) marvinVoice else voice.takeIf { it != "gloomy" && !it.startsWith("marvin_") } ?: "eleven"
    // "Normal" was 1.5 s until 1.13; now 1.2 s, so it answers sooner (10 Dec 2026).
    var pauseMs: Long get() = p.getLong("pauseMs", 1200).let { if (it == 1500L) 1200L else it }; set(v) = p.edit().putLong("pauseMs", v).apply()
    // How long it keeps listening for its name after the last thing said to it. 0: until stopped.
    var listenMins: Long get() = p.getLong("listenMins", 30); set(v) = p.edit().putLong("listenMins", v).apply()
    // How it hears him (1.33): "stream" = live to Deepgram Flux, which decides
    // when he's finished; "pause" = the old way, a clip after a set pause.
    var hearing: String get() = str("hearing", "stream"); set(v) = put("hearing", v)
    var volume: Float get() = p.getFloat("volume", 0.6f); set(v) = p.edit().putFloat("volume", v).apply()

    // Health (health.thewishingstream.com): its own key, passed from its Settings page; steps go there.
    var healthKey: String get() = str("healthKey", ""); set(v) = put("healthKey", v.trim())
    var stepsSentAt: Long get() = p.getLong("stepsSentAt", 0); set(v) = p.edit().putLong("stepsSentAt", v).apply()
    // Garmin Connect's personal API (1.35): Stewart's key, pasted once; the bearer token it buys.
    var garminKey: String get() = str("garminKey", ""); set(v) { put("garminKey", v.trim()); put("garminToken", "") }
    var garminToken: String get() = str("garminToken", ""); set(v) = put("garminToken", v)
    var garminTokenUntil: Long get() = p.getLong("garminTokenUntil", 0); set(v) = p.edit().putLong("garminTokenUntil", v).apply()
    var garminSentAt: Long get() = p.getLong("garminSentAt", 0); set(v) = p.edit().putLong("garminSentAt", v).apply()

    var spotifyClientId: String get() = str("spClient", ""); set(v) = put("spClient", v.trim())
    // At home, music plays on the Sonos (Stewart, 10 Dec 2026: "automatically at home").
    var sonosAtHome: Boolean get() = p.getBoolean("sonosAtHome", true); set(v) = p.edit().putBoolean("sonosAtHome", v).apply()
    var spotifyAccess: String get() = str("spAccess", ""); set(v) = put("spAccess", v)
    var spotifyRefresh: String get() = str("spRefresh", ""); set(v) = put("spRefresh", v)
    var spotifyUntil: Long get() = p.getLong("spUntil", 0); set(v) = p.edit().putLong("spUntil", v).apply()
    var spotifyVerifier: String get() = str("spVerifier", ""); set(v) = put("spVerifier", v)

    // The conversation so far, and what really happened on the phone.
    var history: JSONArray
        get() = runCatching { JSONArray(str("history", "[]")) }.getOrDefault(JSONArray())
        set(v) = put("history", v.toString())
    var sessionStarted: String get() = str("started", ""); set(v) = put("started", v)
    var lastAt: Long get() = p.getLong("lastAt", 0); set(v) = p.edit().putLong("lastAt", v).apply()
    // Conversations whose notes couldn't be saved yet (no signal); retried later.
    var pending: JSONArray
        get() = runCatching { JSONArray(str("pending", "[]")) }.getOrDefault(JSONArray())
        set(v) = put("pending", v.toString())
    var recent: JSONArray
        get() = runCatching { JSONArray(str("recent", "[]")) }.getOrDefault(JSONArray())
        set(v) = put("recent", v.toString())
}
