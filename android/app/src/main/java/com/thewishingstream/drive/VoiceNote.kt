package com.thewishingstream.drive

import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Base64
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

// A WhatsApp voice message from Marvin (Stewart, 11 Dec 2026: "send friends
// messages from Marvin, as the character"). The server speaks the words in
// the chosen voice; this turns that into an audio file and hands it to
// WhatsApp, addressed to the contact's chat. WhatsApp lets no other app
// press Send, so he taps it. It arrives as an audio message, not a
// hold-to-record voice note (that would need screen automation).
object VoiceNote {
    fun make(ctx: Context, dataUrl: String): Pair<File, String> {
        val dir = File(ctx.cacheDir, "voice").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val bytes = Base64.decode(dataUrl.substringAfter(","), Base64.DEFAULT)
        if (!dataUrl.startsWith("data:audio/wav")) {
            val f = File(dir, "Marvin.mp3"); f.writeBytes(bytes); return f to "audio/mpeg"
        }
        val f = File(dir, "Marvin.m4a"); wavToM4a(bytes, f); return f to "audio/mp4"
    }

    fun share(ctx: Context, file: File, mime: String, waNumber: String) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        ctx.startActivity(Intent(Intent.ACTION_SEND).setType(mime).setPackage("com.whatsapp")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra("jid", "$waNumber@s.whatsapp.net")   // opens straight into that chat
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // 16-bit mono PCM WAV (Gemini voices) -> AAC in an .m4a.
    private fun wavToM4a(wav: ByteArray, out: File) {
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val rate = b.getInt(24)
        var p = 12; var dataAt = 44; var dataLen = wav.size - 44
        while (p + 8 <= wav.size) {   // find the "data" chunk
            val id = String(wav, p, 4); val len = b.getInt(p + 4)
            if (id == "data") { dataAt = p + 8; dataLen = minOf(len, wav.size - dataAt); break }
            p += 8 + len
        }
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
        val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1; var fed = 0; var inputDone = false
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = minOf(buf.capacity(), dataLen - fed)
                        val us = fed.toLong() / 2 * 1_000_000 / rate
                        if (n <= 0) { codec.queueInputBuffer(i, 0, 0, us, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { buf.clear(); buf.put(wav, dataAt + fed, n); codec.queueInputBuffer(i, 0, n, us, 0); fed += n }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = mux.addTrack(codec.outputFormat); mux.start() }
                    o >= 0 -> {
                        val ob = codec.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && track >= 0) { ob.position(info.offset); ob.limit(info.offset + info.size); mux.writeSampleData(track, ob, info) }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }; codec.release()
            runCatching { mux.stop() }; mux.release()
        }
    }
}
