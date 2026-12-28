package com.thewishingstream.drive

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

// The drive screen: the wave, and while the mic is on a quiet reminder at the
// bottom of how to stop it (Stewart, 9 Dec 2026: "I'm going to need a reminder
// how to get it to stop listening"): a Stop listening button, and the spoken
// way under it. At the top, a Pocket mode switch (Stewart, 11 Dec 2026: wanted
// "until I stop it" on the front screen for a day with the phone locked in his
// pocket): on = start listening for its name, with Android's battery saver told
// to leave it alone. It switches itself off when a listening limit is reached
// (1.44, ListenLimit.kt). Nothing else has words.
//   tap         talk (or send what it heard, or stop it talking)
//   long press  settings
// It opens Settings by itself until the key, the microphone and the other
// permissions are in place.
class MainActivity : Activity() {
    private lateinit var orb: Wave
    private lateinit var stopHint: LinearLayout
    private lateinit var sayHint: TextView
    private lateinit var listenFor: TextView
    private lateinit var classBtn: TextView
    private val redraw = { orb.invalidate(); showStop() }
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    // Shown whenever the mic is on or it is busy; gone when it is off.
    private fun showStop() {
        stopHint.visibility = if (Live.state == State.IDLE) View.GONE else View.VISIBLE
        sayHint.text = "or say \u201C" + Prefs(this).wakeName + ", stop listening\u201D"
        showListenFor()
        showClass()
    }

