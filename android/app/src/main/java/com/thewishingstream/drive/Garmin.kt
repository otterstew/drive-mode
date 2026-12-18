package com.thewishingstream.drive

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

// Stress, Body Battery, resting heart rate and HRV for Health (1.35); from 1.38 workouts too; from 1.36 also heart rate,
// sleep stages and stress through the day for the last 3 days. Garmin doesn't put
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
    // are already with Health). One call per kind per day, so 9 calls a send.
    private const val DETAIL_DAYS = 3L
    // 1.38: full workout records for the last 2 days only (one call each); older ones are with Health.
    private const val ACTIVITY_DAYS = 2L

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

    /** Fetch the last week from Garmin and send it to Health. Returns what Health found. */
    fun sync(ctx: Context): String {
        val prefs = Prefs(ctx)
        if (prefs.garminKey.isBlank()) throw Exception("Paste your Garmin key first.")
        if (prefs.healthKey.isBlank()) throw Exception("Send Health's key to Murmur first, from Health's Settings.")
        val to = LocalDate.now(); val from = to.minusDays(DAYS - 1)
        val paths = mapOf(
            "summaries" to "/usersummary-service/v2/dailysummaries?startDate=$from&endDate=$to",
            "stress" to "/usersummary-service/stats/stress/daily/$from/$to",
            "body_battery" to "/wellness-service/wellness/bodyBattery/reports/daily?startDate=$from&endDate=$to",
            "hrv" to "/hrv-service/hrv/daily/$from/$to",
        )
        var t = token(prefs)
        val body = JSONObject().put("from", from.toString()).put("to", to.toString())
        val codes = mutableListOf<Int>()
        for ((kind, path) in paths) {
            var (code, json) = get(t, path)
            if (code == 401) { t = token(prefs, fresh = true); val again = get(t, path); code = again.first; json = again.second }
            codes += code
            if (json != null) body.put(kind, json)
        }
        // 1.36: the day's readings, per date, also forwarded untouched. A kind Garmin refuses is left out.
        val detail = JSONObject()
        for (i in 0 until DETAIL_DAYS) {
            val d = to.minusDays(i)
            val day = JSONObject()
            for ((kind, path) in mapOf(
                "heart_rate" to "/wellness-service/wellness/dailyHeartRate?date=$d",
                "sleep" to "/sleep-service/sleep/dailySleep?date=$d",
                // 1.37: dailyStress isn't in the personal API (Garmin refused it), so Body Battery in 15-minute chunks instead.
                "battery" to "/wellness-service/wellness/bodyBattery/reports/daily?startDate=$d&endDate=$d&chunks=96",
            )) {
                var (code, json) = get(t, path)
                if (code == 401) { t = token(prefs, fresh = true); val again = get(t, path); code = again.first; json = again.second }
                codes += code
                if (json != null) day.put(kind, json)
            }
            if (day.length() > 0) detail.put(d.toString(), day)
        }
        if (detail.length() > 0) body.put("detail", detail)
        // 1.38: workouts with Garmin's own figures (distance, heart rate, temperature, laps, sets),
        // which Health Connect leaves out. The list for the week, and each one's full record for
        // the last ACTIVITY_DAYS days. Forwarded untouched like the rest.
        val (listCode, list) = get(t, "/activitylist-service/activities/search/activities?start=0&limit=30&startDate=$from&endDate=$to")
        codes += listCode
        if (list is org.json.JSONArray) {
            body.put("activities", list)
            val full = JSONObject()
            val files = JSONObject()
            val recent = to.minusDays(ACTIVITY_DAYS - 1).toString()
            for (i in 0 until list.length()) {
                val a = list.optJSONObject(i) ?: continue
                val id = a.optLong("activityId"); if (id <= 0) continue
                if (a.optString("startTimeLocal").take(10) < recent) continue
                val (code, json) = get(t, "/activity-service/activity/$id")
                codes += code
                if (json != null) full.put(id.toString(), json)
                // The route: only the original file has the GPS track. Swims, walks and runs only
                // (outdoors, where there is one), base64 of Garmin's zip as it came.
                val type = a.optJSONObject("activityType")?.optString("typeKey").orEmpty()
                if (Regex("swim|walk|run|hik").containsMatchIn(type) && !type.contains("lap_swim") && !type.contains("indoor") && !type.contains("treadmill")) {
                    file(t, "/download-service/files/activity/$id")?.let { files.put(id.toString(), it) }
                }
            }
            if (full.length() > 0) body.put("activity_detail", full)
            if (files.length() > 0) body.put("activity_files", files)
        }
        if (body.length() <= 2) throw Exception("Garmin sent nothing back (" + codes.joinToString() + ").")
        val answer = JSONObject(post(prefs.healthKey, body))
        prefs.garminSentAt = System.currentTimeMillis()
        val found = answer.optJSONArray("found")
        val days = answer.optInt("days")
        return if (days == 0) "Garmin had no day figures yet" else
            "Sent $days day" + (if (days == 1) "" else "s") + " from Garmin" + (if (found != null && found.length() > 0) " (" + (0 until found.length()).joinToString(", ") { found.getString(it).replace('_', ' ') } + ")" else "")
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
