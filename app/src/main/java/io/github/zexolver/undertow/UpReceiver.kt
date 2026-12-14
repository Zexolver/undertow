package io.github.zexolver.undertow

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** UnifiedPush AND_3 protocol constants. */
object Up {
    const val REGISTER = "org.unifiedpush.android.distributor.REGISTER"
    const val UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"
    const val MESSAGE_ACK = "org.unifiedpush.android.distributor.MESSAGE_ACK"
    const val NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT"
    const val REGISTRATION_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
    const val MESSAGE = "org.unifiedpush.android.connector.MESSAGE"
    const val UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED"

    fun send(ctx: Context, pkg: String, action: String, token: String, extra: Intent.() -> Unit = {}) {
        // Include stopped packages: a force-stopped app must still get its pushes.
        ctx.sendBroadcast(
            Intent(action).setPackage(pkg).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra("token", token).apply(extra),
        )
    }

    fun newEndpoint(ctx: Context, r: Registration) {
        val ep = r.endpoint ?: return
        send(ctx, r.pkg, NEW_ENDPOINT, r.token) { putExtra("endpoint", ep) }
    }

    fun failed(ctx: Context, pkg: String, token: String, reason: String) =
        send(ctx, pkg, REGISTRATION_FAILED, token) { putExtra("reason", reason) }
}

/** Receives REGISTER / UNREGISTER / MESSAGE_ACK from apps' connector libraries. */
class UpReceiver : BroadcastReceiver() {

    private fun caller(intent: Intent): String? {
        if (Build.VERSION.SDK_INT >= 34) sentFromPackage?.let { return it }
        @Suppress("DEPRECATION")
        val pi: PendingIntent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra("pi", PendingIntent::class.java) else intent.getParcelableExtra("pi")
        return pi?.creatorPackage
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val token = intent.getStringExtra("token")?.takeIf { it.isNotEmpty() && it.length <= 100 } ?: return
        val st = Store.get(ctx)
        val app = ctx.applicationContext
        when (intent.action) {
            Up.REGISTER -> {
                val pkg = caller(intent) ?: return
                if (!st.ready) return Up.failed(ctx, pkg, token, "ACTION_REQUIRED")
                val regs = st.regs()
                val existing = regs.find { it.token == token }
                if (existing != null) {
                    if (existing.pkg != pkg) return Up.failed(ctx, pkg, token, "INTERNAL_ERROR")
                    // Known token: repeat the endpoint (if the server already gave one).
                    Up.newEndpoint(ctx, existing)
                    return
                }
                val (id, endpoint) = st.newIdentity()
                val vapid = intent.getStringExtra("vapid")?.takeIf { it.length in 80..100 }
                val reg = Registration(token, pkg, id, intent.getStringExtra("message")?.take(100) ?: "", vapid, endpoint)
                regs.add(reg)
                st.saveRegs(regs)
                Up.newEndpoint(ctx, reg) // ntfy: known now; autopush: sent when the server replies
                Daemon.async(goAsync()) { Daemon.add(app, reg) }
            }
            Up.UNREGISTER -> {
                val regs = st.regs()
                val reg = regs.find { it.token == token } ?: return
                val pkg = caller(intent)
                if (pkg != null && pkg != reg.pkg) return
                regs.remove(reg)
                st.saveRegs(regs)
                Up.send(ctx, reg.pkg, Up.UNREGISTERED, token)
                Daemon.async(goAsync()) {
                    if (reg.strict && regs.none { it.pkg == reg.pkg }) Daemon.setStrict(app, reg.pkg, false)
                    Daemon.del(app, reg.id)
                }
            }
            Up.MESSAGE_ACK -> Unit // the push server keeps unacked messages for us
        }
    }
}
