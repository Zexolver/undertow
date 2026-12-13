package io.github.zexolver.undertow

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Starts/stops the privileged `undertowd` process and applies app-op tweaks. */
object Daemon {
    private const val TAG = "Undertow"
    const val BIN = "libundertowd.so" // also the process name (15 chars = comm limit)
    const val LOG = "/data/local/tmp/undertowd.log"

    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val pending = AtomicBoolean(false)

    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, BIN)

    /** Build the shell command that (re)starts the daemon for the current registrations. */
    fun startCommand(ctx: Context): String? {
        val st = Store.get(ctx)
        val regs = st.regs()
        if (!st.ready || regs.isEmpty()) return null
        val sb = StringBuilder("pkill -x $BIN; ")
        if (st.auth.isNotEmpty()) sb.append("UNDERTOW_AUTH=${q(st.auth)} ")
        sb.append("setsid ${q(binary(ctx).absolutePath)} --server ${q(st.server)}")
        sb.append(" --forward ${q(ctx.packageName + "/" + DaemonReceiver::class.java.name)}")
        for (r in regs) sb.append(" --sub ${q(r.topic + "=" + r.pkg)}")
        if (st.since > 0) sb.append(" --since ${st.since}")
        sb.append(" </dev/null >$LOG 2>&1 &")
        return sb.toString()
    }

    /** Blocking: make the running daemon match current settings. */
    fun applyNow(ctx: Context): ShellResult {
        val st = Store.get(ctx)
        val cmd = startCommand(ctx) ?: "pkill -x $BIN; true"
        val mode = if (st.mode == Mode.NONE) return ShellResult(-1, "no privilege mode selected") else st.mode
        val r = Priv.exec(ctx, mode, cmd)
        Priv.release()
        if (r.ok && startCommand(ctx) != null) st.daemonBoot = st.bootCount()
        if (startCommand(ctx) == null) st.status = "stopped"
        Log.i(TAG, "applyNow -> ${r.code} ${r.out.trim()}")
        return r
    }

    /**
     * Coalesce bursts (apps often register several tokens at once) into a single
     * restart. Keeps a receiver's process alive until done if [pr] is given.
     */
    fun applyAsync(ctx: Context, pr: BroadcastReceiver.PendingResult? = null) {
        val app = ctx.applicationContext
        if (!pending.compareAndSet(false, true)) { pr?.finish(); return }
        exec.schedule({
            pending.set(false)
            try { applyNow(app) } finally { pr?.finish() }
        }, 1500, TimeUnit.MILLISECONDS)
    }

    /** Start only if the daemon has not been started during this boot yet. */
    fun ensureThisBoot(ctx: Context, pr: BroadcastReceiver.PendingResult? = null) {
        val st = Store.get(ctx)
        if (!st.ready || st.daemonBoot == st.bootCount()) { pr?.finish(); return }
        applyAsync(ctx, pr)
    }

    fun isRunning(ctx: Context): Boolean {
        val st = Store.get(ctx)
        return Priv.exec(ctx, st.mode, "pidof $BIN").ok
    }

    fun tail(ctx: Context): String = Priv.exec(ctx, Store.get(ctx).mode, "tail -n 40 $LOG").out

    /**
     * Strict mode: deny the app all background execution and park it in the
     * most restricted standby bucket. The daemon temp-allowlists it whenever a
     * push for it arrives, so it still gets to process notifications.
     */
    fun setStrict(ctx: Context, pkg: String, on: Boolean): ShellResult {
        val p = q(pkg)
        val bucket = if (Build.VERSION.SDK_INT >= 30) "restricted" else "rare"
        val cmd = if (on) "cmd appops set $p RUN_ANY_IN_BACKGROUND ignore && am set-standby-bucket $p $bucket"
        else "cmd appops set $p RUN_ANY_IN_BACKGROUND allow && am set-standby-bucket $p active"
        return Priv.exec(ctx, Store.get(ctx).mode, cmd)
    }
}
