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
        if (!st.ready) return
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> Daemon.applyAsync(ctx, goAsync())
            Intent.ACTION_BOOT_COMPLETED -> when (st.mode) {
                Mode.ROOT -> Daemon.ensureThisBoot(ctx, goAsync())
                Mode.SHIZUKU -> if (ShizukuShell.granted()) Daemon.ensureThisBoot(ctx, goAsync())
                Mode.NONE -> Unit
            }
        }
    }
}
