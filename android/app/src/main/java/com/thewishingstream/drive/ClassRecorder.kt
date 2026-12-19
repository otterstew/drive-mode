package com.thewishingstream.drive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Class recorder (1.41, Stewart 19 Dec 2026: "lets build the mode and find
// out"). Records an iFit class through the phone's microphone while iFit plays
// and is cast to the TV, so Health can pull the trainer's cues (moves, work and
// rest times) out of it and line them up with the watch's heart rate.
//
// Unlike the listening mic (Mic.kt), this one:
// - records everything, continuously, with no speech gate;
// - uses the plain MIC source, with no echo cancelling or noise suppression,
//   which would strip out the very sound we want (the class from the TV);
// - never asks for audio focus, so iFit starting to play doesn't stop it.
//   (The phone's own voice recorder pauses on that, 18 Dec test.)
//
// Saved to Download/Murmur as class-<UTC start>.m4a, with a .json beside it:
// exact start and end, and the loudness every 10 s, so a test shows straight
// away whether Android handed it silence once iFit was playing.
class ClassRecorder : Service() {
    companion object {
        const val START = "start"
        const val STOP = "stop"
        @Volatile var recordingSince = 0L   // 0 when not recording; read by the main screen
        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, ClassRecorder::class.java).setAction(START))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, ClassRecorder::class.java).setAction(STOP))
        private const val CHANNEL = "class"
        private const val ID = 7
        private const val SAMPLE_MS = 10_000L
        fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.UK).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
    }

    private var rec: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var audioUri: Uri? = null
    private var name = ""
    private var startedAt = 0L
    private val levels = JSONArray()
    private var wake: PowerManager.WakeLock? = null
    private val main = Handler(Looper.getMainLooper())
    private val sampler = object : Runnable {
        override fun run() {
            val r = rec ?: return
            // Peak since the last call, 0..32767. A run of zeros = Android gave us silence.
            levels.put(runCatching { r.maxAmplitude }.getOrDefault(-1))
            main.postDelayed(this, SAMPLE_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> { finish(); stopSelf() }
            else -> if (rec == null) begin()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        startedAt = System.currentTimeMillis()
        if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(ID, notification())
        // Murmur's own listening holds the mic too; one recorder at a time.
        if (Live.state != State.IDLE) DriveService.stop(this)
        name = "class-" + stamp(startedAt)
        val uri = newFile("$name.m4a", "audio/mp4") ?: return fail()
        val fd = runCatching { contentResolver.openFileDescriptor(uri, "w") }.getOrNull() ?: return fail()
        audioUri = uri; pfd = fd
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16000)        // what Whisper wants; speech needs no more
            r.setAudioEncodingBitRate(48_000)    // about 21 MB an hour
            r.setOutputFile(fd.fileDescriptor)
            r.setOnErrorListener { _, what, extra -> note("error $what/$extra"); finish(); stopSelf() }
            r.prepare(); r.start()
        } catch (e: Exception) { r.release(); note("start failed: ${e.message}"); return fail() }
        rec = r
        recordingSince = startedAt
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "murmur:class").apply { acquire(3 * 60 * 60 * 1000L) }
        main.postDelayed(sampler, SAMPLE_MS)
        Live.changed()
    }

    private val notes = JSONArray()
    private fun note(s: String) { notes.put(s) }

    private fun fail() {
        audioUri?.let { runCatching { contentResolver.delete(it, null, null) } }
        writeLog(System.currentTimeMillis(), ok = false)
        cleanUp(); stopSelf()
    }

    private fun finish() {
        val r = rec ?: return
        main.removeCallbacks(sampler)
        val ended = System.currentTimeMillis()
        runCatching { r.stop() }.onFailure { note("stop failed: ${it.message}") }
        r.release(); rec = null
        runCatching { pfd?.close() }
        audioUri?.let { markDone(it) }
        writeLog(ended, ok = true)
        val audio = audioUri
        cleanUp()
        // Written out on the phone (1.42), once he has said yes to the speech model.
        audio?.let { ClassText.add(this, it, name, startedAt) }
        ClassText.run(this)
    }

    private fun cleanUp() {
        rec = null; pfd = null
        recordingSince = 0
        runCatching { wake?.release() }; wake = null
        Live.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() { finish(); super.onDestroy() }

    private fun writeLog(ended: Long, ok: Boolean) {
        val j = JSONObject()
            .put("file", "$name.m4a").put("ok", ok)
            .put("start", iso(startedAt)).put("end", iso(ended))
            .put("seconds", (ended - startedAt) / 1000)
            .put("source", "MIC").put("sample_every_s", SAMPLE_MS / 1000)
            .put("levels", levels).put("notes", notes)
            .put("app", "Murmur " + runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?"))
        val uri = newFile("$name.json", "application/json") ?: return
        runCatching { contentResolver.openOutputStream(uri)?.use { it.write(j.toString(2).toByteArray()) } }
        markDone(uri)
    }

    // A new file in Download/Murmur, visible in the Files app and shareable to Drive.
    private fun newFile(display: String, mime: String): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, display)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Murmur")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return runCatching { contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) }.getOrNull()
    }

    private fun markDone(uri: Uri) {
        runCatching { contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
    }

    private fun stamp(ms: Long) = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.UK).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Class recording", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 11, Intent(this, ClassRecorder::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(getColor(R.color.accent))
            .setContentTitle("Recording your class")
            .setContentText("Keep the phone in the room. Tap Stop when the class ends.")
            .setUsesChronometer(true).setWhen(startedAt).setShowWhen(true)
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat), "Stop", stop).build())
            .build()
    }
}
