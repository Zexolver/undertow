package io.github.zexolver.undertow

import android.app.Application
import rikka.shizuku.Shizuku
import rikka.sui.Sui

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Sui delivers its binder differently; init is harmless when absent.
        runCatching { Sui.init(packageName) }
        // Any Shizuku-compatible server sends us its binder when it starts
        // (e.g. after boot via autostart). Use that moment to start the daemon.
        Shizuku.addBinderReceivedListenerSticky {
            val st = Store.get(this)
            if (st.mode == Mode.SHIZUKU && ShizukuShell.granted()) Daemon.ensureThisBoot(this)
        }
    }
}
