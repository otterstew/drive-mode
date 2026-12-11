package com.thewishingstream.drive

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

// One microphone that stays open the whole time Murmur is listening (1.28,
// Stewart 11 Dec 2026: "if I say Marvin and start straight away it misses
// it"). Before, every listen opened a new mic (100–300 ms deaf each time), and
// the mic was off while each clip went to the server (0.5–2 s), so whatever
// he said then was lost. Now a thread reads it continuously into a queue, and
// listens take their audio from the queue: nothing said between listens, or
// while the server works, is dropped. Muted only while Murmur itself talks,
// so it doesn't hear its own voice.
class Mic private constructor(private val rec: AudioRecord) {
    val aec = runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
    val ns = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
    private val queue = LinkedBlockingDeque<ShortArray>()
    @Volatile private var alive = true
    @Volatile var mutedUntil = 0L     // its own speech, plus a moment of echo after
    @Volatile var muted = false

    private val pump = Thread {
        rec.startRecording()
        while (alive) {
            val buf = ShortArray(FRAME)
            val n = rec.read(buf, 0, FRAME)
            if (n <= 0) { Thread.sleep(10); continue }
            val t = System.currentTimeMillis()
            if (muted || t < mutedUntil || t < Chime.playingUntil) continue
            injected?.let { inj -> injected = null; for (i in 0 until minOf(n, inj.size)) buf[i] = (buf[i] + inj[i]).coerceIn(-32768, 32767).toShort() }
            queue.addLast(if (n == FRAME) buf else buf.copyOf(n))
            while (queue.size > MAX_FRAMES) queue.pollFirst()
        }
    }.apply { isDaemon = true; name = "murmur-mic"; start() }

    // The next 64 ms of sound, or null if none came within a quarter second.
    fun next(): ShortArray? = queue.poll(250, TimeUnit.MILLISECONDS)
    fun clear() = queue.clear()
    // Debug builds: test audio, mixed over whatever the real mic hears.
    @Volatile private var injected: ShortArray? = null
    fun inject(frame: ShortArray) { injected = frame }
    fun backlog() = queue.size

    fun close() {
        alive = false
        runCatching { pump.join(500) }
        runCatching { rec.stop() }; rec.release()
        runCatching { aec?.release() }; runCatching { ns?.release() }
    }

    companion object {
        const val RATE = 16000
        const val FRAME = 1024                         // 64 ms
        private const val MAX_FRAMES = 15 * RATE / FRAME // keep at most 15 s waiting

        fun open(): Mic? {
            val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), FRAME * 8)
            val rec = try { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size) }
                catch (e: SecurityException) { return null }
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
            return Mic(rec)
        }
    }
}