    // Class recorder (1.41): one tap before an iFit class, one after.
    private fun showClass() {
        val on = ClassRecorder.recordingSince != 0L
        classBtn.text = if (on) "Recording class \u2022 tap to stop" else "Record a class"
        classBtn.setTextColor(getColor(if (on) R.color.on_accent else R.color.ink2))
        (classBtn.background as GradientDrawable).setColor(getColor(if (on) R.color.accent else R.color.surface2))
        classBtn.contentDescription = if (on) "Recording a class. Tap to stop and save it." else "Record a class through the microphone"
    }
    private fun toggleClass() {
        if (ClassRecorder.recordingSince != 0L) { ClassRecorder.stop(this); Toast.makeText(this, "Saved in Download/Murmur", Toast.LENGTH_LONG).show(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        ClassRecorder.start(this)
        Toast.makeText(this, "Recording. Start your class; keep the phone in the room.", Toast.LENGTH_LONG).show()
        offerClassText()
    }
    // Asked while it records, so it never holds up the class. Until he says yes
    // it asks again next time; recordings made meanwhile wait in the queue.
    private fun offerClassText() {
        if (Prefs(this).classText) return
        android.app.AlertDialog.Builder(this)
            .setTitle("Write out your classes?")
            .setMessage("Murmur can turn each class into text on this phone. The sound never leaves it.\n\nIt needs one free download of about 160 MB, on Wi-Fi. It\u2019s recording already, so you can start your class.")
            .setPositiveButton("Download") { _, _ -> Prefs(this).classText = true; ClassText.run(this) }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun pocketOn() = Prefs(this).pocket
    private fun showListenFor() {
        val on = pocketOn()
        listenFor.text = if (on) "Pocket mode: on" else "Pocket mode: off"
        listenFor.setTextColor(getColor(if (on) R.color.on_accent else R.color.ink2))
        (listenFor.background as GradientDrawable).setColor(getColor(if (on) R.color.accent else R.color.surface2))
        listenFor.contentDescription = if (on) "Pocket mode is on: listening for its name. Tap to turn off."
            else "Pocket mode is off. Tap to keep listening for its name with the phone locked."
    }
    private fun togglePocket() {
        val p = Prefs(this)
        if (pocketOn()) { p.pocket = false; showListenFor(); return }
        p.pocket = true; showListenFor()
        // Start listening for the name straight away (Stewart, 11 Dec: "if I'm
        // pressing hands-free mode, surely I'm asking for the microphone to be
        // turned on"). Before the battery dialog: Android won't let the mic
        // start once Murmur is behind that dialog.
        DriveService.listen(this)
        // The battery saver would stop it in a pocket: ask once, Android shows Allow.
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
        }
        Toast.makeText(this, "Lock the phone and say \u201C${p.wakeName}\u201D any time", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        WakeWord.load(this)   // unpack the wake word's model early (first run only takes a few seconds)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        orb = Wave(this)
        orb.isHapticFeedbackEnabled = true
        orb.setOnClickListener { tap() }
        orb.setOnLongClickListener { startActivity(Intent(this, SettingsActivity::class.java)); true }
        orb.contentDescription = "Talk to Murmur"
        val semibold = resources.getFont(R.font.sora_semibold)
        val stop = TextView(this).apply {
            text = "Stop listening"; textSize = 15f; typeface = semibold; setTextColor(getColor(R.color.ink2))
            gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(22), 0, dp(22), 0)
            background = GradientDrawable().apply { setColor(getColor(R.color.surface2)); cornerRadius = dp(24).toFloat() }
            isClickable = true; isFocusable = true
            setOnClickListener { startService(Intent(this@MainActivity, DriveService::class.java).setAction(DriveService.STOP)) }
        }
        sayHint = TextView(this).apply {
            textSize = 13f; typeface = resources.getFont(R.font.sora_regular); setTextColor(getColor(R.color.ink3))
            gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0)
        }
        listenFor = TextView(this).apply {
            textSize = 14f; typeface = semibold; setTextColor(getColor(R.color.ink2))
            gravity = Gravity.CENTER; minHeight = dp(44); setPadding(dp(18), 0, dp(18), 0)
            background = GradientDrawable().apply { setColor(getColor(R.color.surface2)); cornerRadius = dp(22).toFloat() }
            isClickable = true; isFocusable = true
            setOnClickListener { togglePocket() }
        }
        classBtn = TextView(this).apply {
            textSize = 14f; typeface = semibold; setTextColor(getColor(R.color.ink2))
            gravity = Gravity.CENTER; minHeight = dp(44); setPadding(dp(18), 0, dp(18), 0)
            background = GradientDrawable().apply { setColor(getColor(R.color.surface2)); cornerRadius = dp(22).toFloat() }
            isClickable = true; isFocusable = true
            setOnClickListener { toggleClass() }
        }
        stopHint = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(sayHint)
        }
        setContentView(FrameLayout(this).apply {
            addView(orb)
            addView(listenFor, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(20) })
            addView(classBtn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(74) })
            addView(stopHint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(40) })
        }.padForSystemBars())
        showStop()
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    override fun onResume() {
        super.onResume()
        Live.screenVisible = true
        Live.listen(redraw); orb.invalidate(); showStop()
        if (!SettingsActivity.ready(this)) startActivity(Intent(this, SettingsActivity::class.java))
        Steps.syncSoon(this)
        ClassSend.run(this)   // a class still waiting for Health (1.45)
    }

    override fun onPause() { Live.screenVisible = false; Live.unlisten(redraw); super.onPause() }

    private fun tap() {
        if (!SettingsActivity.ready(this)) { startActivity(Intent(this, SettingsActivity::class.java)); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        DriveService.tap(this)
    }

    // drivemode://key?k=...     from the QR code on the Mac
    // drivemode://health?k=...  Health's key, from Health's Settings on this phone (for steps)
    // drivemode://callback      Spotify sign-in coming back
    private fun handle(i: Intent?) {
        // Debug builds only: pass a test recording to the service (emulator testing).
        i?.getStringExtra("testWav")?.let { wav ->
            if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                startForegroundService(Intent(this, DriveService::class.java).setAction("test").putExtra("wav", wav).putExtra("tapped", i.getBooleanExtra("tapped", true)))
            i.removeExtra("testWav")
        }
        val uri = i?.data ?: return
        if (uri.scheme != "drivemode") return
        i.data = null
        when (uri.host) {
            "key" -> uri.getQueryParameter("k")?.takeIf { it.isNotBlank() }?.let {
                Prefs(this).key = it
                Toast.makeText(this, "Key saved", Toast.LENGTH_SHORT).show()
            }
            "health" -> uri.getQueryParameter("k")?.takeIf { it.isNotBlank() }?.let {
                Prefs(this).healthKey = it
                Steps.schedule(this)
                ClassSend.run(this)
                Toast.makeText(this, "Health key saved. Allow steps in Settings.", Toast.LENGTH_LONG).show()
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            "callback" -> {
                val code = uri.getQueryParameter("code")
                if (code == null) { Toast.makeText(this, "Spotify: " + (uri.getQueryParameter("error") ?: "not connected"), Toast.LENGTH_LONG).show(); return }
                Thread {
                    val msg = try {
                        Spotify.finishSignIn(this, code)
                        // Then let Spotify's own app approve remote control, once.
                        Spotify.connect(this, showAuth = true)
                        "Spotify connected"
                    } catch (e: Exception) { e.message ?: "Spotify didn't connect" }
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }.start()
            }
        }
    }

    @Deprecated("Activity API")
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) return
        if (code == 2) toggleClass() else DriveService.tap(this)
    }
}
