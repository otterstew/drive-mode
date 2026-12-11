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
// way under it. Nothing else has words.
//   tap         talk (or send what it heard, or stop it talking)
//   long press  settings
// It opens Settings by itself until the key, the microphone and the other
// permissions are in place.
class MainActivity : Activity() {
    private lateinit var orb: Wave
    private lateinit var stopHint: LinearLayout
    private lateinit var sayHint: TextView
    private val redraw = { orb.invalidate(); showStop() }
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    // Shown whenever the mic is on or it is busy; gone when it is off.
    private fun showStop() {
        stopHint.visibility = if (Live.state == State.IDLE) View.GONE else View.VISIBLE
        sayHint.text = "or say \u201C" + Prefs(this).wakeName + ", stop listening\u201D"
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
        stopHint = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(sayHint)
        }
        setContentView(FrameLayout(this).apply {
            addView(orb)
            addView(stopHint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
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
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) DriveService.tap(this)
    }
}
