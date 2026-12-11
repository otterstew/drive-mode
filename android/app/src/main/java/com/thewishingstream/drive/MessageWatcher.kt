package com.thewishingstream.drive

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentLinkedQueue

// His messages, read out only when he asks (1.24, Stewart 11 Dec 2026: "only
// if I ask you to"). Android's notification
// access lets Murmur see WhatsApp and text-message notifications; their own
// "Reply" button is what a voice reply goes through, so it lands in the right
// chat without the screen. Nothing is stored beyond the last few senders,
// in memory only.
class MessageWatcher : NotificationListenerService() {
    override fun onListenerConnected() { live = this }
    override fun onListenerDisconnected() { if (live === this) live = null }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app = APPS[sbn.packageName] ?: return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0 || n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        val x = n.extras
        val from = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        // A chat notification lists recent messages: the newest is the one that's new.
        val newest = x.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull() as? Bundle
        val text = (newest?.getCharSequence("text") ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        val sender = newest?.getCharSequence("sender")?.toString()?.takeIf { it.isNotBlank() && it != from }
        if (from.isBlank() || text.isBlank() || SKIP.containsMatchIn(text)) return
        val reply = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        val m = Message(app, if (sender != null) "$sender in $from" else from, from, text, reply)
        if (latest.none { it.from == m.from && it.text == m.text }) {   // apps re-post the same notification
            latest.addFirst(m); while (latest.size > 10) latest.removeLast()
            incoming.add(m); while (incoming.size > 20) incoming.poll()
        }
    }

    data class Message(val app: String, val from: String, val chat: String, val text: String, val reply: Notification.Action?)

    companion object {
        private val APPS = mapOf(
            "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp",
            "com.google.android.apps.messaging" to "Messages", "com.samsung.android.messaging" to "Messages",
            "org.thoughtcrime.securesms" to "Signal",
        )
        // WhatsApp's own housekeeping lines, not messages.
        private val SKIP = Regex("^(\\d+ new messages?|Checking for new messages|.*missed (voice|video) call)", RegexOption.IGNORE_CASE)
        @Volatile var live: MessageWatcher? = null   // for Do Not Disturb (1.26)
        val latest = java.util.concurrent.LinkedBlockingDeque<Message>()
        val incoming = ConcurrentLinkedQueue<Message>()

        fun allowed(ctx: Context) = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
            ?.contains(ComponentName(ctx, MessageWatcher::class.java).flattenToString()) == true
        fun askAccess(ctx: Context) = ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

        // The newest message from someone whose name matches (or simply the newest).
        fun find(name: String): Message? {
            val want = name.lowercase().trim()
            return if (want.isBlank()) latest.firstOrNull { it.reply != null }
            else latest.firstOrNull { it.reply != null && (it.chat.lowercase().contains(want) || it.from.lowercase().contains(want)) }
                ?: latest.firstOrNull { it.reply != null && want.split(" ").any { w -> w.length > 2 && it.chat.lowercase().contains(w) } }
        }

        // Sends through the app's own Reply button: true if the app took it.
        fun reply(ctx: Context, m: Message, text: String): Boolean {
            val action = m.reply ?: return false
            val inputs = action.remoteInputs ?: return false
            val data = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
            val fill = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            RemoteInput.addResultsToIntent(inputs, fill, data)
            return runCatching { action.actionIntent.send(ctx, 0, fill); true }.getOrDefault(false)
        }
    }
}
