package com.thewishingstream.drive

import android.content.Context
import org.json.JSONArray

// Everything the app remembers, in one place.
// The one voice (1.39): a plain, neutral stock voice (Stewart, 18 Dec 2026:
// "something close to yours is fine"), quick to start like Marvin, quick.
const val ONE_VOICE = "eleven"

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
    // 1.39 (Settings cleanup, 18 Dec 2026): always listen for its name after an answer.
    val afterAnswer: String get() = "name"
    // Marvin, the gloomy robot, only when he asks (1.25, Stewart 11 Dec 2026):
    // "Marvin, be Marvin" turns it on; "normal mode" or the end of the
    // conversation turns it off.
    // Marvin by default again (1.29, Stewart 11 Dec: "I prefer Marvin as the
    // default, it's just more fun"); "cheer up" / "normal mode" gives plain
    // answers until the conversation ends.
    // Same voice either way since 1.39.
    var marvin: Boolean get() = p.getBoolean("marvinMode2", true); set(v) = p.edit().putBoolean("marvinMode2", v).apply()
    // 1.39 (Stewart, 18 Dec 2026: one voice is fine, the choices can go):
    // one voice whether or not Marvin is in character.
    val voiceNow: String get() = ONE_VOICE
    // Only the fallback when the live stream can't open (1.39: no longer a setting).
    val pauseMs: Long get() = 1200L
    // Pocket mode: go on listening for its name after "I'm done". It used to be
    // listenMins = 0, "until I stop it"; since 1.44 the two limits below always apply.
    var pocket: Boolean get() = p.getBoolean("pocket", p.getLong("listenMins", 30) == 0L); set(v) = p.edit().putBoolean("pocket", v).apply()
    // When listening stops by itself (1.44): minutes without him talking to it, and minutes in all.
    var quietMins: Long get() = p.getLong("quietMins", if (p.getLong("listenMins", 30) == 5L) 5 else ListenLimit.QUIET_MINS); set(v) = p.edit().putLong("quietMins", v).apply()
    var totalMins: Long get() = p.getLong("totalMins", ListenLimit.TOTAL_MINS); set(v) = p.edit().putLong("totalMins", v).apply()
    // How it hears him (1.33): "stream" = live to Deepgram Flux, which decides
    // when he's finished; "pause" = the old way, a clip after a set pause.
    // 1.39: always live; the old way is only the fallback when the stream fails.
    val hearing: String get() = "stream"
    var volume: Float get() = p.getFloat("volume", 0.6f); set(v) = p.edit().putFloat("volume", v).apply()

    // Health (health.thewishingstream.com): its own key, passed from its Settings page; steps go there.
    var healthKey: String get() = str("healthKey", ""); set(v) = put("healthKey", v.trim())
    var stepsSentAt: Long get() = p.getLong("stepsSentAt", 0); set(v) = p.edit().putLong("stepsSentAt", v).apply()
    // Garmin Connect's personal API (1.35): Stewart's key, pasted once; the bearer token it buys.
    var garminKey: String get() = str("garminKey", ""); set(v) { put("garminKey", v.trim()); put("garminToken", "") }
    var garminToken: String get() = str("garminToken", ""); set(v) = put("garminToken", v)
    var garminTokenUntil: Long get() = p.getLong("garminTokenUntil", 0); set(v) = p.edit().putLong("garminTokenUntil", v).apply()
    // The last day (YYYY-MM-DD) Health has kept in full (1.43); blank until the first older days have gone.
    var garminKeptTo: String get() = str("garminKeptTo", ""); set(v) = put("garminKeptTo", v)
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
    // Writing out classes on the phone (1.42): his yes to the speech model, and recordings still to do.
    var classText: Boolean get() = p.getBoolean("classText", false); set(v) = p.edit().putBoolean("classText", v).apply()
    var classQueue: JSONArray
        get() = runCatching { JSONArray(str("classQueue", "[]")) }.getOrDefault(JSONArray())
        set(v) = put("classQueue", v.toString())
    // Conversations whose notes couldn't be saved yet (no signal); retried later.
    var pending: JSONArray
        get() = runCatching { JSONArray(str("pending", "[]")) }.getOrDefault(JSONArray())
        set(v) = put("pending", v.toString())
    var recent: JSONArray
        get() = runCatching { JSONArray(str("recent", "[]")) }.getOrDefault(JSONArray())
        set(v) = put("recent", v.toString())
}
