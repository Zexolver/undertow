package io.github.zexolver.undertow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Root: start the daemon at boot. Shizuku-compatible servers start later; they
 * deliver their binder through ShizukuProvider, which wakes App and triggers
 * the start there. After an app update the daemon binary path changes, so
 * restart unconditionally.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val st = Store.get(ctx)
        if (!st.ready || st.regs().isEmpty()) return
        val app = ctx.applicationContext
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> Daemon.async(goAsync()) { Daemon.applyNow(app) }
            Intent.ACTION_BOOT_COMPLETED -> {
                st.ctlPort = 0 // stale after reboot
                when (st.mode) {
                    Mode.ROOT -> Daemon.ensureRunning(ctx, goAsync())
                    Mode.SHIZUKU -> if (ShizukuShell.granted()) Daemon.ensureRunning(ctx, goAsync())
                    Mode.NONE -> Unit
                }
                // Covers the case where the Shizuku server comes up much later.
                Daemon.scheduleTick(app)
            }
        }
    }
}
