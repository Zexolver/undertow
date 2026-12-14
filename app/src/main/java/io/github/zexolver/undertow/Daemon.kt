package io.github.zexolver.undertow

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/** Starts/stops the privileged `undertowd` process and talks to it. */
object Daemon {
    private const val TAG = "Undertow"
    const val BIN = "libundertowd.so" // also the process name (15 chars = comm limit)
    const val LOG = "/data/local/tmp/undertowd.log"

    /** Serialises all daemon work off the main thread. */
    val exec = Executors.newSingleThreadExecutor()

    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, BIN)

    // ───────────── control socket (no privileged process needed) ─────────────

    /** Preferred control port, derived from the secret; the daemon binds the first free of 8. */
    fun basePort(st: Store): Int = 20000 + (st.secret.hashCode() and 0x7fffffff) % 40000

    /**
     * One request/response over the daemon's loopback control socket. Tries the
     * last known port, then the preferred range (refused connects on loopback
     * fail instantly), so we never depend on the start-up broadcast.
     */
    fun ctl(ctx: Context, req: JSONObject, timeoutMs: Int = 3000): JSONObject? {
        val st = Store.get(ctx)
        val base = basePort(st)
        val ports = (listOf(st.ctlPort) + (base until base + 8)).filter { it > 0 }.distinct()
        for (port in ports) {
            val r = ctlAt(st, port, JSONObject(req.toString()), timeoutMs) ?: continue
            if (port != st.ctlPort) st.ctlPort = port
            return r
        }
        return null
    }

    private fun ctlAt(st: Store, port: Int, req: JSONObject, timeoutMs: Int): JSONObject? {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 500)
                s.soTimeout = timeoutMs
                req.put("s", st.secret)
                s.getOutputStream().write((req.toString() + "\n").toByteArray())
                val line = s.getInputStream().bufferedReader().readLine() ?: return null
                JSONObject(line).takeIf { it.optBoolean("ok") }
            }
        } catch (e: Exception) {
            null
        }
    }

    fun status(ctx: Context): JSONObject? = ctl(ctx, JSONObject().put("op", "status"), timeoutMs = 5000)

    // ───────────── process lifecycle (needs Shizuku or root) ─────────────

    fun startCommand(ctx: Context): String? {
        val st = Store.get(ctx)
        val regs = st.regs()
        if (!st.ready || regs.isEmpty()) return null
        val sb = StringBuilder("pkill -x $BIN; ")
        sb.append("UNDERTOW_SECRET=${q(st.secret)} ")
        if (st.transport == Transport.NTFY && st.auth.isNotEmpty()) sb.append("UNDERTOW_AUTH=${q(st.auth)} ")
        sb.append("setsid ${q(binary(ctx).absolutePath)}")
        sb.append(" --forward ${q(ctx.packageName + "/" + DaemonReceiver::class.java.name)}")
        sb.append(" --transport ${st.transport.name.lowercase()} --server ${q(st.server)}")
        sb.append(" --ctl-port ${basePort(st)}")
        when (st.transport) {
            Transport.AUTOPUSH -> if (st.uaid.isNotEmpty()) sb.append(" --uaid ${q(st.uaid)}")
            Transport.NTFY -> if (st.sinceId.isNotEmpty()) sb.append(" --since ${q(st.sinceId)}")
        }
        for (r in regs) {
            val isNew = st.transport == Transport.AUTOPUSH && r.endpoint == null
            sb.append(" --chan ${q("${r.id},${r.pkg},${r.vapid ?: ""}${if (isNew) ",new" else ""}")}")
        }
        sb.append(" </dev/null >$LOG 2>&1 &")
        return sb.toString()
    }

    /** Blocking: (re)start the daemon to match current settings, or stop it. */
    fun applyNow(ctx: Context): ShellResult {
        val st = Store.get(ctx)
        if (st.mode == Mode.NONE) return ShellResult(-1, "no privilege mode selected")
        val start = startCommand(ctx)
        val r = Priv.exec(ctx, st.mode, start ?: "pkill -x $BIN; true")
        Priv.release()
        if (start != null && r.ok) {
            scheduleTick(ctx)
        } else if (start == null) {
            st.ctlPort = 0
            cancelTick(ctx)
        }
        Log.i(TAG, "applyNow -> ${r.code} ${r.out.trim()}")
        return r
    }

    /** Ask a running daemon to add a channel; start the daemon if it isn't running. */
    fun add(ctx: Context, r: Registration) {
        val req = JSONObject().put("op", "add").put("id", r.id).put("pkg", r.pkg).put("vapid", r.vapid ?: "")
        if (ctl(ctx, req) == null) applyNow(ctx)
    }

    fun del(ctx: Context, id: String) {
        val st = Store.get(ctx)
        if (st.regs().isEmpty()) applyNow(ctx) // nothing left: stop the daemon entirely
        else ctl(ctx, JSONObject().put("op", "del").put("id", id))
    }

    /** Run [f] on the daemon thread, keeping a receiver alive until it finishes. */
    fun async(pr: BroadcastReceiver.PendingResult?, f: () -> Unit) {
        exec.execute { try { f() } finally { pr?.finish() } }
    }

    /**
     * Start the daemon if it isn't answering. A refused loopback connect costs
     * about a millisecond, so this is cheap enough to run on every app start
     * (e.g. when a Shizuku-compatible server comes back mid-boot).
     */
    fun ensureRunning(ctx: Context, pr: BroadcastReceiver.PendingResult? = null) {
        val app = ctx.applicationContext
        val st = Store.get(app)
        if (!st.ready || st.regs().isEmpty()) { pr?.finish(); return }
        async(pr) {
            // Two tries: the daemon may be busy delivering a message right now.
            val alive = status(app) != null || status(app) != null
            if (!alive) applyNow(app)
        }
    }

    fun tail(ctx: Context): String = Priv.exec(ctx, Store.get(ctx).mode, "tail -n 60 $LOG").out

    // ───────────── watchdog alarm ─────────────

    /**
     * Inexact, Doze-friendly alarm. As root the daemon has its own wake-up
     * alarm, so this is only a rare health check (and restarts a dead daemon).
     * In shell mode the daemon cannot set wake-up alarms, so this also pokes it
     * to notice a connection that died while the device slept.
     */
    fun scheduleTick(ctx: Context) {
        val st = Store.get(ctx)
        val interval = if (st.mode == Mode.ROOT) AlarmManager.INTERVAL_HALF_DAY / 2 else AlarmManager.INTERVAL_HALF_HOUR
        ctx.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + interval, tickIntent(ctx),
        )
    }

    private fun cancelTick(ctx: Context) = ctx.getSystemService(AlarmManager::class.java).cancel(tickIntent(ctx))

    private fun tickIntent(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, TickReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // ───────────── strict mode ─────────────

    /**
     * Deny the app all background execution and park it in the most
     * restricted standby bucket. The daemon temp-allowlists it whenever a push
     * for it arrives, so it still gets to process its notifications.
     */
    fun setStrict(ctx: Context, pkg: String, on: Boolean): ShellResult {
        val p = q(pkg)
        val bucket = if (Build.VERSION.SDK_INT >= 30) "restricted" else "rare"
        val cmd = if (on) "cmd appops set $p RUN_ANY_IN_BACKGROUND ignore && am set-standby-bucket $p $bucket"
        else "cmd appops set $p RUN_ANY_IN_BACKGROUND allow && am set-standby-bucket $p active"
        return Priv.exec(ctx, Store.get(ctx).mode, cmd)
    }
}

/** Watchdog alarm: poke the daemon; restart it if it is gone. */
class TickReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val st = Store.get(ctx)
        if (!st.ready || st.regs().isEmpty()) return
        val app = ctx.applicationContext
        Daemon.async(goAsync()) {
            // The daemon may reconnect synchronously, so allow it some time.
            val alive = Daemon.ctl(app, JSONObject().put("op", "tick"), timeoutMs = 25_000) != null
            if (!alive) {
                val canRestart = st.mode == Mode.ROOT || ShizukuShell.granted()
                if (canRestart) Daemon.applyNow(app)
            }
            Daemon.scheduleTick(app)
        }
    }
}
