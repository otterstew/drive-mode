package com.thewishingstream.drive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

// Drive mode itself. A foreground service, so it keeps listening with the
// screen off and with Maps or Spotify in front: the thing the web page
// couldn't do. It records with the phone's own microphone in normal audio
// mode (VOICE_RECOGNITION, no call mode), so the car never thinks a phone
// call has started.
//
// One worker thread runs the loop: listen -> send to the server -> chime or
// speak -> do what was asked -> listen again (for its name) or wait for a tap.
class DriveService : Service() {
    companion object {
        const val FOLLOW_MS = 8000L      // 1.27 conversation mode
        const val DICTATE_QUIET_MS = 20_000L
        const val FILLER_AFTER_MS = 300L // 1.30: just after the "heard you" chime
        const val TAP = "tap"     // the drive screen was tapped
        const val STOP = "stop"   // stop listening and write up the notes

        fun tap(ctx: Context) = ctx.startForegroundService(Intent(ctx, DriveService::class.java).setAction(TAP))
        // Pocket mode switched on (1.29): start listening for the name at once, no tap.
        fun listen(ctx: Context) = ctx.startForegroundService(Intent(ctx, DriveService::class.java).setAction(LISTEN))
        const val LISTEN = "listen"
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, DriveService::class.java).setAction(STOP))

        private const val RATE = Mic.RATE
        private const val FRAME = Mic.FRAME               // 64 ms
        private const val NAME_PAUSE_MS = 4000L           // after a bare "Marvin", wait this long for the rest
        private const val WAIT_MS = 9000L                 // tapped: give up if nothing is said
        private const val MAX_MS = 45000L                 // longest single turn (music can hide the end of speech)
        private const val HANDS_FREE_MAX_MS = 15000L      // hands-free: send at least this often, even over music
        private const val IDLE_FINISH_MS = 10 * 60 * 1000L // write the notes up after 10 quiet minutes
        private const val STALE_MS = 30 * 60 * 1000L       // a conversation older than this is over
    }

    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager
    private var wake: PowerManager.WakeLock? = null
    private var worker: Thread? = null
    @Volatile private var running = false
    private val taps = LinkedBlockingQueue<Boolean>()

    // Set from a tap while listening or speaking; read by the worker.
    @Volatile private var sendNow = false
    @Volatile private var switchToTapped = false
    @Volatile private var hush = false
    @Volatile private var interrupted = false   // tapped while it was talking: listen to him next
    // The listening limits (1.44, ListenLimit.kt): when he last talked to it,
    // and when he started it or last tapped it.
    @Volatile private var addressedAt = 0L
    @Volatile private var startedAt = 0L
    private fun startClock() { startedAt = System.currentTimeMillis(); addressedAt = startedAt }
    private var ended = false   // "I'm done": without Pocket mode, wait for a tap
    // Conversation mode (1.27, Stewart 11 Dec 2026: "keep listening for a
    // follow-up without needing Marvin again"): speech that starts within
    // FOLLOW_MS of its reply needs no name. pendingPrefix holds the first half
    // of a sentence he paused in ("set my alarm for …").
    private var replyEndAt = 0L
    private var lastListenEnd = 0L
    @Volatile private var mic: Mic? = null
    private fun closeMic() { mic?.close(); mic = null }
    private var followUp = false
    private var pendingPrefix = ""
    // Dictation (1.31, Stewart 12 Dec 2026: "listen until I've finished …
    // without interrupting"): every pause is just a pause; nothing is said
    // back until he ends with "over" (or "that's it"), or goes quiet for
    // DICTATE_QUIET_MS, then the whole thing is answered at once.
    private var dictating = false
    @Volatile private var testWav: Pair<ByteArray, Boolean>? = null
    // The background noise level: the quietest moment of the last two
    // seconds (the gaps between words fall to it), kept from one listen to
    // the next. The first version measured the first 0.4 s of each listen;
    // when he was already talking, or its own voice was still echoing, his
    // voice became "background" and it stopped hearing him.
    private val recentLevels = ArrayDeque<Double>()
    private var noise = 0.0
    private var peak = 0.0   // the last time something was said to it
    private var effectsLogged = false
    private var lateDip: AudioFocusRequest? = null
    @Volatile private var lastNamed = false   // the phone's wake word heard the name in the last listen
    // 1.33: the last listen came back as words from the live stream, not a WAV.
    private var streamedText = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WakeWord.load(this)   // the phone's own ear for its name (1.12); takes a few seconds the first time
        prefs = Prefs(this)
        audio = getSystemService(AudioManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> { shutDown(); return START_NOT_STICKY }
            LISTEN -> if (!running) begin(handsFree = true) else { startClock(); if (Live.state == State.IDLE) { startHandsFree = true; taps.offer(true) } }
            // Debug builds only: hear a WAV file instead of the microphone (for testing on the emulator).
            "test" -> if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                testWav = File(filesDir, intent.getStringExtra("wav") ?: "test.wav").readBytes() to intent.getBooleanExtra("tapped", true)
                if (!running) begin() else if (Live.state == State.IDLE) taps.offer(true)
            }
            // Debug builds only: play a WAV into the always-open mic in real time,
            // as if he'd said it (1.28), to test hands-free listening end to end.
            "inject" -> if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) Thread {
                val bytes = File(filesDir, intent.getStringExtra("wav") ?: "test.wav").readBytes()
                val pcm = ShortArray((bytes.size - 44) / 2) { i -> ((bytes[44 + 2 * i + 1].toInt() shl 8) or (bytes[44 + 2 * i].toInt() and 0xff)).toShort() }
                val until = System.currentTimeMillis() + 10_000
                while (mic == null && System.currentTimeMillis() < until) Thread.sleep(50)
                android.util.Log.d("DriveMode", "inject start ${System.currentTimeMillis()}")
                var i = 0
                while (i < pcm.size) { val n = minOf(FRAME, pcm.size - i); mic?.inject(pcm.copyOfRange(i, i + n)); i += n; Thread.sleep(64) }
                android.util.Log.d("DriveMode", "inject end ${System.currentTimeMillis()}")
            }.start()
            // Debug builds only: write out a class recording in filesDir several ways, to compare (1.42).
            "classtest" -> if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) Thread {
                ClassText.compare(this, File(filesDir, intent.getStringExtra("file") ?: "class.m4a"))
            }.start()
            // Debug builds only: run the phone's wake word over a WAV file and log what it heard.
            "waketest" -> if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) Thread {
                val until = System.currentTimeMillis() + 60_000
                while (WakeWord.model == null && System.currentTimeMillis() < until) Thread.sleep(500)
                val r = WakeWord.recogniser(prefs.wakeName)
                val bytes = File(filesDir, intent.getStringExtra("wav") ?: "test.wav").readBytes()
                val pcm = ShortArray((bytes.size - 44) / 2) { i -> ((bytes[44 + 2 * i + 1].toInt() shl 8) or (bytes[44 + 2 * i].toInt() and 0xff)).toShort() }
                var named = false
                if (r != null) {
                    var i = 0
                    while (i < pcm.size) { val n = minOf(FRAME, pcm.size - i); val chunk = pcm.copyOfRange(i, i + n)
                        val fin = r.acceptWaveForm(chunk, n); if (WakeWord.hasName(if (fin) r.result else r.partialResult, prefs.wakeName) && fin) named = true; i += n }
                    if (!named) named = WakeWord.hasName(r.finalResult, prefs.wakeName)
                    r.close()
                }
                android.util.Log.i("DriveMode", "waketest name=${prefs.wakeName} model=${WakeWord.model != null} named=$named")
            }.start()
            else -> {
                if (!running) begin() else onTap()
            }
        }
        return START_NOT_STICKY
    }

    @Volatile private var startHandsFree = false
    private fun begin(handsFree: Boolean = false) {
        val n = notification()
        if (Build.VERSION.SDK_INT >= 30) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(1, n)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "drive:listening").apply { acquire(12 * 60 * 60 * 1000L) }   // 12 h: a working day in his pocket (11 Dec 2026)
        running = true
        startClock()
        Spotify.warmUp(this)
        Filler.prepare(this, prefs.key, prefs.voiceNow)
        worker = Thread({ runCatching { retryPending() }; loop(tapped = !handsFree) }, "drive").also { it.start() }
    }

    // A tap means "I want to talk", whatever it was doing.
    private fun onTap() {
        startClock()
        when (Live.state) {
            State.IDLE -> taps.offer(true)
            State.LISTENING -> if (Live.waitingForName) switchToTapped = true else sendNow = true
            State.SPEAKING -> { hush = true; interrupted = true }
            State.THINKING -> {}
        }
    }

    private fun shutDown() {
        val wasRunning = running
        running = false
        hush = true; taps.offer(false)
        Live.set(State.IDLE)
        Thread {
            worker?.join(3000)
            if (wasRunning) runCatching { finishSession() }
            wake?.takeIf { it.isHeld }?.release()
        }.start()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { running = false; taps.offer(false); super.onDestroy() }

    // ---------------- The loop ----------------

    private fun loop(tapped: Boolean) {
        var nextTapped = tapped
        while (running) {
            if (!nextTapped && !listeningForName()) {
                // Stopped part-way through a dictation: answer what he said so far.
                if (dictating && pendingPrefix.isNotBlank()) {
                    try { turn("", false) } catch (e: Api.Locked) { locked(); break } catch (e: Exception) { Chime.problem() }
                    if (!running) break
                }
                dictating = false
                closeMic()
                Live.set(State.IDLE)
                notify(listening = false)
                if (!waitForTap()) break
                notify(listening = true)
                nextTapped = !startHandsFree; startHandsFree = false
                continue
            }
            val heardTapped = nextTapped
            val wav = record(heardTapped)
            if (!running) break
            if (wav == null) {
                nextTapped = false
                // Dictating and he's gone quiet: answer what he said so far.
                val quiet = System.currentTimeMillis() - replyEndAt
                if (dictating && pendingPrefix.isNotBlank() && quiet > DICTATE_QUIET_MS) {
                    try { turn("", false) } catch (e: Api.Locked) { locked(); break } catch (e: Exception) { dictating = false; Chime.problem() }
                } else if (dictating && pendingPrefix.isBlank() && quiet > 60_000) dictating = false
                continue
            }
            val tappedTurn = heardTapped || wav.second
            // The two-note "heard you" chime the moment he stops talking, so he
            // knows it's on it (1.14). Hands-free only when the phone heard the
            // name, or song lyrics would set it off.
            if (tappedTurn || lastNamed) Chime.heard()
            nextTapped = false
            interrupted = false
            try { turn(wav.first, tappedTurn); nextTapped = interrupted }
            catch (e: Api.Locked) { locked(); break }
            catch (e: Exception) { android.util.Log.w("DriveMode", "turn failed", e); Live.set(State.IDLE); Chime.problem(); Api.log(prefs.key, JSONObject().put("event", "error").put("error", e.message)) }
        }
        closeMic()
        Live.set(State.IDLE)
    }

    // Waits for a tap. Writes up the notes if the conversation goes quiet.
    private fun waitForTap(): Boolean {
        while (running) {
            val t = taps.poll(30, TimeUnit.SECONDS)
            if (t != null) return t && running
            finishIfQuiet()
        }
        return false
    }

    private fun listeningForName(): Boolean {
        if (prefs.afterAnswer == "tap") return false
        if (ended && !prefs.pocket) return false
        val now = System.currentTimeMillis()
        val midTalk = dictating || now - replyEndAt < 15_000
        val why = ListenLimit.reached(now, startedAt, addressedAt, prefs.quietMins, prefs.totalMins, midTalk) ?: return true
        prefs.pocket = false   // so the screen doesn't say it's on; one tap starts it again
        Api.log(prefs.key, JSONObject().put("event", "listen-limit").put("why", why).put("mins", (now - startedAt) / 60_000))
        return false
    }

    private fun finishIfQuiet() {
        if (prefs.history.length() > 0 && System.currentTimeMillis() - prefs.lastAt > IDLE_FINISH_MS) runCatching { finishSession() }
    }

    // ---------------- Listening ----------------

    // Returns the WAV (base64) and whether he tapped part-way through, or null
    // if nothing was said.
    private fun record(tapped: Boolean): Pair<String, Boolean>? {
        val recordEntry = System.currentTimeMillis(); var firstFrameAt = 0L
        testWav?.let { (bytes, t) -> testWav = null; Live.set(State.LISTENING); Thread.sleep(500); return Base64.encodeToString(bytes, Base64.NO_WRAP) to (t || tapped) }
        val handsFree = !tapped
        if (tapped) Chime.listening()
        Live.set(State.LISTENING, waiting = handsFree && prefs.afterAnswer == "name")
        sendNow = false; switchToTapped = false
        // One mic kept open across listens (1.28); a tap starts afresh.
        val rec = mic ?: Mic.open()?.also { mic = it } ?: run { Chime.problem(); if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) running = false else Thread.sleep(2000); return null }
        if (tapped) rec.clear()
        // 8 Dec 2026 (Stewart: "it doesn't seem to hear when music is on").
        // 1. The phone's own echo cancelling and noise suppression, where it
        //    has them, take some of the music out of what the mic hears. How
        //    much depends on the phone, and on whether the music comes out of
        //    the phone or the car's speakers.
        val aec = rec.aec; val ns = rec.ns
        if (!effectsLogged) { effectsLogged = true; Api.log(prefs.key, JSONObject().put("event", "mic-effects").put("aec", aec != null).put("ns", ns != null)) }
        // 2. Tapped with music on: the music dips while he talks, so his words
        //    are clear and the end of what he says can be heard. It comes back
        //    as soon as the listen ends.
        val musicOn = audio.isMusicActive
        val dip = if (tapped && musicOn) AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
            .also { audio.requestAudioFocus(it) } else null
        var dipped = dip != null
        // 4. The phone's own wake word (1.12): listens for the name alongside,
        //    chimes and dips the music the moment it hears it, and tells the
        //    server, so the transcriber mishearing the name doesn't matter.
        val wakeName = prefs.wakeName
        val wake = if (handsFree && prefs.afterAnswer == "name") WakeWord.recogniser(wakeName) else null
        var named = false; var heardName = false
        lastNamed = false
        val lead = ArrayDeque<ShortArray>()   // a moment before he started, so the first word isn't clipped
        val kept = ArrayList<ShortArray>()
        val began = System.currentTimeMillis()
        peak = 0.0
        var floor = 0.0; var spoke = false; var lastLoud = 0L; var firstLoud = 0L; var tappedMidway = false; var restart = false
        val pause = prefs.pauseMs
        // Streamed listening (1.33): opened once he starts talking; if it
        // can't open, this listen falls back to the old pause-and-send way.
        streamedText = false
        val useStream = prefs.hearing == "stream" && prefs.key.isNotBlank()
        if (useStream) Thread { Stream.prefetch(prefs.key) }.start()
        var stream: Stream? = null; var streamTried = false; var forcedAt = 0L
        try {
            var frames = 0L
            while (running) {
                val buf = rec.next() ?: continue
                val n = buf.size
                if (firstFrameAt == 0L) { firstFrameAt = System.currentTimeMillis(); android.util.Log.d("DriveMode", "mic-gap ${firstFrameAt - lastListenEnd} ms (record start ${firstFrameAt - recordEntry} ms, ${rec.backlog()} frames waiting)") }
                // Time by the audio itself, not the clock: frames that waited in
                // the queue while the server worked are caught up on quickly.
                frames += n
                val now = began + frames * 1000 / RATE
                var sum = 0.0
                for (i in 0 until n) { val v = buf[i] / 32768.0; sum += v * v }
                val level = sqrt(sum / n)
                peak = max(peak, level)
                recentLevels.addLast(level); while (recentLevels.size > 32) recentLevels.removeFirst()
                noise = recentLevels.min()
                floor = noise
                val loud = recentLevels.size >= 4 && level > max(noise * 2, 0.006)
                Live.level = ((level - noise) / 0.04).coerceIn(0.0, 1.0).toFloat()
                if (loud) { lastLoud = now; if (!spoke) { spoke = true; firstLoud = now; kept.addAll(lead); lead.clear(); if (pendingPrefix.isNotBlank() && !dictating && now - replyEndAt > 15_000) pendingPrefix = ""; followUp = handsFree && (dictating || pendingPrefix.isNotBlank() || now - replyEndAt < FOLLOW_MS) } }
                // 3. (Removed in 1.40, Stewart 18 Dec 2026: "the volume fades in
                //    and out" while it listens.) Hands-free, a jump in loudness
                //    used to dip the music, and the song's own loud bits kept
                //    setting it off. Now only its name (or a tap) dips it.
                if (wake != null && !named) {
                    val fin = wake.acceptWaveForm(buf, n)
                    val has = WakeWord.hasName(if (fin) wake.result else wake.partialResult, wakeName)
                    if (has && !heardName) {
                        heardName = true
                        android.util.Log.d("DriveMode", "name heard at audio ${now - began} ms, behind real time by ${System.currentTimeMillis() - now} ms")
                        Chime.listening()
                        if (musicOn && !dipped) {
                            dipped = true
                            lateDip = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
                                .also { audio.requestAudioFocus(it) }
                        }
                    }
                    if (fin) { if (has) named = true else heardName = false }   // a final "marvellous" undoes a partial "Marvin"
                    // ...and gives the music back straight away (1.40), rather than
                    // leaving it dipped until the listen ends.
                    if (fin && !has && dip == null) { lateDip?.let { audio.abandonAudioFocusRequest(it) }; lateDip = null; dipped = false }
                    if (heardName && !spoke) { spoke = true; lastLoud = now; firstLoud = now; kept.addAll(lead); lead.clear() }
                }
                if (spoke) kept.add(buf) else { lead.addLast(buf); while (lead.size > 16) lead.removeFirst() }
                // Hands-free, only stream once it's plainly for Murmur (a tap,
                // its name heard on the phone, a follow-up, dictation, or the rest
                // of a paused sentence), so music and podcasts aren't streamed
                // for hours. Everything since he started is sent when it opens.
                val forMurmur = !handsFree || tappedMidway || heardName || followUp || dictating || pendingPrefix.isNotBlank() || prefs.afterAnswer != "name"
                if (spoke && useStream && forMurmur) {
                    val st = stream
                    if (st != null) st.send(buf)
                    else if (!streamTried) {
                        streamTried = true
                        stream = Stream.open(prefs.key, wakeName)?.also { o -> kept.forEach { o.send(it) } }
                        if (stream == null) Api.log(prefs.key, JSONObject().put("event", "stream-error").put("error", "no token"))
                    }
                }
                // What the stream has made of it so far. EndOfTurn is Flux
                // deciding he has finished; while it keeps sending updates he's
                // still talking, so the old pause timer mustn't cut in.
                stream?.let { st ->
                    while (true) {
                        val e = st.events.poll() ?: break
                        when (e.optString("type")) {
                            "TurnInfo" -> {
                                val ev = e.optString("event"); val words = e.optString("transcript").trim()
                                if (ev == "Update" || ev == "StartOfTurn" || ev == "TurnResumed") { if (words.isNotEmpty()) lastLoud = now }
                                if (ev == "EndOfTurn") {
                                    if (words.isEmpty()) return null
                                    streamedText = true
                                    android.util.Log.d("DriveMode", "stream end of turn (${e.optString("trigger")}): \"$words\"")
                                    return words to tappedMidway
                                }
                            }
                            "Error" -> {
                                Api.log(prefs.key, JSONObject().put("event", "stream-error").put("error", e.optString("description")))
                                runCatching { st.close() }; stream = null   // carry on the old way
                            }
                        }
                    }
                }

                if (switchToTapped) {
                    // Tapped while it was waiting for its name: listen to him properly now.
                    switchToTapped = false
                    if (spoke) { tappedMidway = true; Chime.listening() } else { restart = true; break }
                    Live.set(State.LISTENING)
                }
                // A tap sends what it has; with nothing heard yet it keeps listening.
                if (sendNow) { sendNow = false; if (spoke) { val st = stream; if (st != null) { if (forcedAt == 0L) { st.forceEnd(); forcedAt = now }; tappedMidway = true } else return wav(kept) to true } }
                val limit = if (handsFree && !tappedMidway) HANDS_FREE_MAX_MS else MAX_MS
                // "Marvin …" then a pause: wait longer for the rest instead of
                // answering the bare name (1.28, Stewart 11 Dec 2026).
                val nameOnly = heardName && !tappedMidway && lastLoud - firstLoud < 1100
                val st = stream
                if (st != null) {
                    // The stream decides the end. Safety nets: no words for 8 s,
                    // or the time limit, ends the turn on what it has; if the
                    // stream still says nothing 2.5 s later, the clip goes the old way.
                    if (forcedAt == 0L && (now - lastLoud > 8000 || now - began > limit)) { st.forceEnd(); forcedAt = now }
                    if (forcedAt != 0L && now - forcedAt > 2500) return wav(kept) to tappedMidway
                    continue
                }
                if (spoke && now - lastLoud > (if (nameOnly) NAME_PAUSE_MS else pause)) return wav(kept) to tappedMidway
                if (!spoke && now - began > WAIT_MS) return null
                if (now - began > limit) return if (spoke) wav(kept) to tappedMidway else null
            }
        } finally {
            stream?.let { runCatching { it.close() } }
            lastListenEnd = System.currentTimeMillis()
            android.util.Log.d("DriveMode", "listened ${System.currentTimeMillis() - began} ms: noise %.4f peak %.4f spoke $spoke".format(floor, peak))
            // He tapped but nothing counted as speech: report the levels, for tuning.
            if (tapped && !spoke && running) Api.log(prefs.key, JSONObject().put("event", "unheard").put("noise", floor).put("peak", peak))
            if (wake != null) {
                if (!named && heardName) named = WakeWord.hasName(runCatching { wake.finalResult }.getOrDefault(""), wakeName)
                lastNamed = named
                runCatching { wake.close() }
            }
            dip?.let { audio.abandonAudioFocusRequest(it) }
            lateDip?.let { audio.abandonAudioFocusRequest(it) }; lateDip = null
            Live.level = 0f
        }
        return if (restart) record(true) else null
    }

    private fun wav(frames: List<ShortArray>): String {
        val samples = frames.sumOf { it.size }
        val b = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(samples * 2)
        for (f in frames) for (s in f) b.putShort(s)
        return Base64.encodeToString(b.array(), Base64.NO_WRAP)
    }

    // ---------------- One turn ----------------

    private fun turn(wav: String, tapped: Boolean) {
        val now = System.currentTimeMillis()
        if (prefs.history.length() > 0 && now - prefs.lastAt > STALE_MS) finishSession()
        if (prefs.history.length() == 0) prefs.sessionStarted = iso(now)
        Live.set(State.THINKING)
        val nameRule = prefs.afterAnswer == "name"
        val body = JSONObject()
            .put("mode", "drive").put("history", prefs.history).apply { if (streamedText) put("text", wav) else put("audio", wav) }
            .put("voice", prefs.voiceNow).put("marvin", prefs.marvin).put("recent", prefs.recent).put("handsFree", !tapped)   // 1.39: one voice, so Marvin's manner is sent on its own
        if (nameRule) body.put("wakeName", prefs.wakeName)
        if (!tapped && lastNamed) body.put("named", true)
        if (!tapped && followUp) body.put("followUp", true)
        if (dictating) body.put("dictating", true)
        if (pendingPrefix.isNotBlank()) body.put("prefix", pendingPrefix)
        val keptPrefix = pendingPrefix
        pendingPrefix = ""
        body.put("canContinue", true)
        // His recent messages (1.29): the server reads them to him itself when
        // he asks, instead of the phone reading a list out.
        if (MessageWatcher.allowed(this)) body.put("messages", JSONArray().apply {
            MessageWatcher.recent(this@DriveService).take(25).forEach { m ->
                put(JSONObject().put("app", m.app).put("from", m.from).put("text", m.text.take(300)).put("minsAgo", (System.currentTimeMillis() - m.time) / 60_000))
            }
        })
        body.put("actFirst", true)
        body.put("splitVoice", true)   // 1.14: first sentence comes back voiced, the rest is fetched while it plays   // 1.13: do commands first, fetch any spoken line afterwards
        // 1.30 (Stewart, 11 Dec 2026: cut the pause): a holding line, ready on
        // the phone, plays while the answer is worked out. Only when it was
        // clearly spoken to (a tap, or its name), never for overheard talk.
        Filler.prepare(this, prefs.key, prefs.voiceNow)
        val filler = if ((tapped || lastNamed) && !dictating && wav.isNotEmpty()) Filler.pick(this, prefs.voiceNow, prefs.marvin) else null
        if (filler != null) body.put("filler", filler.first)
        val sent = System.currentTimeMillis()
        val call = java.util.concurrent.CompletableFuture.supplyAsync { Api.call(prefs.key, "/turn", body) }
        var holding: Thread? = null
        var fillerAt = 0L
        if (filler != null && runCatching { call.get(FILLER_AFTER_MS, TimeUnit.MILLISECONDS) }.isFailure && !call.isDone) {
            fillerAt = System.currentTimeMillis() - sent
            holding = Thread { playFile(filler.second) }.also { it.start() }
        }
        val r = try { call.get() } catch (e: java.util.concurrent.ExecutionException) { holding?.join(); throw e.cause ?: e }
        // Nothing to say after all (overheard, or he's mid-sentence): cut it short.
        val cut = holding != null && (r.optString("heard").isBlank() || r.optBoolean("incomplete") || r.optBoolean("ignored"))
        if (cut) hush = true
        holding?.join()
        if (cut) hush = false
        val heard = r.optString("heard")
        android.util.Log.d("DriveMode", "heard \"$heard\" quiet=${r.optBoolean("quiet")} ignored=${r.optBoolean("ignored")} say \"${r.optString("say")}\" actions=${r.optJSONArray("actions")}")
        // Nothing made out (a cough, the wind): keep what he'd said so far
        // (1.32; 12 Dec a blank bit lost 31 words of a dictated message).
        if (heard.isBlank()) { pendingPrefix = keptPrefix; if (dictating) replyEndAt = System.currentTimeMillis(); return }
        if (r.optBoolean("incomplete")) {
            // He paused mid-sentence: keep listening for the rest, no name needed.
            pendingPrefix = heard; replyEndAt = System.currentTimeMillis()
            if (dictating) addressedAt = replyEndAt   // dictating is talking to it
            if (!dictating) Api.log(prefs.key, JSONObject().put("event", "incomplete").put("heard", heard))
            return
        }
        if (r.optBoolean("ignored")) { pendingPrefix = keptPrefix; Api.log(prefs.key, JSONObject().put("event", "ignored").put("heard", heard)); return }
        dictating = false
        ended = false

        addressedAt = System.currentTimeMillis()
        val say = r.optString("say")
        val history = prefs.history
        history.put(JSONObject().put("role", "user").put("text", heard))
        if (say.isNotBlank()) history.put(JSONObject().put("role", "assistant").put("text", say))
        prefs.history = history
        prefs.lastAt = System.currentTimeMillis()
        val actions = r.optJSONArray("actions") ?: JSONArray()
        Api.log(prefs.key, JSONObject().put("event", "turn").put("heard", heard).put("said", say).put("actions", actions)
            .put("server", r.opt("timing")).put("roundTripMs", System.currentTimeMillis() - sent).put("kb", wav.length / 1024).put("noise", noise).put("peak", peak).put("named", lastNamed).put("followUp", followUp).put("fillerMs", if (holding != null) fillerAt else -1).put("streamed", streamedText)
            .put("v", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")))

        // A plain command: no words, just a chime, and do it (Stewart: "it
        // should just put the song on"). It only talks for conversation.
        // The chime comes after it's done, and only if it worked: it used to
        // chime first, then play the problem notes 20 s later when Spotify
        // didn't answer.
        if (r.optBoolean("quiet")) {
            var ok = true
            for (i in 0 until actions.length()) ok = act(actions.getJSONObject(i)) && ok
            if (ok && !dictating) Chime.done()
        } else if (r.optBoolean("speakAfter")) {
            // 1.13 (Stewart, 10 Dec: "the gap is too long"): do it first, then
            // say the line, fetched now so the command never waits on the voice.
            var ok = true
            for (i in 0 until actions.length()) ok = act(actions.getJSONObject(i)) && ok
            // Never claim it worked when it didn't (Stewart, 11 Dec: "it said
            // the alarm was set, but there was no alarm").
            val line = if (ok) r.optString("say") else "Sorry, that didn't work."
            if (!ok) { val h = prefs.history; h.put(JSONObject().put("role", "assistant").put("text", "(That didn't work: ${prefs.recent.optString(prefs.recent.length() - 1)})")); prefs.history = h }
            if (line.isNotBlank()) runCatching { Api.call(prefs.key, "/speak", JSONObject().put("text", line).put("voice", prefs.voiceNow)).optString("audio") }
                .onSuccess { speak(it) }.onFailure { Chime.done() }
        } else {
            // 1.14 (Stewart, 10 Dec: "faster answers"): the first sentence is
            // played as soon as it arrives; the other sentences are all asked
            // for at once, in parallel, and played in order behind it.
            val parts = r.optJSONArray("restParts") ?: JSONArray().apply { r.optString("rest").takeIf { it.isNotBlank() }?.let { put(it) } }
            val voice = prefs.voiceNow
            val later = (0 until parts.length()).map { i ->
                java.util.concurrent.CompletableFuture.supplyAsync {
                    runCatching { Api.call(prefs.key, "/speak", JSONObject().put("text", parts.getString(i)).put("voice", voice)).optString("audio") }.getOrDefault("")
                }
            }
            speak(r.optString("audio"))
            for (f in later) {
                if (hush || !running) break
                val clip = runCatching { f.get(20, TimeUnit.SECONDS) }.getOrDefault("")
                if (hush || !running) break
                speak(clip)
            }
            for (i in 0 until actions.length()) act(actions.getJSONObject(i))
        }

        // "Jarvis, stop listening" (9 Dec 2026): the mic goes off completely,
        // as if he'd tapped Stop in the notification. The notes are written up.
        replyEndAt = System.currentTimeMillis()
        if (r.optBoolean("stop")) { replyEndAt = 0; shutDown(); return }
        if (r.optBoolean("end")) { ended = true; replyEndAt = 0; Live.set(State.IDLE); finishSession() }
    }

    // ---------------- Messages (1.24) ----------------

    // His WhatsApp / text messages, read out only when he asks (Stewart, 11 Dec
    // 2026: "only if I ask you to"). New ones since the last read-out first;
    // if there are none, the latest few. They go into the conversation, so
    // "Marvin, reply saying …" knows who to answer.
    private fun readMessages(name: String): Boolean {
        if (!MessageWatcher.allowed(this)) { outcome("Messages: Murmur isn't allowed to see notifications yet. Tell him to tap \"Read messages\" in Murmur's Settings."); Chime.problem(); return false }
        val want = name.lowercase().trim()
        val fits = { m: MessageWatcher.Message -> want.isBlank() || m.chat.lowercase().contains(want) || m.from.lowercase().contains(want) }
        val fresh = MessageWatcher.incoming.filter(fits)
        val list = (fresh.ifEmpty { MessageWatcher.latest.filter(fits).take(3) }).take(6)
        MessageWatcher.incoming.removeAll(fresh.toSet())
        val history = prefs.history
        val lines = if (list.isEmpty()) listOf(if (want.isBlank()) "No new messages." else "Nothing recent from $name.")
            else (if (fresh.isEmpty()) listOf("No new ones. The latest:") else emptyList()) + list.map { "${it.from}, on ${it.app}: ${it.text.take(400)}" }
        for (line in lines) {
            if (hush || !running) break
            runCatching { Api.call(prefs.key, "/speak", JSONObject().put("text", line).put("voice", prefs.voiceNow)).optString("audio") }.onSuccess { speak(it) }
            history.put(JSONObject().put("role", "assistant").put("text", "(Message read out) $line"))
        }
        prefs.history = history
        prefs.lastAt = System.currentTimeMillis()
        outcome("Messages: read out ${list.size}.")
        return true
    }

    private fun replyTo(name: String, text: String): Boolean {
        if (text.isBlank()) return false
        val m = MessageWatcher.find(name)
        if (m == null) { outcome("Reply: no recent message from ${name.ifBlank { "anyone" }} that can be answered from here. Offer to open WhatsApp instead."); Chime.problem(); return false }
        return if (MessageWatcher.reply(this, m, text)) {
            outcome("Reply sent to ${m.chat} on ${m.app}: \"$text\"")
            Api.log(prefs.key, JSONObject().put("event", "reply-sent").put("app", m.app))
            true
        } else { outcome("Reply to ${m.chat}: ${m.app} didn't take it."); Chime.problem(); false }
    }

    // ---------------- Speaking ----------------

    private fun speak(dataUrl: String) {
        if (!dataUrl.startsWith("data:")) return
        val bytes = Base64.decode(dataUrl.substringAfter(","), Base64.DEFAULT)
        val ext = if (dataUrl.startsWith("data:audio/wav")) "wav" else "mp3"
        playFile(File(cacheDir, "say.$ext").apply { writeBytes(bytes) })
    }

    private fun playFile(file: File) {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        // Music dips while it talks, then comes back.
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        audio.requestAudioFocus(focus)
        hush = false
        mic?.muted = true
        Live.set(State.SPEAKING)
        val done = CountDownLatch(1)
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(attrs)
            player.setDataSource(file.path)
            player.setVolume(prefs.volume, prefs.volume)
            player.setOnCompletionListener { done.countDown() }
            player.setOnErrorListener { _, _, _ -> done.countDown(); true }
            player.prepare()
            player.start()
            while (!done.await(100, TimeUnit.MILLISECONDS)) if (hush || !running) break
        } finally {
            runCatching { player.stop() }; player.release()
            audio.abandonAudioFocusRequest(focus)
            mic?.let { it.mutedUntil = System.currentTimeMillis() + 250; it.muted = false }
        }
    }

    // ---------------- Doing things on the phone ----------------

    // Each returns true if it worked (failures play the problem notes themselves).
    private fun act(a: JSONObject): Boolean = when (a.optString("type")) {
        "directions" -> directions(a.optString("destination"))
        "music" -> music(a)
        "call" -> call(a.optString("name"), a.optString("which"))
        "open_app" -> openApp(a.optString("app"))
        "timer" -> timer(a.optInt("seconds"), a.optString("label"))
        "read_messages" -> readMessages(a.optString("name"))
        "character" -> { prefs.marvin = a.optBoolean("on"); outcome(if (prefs.marvin) "Marvin is back." else "Plain answers until this conversation ends."); true }
        "reply" -> replyTo(a.optString("name"), a.optString("text"))
        "alarm" -> alarm(a.optString("time"), a.optString("label"))
        "dnd" -> doNotDisturb(a.optBoolean("on", true))
        "listen_until_done", "dictate" -> { dictating = true; pendingPrefix = ""; Chime.listening(); true }
        "whatsapp" -> whatsapp(a.optString("name"), a.optString("text"))
        "whatsapp_voice" -> whatsappVoice(a.optString("name"), a.optString("text"))
        else -> true
    }

    // "Marvin, call Trisha" (Stewart, 11 Dec 2026). Finds the contact and
    // rings straight away (or opens the dialler if calls aren't allowed). If
    // two different people fit equally well, it doesn't guess: the AI asks.
    private fun call(name: String, which: String): Boolean {
        val (person, number) = contactNumber(name, which) ?: return false
        if (!canOpenApps()) { outcome("Phone: couldn't ring $person from the background. Tell him to allow it in Murmur's settings."); Chime.problem(); return false }
        val canCall = checkSelfPermission(android.Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return try {
            startActivity(Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            outcome(if (canCall) "Phone: calling $person." else "Phone: opened the dialler for $person; he has to press call (calls aren't allowed in Murmur's settings).")
            Api.log(prefs.key, JSONObject().put("event", "call").put("direct", canCall))
            true
        } catch (e: Exception) { outcome("Phone: couldn't call $person (${e.message})."); Chime.problem(); false }
    }

    // "Marvin, WhatsApp Trisha saying I'm on my way" (11 Dec 2026). Opens the
    // chat with the words typed in; WhatsApp has no way for another app to
    // press send, so he sends it (or records a voice note) himself.
    private fun whatsapp(name: String, text: String): Boolean {
        val (person, number) = contactNumber(name, "mobile") ?: return false
        if (!canOpenApps()) { outcome("WhatsApp: couldn't open from the background. Tell him to allow it in Murmur's settings."); Chime.problem(); return false }
        val digits = waNumber(number)
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits" + if (text.isNotBlank()) "?text=" + Uri.encode(text) else "")).setPackage("com.whatsapp").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            outcome("WhatsApp: opened the chat with $person" + (if (text.isNotBlank()) " with the message typed in; he presses send." else ".") + lockedNote())
            true
        } catch (e: Exception) { outcome("WhatsApp: couldn't open a chat with $person (${e.message})."); Chime.problem(); false }
    }

    // +44 7700 900123 / 07700 900123 -> 447700900123 (WhatsApp's form).
    private fun waNumber(number: String) = number.filter { it.isDigit() || it == '+' }.let { if (it.startsWith("+")) it.drop(1) else if (it.startsWith("00")) it.drop(2) else if (it.startsWith("0")) "44" + it.drop(1) else it }

    // "Marvin, send Dave a voice message saying …": Marvin says it, in his
    // voice, and it goes to Dave's WhatsApp chat ready to send.
    private fun whatsappVoice(name: String, text: String): Boolean {
        if (text.isBlank()) return false
        val (person, number) = contactNumber(name, "mobile") ?: return false
        if (!canOpenApps()) { outcome("WhatsApp: couldn't open from the background. Tell him to allow it in Murmur's settings."); Chime.problem(); return false }
        return try {
            val audio = Api.call(prefs.key, "/speak", JSONObject().put("text", text).put("voice", "gloomy")).optString("audio")
            if (!audio.startsWith("data:")) throw Exception("no voice came back")
            val (file, mime) = VoiceNote.make(this, audio)
            VoiceNote.share(this, file, mime, waNumber(number))
            outcome("WhatsApp: a voice message to $person is ready in their chat; he presses send." + lockedNote())
            Api.log(prefs.key, JSONObject().put("event", "whatsapp-voice").put("kb", file.length() / 1024))
            true
        } catch (e: Exception) { outcome("WhatsApp: couldn't make the voice message for $person (${e.message})."); Chime.problem(); false }
    }

    // The best phone number for a contact he named, or null (with the reason
    // recorded so the AI can ask).
    private fun contactNumber(name: String, which: String): Pair<String, String>? {
        val want = name.trim().lowercase()
        if (want.isBlank()) return null
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            outcome("Phone: can't look up $name, because Murmur isn't allowed to read contacts. Tell him to allow it in Murmur's settings."); Chime.problem(); return null
        }
        data class Num(val person: String, val number: String, val type: Int, val score: Int)
        val found = mutableListOf<Num>()
        contentResolver.query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER, android.provider.ContactsContract.CommonDataKinds.Phone.TYPE),
            null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val person = c.getString(0) ?: continue
                val n = person.lowercase()
                val score = when {
                    n == want -> 3
                    n.split(Regex("\\s+")).firstOrNull() == want || n.startsWith("$want ") -> 2
                    n.contains(want) || want.contains(n) -> 1
                    else -> 0
                }
                if (score > 0) found.add(Num(person, c.getString(1) ?: continue, c.getInt(2), score))
            }
        }
        if (found.isEmpty()) { outcome("Phone: no contact called \"$name\"."); Chime.problem(); return null }
        val best = found.maxOf { it.score }
        val people = found.filter { it.score == best }.map { it.person }.distinct()
        if (people.size > 1) { outcome("Phone: several contacts fit \"$name\" (${people.take(4).joinToString()}); ask him which."); return null }
        val nums = found.filter { it.person == people[0] }
        val t = android.provider.ContactsContract.CommonDataKinds.Phone::class.java.let { _ ->
            when (which.lowercase()) {
                "home" -> android.provider.ContactsContract.CommonDataKinds.Phone.TYPE_HOME
                "work" -> android.provider.ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                else -> android.provider.ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
            }
        }
        val distinct = nums.distinctBy { it.number.filter { ch -> ch.isDigit() || ch == '+' } }
        val pick = distinct.firstOrNull { it.type == t } ?: if (which.isBlank() || distinct.size == 1) distinct.first() else null
        if (pick == null) { outcome("Phone: ${people[0]} has no $which number; ask him which (${distinct.size} numbers)."); return null }
        return pick.person to pick.number
    }

    // "Marvin, open Waking Up": any app with a home-screen icon, by its name.
    // Timers and alarms go to the phone's Clock app without showing it (11 Dec
    // 2026: renovation work with the phone in his pocket).
    // Do Not Disturb on/off by voice (1.26, Stewart 11 Dec 2026). Uses the
    // "Do Not Disturb access" grant if he gave it, else the notification access
    // Murmur already has for messages (a listener may set the filter too).
    // Alarms still ring: "on" means Priority only, Android's normal DND.
    private fun doNotDisturb(on: Boolean): Boolean {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        val filter = if (on) android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY else android.app.NotificationManager.INTERRUPTION_FILTER_ALL
        val done = when {
            nm.isNotificationPolicyAccessGranted -> runCatching { nm.setInterruptionFilter(filter) }.isSuccess
            MessageWatcher.live != null -> runCatching { MessageWatcher.live!!.requestInterruptionFilter(filter) }.isSuccess
            else -> false
        }
        if (!done) {
            outcome("Do Not Disturb: Murmur isn't allowed to change it. Tell him to tap \"Do Not Disturb\" in Murmur's Settings.")
            Chime.problem(); return false
        }
        outcome(if (on) "Do Not Disturb is on (alarms still ring)." else "Do Not Disturb is off.")
        return true
    }

    private fun timer(seconds: Int, label: String): Boolean {
        if (seconds <= 0) return false
        return try {
            startActivity(Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                .apply { if (label.isNotBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label) }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val m = seconds / 60; val sec = seconds % 60
            outcome("Clock: timer set for " + listOfNotNull(if (m > 0) "$m min" else null, if (sec > 0) "$sec s" else null).joinToString(" ") + (if (label.isNotBlank()) " ($label)." else "."))
            true
        } catch (e: Exception) { outcome("Clock: couldn't set the timer (${e.message})."); Chime.problem(); false }
    }

    private fun alarm(time: String, label: String): Boolean {
        val m = Regex("^(\\d{1,2})[:.](\\d{2})").find(time.trim()) ?: return false
        val h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
        if (h > 23 || min > 59) return false
        return try {
            startActivity(Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                .putExtra(android.provider.AlarmClock.EXTRA_HOUR, h)
                .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, min)
                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                .apply { if (label.isNotBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label) }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            // Check the Clock app really made it: its alarms show up as the
            // phone's next alarm. If the next one is the time asked for (or an
            // earlier one, which hides it), it's there.
            val want = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, min); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
            val am = getSystemService(android.app.AlarmManager::class.java)
            var next = 0L
            for (i in 0 until 12) { next = am.nextAlarmClock?.triggerTime ?: 0L; if (next != 0L && next <= want + 60_000) break; Thread.sleep(250) }
            if (next == 0L || next > want + 60_000) {
                outcome("Clock: asked the Clock app for a %02d:%02d alarm, but it didn't appear. Tell him it didn't work.".format(h, min)); Chime.problem(); return false
            }
            outcome("Clock: alarm set for %02d:%02d".format(h, min) + (if (label.isNotBlank()) " ($label)." else "."))
            true
        } catch (e: Exception) { outcome("Clock: couldn't set the alarm (${e.message})."); Chime.problem(); false }
    }

    private fun openApp(name: String): Boolean {
        val want = name.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (want.isBlank()) return false
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, 0).map { it to it.loadLabel(packageManager).toString() }
        val norm = { s: String -> s.lowercase().replace(Regex("[^a-z0-9]"), "") }
        val hit = apps.firstOrNull { norm(it.second) == want } ?: apps.firstOrNull { norm(it.second).startsWith(want) }
            ?: apps.firstOrNull { norm(it.second).contains(want) || want.contains(norm(it.second)) && norm(it.second).length > 3 }
        if (hit == null) { outcome("Phone: no app called \"$name\" on this phone."); Chime.problem(); return false }
        if (!canOpenApps()) { outcome("Phone: couldn't open ${hit.second} from the background. Tell him to allow it in Murmur's settings."); Chime.problem(); return false }
        return try {
            val info = hit.first.activityInfo
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(info.packageName, info.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            outcome("Phone: opened ${hit.second}." + lockedNote()); true
        } catch (e: Exception) { outcome("Phone: couldn't open ${hit.second} (${e.message})."); Chime.problem(); false }
    }

    // The phone is locked (in his pocket): apps open behind the lock screen.
    private fun lockedNote() = if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) " The phone is locked, so he'll see it when he unlocks it; tell him so in a few words." else ""

    private fun canOpenApps() = Live.screenVisible || Settings.canDrawOverlays(this)

    private fun directions(dest: String): Boolean {
        if (dest.isBlank()) return false
        val nav = Uri.parse("google.navigation:q=" + Uri.encode(dest) + "&mode=d")
        // From the background, Android only lets it open Maps with the
        // "display over other apps" permission (asked for in Settings). With
        // the drive screen in front it needs nothing.
        if (!canOpenApps()) {
            outcome("Maps: could not open directions to $dest, because the app isn't allowed to open other apps from the background. Tell him to allow it in Murmur's settings.")
            Chime.problem(); return false
        }
        return try {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, nav).setPackage("com.google.android.apps.maps").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: android.content.ActivityNotFoundException) {
                // Maps missing or disabled: any app that can search a place.
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(dest))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            outcome("Maps: opened directions to $dest." + lockedNote()); true
        } catch (e: Exception) { outcome("Maps: could not open directions to $dest (${e.message})."); Chime.problem(); false }
    }

    private fun music(a: JSONObject): Boolean {
        val command = a.optString("command")
        val query = a.optString("query")
        val wasInFront = Live.screenVisible
        val began = System.currentTimeMillis()
        // At home, the Sonos (1.15). "On the phone" keeps it on the phone.
        val named = a.optString("speaker")
        val wantPhone = Regex("phone|earphone|headphone|car|here", RegexOption.IGNORE_CASE).containsMatchIn(named)
        if (!wantPhone && (prefs.sonosAtHome || named.isNotBlank())) {
            if (command == "play" && query.isNotBlank()) {
                val sp = Sonos.pick(Sonos.speakers(this), named)
                if (sp != null) {
                    try {
                        val (uri, name) = Spotify.search(this, query, a.optString("kind").ifBlank { "track" })
                            ?: run { outcome("Spotify: found nothing for \"$query\"."); Chime.problem(); return false }
                        Sonos.play(this, sp, uri)
                        outcome("Spotify: playing \"$name\" on the ${sp.room} Sonos. Confirmed by Spotify.")
                        Api.log(prefs.key, JSONObject().put("event", "sonos-playing").put("room", sp.room).put("uri", uri).put("ms", System.currentTimeMillis() - began))
                        return true
                    } catch (e: Exception) {
                        // Couldn't reach it through Spotify: play on the phone instead, and say why in the logs.
                        outcome("Sonos: couldn't play on the ${sp.room} speaker (${e.message}), so it's playing on the phone.")
                        Api.log(prefs.key, JSONObject().put("event", "sonos-error").put("room", sp.room).put("error", e.message))
                    }
                }
            } else if (command != "play" || query.isBlank()) {
                Sonos.playingOn?.let { sp ->
                    try {
                        Sonos.command(this, sp, if (command == "play") "resume" else command)
                        outcome("Sonos: $command done on the ${sp.room} speaker.")
                        return true
                    } catch (e: Exception) {
                        Api.log(prefs.key, JSONObject().put("event", "sonos-error").put("room", sp.room).put("command", command).put("error", e.message))
                        Sonos.playingOn = null
                    }
                }
            }
        }
        return try {
            val opened: Boolean
            if (command == "play" && query.isNotBlank()) {
                Sonos.playingOn = null
                val (uri, name) = Spotify.search(this, query, a.optString("kind").ifBlank { "track" })
                    ?: run { outcome("Spotify: found nothing for \"$query\"."); Chime.problem(); return false }
                opened = Spotify.command(this, "play", uri)
                outcome("Spotify: playing \"$name\". Confirmed by Spotify.")
                Api.log(prefs.key, JSONObject().put("event", "spotify-playing").put("uri", uri).put("name", name).put("woke", opened).put("ms", System.currentTimeMillis() - began))
            } else {
                opened = Spotify.command(this, if (command == "play") "resume" else command)
                outcome("Spotify: $command done. Confirmed by Spotify.")
            }
            // Spotify had to be opened to wake it: put the drive screen back.
            if (opened && wasInFront) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            true
        } catch (e: Exception) {
            outcome("Spotify: $command${if (query.isNotBlank()) " \"$query\"" else ""} failed (${e.message}).")
            Api.log(prefs.key, JSONObject().put("event", "spotify-error").put("command", command).put("error", e.message).put("ms", System.currentTimeMillis() - began))
            Chime.problem()
            false
        }
    }

    // What really happened, so the AI never claims something that didn't.
    private fun outcome(text: String) {
        android.util.Log.d("DriveMode", "outcome: $text")
        Api.log(prefs.key, JSONObject().put("event", "outcome").put("text", text))   // so Maps problems show in the logs too
        val t = SimpleDateFormat("HH:mm", Locale.UK).format(Date())
        val recent = prefs.recent
        recent.put("$t $text")
        val keep = JSONArray(); for (i in max(0, recent.length() - 6) until recent.length()) keep.put(recent.get(i))
        prefs.recent = keep
    }

    // ---------------- Notes ----------------

    private fun finishSession() {
        val history = prefs.history
        val started = prefs.sessionStarted
        prefs.history = JSONArray(); prefs.recent = JSONArray()
        prefs.marvin = true    // a new conversation starts as Marvin (1.29)
        if (history.length() == 0) return
        val body = JSONObject().put("mode", "drive").put("history", history).put("startedAt", started)
        try { Api.call(prefs.key, "/finish", body, 90000) }
        catch (e: Exception) { prefs.pending = prefs.pending.put(body) }   // no signal: try again next time
    }

    private fun retryPending() {
        val waiting = prefs.pending
        if (waiting.length() == 0) return
        prefs.pending = JSONArray()
        for (i in 0 until waiting.length()) {
            val body = waiting.getJSONObject(i)
            try { Api.call(prefs.key, "/finish", body, 90000) } catch (e: Exception) { prefs.pending = prefs.pending.put(body) }
        }
    }

    private fun locked() {
        Chime.problem()
        running = false
        startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("locked", true))
        Thread { shutDown() }.start()
    }

    private fun iso(ms: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.UK).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    // ---------------- Notification (needed to listen in the background) ----------------

    // Says whether the mic is on (1.44); "Talk" stays there to start it again.
    private fun notify(listening: Boolean) { if (running) getSystemService(NotificationManager::class.java).notify(1, notification(listening)) }

    private fun notification(listening: Boolean = true): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("drive", "Listening", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, DriveService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        // "Talk" works from the lock screen (1.19, Stewart: phone locked in his pocket).
        val talk = PendingIntent.getService(this, 2, Intent(this, DriveService::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "drive")
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(getColor(R.color.accent))
            .setContentTitle(if (listening) "Murmur is listening" else "Murmur has stopped listening")
            .setContentText(if (listening) "Say “${prefs.wakeName}”, or tap to open" else "Tap Talk to start again")
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat), "Talk", talk).build())
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat), "Stop", stop).build())
            .build()
    }
}
