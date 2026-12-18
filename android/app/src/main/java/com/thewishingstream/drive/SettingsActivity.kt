package com.thewishingstream.drive

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.io.File

// Settings: setup steps first (each says whether it is done), then how it
// listens and talks. Built in code: one column in Wave (design/DESIGN.md):
// misty ground, white rows, Sora, one indigo for the primary action and what's
// done. Words in sentence case. Not for use while driving: the drive screen has
// no words.
class SettingsActivity : Activity() {
    companion object {
        fun ready(ctx: Context) = Prefs(ctx).key.isNotBlank() &&
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private lateinit var prefs: Prefs
    private lateinit var col: LinearLayout
    private val ink by lazy { getColor(R.color.ink) }
    private val ink2 by lazy { getColor(R.color.ink2) }
    private val surface by lazy { getColor(R.color.surface) }
    private val surface2 by lazy { getColor(R.color.surface2) }
    private val accent by lazy { getColor(R.color.accent) }
    private val accentText by lazy { getColor(R.color.accent_text) }
    private val onAccent by lazy { getColor(R.color.on_accent) }
    private val fail by lazy { getColor(R.color.fail) }
    private val regular by lazy { resources.getFont(R.font.sora_regular) }
    private val semibold by lazy { resources.getFont(R.font.sora_semibold) }
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        prefs = Prefs(this)
    }

    override fun onResume() { super.onResume(); build() }   // permission results come back here

