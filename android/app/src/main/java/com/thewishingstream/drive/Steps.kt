package com.thewishingstream.drive

import android.content.Context
import android.content.Intent
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.Period
import java.util.concurrent.TimeUnit

// Steps for the Health app (health.thewishingstream.com). Android keeps the
// phone's step count in Health Connect, which only an installed app can read:
// there is no web API for it. So this app, already on the phone, reads the
// last week's daily totals and sends them to the health function, which keeps
// one row a day.
//
// Since 1.11 it also sends workouts (Health Connect exercise sessions: when,
// how long, what kind, the app that wrote it and its title), so iFit classes
// reach Health without typing. Health decides which apps' workouts count.
//
// Since 1.34 it sends sleep too (Garmin's nights: minutes asleep, to bed, up).
// Since 1.35, with each send, Garmin's stress, Body Battery, resting heart and HRV (Garmin.kt).
//
// It sends when the app is opened, from Settings ("Send steps now"), and every
// few hours in the background where Android allows background reads.
object Steps {
    private const val HEALTH = "https://uftlxeahciewiitclkbu.functions.supabase.co/health/steps"
    private const val HEALTH_EXERCISE = "https://uftlxeahciewiitclkbu.functions.supabase.co/health/exercise"
    private const val HEALTH_SLEEP = "https://uftlxeahciewiitclkbu.functions.supabase.co/health/sleep"
    private const val DAYS = 7L
    val READ = HealthPermission.getReadPermission(StepsRecord::class)
    val EXERCISE = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    val SLEEP = HealthPermission.getReadPermission(SleepSessionRecord::class)
    const val BACKGROUND = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

    fun available(ctx: Context) = HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE
    private fun client(ctx: Context) = HealthConnectClient.getOrCreate(ctx)

    fun canReadInBackground(ctx: Context) = available(ctx) &&
        client(ctx).features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    /** The permissions to ask for: steps, workouts, sleep, and background reading where the phone has it. */
    fun wanted(ctx: Context) = if (canReadInBackground(ctx)) setOf(READ, EXERCISE, SLEEP, BACKGROUND) else setOf(READ, EXERCISE, SLEEP)

    /** Blocking: call off the main thread. */
    fun granted(ctx: Context): Set<String> = if (!available(ctx)) emptySet() else
        runCatching { runBlocking { client(ctx).permissionController.getGrantedPermissions() } }.getOrDefault(emptySet())

    /** The system screen that asks for the permissions (Activity here is a plain Activity, so no result contract). */
    fun askIntent(ctx: Context): Intent = PermissionController.createRequestPermissionResultContract().createIntent(ctx, wanted(ctx))

