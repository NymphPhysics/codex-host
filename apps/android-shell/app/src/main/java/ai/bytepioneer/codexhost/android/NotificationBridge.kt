package ai.bytepioneer.codexhost.android

import android.Manifest
import android.content.Intent
import android.provider.Settings
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import ai.bytepioneer.codexhost.android.core.Origin
import org.json.JSONObject

/** Each reply proxy only addresses the frame that registered for notification clicks. */
internal class NotificationBridge(private val activity: SessionWebActivity) {
    private val notifications by lazy { TaskNotifications(activity) }
    private val permissionReplies = mutableListOf<(Any) -> Unit>()
    private val request = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notifications.recordPermission(granted)
        val callbacks = permissionReplies.toList()
        permissionReplies.clear()
        callbacks.forEach { it(notifications.permission()) }
    }
    private var listener: Pair<String, JavaScriptReplyProxy>? = null
    private var pending: Pair<String, JSONObject>? = null
    private val owner = Any()

    fun activate() {
        activeOwner = owner
    }

    fun resetPage() {
        listener = null
    }

    fun clear(hostId: String) {
        if (pending?.first == hostId) pending = null
        notifications.clear(hostId)
    }

    fun select(hostId: String, intent: Intent?) {
        pending = null
        if (intent == null) return
        val key = if (intent.hasExtra("roomId")) "roomId" else "sessionId"
        val target = intent.getStringExtra(key) ?: return
        intent.removeExtra(key)
        pending = hostId to JSONObject().put(key, target)
        dispatch()
    }

    private fun dispatch() {
        val (hostId, proxy) = listener ?: return
        val (owner, target) = pending ?: return
        if (owner != hostId) return
        proxy.postMessage(JSONObject().put("click", target).toString())
        pending = null
    }

    fun install(view: WebView, origin: Origin, hostId: String, current: () -> Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) return
        val origins = setOf(origin.address)
        WebViewCompat.addWebMessageListener(view, "__chNotificationPort", origins) { _, message, source, main, proxy ->
            if (!main || !current() || Origin.parse(source.toString()) != origin ||
                message.type != WebMessageCompat.TYPE_STRING
            ) return@addWebMessageListener
            val raw = message.data?.takeIf { it.length <= 8192 } ?: return@addWebMessageListener
            val input = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
            val id = input.optInt("id")
            val reply: (Any) -> Unit = { value ->
                if (current()) proxy.postMessage(JSONObject().put("id", id).put("value", value).toString())
            }
            when (input.optString("method")) {
                "listen" -> {
                    listener = hostId to proxy
                    dispatch()
                }
                "getState" -> reply(JSONObject()
                    .put("enabled", notifications.enabled(hostId))
                    .put("permission", notifications.permission()))
                "requestPermission" -> {
                    val state = notifications.permission()
                    if (permissionReplies.isNotEmpty()) {
                        permissionReplies.add(reply)
                    } else if (state != "prompt" || !activity.hasWindowFocus()) {
                        reply(state)
                    } else {
                        permissionReplies.add(reply)
                        request.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                "setEnabled" -> {
                    val enabled = input.opt("value") as? Boolean
                    reply(enabled != null && notifications.setEnabled(hostId, enabled))
                }
                "send" -> {
                    val payload = input.optJSONObject("value")
                    reply(activeOwner === owner && payload != null && notifications.send(hostId, payload))
                }
                "openSystemSettings" -> reply(activity.hasWindowFocus() && runCatching {
                    activity.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
                }.isSuccess)
            }
        }
        WebViewCompat.addDocumentStartJavaScript(view, SCRIPT, origins)
    }

    companion object {
        // Pairing can leave a live session in the back stack. Keep delivery with the last
        // resumed session even when the entire app moves to the background.
        private var activeOwner: Any? = null

        private val SCRIPT = """
            (() => {
              if (window !== top || !window.__chNotificationPort) return;
              const port = window.__chNotificationPort;
              const calls = new Map(), listeners = new Set();
              let next = 0;
              port.onmessage = event => {
                const {id, value, click} = JSON.parse(event.data);
                if (click) listeners.forEach(listener => listener(click));
                else if (calls.has(id)) calls.get(id)(value);
              };
              const call = (method, value) => new Promise((resolve, reject) => {
                const id = ++next;
                const timer = setTimeout(() => {
                  calls.delete(id);
                  reject(new Error("Notification request timed out"));
                }, 60000);
                calls.set(id, result => {
                  calls.delete(id);
                  clearTimeout(timer);
                  resolve(result);
                });
                port.postMessage(JSON.stringify({id, method, value}));
              });
              window.__codexhostNotifications = {
                getState: () => call("getState"),
                requestPermission: () => call("requestPermission"),
                setEnabled: value => call("setEnabled", value),
                send: value => call("send", value),
                openSystemSettings: () => call("openSystemSettings"),
                onClick(listener) {
                  listeners.add(listener);
                  port.postMessage(JSON.stringify({method:"listen"}));
                  return () => listeners.delete(listener);
                }
              };
            })();
        """.trimIndent()
    }
}
