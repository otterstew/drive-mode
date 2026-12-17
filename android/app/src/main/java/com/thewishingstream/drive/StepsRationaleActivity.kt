package com.thewishingstream.drive

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView

// What Health Connect shows when asked why this app reads steps. Required by Health Connect.
class StepsRationaleActivity : Activity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val pad = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 20f, resources.displayMetrics).toInt()
        setContentView(ScrollView(this).apply {
            addView(TextView(this@StepsRationaleActivity).apply {
                setPadding(pad, pad, pad, pad); textSize = 16f; setTextColor(getColor(R.color.ink)); typeface = resources.getFont(R.font.sora_regular)
                text = "Murmur reads your daily step totals, workouts and sleep for the last week and sends them to your own Health page " +
                    "(health.thewishingstream.com), where they show beside your swims and food.\n\n" +
                    "For a workout that is when, how long, what kind and its title; for a night, minutes asleep and the times you went to bed and got up. It reads nothing else from Health Connect and never writes to it. " +
                    "Turn it off any time in Health Connect."
            })
        }.padForSystemBars())
    }
}
