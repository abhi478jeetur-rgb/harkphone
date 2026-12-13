package com.harkphone.app

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Notifications padhna aur inline (RemoteInput) reply bhejna.
 *
 * Haal ki suchi phone ki yaad me rehti hai (app band to suchi saaf).
 * Banking/payment/password apps ki notifications suchi me aati hi nahi,
 * taaki OTP jaisi cheez relay tak na pahunche.
 */
class HarkNotificationListener : NotificationListenerService() {

    companion object {
        @Volatile
        var instance: HarkNotificationListener? = null
            private set
    }

    private data class Record(
        val key: String,
        val packageName: String,
        val app: String,
        val title: String,
        val text: String,
        val postTime: Long,
        val ongoing: Boolean
    )

    /** Nayi pehle. */
    private val history = ArrayDeque<Record>()

    /** Reply ke liye zinda notification, key se. */
    private val active = ConcurrentHashMap<String, StatusBarNotification>()

    /** Aakhri notifications() suchi ke index -> key, reply {index} ke liye. */
    @Volatile
    private var lastListKeys: List<String> = emptyList()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        try {
            activeNotifications?.forEach { sbn -> remember(sbn) }
        } catch (e: Exception) {
            // Kuch phone par ye turant nahi milta; nayi notifications aati rahengi.
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) remember(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) active.remove(sbn.key)
    }

    private fun remember(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return // apni hi notification nahi
        active[sbn.key] = sbn

        val extras = sbn.notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        var text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        }
        if (title.isEmpty() && text.isEmpty()) return

        val record = Record(
            key = sbn.key,
            packageName = sbn.packageName ?: "",
            app = DeviceInfo.appLabel(this, sbn.packageName),
            title = title,
            text = text,
            postTime = sbn.postTime,
            ongoing = sbn.isOngoing
        )
        synchronized(history) {
            history.removeAll { it.key == record.key }
            history.addFirst(record)
            while (history.size > Config.MAX_NOTIFICATIONS) {
                history.removeLast()
            }
        }
    }

    private fun replyAction(sbn: StatusBarNotification?): Notification.Action? {
        val actions = sbn?.notification?.actions ?: return null
        return actions.firstOrNull { action ->
            val inputs = action.remoteInputs
            inputs != null && inputs.isNotEmpty()
        }
    }

    fun canReply(key: String): Boolean = replyAction(active[key]) != null

    /**
     * Haal ki suchi. args.limit se ginati seemit ho sakti hai (default 20).
     * Har item: index, id/key, app, package, title, text, time, can_reply.
     */
    fun list(limit: Int): JSONObject {
        // Zinda notifications ko taaza kar lo (listener judne ke baad wali bhi aa jayen).
        try {
            activeNotifications?.forEach { sbn -> remember(sbn) }
        } catch (e: Exception) {
            // Yaad wali suchi hi kaafi hai.
        }

        val seema = if (limit in 1..Config.MAX_NOTIFICATIONS) limit else 20
        val samayFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val items = JSONArray()
        val keys = ArrayList<String>()

        val snapshot: List<Record>
        synchronized(history) { snapshot = ArrayList(history) }

        for (record in snapshot) {
            if (items.length() >= seema) break
            if (Guard.isBlocked(record.packageName)) continue
            val index = items.length()
            keys.add(record.key)
            items.put(
                JSONObject()
                    .put("index", index)
                    .put("id", record.key)
                    .put("key", record.key)
                    .put("app", record.app)
                    .put("package", record.packageName)
                    .put("title", record.title)
                    .put("text", record.text)
                    .put("time", record.postTime)
                    .put("time_text", samayFormat.format(Date(record.postTime)))
                    .put("ongoing", record.ongoing)
                    .put("can_reply", canReply(record.key))
            )
        }
        lastListKeys = keys
        return JSONObject().put("count", items.length()).put("notifications", items)
    }

    /**
     * Inline jawab. args me key/id do, ya aakhri suchi ka index.
     */
    fun reply(key: String?, index: Int?, text: String): JSONObject {
        if (text.isBlank()) throw CommandException("reply ke liye text khaali hai.")
        val asalKey = when {
            !key.isNullOrBlank() -> key
            index != null -> lastListKeys.getOrNull(index)
                ?: throw CommandException(
                    "Index $index suchi me nahi hai. Pehle notifications command chalao."
                )
            else -> throw CommandException("reply ke liye key ya index chahiye.")
        }

        val sbn = active[asalKey]
            ?: throw CommandException("Wo notification ab zinda nahi hai (hat gayi hogi).")
        if (Guard.isBlocked(sbn.packageName)) {
            throw CommandException("Mana hai: surakshit app ki notification par reply nahi hoga.")
        }
        val action = replyAction(sbn)
            ?: throw CommandException("Is notification par inline reply nahi ho sakta.")
        val remoteInput = action.remoteInputs?.firstOrNull()
            ?: throw CommandException("Is notification par inline reply nahi ho sakta.")

        val intent = Intent()
        val bundle = Bundle()
        bundle.putCharSequence(remoteInput.resultKey, text)
        RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
        try {
            action.actionIntent.send(this, 0, intent)
        } catch (e: Exception) {
            throw CommandException("Reply nahi gaya: ${e.message}")
        }
        return JSONObject()
            .put("replied", true)
            .put("key", asalKey)
            .put("app", DeviceInfo.appLabel(this, sbn.packageName))
    }
}
