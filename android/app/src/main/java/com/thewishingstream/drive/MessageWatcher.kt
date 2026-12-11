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
    override fun onListenerConnected() {
        live = this
        // Messages already showing when Murmur (re)starts count too (1.29).
        runCatching { activeNotifications?.forEach { take(it) } }
    }
    override fun onListenerDisconnected() { if (live === this) live = null }
    override fun onNotificationPosted(sbn: StatusBarNotification) = take(sbn)

    private fun take(sbn: StatusBarNotification) {
        val app = APPS[sbn.packageName] ?: return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0 || n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        val x = n.extras
        val chat = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        if (chat.isBlank()) return
        val reply = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        // A chat notification carries the recent messages of that chat: keep them all.
        val bundles = x.getParcelableArray(Notification.EXTRA_MESSAGES)?.mapNotNull { it as? Bundle }.orEmpty()
        val found = if (bundles.isNotEmpty()) bundles.map { b ->
            // No sender (and no sender_person) is his own message in that chat.
            val raw = b.getCharSequence("sender")?.toString()
            val mine = raw.isNullOrBlank() && b.get("sender_person") == null
            val sender = raw?.takeIf { it.isNotBlank() && it != chat }
            Message(app, if (mine) "You (to $chat)" else if (sender != null) "$sender in $chat" else chat, chat, b.getCharSequence("text")?.toString()?.trim().orEmpty(), null, b.getLong("time").takeIf { it > 0 } ?: sbn.postTime)
        } else listOf(Message(app, chat, chat, x.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty(), null, sbn.postTime))
        if (reply != null) replies[chat] = reply
        var added = false
        for (m in found) {
            if (m.text.isBlank() || SKIP.containsMatchIn(m.text)) continue
            if (store(this).none { it.chat == m.chat && it.text == m.text && Math.abs(it.time - m.time) < 120_000 }) {   // apps re-post the same notification
                store(this).add(0, m); incoming.add(m); while (incoming.size > 20) incoming.poll(); added = true
            }
        }
        if (added) save(this)
    }

    data class Message(val app: String, val from: String, val chat: String, val text: String, val unused: Notification.Action?, val time: Long) {
        val reply: Notification.Action? get() = replies[chat]
    }

    companion object {
        private val APPS = mapOf(
            "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp",
            "com.google.android.apps.messaging" to "Messages", "com.samsung.android.messaging" to "Messages",
            "org.thoughtcrime.securesms" to "Signal",
        )
        // WhatsApp's own housekeeping lines, not messages.
        private val SKIP = Regex("^(\\d+ new messages?|Checking for new messages|.*missed (voice|video) call)", RegexOption.IGNORE_CASE)
        @Volatile var live: MessageWatcher? = null   // for Do Not Disturb (1.26)
        // The last 48 hours of messages it has seen, newest first, kept on the
        // phone (1.29, Stewart 11 Dec 2026: it found nothing from Rob because
        // the list lived in memory and was wiped when Murmur was updated).
        // Each chat's Reply button is kept in memory only.
        private const val KEEP_MS = 48 * 3600_000L
        private var all: MutableList<Message>? = null
        val replies = java.util.concurrent.ConcurrentHashMap<String, Notification.Action>()
        @Synchronized fun store(ctx: Context): MutableList<Message> {
            all?.let { return it }
            val list = java.util.Collections.synchronizedList(ArrayList<Message>())
            runCatching {
                val a = org.json.JSONArray(java.io.File(ctx.filesDir, "messages.json").readText())
                for (i in 0 until a.length()) { val o = a.getJSONObject(i); list.add(Message(o.getString("app"), o.getString("from"), o.getString("chat"), o.getString("text"), null, o.getLong("time"))) }
            }
            all = list; return list
        }
        @Synchronized fun save(ctx: Context) {
            val list = store(ctx); val cut = System.currentTimeMillis() - KEEP_MS
            synchronized(list) { list.removeAll { it.time < cut }; list.sortByDescending { it.time }; while (list.size > 200) list.removeAt(list.size - 1) }
            val a = org.json.JSONArray()
            synchronized(list) { list.forEach { a.put(org.json.JSONObject().put("app", it.app).put("from", it.from).put("chat", it.chat).put("text", it.text).put("time", it.time)) } }
            runCatching { java.io.File(ctx.filesDir, "messages.json").writeText(a.toString()) }
        }
        fun recent(ctx: Context): List<Message> { val cut = System.currentTimeMillis() - KEEP_MS; return synchronized(store(ctx)) { store(ctx).filter { it.time >= cut } } }
        val latest: List<Message> get() = all?.let { synchronized(it) { it.toList() } } ?: emptyList()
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
