package io.github.zexolver.undertow

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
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
import org.json.JSONObject
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private lateinit var st: Store
    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var privView: TextView
    private lateinit var regsBox: LinearLayout
    private lateinit var server: EditText
    private lateinit var auth: EditText
    private lateinit var enabled: Switch
    private var transportChoice = Transport.AUTOPUSH

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
    private val binderListener = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun heading(t: String) = TextView(this).apply {
        text = t; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(18), 0, dp(6))
    }

    private fun body(t: String = "") = TextView(this).apply { text = t; textSize = 14f; setPadding(0, dp(2), 0, dp(2)) }

    private fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }

    private fun bg(f: () -> Unit) = Daemon.exec.execute(f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        st = Store.get(this)
        transportChoice = st.transport
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(24)) }
        setContentView(ScrollView(this).apply { addView(root); fitsSystemWindows = true })

        root.addView(body(getString(R.string.tagline)))

        root.addView(heading("Status"))
        statusView = body().also { root.addView(it) }

        root.addView(heading("Privilege"))
        privView = body().also { root.addView(it) }
        root.addView(RadioGroup(this).apply {
            addView(RadioButton(context).apply { id = 1; text = "Shizuku-compatible (Shizuku, Shizuku+, Sui, forks…)" })
            addView(RadioButton(context).apply { id = 2; text = "Root (su)" })
            check(when (st.mode) { Mode.SHIZUKU -> 1; Mode.ROOT -> 2; Mode.NONE -> -1 })
            setOnCheckedChangeListener { _, id -> st.mode = if (id == 1) Mode.SHIZUKU else Mode.ROOT; refresh() }
        })
        root.addView(LinearLayout(this).apply {
            addView(button("Grant Shizuku") {
                if (!ShizukuShell.running()) toast("No Shizuku-compatible server is running")
                else if (ShizukuShell.granted()) toast("Already granted")
                else Shizuku.requestPermission(1)
            })
            addView(button("Test root") {
                bg { val ok = RootShell.available(); runOnUiThread { toast(if (ok) "Root OK" else "Root not available") } }
            })
        })

        root.addView(heading("Push service"))
        root.addView(RadioGroup(this).apply {
            Transport.entries.forEachIndexed { i, t -> addView(RadioButton(context).apply { id = 100 + i; text = t.label }) }
            check(100 + transportChoice.ordinal)
            setOnCheckedChangeListener { _, id -> transportChoice = Transport.entries[id - 100]; showServer() }
        })
        server = EditText(this).apply { inputType = InputType.TYPE_TEXT_VARIATION_URI; isSingleLine = true }
        root.addView(server)
        auth = EditText(this).apply {
            setText(st.auth); hint = "ntfy Authorization header (optional), e.g. Bearer tk_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(auth)
        showServer()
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

    private fun showServer() {
        val saved = if (transportChoice == st.transport) st.customServer else ""
        server.setText(saved)
        server.hint = transportChoice.defaultServer
        auth.visibility = if (transportChoice == Transport.NTFY) View.VISIBLE else View.GONE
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
        val custom = server.text.toString().trim().trimEnd('/')
        val schemes = if (transportChoice == Transport.AUTOPUSH) listOf("wss://", "ws://") else listOf("https://", "http://")
        if (custom.isNotEmpty() && schemes.none { custom.startsWith(it) }) {
            toast("Server must start with ${schemes.joinToString(" or ")}"); return
        }
        if (st.mode == Mode.NONE) { toast("Pick Shizuku or root first"); return }
        val oldServer = st.server
        val oldTransport = st.transport
        st.transport = transportChoice
        st.customServer = custom
        st.auth = auth.text.toString()
        st.enabled = enabled.isChecked
        if (st.transport != oldTransport || st.server != oldServer) {
            // Every endpoint changes: give each registration a new identity.
            st.uaid = ""
            st.sinceId = ""
            val regs = st.regs()
            regs.forEach { val (id, ep) = st.newIdentity(); it.id = id; it.endpoint = ep }
            st.saveRegs(regs)
            regs.forEach { Up.newEndpoint(this, it) } // ntfy now; autopush once assigned
        }
        bg {
            val r = Daemon.applyNow(this)
            runOnUiThread {
                toast(if (r.ok) "Applied" else "Failed: ${r.out.trim().take(200)}")
                statusView.postDelayed({ refresh() }, 2500)
            }
        }
    }

    private fun refresh() {
        privView.text = when {
            !ShizukuShell.running() -> "Shizuku-compatible server: not running"
            !ShizukuShell.granted() -> "Shizuku-compatible server: running, permission not granted"
            else -> "Shizuku-compatible server: ready — ${ShizukuShell.describe()}"
        }
        bg {
            val s = Daemon.status(this)
            runOnUiThread { statusView.text = describe(s) }
        }
        renderRegs()
    }

    private fun describe(s: JSONObject?): String {
        if (s == null) return if (st.ready && st.regs().isNotEmpty()) "Daemon: not running" else "Daemon: idle (nothing to do)"
        fun dur(sec: Long) = when {
            sec < 120 -> "${sec}s"; sec < 7200 -> "${sec / 60}m"; else -> "${sec / 3600}h"
        }
        val who = if (s.optInt("uid") == 0) "root" else "shell"
        return buildString {
            append("Daemon: running as $who, up ${dur(s.optLong("uptime_s"))}\n")
            append("Stream: ")
            if (s.optBoolean("connected")) append("connected ${dur(s.optLong("connected_for_s"))}, last traffic ${dur(s.optLong("last_rx_age_s"))} ago")
            else append("disconnected — ${s.optString("last_error").ifEmpty { "connecting…" }}")
            append("\nServer: ${s.optString("server")} (${s.optString("transport")})")
            append("\nWatchdog: ${if (s.optBoolean("wake_alarm")) "wake-up alarm (root)" else "Doze-friendly app alarm"}")
            append(" · network monitor: ${if (s.optBoolean("netlink")) "on" else "off"}")
            val pending = s.optInt("pending_registrations")
            if (pending > 0) append("\n$pending registration(s) waiting for the server")
        }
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
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            card.addView(TextView(this).apply { text = label; textSize = 16f; setTypeface(typeface, Typeface.BOLD) })
            card.addView(body(buildString {
                if (r.description.isNotEmpty()) append(r.description).append(" · ")
                append("${r.count} message(s)")
                if (r.endpoint == null) append(" · waiting for endpoint")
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
        bg {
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
                bg {
                    if (r.strict && l.none { it.pkg == r.pkg }) { Daemon.setStrict(this, r.pkg, false); Priv.release() }
                    Daemon.del(this, r.id)
                    runOnUiThread { refresh() }
                }
            }.show()
    }

    private fun showLog() {
        bg {
            val log = Daemon.tail(this).ifBlank { "(empty — is the daemon running?)" }
            Priv.release()
            runOnUiThread {
                AlertDialog.Builder(this).setTitle("undertowd log")
                    .setMessage(log).setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }
}
