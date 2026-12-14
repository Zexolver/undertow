package io.github.zexolver.undertow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64

/**
 * Receives events from undertowd. Protected by android.permission.DUMP in the
 * manifest, which only shell, root and the system hold, so ordinary apps
 * cannot inject fake pushes. The daemon only wakes us for real work: a
 * message, an endpoint, or its own start-up.
 */
class DaemonReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val st = Store.get(ctx)
        when (intent.getStringExtra("ev")) {
            "msg" -> {
                val id = intent.getStringExtra("c") ?: return
                val reg = st.regs().find { it.id == id } ?: return
                val body = runCatching { Base64.decode(intent.getStringExtra("b"), Base64.DEFAULT) }.getOrNull() ?: return
                if (body.isEmpty() || body.size > 4096) return
                // No "id" extra: autopush message versions exceed the spec's
                // 100-byte limit, and acks are handled daemon-side anyway.
                Up.send(ctx, reg.pkg, Up.MESSAGE, reg.token) { putExtra("bytesMessage", body) }
                st.update({ it.id == id }) { it.count++ }
                if (st.transport == Transport.NTFY) {
                    intent.getStringExtra("ts")?.toLongOrNull()?.let { if (it > st.since) st.since = it }
                }
            }
            "ep" -> {
                val id = intent.getStringExtra("c") ?: return
                val url = intent.getStringExtra("u") ?: return
                var changed = false
                val reg = st.update({ it.id == id }) { changed = it.endpoint != url; it.endpoint = url } ?: return
                if (changed) Up.newEndpoint(ctx, reg)
            }
            "regfail" -> {
                val id = intent.getStringExtra("c") ?: return
                val regs = st.regs()
                val reg = regs.find { it.id == id } ?: return
                regs.remove(reg)
                st.saveRegs(regs)
                Up.failed(ctx, reg.pkg, reg.token, "INTERNAL_ERROR")
            }
            "uaid" -> st.uaid = intent.getStringExtra("u") ?: return
            "ctl" -> {
                st.ctlPort = intent.getStringExtra("port")?.toIntOrNull() ?: return
            }
        }
    }
}
