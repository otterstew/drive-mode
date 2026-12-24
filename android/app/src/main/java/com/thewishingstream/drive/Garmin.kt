package com.thewishingstream.drive

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

// Stress, Body Battery, resting heart rate and HRV for Health (1.35); from 1.38 workouts too; from 1.36 also heart rate,
// sleep stages and stress through the day for the last 3 days; from 1.43 everything its personal API offers,
// with older days caught up. Garmin doesn't put
// these in Health Connect, so they come from Garmin Connect's personal API with Stewart's
// own key. Garmin refuses that API from cloud servers (since about 3 Dec 2026), so this
// phone fetches and forwards Garmin's answers untouched to Health's POST /garmin, which
// reads them. A change in Garmin's shapes is then a server fix, not a new APK.
//
// The key is pasted once into Settings and stays on this phone. It's swapped for a bearer
// token (about a day), kept until it has under an hour left.
object Garmin {
    private const val BASE = "https://personal.connectapi.garmin.com"
    private const val TOKEN = "$BASE/personalapitoken-service/personal-api/personal-api-key/token"
    private const val HEALTH_GARMIN = "https://uftlxeahciewiitclkbu.functions.supabase.co/health/garmin"
    private const val DAYS = 7L
    // 1.36: heart rate, sleep and stress through the day, for the last few days only (older days
    // are already with Health). One call per kind per day.
    private const val DETAIL_DAYS = 3L
    // 1.38: full workout records and files for the last 2 days only; older ones are with Health.
    private const val ACTIVITY_DAYS = 2L

    // 1.43: older days are fetched in full once, this many at a time and at most this many sends an hour,
    // from the first day the watch was worn.
    private const val CATCH_UP_DAYS = 3L
    private const val CATCH_UP_SENDS = 4
    private const val FIRST_DAY = "2026-12-17"
    private const val FILES_MAX = 5_000_000 // base64 characters of workout files in one send

    fun ready(ctx: Context) = Prefs(ctx).garminKey.isNotBlank() && Prefs(ctx).healthKey.isNotBlank()

    private fun token(prefs: Prefs, fresh: Boolean = false): String {
        val now = System.currentTimeMillis() / 1000
        if (!fresh && prefs.garminToken.isNotBlank() && prefs.garminTokenUntil - now > 3600) return prefs.garminToken
        val c = URL(TOKEN).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 20000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("Authorization", "ApiKey " + prefs.garminKey)
        c.outputStream.use { } // empty body, Content-Length: 0
        val code = c.responseCode
        if (code == 400 || code == 401 || code == 403 || code == 404) throw Exception("Garmin didn't accept the key ($code). Make a new one in Garmin Connect and paste it here.")
        if (code == 429) throw Exception("Garmin says too many tries. Leave it an hour.")
        if (code >= 400) throw Exception("Garmin answered $code.")
        val t = c.inputStream.bufferedReader().use { it.readText() }.trim()
        prefs.garminToken = t
        prefs.garminTokenUntil = expiry(t) ?: (now + 3600 * 2)
        return t
    }

    /** The JWT's exp, in seconds. */
    private fun expiry(jwt: String): Long? = runCatching {
        val part = jwt.split(".")[1]
        JSONObject(String(Base64.decode(part, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))).getLong("exp")
    }.getOrNull()

    /** One answer from Garmin, as JSON (object or array), or null if that one failed. */
    private fun get(token: String, path: String): Pair<Int, Any?> {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 30000
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("Authorization", "Bearer $token")
        val code = c.responseCode
        if (code >= 400) return code to null
        val text = c.inputStream.bufferedReader().use { it.readText() }
        return code to runCatching { JSONTokener(text).nextValue() }.getOrNull()
    }

    /** The original activity file (a zip with the FIT file), as base64, or null. Capped at 2 MB. */
    private fun file(token: String, path: String): String? = runCatching {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 60000
        c.setRequestProperty("Accept", "application/zip, application/x-zip-compressed, application/octet-stream")
        c.setRequestProperty("Authorization", "Bearer $token")
        if (c.responseCode >= 400) return null
        val bytes = c.inputStream.use { it.readBytes() }
        if (bytes.isEmpty() || bytes.size > 2_000_000) null else Base64.encodeToString(bytes, Base64.NO_WRAP)
    }.getOrNull()

