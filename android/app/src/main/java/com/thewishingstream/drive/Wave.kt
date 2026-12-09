package com.thewishingstream.drive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// The whole drive screen, in Wave (design/DESIGN.md): five rounded bars and
// no words (Stewart: "there shouldn't be words on the screen, it's a driving
// app"). Each state has its own shape and movement, so a glance tells them apart:
//   off                five still dots, soft indigo
//   waiting for name   the dots roll gently, and swell with sound; mic line on
//   listening to him   indigo bars jumping with his voice; mic line on
//   thinking           a ripple travelling along the dots
//   talking            ink bars swaying
// The mic line is a thin indigo line along the top edge whenever the
// microphone is on, seen from the corner of an eye.
class Wave(ctx: Context) : View(ctx) {
    private val bg = ctx.getColor(R.color.bg)
    private val ink = ctx.getColor(R.color.ink)
    private val accent = ctx.getColor(R.color.accent)
    private val rest = ctx.getColor(R.color.wave_rest)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bar = RectF()
    private val start = System.currentTimeMillis()
    private var shown = 0f   // the mic level, smoothed so the bars move calmly
    // Each bar's share of the voice: the middle one tallest, like the icon.
    private val shape = floatArrayOf(0.45f, 0.8f, 1f, 0.7f, 0.4f)

    override fun onDraw(c: Canvas) {
        val t = (System.currentTimeMillis() - start) / 1000f
        val state = Live.state
        shown += (Live.level - shown) * if (Live.level > shown) 0.5f else 0.12f

        c.drawColor(bg)
        val w = min(width, height) * 0.075f          // bar width
        val gap = w * 0.6f
        val tall = min(width, height) * 0.42f        // tallest a bar gets
        val total = 5 * w + 4 * gap
        val x0 = (width - total) / 2f; val cy = height / 2f

        paint.color = when (state) { State.IDLE -> rest; State.SPEAKING -> ink; State.LISTENING -> if (Live.waitingForName) rest else accent; State.THINKING -> accent }
        for (i in 0 until 5) {
            var h = w        // a dot
            var dy = 0f
            when (state) {
                State.IDLE -> {}
                State.LISTENING -> if (Live.waitingForName) {
                    h = w * (1f + 0.35f * (0.5f + 0.5f * sin(t * 2.6f - i * 0.6f)) + 1.6f * shown * shape[i])
                } else {
                    // His voice, with a little life of its own so silence still breathes.
                    val wobble = 0.5f + 0.5f * sin(t * (7f + i) + i)
                    h = w * 1.3f + (tall - w * 1.3f) * min(1f, shown * shape[i] * (0.75f + 0.5f * wobble))
                }
                State.THINKING -> {
                    val p = ((t * 1.1f) - i * 0.12f) % 1f
                    dy = -w * 1.3f * max(0f, sin(p * 2f * PI.toFloat()))
                }
                State.SPEAKING -> {
                    h = w * 1.8f + (tall * 0.72f - w * 1.8f) * (0.5f + 0.5f * sin(t * 9f + i * 1.3f)) * shape[i]
                }
            }
            val x = x0 + i * (w + gap)
            bar.set(x, cy - h / 2f + dy, x + w, cy + h / 2f + dy)
            c.drawRoundRect(bar, w / 2f, w / 2f, paint)
        }
        if (state == State.LISTENING) {
            paint.color = accent
            c.drawRect(0f, 0f, width.toFloat(), resources.displayMetrics.density * 4f, paint)
        }
        if (state != State.IDLE) postInvalidateOnAnimation()
    }
}
