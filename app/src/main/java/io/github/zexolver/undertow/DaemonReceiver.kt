package io.github.zexolver.undertow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64

/**
 * Receives events from undertowd. Protected by android.permission.DUMP in the
 * manifest, which only shell, root and the system hold — ordinary apps cannot
 * inject fake pushes.
 */
class DaemonReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val st = Store.get(ctx)
        st.daemonBoot = st.bootCount()
        when (intent.getStringExtra("ev")) {
            "msg" -> {
                val topic = intent.getStringExtra("t") ?: return
                val reg = st.regs().find { it.topic == topic } ?: return
                val body = runCatching { Base64.decode(intent.getStringExtra("b"), Base64.DEFAULT) }.getOrNull() ?: return
                if (body.isEmpty() || body.size > 4096) return
                Up.send(ctx, reg.pkg, Up.MESSAGE, reg.token) {
                    putExtra("bytesMessage", body)
                    intent.getStringExtra("i")?.let { putExtra("id", it) }
                }
                st.update(reg.token) { it.count++ }
                intent.getStringExtra("ts")?.toLongOrNull()?.let { if (it > st.since) st.since = it }
            }
            "up" -> st.status = "connected"
            "down" -> st.status = "disconnected: " + (intent.getStringExtra("err") ?: "")
        }
    }
}