    /** One send's worth of asking: the token, and what Garmin answered for each kind. */
    private class Ask(val prefs: Prefs) {
        var bearer = token(prefs)
        val codes = JSONObject() // kind -> the last answer code, sent to Health so a refused kind can be seen there
        var full = false         // Garmin said "too many" (429): ask nothing more this time

        /** An answer as JSON, or null if Garmin refused it. optional: a failed connection is null too, so a
         *  new kind that Garmin is slow or odd about never stops the figures that matter. */
        fun json(kind: String, path: String, optional: Boolean = false): Any? {
            if (full) return null
            val (code, json) = try {
                var got = get(bearer, path)
                if (got.first == 401) { bearer = token(prefs, fresh = true); got = get(bearer, path) }
                got
            } catch (e: java.io.IOException) { if (!optional) throw e; 0 to null }
            codes.put(kind, code)
            if (code == 429) full = true
            return json
        }
    }

    /** Fetch the last week from Garmin and send it to Health, then older days Health hasn't kept yet.
     *  Returns what Health found. One send at a time: the hourly send and the button can meet. */
    @Synchronized
    fun sync(ctx: Context): String {
        val prefs = Prefs(ctx)
        if (prefs.garminKey.isBlank()) throw Exception("Paste your Garmin key first.")
        if (prefs.healthKey.isBlank()) throw Exception("Send Health's key to Murmur first, from Health's Settings.")
        val to = LocalDate.now()
        val ask = Ask(prefs)
        val answer = JSONObject(post(prefs.healthKey, collect(ask, to.minusDays(DAYS - 1), to, DETAIL_DAYS, ACTIVITY_DAYS)))
        prefs.garminSentAt = System.currentTimeMillis()
        // Today's send has gone; a problem with the older days waits for the next one.
        val older = runCatching { catchUp(prefs, ask, to, kept = !answer.isNull("kept")) }.getOrDefault(0)
        val found = answer.optJSONArray("found")
        val days = answer.optInt("days")
        return (if (days == 0) "Garmin had no day figures yet" else
            "Sent $days day" + (if (days == 1) "" else "s") + " from Garmin" + (if (found != null && found.length() > 0) " (" + (0 until found.length()).joinToString(", ") { found.getString(it).replace('_', ' ') } + ")" else "")) +
            (if (older > 0) ", and $older older day" + (if (older == 1) "" else "s") else "")
    }

    /** 1.43: Health keeps every day's answers from its v1.17. Days before the ones a normal send covers in
     *  full are fetched once, a few days at a time, starting from the watch's first day; the pointer then follows
     *  along, so a phone that was off for a while fills its own gap. [kept] is false while Health can't keep
     *  them yet (older server, or its table not made), and then nothing older is asked for. */
    private fun catchUp(prefs: Prefs, ask: Ask, today: LocalDate, kept: Boolean): Int {
        if (!kept) return 0
        val last = today.minusDays(minOf(DETAIL_DAYS, ACTIVITY_DAYS)) // the newest day a normal send no longer covers in full
        var next = runCatching { LocalDate.parse(prefs.garminKeptTo).plusDays(1) }.getOrDefault(LocalDate.parse(FIRST_DAY))
        var sent = 0
        var sends = 0
        while (!next.isAfter(last) && !ask.full && sends++ < CATCH_UP_SENDS) {
            val end = minOf(next.plusDays(CATCH_UP_DAYS - 1), last)
            val n = java.time.temporal.ChronoUnit.DAYS.between(next, end) + 1
            val body = collect(ask, next, end, n, n)
            if (ask.full) break // only part of it came: ask again next time
            val answer = JSONObject(post(prefs.healthKey, body.put("catch_up", true)))
            if (answer.isNull("kept")) break
            prefs.garminKeptTo = end.toString()
            sent += n.toInt()
            next = end.plusDays(1)
        }
        return sent
    }

