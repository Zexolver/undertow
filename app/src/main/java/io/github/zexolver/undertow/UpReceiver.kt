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
        ctx.sendBroadcast(Intent(action).setPackage(pkg).putExtra("token", token).apply(extra))
    }

    fun newEndpoint(ctx: Context, r: Registration) =
        send(ctx, r.pkg, NEW_ENDPOINT, r.token) { putExtra("endpoint", Store.get(ctx).endpoint(r)) }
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
        when (intent.action) {
            Up.REGISTER -> {
                val pkg = caller(intent) ?: return
                if (!st.ready) {
                    Up.send(ctx, pkg, Up.REGISTRATION_FAILED, token) { putExtra("reason", "ACTION_REQUIRED") }
                    return
                }
                val regs = st.regs()
                val existing = regs.find { it.token == token }
                if (existing != null && existing.pkg != pkg) {
                    Up.send(ctx, pkg, Up.REGISTRATION_FAILED, token) { putExtra("reason", "INTERNAL_ERROR") }
                    return
                }
                val reg = existing ?: Registration(
                    token, pkg, Store.newTopic(),
                    intent.getStringExtra("message")?.take(100) ?: "",
                ).also { regs.add(it); st.saveRegs(regs) }
                Up.newEndpoint(ctx, reg)
                if (existing == null) Daemon.applyAsync(ctx, goAsync())
            }
            Up.UNREGISTER -> {
                val regs = st.regs()
                val reg = regs.find { it.token == token } ?: return
                val pkg = caller(intent)
                if (pkg != null && pkg != reg.pkg) return
                regs.remove(reg)
                st.saveRegs(regs)
                Up.send(ctx, reg.pkg, Up.UNREGISTERED, token)
                val pr = goAsync()
                Thread {
                    try {
                        if (reg.strict && regs.none { it.pkg == reg.pkg }) Daemon.setStrict(ctx, reg.pkg, false)
                    } finally {
                        Daemon.applyAsync(ctx, pr)
                    }
                }.start()
            }
            Up.MESSAGE_ACK -> Unit // delivery is best-effort; ntfy keeps the backlog
        }
    }
}
