package io.github.zexolver.undertow

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ShellResult(val code: Int, val out: String) {
    val ok get() = code == 0
}

/**
 * Privileged shell access. Every call blocks, so call only from a background
 * thread.
 *
 * Shizuku mode speaks the generic Shizuku binder protocol, so it works with
 * whatever server hands us a binder: Shizuku, Shizuku+, Shizuku Next, Sui and
 * other forks. We never look for a particular manager package.
 */
object Priv {
    fun exec(ctx: Context, mode: Mode, cmd: String): ShellResult = when (mode) {
        Mode.ROOT -> RootShell.exec(cmd)
        Mode.SHIZUKU -> ShizukuShell.exec(ctx, cmd)
        Mode.NONE -> ShellResult(-1, "no privilege mode selected")
    }

    /** Free resources (stops the Shizuku user-service process). */
    fun release() = ShizukuShell.release()
}

object RootShell {
    fun exec(cmd: String): ShellResult = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroy(); ShellResult(-1, "su timed out") }
        else ShellResult(p.exitValue(), out)
    } catch (e: Exception) {
        ShellResult(-1, "su unavailable: ${e.message}")
    }

    fun available(): Boolean = exec("id -u").let { it.ok && it.out.trim() == "0" }
}

object ShizukuShell {
    private val lock = Object()
    private var svc: IShellService? = null
    private var args: Shizuku.UserServiceArgs? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            synchronized(lock) {
                svc = if (binder != null && binder.pingBinder()) IShellService.Stub.asInterface(binder) else null
                lock.notifyAll()
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) { svc = null }
        }
    }

    /** A server (any Shizuku-compatible implementation) is running. */
    fun running(): Boolean = runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false)

    fun granted(): Boolean =
        running() && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** Identity of the server we're talking to, for the UI ("uid 2000, API 13"). */
    fun describe(): String = runCatching {
        val uid = Shizuku.getUid()
        "uid $uid (${if (uid == 0) "root" else "adb/shell"}), API ${Shizuku.getVersion()}"
    }.getOrDefault("unknown")

    private fun bind(ctx: Context): IShellService? {
        synchronized(lock) {
            svc?.let { if (it.asBinder().pingBinder()) return it }
            val a = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ShellService::class.java.name))
                .daemon(false)
                .processNameSuffix("shell")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            args = a
            val latch = CountDownLatch(1)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { Shizuku.bindUserService(a, conn) }
                latch.countDown()
            }
            latch.await(5, TimeUnit.SECONDS)
            val deadline = System.currentTimeMillis() + 15_000
            while (svc == null && System.currentTimeMillis() < deadline) {
                lock.wait(500)
            }
            return svc
        }
    }

    fun exec(ctx: Context, cmd: String): ShellResult {
        if (!running()) return ShellResult(-1, "no Shizuku-compatible server is running")
        if (!granted()) return ShellResult(-1, "Shizuku permission not granted")
        val s = bind(ctx) ?: return ShellResult(-1, "could not start Shizuku user service")
        return try {
            val r = s.exec(cmd)
            val nl = r.indexOf('\n')
            ShellResult(r.substring(0, nl).toInt(), r.substring(nl + 1))
        } catch (e: Exception) {
            ShellResult(-1, "Shizuku call failed: ${e.message}")
        }
    }

    fun release() {
        val a = synchronized(lock) { args.also { args = null; svc = null } } ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { Shizuku.unbindUserService(a, conn, true) }
        }
    }
}