    /** Garmin's answers for from..to, untouched: the day figures for all of it, the readings through the day
     *  for its last [detailDays], and the full workout records and files for its last [activityDays]. */
    private fun collect(ask: Ask, from: LocalDate, to: LocalDate, detailDays: Long, activityDays: Long): JSONObject {
        val body = JSONObject().put("from", from.toString()).put("to", to.toString())
        fun whole(kind: String, path: String, optional: Boolean = false) { ask.json(kind, path, optional)?.let { body.put(kind, it) } }
        whole("summaries", "/usersummary-service/v2/dailysummaries?startDate=$from&endDate=$to")
        whole("stress", "/usersummary-service/stats/stress/daily/$from/$to")
        whole("body_battery", "/wellness-service/wellness/bodyBattery/reports/daily?startDate=$from&endDate=$to")
        whole("hrv", "/hrv-service/hrv/daily/$from/$to")
        // 1.43: the rest of what the personal API offers (Stewart, 24 Dec 2026: all of it in his own database).
        whole("vo2max", "/metrics-service/metrics/maxmet/daily/$from/$to", optional = true)
        whole("found_activities", "/wellnessactivity-service/activity/summary/range/$from/$to", optional = true)
        whole("heart_rate_zones", "/biometric-service/heartRateZones/v2", optional = true)
        // 1.36: the day's readings, per date, also forwarded untouched. A kind Garmin refuses is left out.
        val detail = JSONObject()
        for (i in 0 until detailDays) {
            val d = to.minusDays(i)
            val day = JSONObject()
            fun part(kind: String, path: String, optional: Boolean = false) { ask.json(kind, path, optional)?.let { day.put(kind, it) } }
            part("heart_rate", "/wellness-service/wellness/dailyHeartRate?date=$d")
            part("sleep", "/sleep-service/sleep/dailySleep?date=$d")
            // 1.37: dailyStress isn't in the personal API (Garmin refused it), so Body Battery in 15-minute chunks instead.
            part("battery", "/wellness-service/wellness/bodyBattery/reports/daily?startDate=$d&endDate=$d&chunks=96")
            // 1.43: HRV and blood oxygen through the night, and fitness age.
            part("hrv_night", "/hrv-service/hrv/$d", optional = true)
            part("oxygen", "/wellness-service/wellness/daily/spo2acclimation/$d", optional = true)
            part("fitness_age", "/fitnessage-service/fitnessage/v2/$d", optional = true)
            if (day.length() > 0) detail.put(d.toString(), day)
        }
        if (detail.length() > 0) body.put("detail", detail)
        // 1.38: workouts with Garmin's own figures (distance, heart rate, temperature, laps, sets),
        // which Health Connect leaves out. The list for the whole span, and each one's full record for
        // its last days. Forwarded untouched like the rest.
        val list = ask.json("activities", "/activitylist-service/activities/search/activities?start=0&limit=50&startDate=$from&endDate=$to")
        if (list is org.json.JSONArray) {
            body.put("activities", list)
            val full = JSONObject()
            val files = JSONObject()
            var size = 0
            val recent = to.minusDays(activityDays - 1).toString()
            for (i in 0 until list.length()) {
                val a = list.optJSONObject(i) ?: continue
                val id = a.optLong("activityId"); if (id <= 0) continue
                if (a.optString("startTimeLocal").take(10) < recent) continue
                ask.json("activity_detail", "/activity-service/activity/$id")?.let { full.put(id.toString(), it) }
                // The original recording, base64 of Garmin's zip as it came: the route, and heart rate second by
                // second. Every kind of workout from 1.43 (was outdoor swims, walks and runs only).
                if (!ask.full && size < FILES_MAX) file(ask.bearer, "/download-service/files/activity/$id")?.let { files.put(id.toString(), it); size += it.length }
            }
            if (full.length() > 0) body.put("activity_detail", full)
            if (files.length() > 0) body.put("activity_files", files)
        }
        if (body.length() <= 2) throw Exception("Garmin sent nothing back (" + ask.codes.keys().asSequence().joinToString { "$it ${ask.codes.get(it)}" } + ").")
        return body.put("asked", JSONObject(ask.codes.toString()))
    }

    private fun post(key: String, body: JSONObject): String {
        val c = URL(HEALTH_GARMIN).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 30000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("x-health-key", key)
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        if (code == 401) throw Exception("Health didn't accept the key. Send it again from Health's Settings.")
        if (code >= 400) {
            val why = runCatching { JSONObject(c.errorStream.bufferedReader().use { it.readText() }).optString("error") }.getOrNull()
            throw Exception(if (why.isNullOrBlank()) "Health answered $code." else "Health said: $why")
        }
        return c.inputStream.bufferedReader().use { it.readText() }
    }
}
