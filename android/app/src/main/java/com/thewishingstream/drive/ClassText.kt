package com.thewishingstream.drive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.abs

// Writes out a recorded class on the phone (1.42, Stewart 19 Dec 2026: "i would
// rather have the free transcribe on the phone"). Whisper base.en through
// sherpa-onnx: free, offline, and the sound never leaves the phone.
//
// The recording is cut into short windows at quiet moments, and each is
// transcribed on its own with nothing carried over from the one before: with
// carry-over, Whisper gets stuck repeating itself over workout music.
//
// The model (about 160 MB) isn't in the app. It is fetched once, on Wi-Fi,
// after he says yes (MainActivity.offerClassText).
object ClassText {
    private const val TAG = "ClassText"
    private const val RATE = 16000
    // 28 s beat 15 s on a real 37-minute class (19 Dec): with more to go on it caught the
    // list of moves and the 40/20 timing. Whisper takes 30 s at most.
    private const val WINDOW_S = 28
    private const val WORK = "class-text"

    // ---- The model -------------------------------------------------------
    // Pinned to one revision, and each file checked before it is used.
    private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base.en/resolve/59eea950fc76df2453efb57e6c0fd334548e8ffe/"
    private class Part(val name: String, val size: Long, val sha: String)
    private val parts = listOf(
        Part("base.en-encoder.int8.onnx", 29120534, "ef6b936f4c9b1d90a3b68634b60c4ed8576b26172b33c2535ec0e933c9edb823"),
        Part("base.en-decoder.int8.onnx", 130669978, "f7162ad6db2dbef16cfaeaa7f945b9d7dd9c1b8d472f6aca82f2273d185e4d41"),
        Part("base.en-tokens.txt", 835554, "306cd27f03c1a714eca7108e03d66b7dc042abe8c258b44c199a7ed9838dd930"),
    )
    private fun dir(ctx: Context) = File(ctx.filesDir, "whisper-base.en").apply { mkdirs() }
    // A file only gets its real name once its fingerprint has been checked.
    fun modelReady(ctx: Context) = parts.all { File(dir(ctx), it.name).length() == it.size }

    private fun fetchModel(ctx: Context, stopped: () -> Boolean, progress: (Int) -> Unit) {
        val total = parts.sumOf { it.size }
        var before = 0L
        for (p in parts) {
            val out = File(dir(ctx), p.name)
            if (out.length() != p.size) {
                val tmp = File(dir(ctx), p.name + ".part")
                val c = URL(BASE + p.name).openConnection() as HttpURLConnection
                c.connectTimeout = 20_000; c.readTimeout = 30_000
                val md = MessageDigest.getInstance("SHA-256")
                try {
                    if (c.responseCode != 200) throw Exception("model download answered ${c.responseCode}")
                    c.inputStream.use { i -> tmp.outputStream().use { o ->
                        val b = ByteArray(1 shl 16); var got = 0L
                        while (true) {
                            if (stopped()) throw Exception("stopped")
                            val n = i.read(b); if (n < 0) break
                            o.write(b, 0, n); md.update(b, 0, n); got += n
                            progress(((before + got) * 100 / total).toInt())
                        }
                    } }
                } finally { c.disconnect() }
                if (md.digest().joinToString("") { "%02x".format(it) } != p.sha) { tmp.delete(); throw Exception("${p.name} arrived damaged") }
                if (!tmp.renameTo(out)) throw Exception("couldn't save ${p.name}")
            }
            before += p.size
        }
    }

    private fun recogniser(ctx: Context): OfflineRecognizer {
        val d = dir(ctx)
        return OfflineRecognizer(null, OfflineRecognizerConfig().apply {
            modelConfig = OfflineModelConfig().apply {
                whisper = OfflineWhisperModelConfig().apply {
                    encoder = File(d, parts[0].name).path
                    decoder = File(d, parts[1].name).path
                    language = "en"; task = "transcribe"
                }
                tokens = File(d, parts[2].name).path
                modelType = "whisper"
                numThreads = 4
            }
        })
    }

