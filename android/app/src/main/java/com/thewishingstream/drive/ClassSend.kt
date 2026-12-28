package com.thewishingstream.drive

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

// Sends a written-out class to Health (1.45, Stewart 28 Dec 2026: "Yes do that thanks").
// Only the words go, with the recording's start and end; the sound never leaves the phone.
// Health picks out the sections and lines them up with the watch's workout.
//
// Each class waits in its own file until Health has it, so a class written out with no
// signal, or before Health's key is here, still goes later. Retries back off up to a few hours.
object ClassSend {
    private const val TAG = "ClassSend"
    private const val URL_CLASS = "https://uftlxeahciewiitclkbu.functions.supabase.co/health/class"
    private const val WORK = "class-send"
    private fun dir(ctx: Context) = File(ctx.filesDir, "classes-to-send").apply { mkdirs() }

    /** Queue one class and start sending. */
    fun add(ctx: Context, name: String, startMs: Long, endMs: Long, text: String) {
        val body = JSONObject().put("start", ClassRecorder.iso(startMs)).put("end", ClassRecorder.iso(endMs)).put("text", text)
        val f = File(dir(ctx), "$name.json"); val tmp = File(f.path + ".tmp")
        tmp.writeText(body.toString()); tmp.renameTo(f)
        run(ctx)
    }

    fun run(ctx: Context) {
        if (dir(ctx).listFiles { f -> f.name.endsWith(".json") }.isNullOrEmpty()) return
        val work = OneTimeWorkRequestBuilder<Worker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, work)
    }

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
            val ctx = applicationContext
            val key = Prefs(ctx).healthKey
            if (key.isBlank()) return@withContext Result.success() // sent once the key arrives (MainActivity calls run)
            var again = false
            for (f in dir(ctx).listFiles { x -> x.name.endsWith(".json") }.orEmpty().sortedBy { it.name }) {
                when (val code = post(key, f.readText())) {
                    in 200..299 -> { f.delete(); android.util.Log.i(TAG, "${f.name} sent") }
                    // Health refused this class itself (too long, no timed lines): sending it again won't help.
                    400, 413 -> { f.delete(); android.util.Log.w(TAG, "${f.name} refused with $code") }
                    else -> { again = true; android.util.Log.w(TAG, "${f.name}: Health answered $code") }
                }
            }
            if (again && runAttemptCount < 10) Result.retry() else Result.success()
        }
    }

    /** The answer's code, or 0 when Health couldn't be reached. Claude takes a while over a long class. */
    private fun post(key: String, body: String): Int = try {
        val c = URL(URL_CLASS).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 120_000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("x-health-key", key)
        c.setRequestProperty("Content-Type", "application/json")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            c.responseCode
        } finally { c.disconnect() }
    } catch (e: Exception) { android.util.Log.w(TAG, "class send: ${e.message}"); 0 }
}