    /** Health Connect's own page for this app, best first. Android stops showing the
     *  permission box once it has been answered (or dismissed) twice, and some phones
     *  never show the background switch in it; this page always has both switches. */
    fun manageIntents(ctx: Context): List<Intent> = buildList {
        if (android.os.Build.VERSION.SDK_INT >= 34)
            add(Intent("android.health.connect.action.MANAGE_HEALTH_PERMISSIONS").putExtra(Intent.EXTRA_PACKAGE_NAME, ctx.packageName))
        add(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))
        add(Intent("android.health.connect.action.HEALTH_HOME_SETTINGS"))
    }

    /** The last week's daily step totals, oldest first. */
    suspend fun read(ctx: Context): JSONArray {
        val today = LocalDate.now()
        val start = today.minusDays(DAYS - 1).atStartOfDay()
        val rows = client(ctx).aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics = setOf(StepsRecord.COUNT_TOTAL),
                timeRangeFilter = TimeRangeFilter.between(start, today.plusDays(1).atStartOfDay()),
                timeRangeSlicer = Period.ofDays(1),
            )
        )
        val out = JSONArray()
        for (r in rows) {
            val steps = r.result[StepsRecord.COUNT_TOTAL] ?: continue
            out.put(JSONObject().put("date", r.startTime.toLocalDate().toString()).put("steps", steps))
        }
        if (out.length() > 0) return out
        // Totals only count apps on Health Connect's "data sources and priority" list, and an app
        // that has just been allowed (Samsung Health, here) may not be on it yet. So when the totals
        // come back empty, add up the records themselves: per day and app, then the app with most.
        return fromRecords(ctx, start, today.plusDays(1).atStartOfDay())
    }

    private suspend fun fromRecords(ctx: Context, start: java.time.LocalDateTime, end: java.time.LocalDateTime): JSONArray {
        val zone = java.time.ZoneId.systemDefault()
        val byDayApp = HashMap<Pair<LocalDate, String>, Long>()
        var token: String? = null
        var pages = 0
        do {
            val res = client(ctx).readRecords(ReadRecordsRequest(StepsRecord::class, TimeRangeFilter.between(start, end), pageSize = 1000, pageToken = token))
            for (r in res.records) {
                val k = r.startTime.atZone(zone).toLocalDate() to r.metadata.dataOrigin.packageName
                byDayApp[k] = (byDayApp[k] ?: 0L) + r.count
            }
            token = res.pageToken
        } while (token != null && ++pages < 20)
        val best = java.util.TreeMap<LocalDate, Long>()
        for ((k, n) in byDayApp) if (n > (best[k.first] ?: -1L)) best[k.first] = n
        val out = JSONArray()
        for ((d, n) in best) out.put(JSONObject().put("date", d.toString()).put("steps", n))
        return out
    }

    /** The last week's workouts, as Health Connect has them. */
    suspend fun workouts(ctx: Context): JSONArray {
        val zone = java.time.ZoneId.systemDefault()
        val start = LocalDate.now().minusDays(DAYS - 1).atStartOfDay()
        val end = LocalDate.now().plusDays(1).atStartOfDay()
        val out = JSONArray()
        var token: String? = null
        var pages = 0
        do {
            val res = client(ctx).readRecords(ReadRecordsRequest(ExerciseSessionRecord::class, TimeRangeFilter.between(start, end), pageSize = 200, pageToken = token))
            for (r in res.records) {
                val offset = r.startZoneOffset
                val local = if (offset != null) r.startTime.atOffset(offset).toLocalDate() else r.startTime.atZone(zone).toLocalDate()
                out.put(JSONObject()
                    .put("id", r.metadata.id)
                    .put("date", local.toString())
                    .put("start", r.startTime.toString())
                    .put("end", r.endTime.toString())
                    .put("type", r.exerciseType)
                    .put("title", r.title ?: "")
                    .put("app", r.metadata.dataOrigin.packageName))
            }
            token = res.pageToken
        } while (token != null && ++pages < 10)
        return out
    }

    /** Workouts, if allowed. Returns how many Health wrote into the Journal. */
    suspend fun syncWorkouts(ctx: Context): Int {
        val prefs = Prefs(ctx)
        if (prefs.healthKey.isBlank() || !available(ctx)) return 0
        if (EXERCISE !in client(ctx).permissionController.getGrantedPermissions()) return 0
        val sessions = workouts(ctx)
        if (sessions.length() == 0) return 0
        val answer = post(prefs.healthKey, JSONObject().put("sessions", sessions), HEALTH_EXERCISE)
        return runCatching { JSONObject(answer).optJSONArray("added")?.length() ?: 0 }.getOrDefault(0)
    }

    /** The last week's nights. Time awake is left out; a night belongs to the morning he woke. */
    suspend fun nights(ctx: Context): JSONArray {
        val zone = java.time.ZoneId.systemDefault()
        val clock = java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)
        val awake = setOf(SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED, SleepSessionRecord.STAGE_TYPE_OUT_OF_BED)
        val start = LocalDate.now().minusDays(DAYS).atStartOfDay()
        val end = LocalDate.now().plusDays(1).atStartOfDay()
        val out = JSONArray()
        var token: String? = null
        var pages = 0
        do {
            val res = client(ctx).readRecords(ReadRecordsRequest(SleepSessionRecord::class, TimeRangeFilter.between(start, end), pageSize = 200, pageToken = token))
            for (r in res.records) {
                val bed = r.startTime.atZone(r.startZoneOffset ?: zone)
                val woke = r.endTime.atZone(r.endZoneOffset ?: zone)
                val up = r.stages.filter { it.stage in awake }.sumOf { java.time.Duration.between(it.startTime, it.endTime).toMinutes() }
                val minutes = (java.time.Duration.between(r.startTime, r.endTime).toMinutes() - up).coerceIn(0L, 1440L)
                out.put(JSONObject()
                    .put("date", woke.toLocalDate().toString())
                    .put("minutes", minutes)
                    .put("bed", bed.format(clock))
                    .put("woke", woke.format(clock))
                    .put("app", r.metadata.dataOrigin.packageName))
            }
            token = res.pageToken
        } while (token != null && ++pages < 10)
        return out
    }

    /** Sleep, if allowed. Returns how many nights Health kept. */
    suspend fun syncSleep(ctx: Context): Int {
        val prefs = Prefs(ctx)
        if (prefs.healthKey.isBlank() || !available(ctx)) return 0
        if (SLEEP !in client(ctx).permissionController.getGrantedPermissions()) return 0
        val sessions = nights(ctx)
        if (sessions.length() == 0) return 0
        return JSONObject(post(prefs.healthKey, JSONObject().put("sessions", sessions), HEALTH_SLEEP)).optInt("nights")
    }

    /** Read and send. Returns how many days went, or throws with a message worth showing. */
    suspend fun sync(ctx: Context, garmin: Boolean = true): Int {
        val prefs = Prefs(ctx)
        if (prefs.healthKey.isBlank()) throw Exception("Open Health's Settings on this phone and tap the button that sends the key to this app (Murmur).")
        if (!available(ctx)) throw Exception("Health Connect isn't on this phone.")
        if (READ !in client(ctx).permissionController.getGrantedPermissions()) throw Exception("Allow steps first.")
        val days = read(ctx)
        // Health Connect only holds steps that another app (Google Fit, Samsung Health, Fitbit)
        // writes there. With none, say so here rather than send an empty list.
        if (days.length() == 0) throw Exception("Health Connect has no steps for the last week. In Health Connect, let your step-counting app (Google Fit, Samsung Health or Fitbit) write Steps, then try again.")
        post(prefs.healthKey, JSONObject().put("days", days).put("source", "health-connect"))
        prefs.stepsSentAt = System.currentTimeMillis()
        runCatching { syncWorkouts(ctx) } // steps went; a workout problem shows on "Send workouts now"
        runCatching { syncSleep(ctx) }    // and a sleep problem on "Send sleep now"
        if (garmin && Garmin.ready(ctx)) runCatching { Garmin.sync(ctx) } // and Garmin's on "Send Garmin now"
        return days.length()
    }

    private fun post(key: String, body: JSONObject, url: String = HEALTH): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 20000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("x-health-key", key)
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        if (code == 401) throw Exception("Health didn't accept the key. Send it again from Health's Settings.")
        if (code >= 400) {
            // Health says what was wrong in {"error": "..."}; show that rather than a bare code.
            val why = runCatching { JSONObject(c.errorStream.bufferedReader().use { it.readText() }).optString("error") }.getOrNull()
            throw Exception(if (why.isNullOrBlank()) "Health answered $code." else "Health said: $why")
        }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    /** Every hour while the phone has a connection (1.38; was 3 hours). UPDATE so phones on the old
     *  3-hour schedule move to hourly without reinstalling. */
    fun schedule(ctx: Context) {
        val work = PeriodicWorkRequestBuilder<Worker>(1, TimeUnit.HOURS)
            .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("health-steps", ExistingPeriodicWorkPolicy.UPDATE, work)
    }

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            val ctx = applicationContext
            if (Prefs(ctx).healthKey.isBlank()) return Result.success()
            // Garmin Connect's figures don't come through Health Connect, so they go every hour
            // whatever Health Connect allows in the background (1.38).
            val garmin = if (Garmin.ready(ctx)) runCatching { Garmin.sync(ctx) }.isSuccess else true
            if (!available(ctx)) return Result.success()
            val granted = client(ctx).permissionController.getGrantedPermissions()
            if (READ !in granted || BACKGROUND !in granted) return Result.success() // steps go when the app is opened instead
            // sync() sends Garmin's too; it has just gone, so send only Health Connect's here.
            return runCatching { sync(ctx, garmin = false) }.fold({ Result.success() }, { Result.retry() })
        }
    }

    /** Fire and forget, for when the app comes to the front. Quiet: Settings shows when it last went. */
    fun syncSoon(ctx: Context) {
        val prefs = Prefs(ctx)
        if (prefs.healthKey.isBlank() || System.currentTimeMillis() - prefs.stepsSentAt < 30 * 60 * 1000) return
        Thread { runCatching { runBlocking { sync(ctx.applicationContext) } } }.start()
    }
}
