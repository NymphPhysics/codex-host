package ai.bytepioneer.codexhost.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.UUID

/** The paired computer is supplied by the shell, never by a web message. */
internal class TaskNotifications(private val context: Context) {
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val preferences = context.getSharedPreferences("task_notifications", Context.MODE_PRIVATE)
    private val recent = ArrayDeque<Long>()

    private val channels = mapOf(
        "turn" to R.string.notification_turn,
        "error" to R.string.notification_error,
        "approval" to R.string.notification_approval,
        "question" to R.string.notification_question,
    )

    fun permission(): String {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return if (preferences.getBoolean("denied", false)) "denied" else "prompt"
        return if (manager.areNotificationsEnabled()) "granted" else "denied"
    }

    fun recordPermission(granted: Boolean) {
        preferences.edit().putBoolean("denied", !granted).apply()
    }

    fun enabled(hostId: String): Boolean = preferences.getBoolean("enabled.$hostId", false)

    fun clear(hostId: String) {
        preferences.edit().remove("enabled.$hostId").apply()
        for (item in manager.activeNotifications) {
            if (item.tag?.startsWith("$hostId/") == true) manager.cancel(item.tag, item.id)
        }
    }

    fun setEnabled(hostId: String, enabled: Boolean): Boolean {
        if (enabled) {
            if (permission() != "granted") return false
            manager.createNotificationChannels(channels.map { (kind, name) ->
                val importance = if (kind == "approval" || kind == "question") {
                    NotificationManager.IMPORTANCE_HIGH
                } else NotificationManager.IMPORTANCE_DEFAULT
                NotificationChannel("task.$kind", context.getString(name), importance)
            })
            preferences.edit().putBoolean("enabled.$hostId", true).apply()
        } else clear(hostId)
        return enabled
    }

    fun send(hostId: String, message: JSONObject): Boolean {
        if (!enabled(hostId) || permission() != "granted") return false
        val kind = message.opt("kind") as? String ?: return false
        val test = kind == "test"
        val label = if (test) R.string.notification_test else channels[kind] ?: return false
        val channel = if (test) "task.turn" else "task.$kind"
        val importance = manager.getNotificationChannel(channel)?.importance ?: return false
        if (importance == NotificationManager.IMPORTANCE_NONE) return false
        val field = if (message.has("roomId")) "roomId" else "sessionId"
        val target = if (test) "" else (message.opt(field) as? String)
            ?.takeIf { it.isNotBlank() && it.length <= 1024 } ?: return false
        val now = SystemClock.elapsedRealtime()
        while (recent.isNotEmpty() && now - recent.first() >= 5000) recent.removeFirst()
        if (recent.size >= 10) return false
        recent.addLast(now)

        // Identity includes the computer and kind so another task cannot replace an approval.
        val tag = "$hostId/" + UUID.nameUUIDFromBytes("$kind/$field/$target".toByteArray())
        val click = SessionWebActivity.intent(context, hostId)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(tag)
        if (!test) click.putExtra(field, target)
        val pending = PendingIntent.getActivity(
            context, 0, click, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun builder() = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_codexhost_mark)
            .setAutoCancel(true)
            .setContentIntent(pending)
        // A session title can be derived from the first user prompt.
        val publicVersion = builder().setContentTitle(context.getString(R.string.notification_private)).build()
        val notification = builder()
            .setContentTitle(context.getString(label))
            .setContentText((message.opt("title") as? String)?.take(120))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        return try {
            manager.notify(tag, 1, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
