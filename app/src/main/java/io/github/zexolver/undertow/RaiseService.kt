package io.github.zexolver.undertow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

/**
 * Hands a push to its app the way the UnifiedPush spec (AND_3) asks: raise the
 * app to the foreground first, then send MESSAGE.
 *
 * undertowd temp-allowlists both us and the target before waking us, so we
 * may start this short foreground service from the background. While we are
 * in the foreground we bind the target's connector service
 * `org.unifiedpush.android.connector.RAISE_TO_FOREGROUND` for 5 s after its
 * last message. That gives the app a foreground process state: network even
 * in Doze, and the right to start its own foreground service. Apps such as
 * Fluxer need that to download avatars and images for a rich notification.
 * This matches what gCompat-UP and other distributors do.
 *
 * The notification is deferred, so Android does not show it for a run this
 * short (about 5 s).
 */
class RaiseService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val links = HashMap<String, Link>()
    private var lastStartId = 0

    /** One binding per target package, kept alive while messages keep coming. */
    private inner class Link(val pkg: String) : ServiceConnection, Runnable {
        var bound = false
        var connected = false
        val queue = ArrayList<Pair<String, ByteArray>>()

        fun deliver(token: String, body: ByteArray) {
            main.removeCallbacks(this)
            main.postDelayed(this, HOLD_MS)
            if (connected || !bound) send(token, body) else queue.add(token to body)
        }

        fun send(token: String, body: ByteArray) =
            Up.send(this@RaiseService, pkg, Up.MESSAGE, token) { putExtra("bytesMessage", body) }

        fun flush() {
            queue.forEach { (t, b) -> send(t, b) }
            queue.clear()
        }

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            connected = true
            flush()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            connected = false
        }

        override fun onBindingDied(name: ComponentName?) = flush()
        override fun onNullBinding(name: ComponentName?) = flush()

        /** Hold expired. */
        override fun run() {
            flush()
            if (bound) runCatching { unbindService(this) }
            bound = false
            links.remove(pkg)
            if (links.isEmpty()) stopSelf(lastStartId)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        goForeground()
        val pkg = intent?.getStringExtra(EXTRA_PKG)
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        val body = intent?.getByteArrayExtra(EXTRA_BODY)
        if (pkg == null || token == null || body == null) {
            if (links.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        val link = links.getOrPut(pkg) {
            Link(pkg).also { l ->
                l.bound = hasRaiseService(pkg) && runCatching {
                    bindService(Intent(RAISE).setPackage(pkg), l, BIND_AUTO_CREATE)
                }.getOrDefault(false)
                if (!l.bound) Log.i(TAG, "$pkg: no raise-to-foreground service, sending directly")
                // Do not wait forever for a slow bind; the message must still go out.
                if (l.bound) main.postDelayed({ if (!l.connected) l.flush() }, BIND_WAIT_MS)
            }
        }
        link.deliver(token, body)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        links.values.forEach { l ->
            l.flush()
            if (l.bound) runCatching { unbindService(l) }
        }
        links.clear()
        super.onDestroy()
    }

    // shortService (API 34+) needs no extra permission and suits a few seconds' work.
    @Suppress("InlinedApi")
    private fun goForeground() {
        val type = when {
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            else -> 0
        }
        runCatching {
            if (type != 0) startForeground(NOTIF_ID, notification(), type) else startForeground(NOTIF_ID, notification())
        }.onFailure { Log.w(TAG, "startForeground failed: $it") }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Push delivery", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) },
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Delivering push")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
            .setLocalOnly(true)
            .setOngoing(true)
            .build()
    }

    private fun hasRaiseService(pkg: String): Boolean {
        val i = Intent(RAISE).setPackage(pkg)
        val list = if (Build.VERSION.SDK_INT >= 33) packageManager.queryIntentServices(i, PackageManager.ResolveInfoFlags.of(0))
        else @Suppress("DEPRECATION") packageManager.queryIntentServices(i, 0)
        return list.any { it.serviceInfo.exported }
    }

    companion object {
        private const val TAG = "UndertowRaise"
        const val RAISE = "org.unifiedpush.android.connector.RAISE_TO_FOREGROUND"
        private const val CHANNEL = "delivery"
        private const val NOTIF_ID = 0x7570
        private const val HOLD_MS = 5_000L
        private const val BIND_WAIT_MS = 2_000L
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_TOKEN = "token"
        private const val EXTRA_BODY = "body"

        /** Deliver [body] to [pkg]; falls back to a plain broadcast if we cannot go foreground. */
        fun deliver(ctx: Context, pkg: String, token: String, body: ByteArray) {
            val i = Intent(ctx, RaiseService::class.java)
                .putExtra(EXTRA_PKG, pkg).putExtra(EXTRA_TOKEN, token).putExtra(EXTRA_BODY, body)
            val ok = runCatching { ctx.startForegroundService(i) }
                .onFailure { Log.w(TAG, "cannot start foreground ($it); sending without raise") }
                .isSuccess
            if (!ok) Up.send(ctx, pkg, Up.MESSAGE, token) { putExtra("bytesMessage", body) }
        }
    }
}