    // ---- The queue -------------------------------------------------------
    // Recordings waiting to be written out: kept in Prefs, so a class recorded
    // before the model is there is still done later.
    @Synchronized fun add(ctx: Context, audio: Uri, name: String, startedAt: Long) {
        val p = Prefs(ctx)
        p.classQueue = p.classQueue.put(JSONObject().put("uri", audio.toString()).put("name", name).put("start", startedAt))
    }
    @Synchronized private fun first(ctx: Context): JSONObject? = Prefs(ctx).classQueue.optJSONObject(0)
    @Synchronized private fun done(ctx: Context, name: String) {
        val p = Prefs(ctx); val left = JSONArray(); val q = p.classQueue
        for (i in 0 until q.length()) q.getJSONObject(i).let { if (it.optString("name") != name) left.put(it) }
        p.classQueue = left
        File(ctx.filesDir, "$name.progress").delete()
    }

    /** Start (or restart) the work. REPLACE is safe: progress is kept after every window. */
    fun run(ctx: Context) {
        if (!Prefs(ctx).classText) return
        val need = if (modelReady(ctx)) NetworkType.NOT_REQUIRED else NetworkType.UNMETERED
        val work = OneTimeWorkRequestBuilder<Worker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(need).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, work)
    }

    private val one = Mutex()   // a replaced worker may still be finishing its window

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun getForegroundInfo() = info("Getting ready", 0)
        private fun info(text: String, pct: Int) = ForegroundInfo(8, note(applicationContext, text, pct), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        override suspend fun doWork(): Result = withContext(Dispatchers.Default) { one.withLock {
            val ctx = applicationContext
            // Keeps Android from stopping it after 10 minutes. Not allowed if the
            // app is in the background; then it just carries on where it left off.
            runCatching { setForeground(info("Getting ready", 0)) }
            val nm = ctx.getSystemService(NotificationManager::class.java)
            var shown = -1
            fun show(text: String, pct: Int) { if (pct != shown) { shown = pct; nm.notify(8, note(ctx, text, pct)) } }
            try {
                if (!modelReady(ctx)) fetchModel(ctx, { isStopped }) { show("Getting the speech model", it) }
                var rec: OfflineRecognizer? = null
                try {
                    while (true) {
                        val job = first(ctx) ?: break
                        // The phone has enough to do during a class; stopping the recording starts this again.
                        if (ClassRecorder.recordingSince != 0L) break
                        val r = rec ?: recogniser(ctx).also { rec = it }
                        if (!writeOut(ctx, r, job, { isStopped || ClassRecorder.recordingSince != 0L }) { show("Writing out your class", it) })
                            return@withLock Result.success()
                    }
                } finally { rec?.release() }
                Result.success()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "class text: ${e.message}", e)
                if (runAttemptCount < 8) Result.retry() else Result.failure()
            } finally { nm.cancel(8) }
        } }
    }

    // ---- Writing one class out ---------------------------------------------
    // True when finished, false when told to stop part-way.
    private fun writeOut(ctx: Context, r: OfflineRecognizer, job: JSONObject, stop: () -> Boolean, progress: (Int) -> Unit): Boolean {
        val name = job.getString("name"); val uri = Uri.parse(job.getString("uri"))
        val keep = File(ctx.filesDir, "$name.progress")
        val saved = runCatching { JSONObject(keep.readText()) }.getOrNull()
        val lines = saved?.optJSONArray("lines") ?: JSONArray()
        val from = saved?.optLong("samples") ?: 0L
        val t0 = System.currentTimeMillis()
        val finished = try {
            windows(ctx, uri, from) { pcm, at, pct ->
                if (stop()) return@windows false
                val text = hear(r, pcm)
                if (text.isNotEmpty()) lines.put(JSONObject().put("s", at / RATE.toDouble()).put("e", (at + pcm.size) / RATE.toDouble()).put("t", text))
                val tmp = File(keep.path + ".tmp")
                tmp.writeText(JSONObject().put("samples", at + pcm.size).put("lines", lines).toString()); tmp.renameTo(keep)
                progress(pct)
                true
            }
        } catch (e: java.io.FileNotFoundException) {   // he deleted the recording
            done(ctx, name); return true
        }
        if (!finished) return false
        val out = StringBuilder("Class recorded ${ClassRecorder.iso(job.getLong("start"))}\nTimes are from the start of the recording. Written out on the phone by Murmur (Whisper base).\n\n")
        for (i in 0 until lines.length()) lines.getJSONObject(i).let { out.append("[${clock(it.getDouble("s"))} - ${clock(it.getDouble("e"))}] ${it.getString("t")}\n") }
        if (lines.length() == 0) out.append("No speech was heard in this recording.\n")
        val file = save(ctx, "$name.txt", out.toString())
        // Health gets the words too (1.45), to pick out the sections. The end is where the sound ran out.
        val start = job.getLong("start")
        if (lines.length() > 0) ClassSend.add(ctx, name, start, start + (lastSample(keep) * 1000L / RATE), out.toString())
        done(ctx, name)
        android.util.Log.i(TAG, "$name written out in ${System.currentTimeMillis() - t0} ms, ${lines.length()} lines")
        val open = PendingIntent.getActivity(ctx, 12, Intent(Intent.ACTION_VIEW).setDataAndType(file, "text/plain").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        ctx.getSystemService(NotificationManager::class.java).notify(9, base(ctx).setContentTitle("Your class is written out")
            .setContentText("Saved in Download/Murmur. Tap to read it.").setContentIntent(open).setAutoCancel(true).build())
        return true
    }

    private fun lastSample(keep: File) = runCatching { JSONObject(keep.readText()).optLong("samples") }.getOrNull() ?: 0L

    private fun clock(s: Double) = "%d:%02d".format(s.toInt() / 60, s.toInt() % 60)

    private fun save(ctx: Context, display: String, text: String): Uri {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, display)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Murmur")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception("couldn't save the text")
        (ctx.contentResolver.openOutputStream(uri) ?: throw Exception("couldn't save the text")).use { it.write(text.toByteArray()) }
        return uri
    }

    /** One window to text. The trainer is often far quieter than a knock or a
     *  voice near the phone, so level to the general loudness, not the peaks. */
    private fun hear(r: OfflineRecognizer, pcm: ShortArray, level: Boolean = true): String {
        val loud = pcm.map { abs(it.toInt()) }.sorted()[(pcm.size * 0.99).toInt().coerceAtMost(pcm.size - 1)]
        if (loud < 8) return ""   // Android gave it silence
        val gain = if (level) (10000f / loud).coerceIn(1f, 60f) else 1f
        val s = r.createStream()
        try {
            s.acceptWaveform(FloatArray(pcm.size) { (pcm[it] * gain / 32768f).coerceIn(-1f, 1f) }, RATE)
            r.decode(s)
            val t = r.getResult(s).text.trim()
            // "[Music]", "(upbeat music)", "*music*" and the like aren't words; nor is one cut off before its end.
            return t.replace(Regex("\\[[^]]*(]|$)|\\([^)]*(\\)|$)|\\*[^*]*(\\*|$)|♪"), " ").replace(Regex("\\s+"), " ").trim().takeIf { x -> x.any { it.isLetterOrDigit() } }?.let { unloop(it) } ?: ""
        } finally { s.release() }
    }

    /** Over music Whisper can say one phrase again and again. Three or more in a row become one. */
    private fun unloop(t: String) = t.replace(Regex("(\\b.{2,80}?[.!?,]?)(?:\\s+\\1){2,}(?:\\s+\\S.{0,80}$)?", RegexOption.IGNORE_CASE)) { m ->
        // A last repeat cut off part-way goes too; anything else after the loop stays.
        val phrase = m.groupValues[1]; val rest = m.value.replace(phrase, "", ignoreCase = true).trim()
        if (rest.isEmpty() || phrase.startsWith(rest, ignoreCase = true)) phrase else "$phrase $rest"
    }

    /** Decodes the recording and hands it over in windows of up to WINDOW_S,
     *  each cut at the quietest moment in its second half. Stops if told false. */
    private fun windows(ctx: Context, uri: Uri, from: Long, seconds: Int = WINDOW_S, each: (ShortArray, Long, Int) -> Boolean): Boolean {
        val max = seconds * RATE
        var buf = ShortArray(max * 2); var have = 0; var at = 0L; var total = 0L; var skip = from
        fun give(n: Int): Boolean {
            val ok = each(buf.copyOf(n), from + at, if (total > 0) ((from + at + n) * 100 / total).toInt().coerceAtMost(100) else 0)
            System.arraycopy(buf, n, buf, 0, have - n); have -= n; at += n
            return ok
        }
        fun cut(): Int {
            val f = RATE / 5; var best = max; var low = Long.MAX_VALUE; var i = max / 2
            while (i + f <= max) { var e = 0L; for (k in i until i + f) e += abs(buf[k].toInt()); if (e < low) { low = e; best = i + f / 2 }; i += f / 2 }
            return best
        }
        val ex = MediaExtractor(); var codec: MediaCodec? = null
        try {
            (ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException()).use { ex.setDataSource(it.fileDescriptor) }
            val track = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            total = fmt.getLong(MediaFormat.KEY_DURATION) * RATE / 1_000_000
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!); codec = c
            c.configure(fmt, null, null, 0); c.start()
            val bi = MediaCodec.BufferInfo(); var fed = false
            while (true) {
                if (!fed) { val i = c.dequeueInputBuffer(10_000); if (i >= 0) {
                    val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                    if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                    else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                } }
                val o = c.dequeueOutputBuffer(bi, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) check(c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) == RATE) { "unexpected sample rate" }
                if (o < 0) continue
                val s = c.getOutputBuffer(o)!!.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                if (skip > 0) { val n = minOf(skip, s.remaining().toLong()).toInt(); s.position(s.position() + n); skip -= n }
                val n = s.remaining()
                if (have + n > buf.size) buf = buf.copyOf(have + n + max)
                s.get(buf, have, n); have += n
                c.releaseOutputBuffer(o, false)
                while (have >= max) if (!give(cut())) return false
                if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            return have < RATE / 2 || give(have)
        } finally { runCatching { codec?.stop() }; codec?.release(); ex.release() }
    }

    /** Debug builds: the same recording with different window lengths, logged (DriveService "classtest"). */
    fun compare(ctx: Context, file: File) {
        val r = recogniser(ctx)
        try { for (secs in listOf(15, 28)) for (level in listOf(false, true)) {
            val t0 = System.currentTimeMillis()
            windows(ctx, Uri.fromFile(file), 0, secs) { pcm, at, _ ->
                val t = hear(r, pcm, level)
                if (t.isNotEmpty()) android.util.Log.i(TAG, "w$secs level=$level [${clock(at / RATE.toDouble())}] $t"); true
            }
            android.util.Log.i(TAG, "w$secs level=$level took ${System.currentTimeMillis() - t0} ms")
        } } finally { r.release() }
        android.util.Log.i(TAG, "compare DONE")
    }

    // ---- Notifications -----------------------------------------------------
    private fun base(ctx: Context): Notification.Builder {
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("classtext", "Writing out classes", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(ctx, "classtext").setSmallIcon(R.drawable.ic_stat).setColor(ctx.getColor(R.color.accent))
    }
    private fun note(ctx: Context, text: String, pct: Int) = base(ctx).setContentTitle(text).setProgress(100, pct, pct == 0).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(ctx, 13, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
}
