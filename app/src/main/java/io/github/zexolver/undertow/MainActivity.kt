package io.github.zexolver.undertow

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val bg = Executors.newSingleThreadExecutor()
    private lateinit var st: Store
    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var privView: TextView
    private lateinit var regsBox: LinearLayout
    private lateinit var server: EditText
    private lateinit var auth: EditText
    private lateinit var enabled: Switch
    private lateinit var modeGroup: RadioGroup

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
    private val binderListener = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun heading(t: String) = TextView(this).apply {
        text = t; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(18), 0, dp(6))
    }

    private fun body(t: String = "") = TextView(this).apply { text = t; textSize = 14f; setPadding(0, dp(2), 0, dp(2)) }

    private fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        st = Store.get(this)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(24)) }
        val scroll = ScrollView(this).apply { addView(root); fitsSystemWindows = true }
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = getString(R.string.app_name); textSize = 26f; setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(body(getString(R.string.tagline)))

        root.addView(heading("Status"))
        statusView = body().also { root.addView(it) }

        root.addView(heading("Privilege"))
        privView = body().also { root.addView(it) }
        modeGroup = RadioGroup(this).apply {
            addView(RadioButton(context).apply { id = 1; text = "Shizuku-compatible (Shizuku, Shizuku+, Sui, forks…)" })
            addView(RadioButton(context).apply { id = 2; text = "Root (su)" })
            check(when (st.mode) { Mode.SHIZUKU -> 1; Mode.ROOT -> 2; Mode.NONE -> -1 })
            setOnCheckedChangeListener { _, id -> st.mode = if (id == 1) Mode.SHIZUKU else Mode.ROOT; refresh() }
        }
        root.addView(modeGroup)
        root.addView(button("Grant Shizuku permission") {
            if (!ShizukuShell.running()) toast("No Shizuku-compatible server is running")
            else if (ShizukuShell.granted()) toast("Already granted")
            else Shizuku.requestPermission(1)
        })
        root.addView(button("Test root access") {
            bg.execute { val ok = RootShell.available(); runOnUiThread { toast(if (ok) "Root OK" else "Root not available") } }
        })

        root.addView(heading("Push server (ntfy)"))
        root.addView(body("Any ntfy server works: ntfy.sh or your own. All apps share one connection."))
        server = EditText(this).apply {
            setText(st.server); hint = Store.DEFAULT_SERVER; inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(server)
        auth = EditText(this).apply {
            setText(st.auth); hint = "Authorization header (optional), e.g. Bearer tk_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(auth)
        enabled = Switch(this).apply { text = "Run push daemon"; isChecked = st.enabled; setPadding(0, dp(8), 0, dp(8)) }
        root.addView(enabled)
        root.addView(button("Save & apply") { save() })

        root.addView(heading("Registered apps"))
        root.addView(body("“Wake only on push” background-restricts an app; Undertow briefly lets it run whenever a push for it arrives."))
        regsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(regsBox)

        root.addView(heading("Diagnostics"))
        root.addView(LinearLayout(this).apply {
            addView(button("Daemon log") { showLog() })
            addView(button("Refresh") { refresh() })
        })

        Shizuku.addRequestPermissionResultListener(permListener)
        Shizuku.addBinderReceivedListenerSticky(binderListener)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permListener)
        Shizuku.removeBinderReceivedListener(binderListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun save() {
        val newServer = server.text.toString().trim().trimEnd('/').ifEmpty { Store.DEFAULT_SERVER }
        if (!newServer.startsWith("https://") && !newServer.startsWith("http://")) {
            toast("Server must start with https:// or http://"); return
        }
        if (st.mode == Mode.NONE) { toast("Pick Shizuku or root first"); return }
        val serverChanged = newServer != st.server
        st.server = newServer
        st.auth = auth.text.toString()
        st.enabled = enabled.isChecked
        if (serverChanged) {
            st.since = 0
            // Endpoints embed the server URL: tell every app its new endpoint.
            st.regs().forEach { Up.newEndpoint(this, it) }
        }
        bg.execute {
            val r = Daemon.applyNow(this)
            runOnUiThread {
                toast(if (r.ok) "Applied" else "Failed: ${r.out.trim().take(200)}")
                refresh()
            }
        }
    }

    private fun refresh() {
        val shz = when {
            !ShizukuShell.running() -> "Shizuku-compatible server: not running"
            !ShizukuShell.granted() -> "Shizuku-compatible server: running, permission not granted"
            else -> "Shizuku-compatible server: ready — ${ShizukuShell.describe()}"
        }
        privView.text = shz
        val at = if (st.statusAt > 0) " (" + DateUtils.getRelativeTimeSpanString(st.statusAt) + ")" else ""
        statusView.text = "Stream: ${st.status.ifEmpty { "never started" }}$at\nChecking daemon…"
        bg.execute {
            val running = st.mode != Mode.NONE && Daemon.isRunning(this)
            Priv.release()
            runOnUiThread {
                statusView.text = "Daemon: ${if (running) "running" else "not running"}\n" +
                    "Stream: ${st.status.ifEmpty { "never started" }}$at\n" +
                    "Server: ${st.server}"
            }
        }
        renderRegs()
    }

    private fun renderRegs() {
        regsBox.removeAllViews()
        val regs = st.regs()
        if (regs.isEmpty()) {
            regsBox.addView(body("None yet. In a UnifiedPush app (Tusky, Element/SchildiChat, FluffyChat, Fedilab, Molly, …) choose Undertow as the push distributor."))
            return
        }
        for (r in regs.sortedBy { it.pkg }) {
            val label = runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(r.pkg, 0)).toString()
            }.getOrElse { if (it is PackageManager.NameNotFoundException) "${r.pkg} (uninstalled)" else r.pkg }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8))
            }
            card.addView(TextView(this).apply { text = label; textSize = 16f; setTypeface(typeface, Typeface.BOLD) })
            card.addView(body(buildString {
                if (r.description.isNotEmpty()) append(r.description).append(" · ")
                append("${r.count} message(s) · ${r.topic}")
            }))
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(Switch(this).apply {
                text = "Wake only on push"; isChecked = r.strict
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                setOnCheckedChangeListener { b: CompoundButton, on -> toggleStrict(r, on, b) }
            })
            row.addView(button("Remove") { confirmRemove(r, label) })
            card.addView(row)
            card.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1)); setBackgroundColor(0x33888888)
            })
            regsBox.addView(card)
        }
    }

    private fun toggleStrict(r: Registration, on: Boolean, b: CompoundButton) {
        bg.execute {
            val res = Daemon.setStrict(this, r.pkg, on)
            Priv.release()
            runOnUiThread {
                if (res.ok) {
                    // Strictness is per app: apply to all of its registrations.
                    val l = st.regs(); l.filter { it.pkg == r.pkg }.forEach { it.strict = on }; st.saveRegs(l)
                } else {
                    b.isChecked = !on
                    toast("Failed: ${res.out.trim().take(200)}")
                }
            }
        }
    }

    private fun confirmRemove(r: Registration, label: String) {
        AlertDialog.Builder(this)
            .setTitle("Remove $label?")
            .setMessage("The app will be told its push registration ended.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Remove") { _, _ ->
                val l = st.regs(); l.removeAll { it.token == r.token }; st.saveRegs(l)
                Up.send(this, r.pkg, Up.UNREGISTERED, r.token)
                bg.execute {
                    if (r.strict && l.none { it.pkg == r.pkg }) Daemon.setStrict(this, r.pkg, false)
                    Daemon.applyNow(this)
                    runOnUiThread { refresh() }
                }
            }.show()
    }

    private fun showLog() {
        bg.execute {
            val log = Daemon.tail(this).ifBlank { "(empty — is the daemon running?)" }
            Priv.release()
            runOnUiThread {
                AlertDialog.Builder(this).setTitle("undertowd log")
                    .setMessage(log).setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }
}
