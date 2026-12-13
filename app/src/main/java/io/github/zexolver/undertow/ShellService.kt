package io.github.zexolver.undertow

import android.content.Context
import kotlin.system.exitProcess

/**
 * Runs inside the Shizuku-compatible server's user-service process (shell or
 * root uid). Only used briefly to launch/stop the daemon and set app-ops.
 */
class ShellService() : IShellService.Stub() {

    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(cmd: String): String {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return "${p.waitFor()}\n$out"
    }
}