    private fun build() {
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(28), dp(20), dp(40)) }
        setContentView(ScrollView(this).apply { addView(col) }.padForSystemBars())

        heading("Murmur", 30)
        if (intent.getBooleanExtra("locked", false) && prefs.key.isNotBlank()) note("The server didn't accept the drive key. Scan the QR code on the Mac again.")

        heading("Set up", 22)
        step("Key", prefs.key.isNotBlank(), "Scan the QR code on the Mac, or paste the key here.")
        val key = field(prefs.key, password = true) { prefs.key = it.trim() }
        step("Microphone", granted(Manifest.permission.RECORD_AUDIO), "So it can hear you.") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        if (Build.VERSION.SDK_INT >= 33) step("Notifications", granted(Manifest.permission.POST_NOTIFICATIONS), "Android shows one while it listens, with a Stop button.") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        step("Open Maps from the background", Settings.canDrawOverlays(this), "Android calls this “display over other apps”. It lets it start directions while Spotify is in front.") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        step("Contacts and calls", granted(Manifest.permission.READ_CONTACTS) && granted(Manifest.permission.CALL_PHONE), "So “Marvin, call Trisha” finds her and rings.") {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE), 3)
        }
        // 1.20: so the battery saver doesn't stop it in his pocket (Stewart, 11 Dec 2026).
        step("Keep listening when locked", getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName), "So the battery saver doesn't stop it while the phone is locked in your pocket. Tap, then Allow.") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
        }
        // 1.24: messages read out while it listens, and voice replies.
        step("Read messages", MessageWatcher.allowed(this), "So \u201C${prefs.wakeName}, any messages?\u201D reads your WhatsApp and texts (only when you ask), and can send your replies. Tap, then turn on Murmur.") { MessageWatcher.askAccess(this) }
        step("Do Not Disturb", getSystemService(android.app.NotificationManager::class.java).isNotificationPolicyAccessGranted, "So \u201C${prefs.wakeName}, turn on Do Not Disturb\u201D works. Tap, then turn on Murmur.") { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
        step("Spotify", Spotify.signedIn(this), "Paste the client ID from the Spotify developer dashboard, then connect.")
        field(prefs.spotifyClientId, hint = "Spotify client ID") { prefs.spotifyClientId = it }
        button(if (Spotify.signedIn(this)) "Connect Spotify again" else "Connect Spotify") {
            saveFields()   // the box may still have the cursor in it, so save what's typed first
            if (prefs.spotifyClientId.isBlank()) say("Paste the client ID first.") else Spotify.signIn(this)
        }

        label("At home, play music on")
        choice(listOf("sonos" to "The Sonos", "phone" to "The phone"), if (prefs.sonosAtHome) "sonos" else "phone") { prefs.sonosAtHome = it == "sonos" }

        heading("Steps for Health", 22)
        steps()

        heading("Listening", 22)
        label("Its name")
        field(prefs.wakeName) { prefs.wakeName = it }
        label("After an answer")
        choice(listOf("name" to "Listen for its name", "keep" to "Keep listening (it guesses)", "tap" to "Wait for a tap"), prefs.afterAnswer) { prefs.afterAnswer = it }
        label("Listen for its name for")
        choice(listOf("5" to "5 minutes", "30" to "30 minutes", "0" to "Until I stop it"), prefs.listenMins.toString()) { prefs.listenMins = it.toLong() }
        label("How it hears you")
        choice(listOf("stream" to "Live (knows when you've finished)", "pause" to "Old way (waits for a pause)"), prefs.hearing) { prefs.hearing = it }
        label("Pause before it answers (old way only)")
        choice(listOf("1000" to "Short", "1200" to "Normal", "3000" to "Long"), prefs.pauseMs.toString()) { prefs.pauseMs = it.toLong() }

        heading("Voice", 22)
        val voices = RadioGroup(this); col.addView(voices)
        listOf("eleven" to "ElevenLabs, male (most lifelike)", "gemini" to "Gemini, male", "gemini_f" to "Gemini, female").forEach { (id, l) -> radio(voices, id, l, prefs.voiceNow) { prefs.voice = id } }
        loadVoices(voices)
        label("Marvin's voice")
        choice(listOf("marvin_deep" to "Deep and slow", "marvin_husky" to "Husky and slow", "marvin_slow" to "Quick, a bit slower", "marvin_fast" to "Quick (1.29)", "gloomy" to "Gloomiest, but 3 seconds slower"), prefs.marvinVoice) { prefs.marvinVoice = it }
        label("Volume")
        col.addView(SeekBar(this).apply {
            max = 100; progress = (prefs.volume * 100).toInt()
            progressTintList = android.content.res.ColorStateList.valueOf(accent); thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) prefs.volume = p / 100f }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))
        button("Play a sample") { saveFields(); if (prefs.key.isBlank()) say("Add the key first.") else sample() }

        space(24)
        button("Done", primary = true) { saveFields(); prefs.key = key.text.toString().trim(); finish() }
        // The version, so he can tell which build is installed (9 Dec 2026).
        space(20)
        val v = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        col.addView(TextView(this).apply {
            text = "Murmur " + (v?.versionName ?: "") + (v?.let { " (" + it.longVersionCode + ")" } ?: "")
            textSize = 13f; typeface = regular; setTextColor(ink2); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    // Steps go to the Health app. Three steps of its own: Health's key, Health Connect, then
    // the permission. Whether it's granted needs a blocking call, so that row fills in after.
    private fun steps() {
        step("Health key", prefs.healthKey.isNotBlank(), "Open health.thewishingstream.com in Chrome on this phone, then Settings, and tap the button that sends the key to this app.")
        if (!Steps.available(this)) {
            step("Health Connect", false, "Android's store for steps. Install or update it from the Play Store.") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.apps.healthdata")))
            }
            return
        }
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(holder)
        Thread {
            val granted = Steps.granted(this)
            val bg = Steps.canReadInBackground(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val keep = col; col = holder
                // Steps alone is enough to send them (on opening the app). Reading in the
                // background is a second, optional switch: some phones leave it out of the
                // permission box, which used to keep this row from ever showing Done.
                val allowed = Steps.READ in granted
                step("Allow steps", allowed, "Reads your daily step totals. Tap, then allow Steps for Murmur.") { askSteps() }
                if (allowed && bg) step("Every hour", Steps.BACKGROUND in granted,
                    "Sends steps, workouts and sleep every hour without opening Murmur. Tap, then in Health Connect → Murmur turn on “Access data in the background”.") { openHealthConnect() }
                // Workouts (1.11): iFit's and the Garmin watch's exercise sessions, for Health's Move ring.
                if (allowed) step("Allow workouts", Steps.EXERCISE in granted,
                    "Sends your workouts (Garmin and iFit) to Health. Tap, then allow Exercise for Murmur.") { askSteps() }
                // Sleep (1.34): the watch's nights.
                if (allowed) step("Allow sleep", Steps.SLEEP in granted,
                    "Sends your nights from the Garmin watch to Health. Tap, then allow Sleep for Murmur.") { askSteps() }
                val sent = prefs.stepsSentAt
                label(if (sent == 0L) "Not sent yet" else "Last sent " + android.text.format.DateUtils.getRelativeTimeSpanString(sent))
                button("Send steps now") {
                    Thread {
                        val msg = runCatching { kotlinx.coroutines.runBlocking { Steps.sync(this@SettingsActivity) } }.fold({ "Sent $it days of steps to Health" }, { it.message ?: "Steps didn't send" })
                        runOnUiThread { say(msg); build() }
                    }.start()
                }
                if (Steps.EXERCISE in granted) button("Send workouts now") {
                    Thread {
                        val msg = runCatching { kotlinx.coroutines.runBlocking { Steps.syncWorkouts(this@SettingsActivity) } }
                            .fold({ if (it == 0) "No new workouts for Health" else "$it new workout" + (if (it == 1) "" else "s") + " added to Health" }, { it.message ?: "Workouts didn't send" })
                        runOnUiThread { say(msg); build() }
                    }.start()
                }
                if (Steps.SLEEP in granted) button("Send sleep now") {
                    Thread {
                        val msg = runCatching { kotlinx.coroutines.runBlocking { Steps.syncSleep(this@SettingsActivity) } }
                            .fold({ if (it == 0) "No nights in Health Connect yet" else "Sent $it night" + (if (it == 1) "" else "s") + " to Health" }, { it.message ?: "Sleep didn't send" })
                        runOnUiThread { say(msg); build() }
                    }.start()
                }
                // Garmin (1.35): stress, Body Battery, resting heart and HRV, from Garmin Connect itself.
                step("Garmin key", prefs.garminKey.isNotBlank(),
                    "For stress and Body Battery. Paste the personal API key you made in Garmin Connect. It stays on this phone.")
                field("", if (prefs.garminKey.isBlank()) "Paste the Garmin key" else "Saved. Paste a new one to replace it", password = true) { if (it.isNotBlank()) prefs.garminKey = it }
                if (prefs.garminKey.isNotBlank()) {
                    val g = prefs.garminSentAt
                    label(if (g == 0L) "Garmin not sent yet" else "Garmin last sent " + android.text.format.DateUtils.getRelativeTimeSpanString(g))
                }
                button("Send Garmin now") {
                    saveFields()
                    Thread {
                        val msg = runCatching { Garmin.sync(this@SettingsActivity) }.fold({ it }, { it.message ?: "Garmin didn't send" })
                        runOnUiThread { say(msg); build() }
                    }.start()
                }
                col = keep
            }
        }.start()
    }

    private var askedAt = 0L

    // Ask with Android's permission box. If it comes straight back with nothing allowed,
    // Android didn't show it (it stops after two answers), so open Health Connect instead.
    private fun askSteps() {
        askedAt = System.currentTimeMillis()
        try { @Suppress("DEPRECATION") startActivityForResult(Steps.askIntent(this), 7) }
        catch (e: Exception) { openHealthConnect() }
    }

    @Deprecated("Plain Activity")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(code, result, data)
        if (code != 7) return
        val quick = System.currentTimeMillis() - askedAt < 1500
        Thread {
            // All three, not any: with steps already allowed, a box Android never showed for
            // workouts or sleep used to say "Allowed" and leave them off.
            val ok = Steps.granted(this).containsAll(setOf(Steps.READ, Steps.EXERCISE, Steps.SLEEP))
            runOnUiThread {
                if (ok) { say("Allowed. Tap “Send steps now”."); build() }
                else if (quick) { say("Android didn't show the box, so here's Health Connect: allow Steps, Exercise and Sleep for Murmur."); openHealthConnect() }
                else say("Something is still off. Tap the row that isn't Done to try again.")
            }
        }.start()
    }

    private fun openHealthConnect() {
        for (i in Steps.manageIntents(this)) {
            try { startActivity(i); return } catch (e: Exception) { }
        }
        say("Open Health Connect, then App permissions → Murmur, and allow Steps, Exercise and Sleep.")
    }

    // ---------- Pieces ----------

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun heading(text: String, size: Int) {
        space(if (size > 24) 0 else 20)
        col.addView(TextView(this).apply {
            this.text = text; textSize = if (size > 24) 28f else 17f; typeface = semibold; setTextColor(ink)
            letterSpacing = if (size > 24) -0.02f else -0.01f
        })
        space(if (size > 24) 4 else 6)
    }
    private fun label(text: String) { space(14); col.addView(TextView(this).apply { this.text = text; textSize = 13.5f; typeface = semibold; setTextColor(ink2) }) }
    private fun say(text: String) = android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
    private fun saveFields() = fields.forEach { (e, save) -> save(e.text.toString()) }
    private fun note(text: String) { col.addView(TextView(this).apply { this.text = text; textSize = 15f; setTextColor(fail); setPadding(0, dp(6), 0, dp(6)) }, 1) }
    private fun space(h: Int) = col.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, dp(h)))

    // A setup step: what it is, whether it's done, why; tap to fix.
    private fun step(title: String, done: Boolean, why: String, fix: (() -> Unit)? = null) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(10).toFloat() }
            if (fix != null && !done) setOnClickListener { fix() }
        }
        // Title on the left; on the right "Done" in indigo, or what to do next.
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply { text = title; textSize = 15f; typeface = semibold; setTextColor(ink) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(TextView(this).apply {
            text = if (done) "Done" else if (fix != null) "Set up  →" else "To do"
            textSize = 13.5f; typeface = semibold; setTextColor(if (done) accentText else ink2)
        })
        row.addView(top)
        if (!done) row.addView(TextView(this).apply { text = why; textSize = 13.5f; typeface = regular; setTextColor(ink2); setPadding(0, dp(4), 0, 0) })
        row.contentDescription = title + if (done) ", done" else ", not done. $why"
        col.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    private fun field(value: String, hint: String = "", password: Boolean = false, save: (String) -> Unit): EditText {
        val e = EditText(this).apply {
            setText(value); this.hint = hint; textSize = 15f; typeface = regular; setTextColor(ink); setHintTextColor(ink2); setSingleLine()
            setPadding(dp(14), dp(12), dp(14), dp(12)); minHeight = dp(48)
            background = GradientDrawable().apply { setColor(surface2); cornerRadius = dp(10).toFloat() }
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setOnFocusChangeListener { _, has -> if (!has) save(text.toString()) }
        }
        col.addView(e, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        fields.add(e to save)
        return e
    }
    private val fields = mutableListOf<Pair<EditText, (String) -> Unit>>()
    override fun onPause() { saveFields(); super.onPause() }

    private fun choice(options: List<Pair<String, String>>, current: String, pick: (String) -> Unit) {
        val g = RadioGroup(this); col.addView(g)
        options.forEach { (id, l) -> radio(g, id, l, current) { pick(id) } }
    }
    private fun radio(g: RadioGroup, id: String, label: String, current: String, pick: () -> Unit) {
        // Each button needs its own view id, or the group can't untick the others.
        val b = RadioButton(this).apply {
            this.id = View.generateViewId()
            text = label; textSize = 15f; typeface = regular; setTextColor(ink); buttonTintList = android.content.res.ColorStateList.valueOf(accent)
            tag = id; minHeight = dp(44)
            setOnClickListener { pick() }
        }
        g.addView(b)
        if (id == current) g.check(b.id)
    }

    private fun button(text: String, primary: Boolean = false, go: () -> Unit) {
        col.addView(Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 15f; typeface = semibold; gravity = Gravity.CENTER
            stateListAnimator = null; elevation = 0f
            setTextColor(if (primary) onAccent else ink)
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(if (primary) accent else surface2) }
            setOnClickListener { go() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { topMargin = dp(12) })
    }

    // The server's list of voices, in case it has more than the built-in three.
    private fun loadVoices(group: RadioGroup) {
        if (prefs.key.isBlank()) return
        Thread {
            val list = runCatching { Api.call(prefs.key, "/ping", timeoutMs = 10000).optJSONArray("voices") }.getOrNull() ?: return@Thread
            runOnUiThread {
                group.removeAllViews()
                for (i in 0 until list.length()) {
                    val v = list.getJSONObject(i); val id = v.getString("id")
                    if (id == "gloomy" || id.startsWith("marvin_")) continue   // Marvin's voices have their own choice below (1.29)
                    radio(group, id, v.getString("label"), prefs.voiceNow) { prefs.voice = id }
                }
            }
        }.start()
    }

    // One sample at a time: taps while it is fetching are ignored (it takes a
    // second or two), and a tap while one plays stops it and fetches afresh.
    @Volatile private var fetching = false
    private var player: MediaPlayer? = null
    override fun onStop() { player?.release(); player = null; super.onStop() }

    private fun sample() {
        if (prefs.key.isBlank() || fetching) return
        player?.release(); player = null
        fetching = true
        say("Getting the sample\u2026")
        Thread {
            val r = runCatching { Api.call(prefs.key, "/speak", JSONObject().put("text", "Hello Stewart. This is how I'll sound in the car.").put("voice", prefs.voice), 20000) }.getOrNull()
            val url = r?.optString("audio").orEmpty()
            if (!url.startsWith("data:")) { fetching = false; runOnUiThread { say(r?.optString("error")?.ifBlank { null } ?: "The sample didn't play.") }; return@Thread }
            val f = File(cacheDir, if (url.startsWith("data:audio/wav")) "sample.wav" else "sample.mp3").apply { writeBytes(Base64.decode(url.substringAfter(","), Base64.DEFAULT)) }
            runOnUiThread {
                fetching = false
                player?.release()
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource(f.path); setVolume(prefs.volume, prefs.volume); prepare(); start()
                }
            }
        }.start()
    }
}
