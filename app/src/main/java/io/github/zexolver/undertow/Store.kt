package io.github.zexolver.undertow

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

enum class Mode { NONE, SHIZUKU, ROOT }

enum class Transport(val label: String, val defaultServer: String) {
    AUTOPUSH("Mozilla push (fewest wake-ups)", "wss://push.services.mozilla.com/"),
    NTFY("ntfy (ntfy.sh or self-hosted)", "https://ntfy.sh"),
}

data class Registration(
    val token: String,
    val pkg: String,
    /** autopush channel ID (UUID) or ntfy topic. */
    var id: String,
    val description: String,
    val vapid: String?,
    /** null until the push server has assigned one (autopush). */
    var endpoint: String?,
    /** Background-restrict the app; it only runs when a push wakes it. */
    var strict: Boolean = false,
    var count: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("token", token).put("pkg", pkg).put("id", id).put("desc", description)
        .put("vapid", vapid ?: "").put("endpoint", endpoint ?: "")
        .put("strict", strict).put("count", count)

    companion object {
        fun fromJson(o: JSONObject) = Registration(
            o.getString("token"), o.getString("pkg"), o.getString("id"), o.optString("desc"),
            o.optString("vapid").ifEmpty { null }, o.optString("endpoint").ifEmpty { null },
            o.optBoolean("strict"), o.optLong("count"),
        )
    }
}

/** All persistent state. Synchronised because receivers and UI share it. */
class Store private constructor(private val ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("undertow", Context.MODE_PRIVATE)

    init {
        migrateV1()
    }

    /** v0.1 was ntfy-only and stored "topic" instead of "id". */
    private fun migrateV1() {
        val raw = p.getString("regs", "[]")!!
        if (!raw.contains("\"topic\"") || p.contains("transport")) return
        val server = p.getString("server", "")!!.ifEmpty { Transport.NTFY.defaultServer }
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val topic = o.optString("topic")
            o.put("id", topic).put("endpoint", "$server/$topic?up=1")
        }
        p.edit().putString("transport", Transport.NTFY.name)
            .putString("server_NTFY", if (server == Transport.NTFY.defaultServer) "" else server)
            .putString("regs", arr.toString()).apply()
    }

    var mode: Mode
        get() = runCatching { Mode.valueOf(p.getString("mode", "NONE")!!) }.getOrDefault(Mode.NONE)
        set(v) = p.edit().putString("mode", v.name).apply()

    var transport: Transport
        get() = runCatching { Transport.valueOf(p.getString("transport", "AUTOPUSH")!!) }.getOrDefault(Transport.AUTOPUSH)
        set(v) = p.edit().putString("transport", v.name).apply()

    /** Custom server for the current transport; empty = transport default. */
    var customServer: String
        get() = p.getString("server_" + transport.name, "")!!
        set(v) = p.edit().putString("server_" + transport.name, v.trim().trimEnd('/')).apply()

    val server: String get() = customServer.ifEmpty { transport.defaultServer }

    /** ntfy Authorization header value, e.g. "Bearer tk_..." (optional). */
    var auth: String
        get() = p.getString("auth", "")!!
        set(v) = p.edit().putString("auth", v.trim()).apply()

    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()

    /** ntfy: id of the newest delivered message; restarts resume after it. */
    var sinceId: String
        get() = p.getString("sinceId", "")!!
        set(v) = p.edit().putString("sinceId", v).apply()

    /** autopush user-agent id; losing it means re-registering every channel. */
    var uaid: String
        get() = p.getString("uaid", "")!!
        set(v) = p.edit().putString("uaid", v).apply()

    var ctlPort: Int
        get() = p.getInt("ctlPort", 0)
        set(v) = p.edit().putInt("ctlPort", v).apply()

    /** Shared secret for the daemon's loopback control socket. */
    val secret: String
        @Synchronized get() = p.getString("secret", null) ?: ByteArray(24).also { rng.nextBytes(it) }
            .joinToString("") { "%02x".format(it) }.also { p.edit().putString("secret", it).apply() }

    val ready: Boolean get() = enabled && mode != Mode.NONE

    @Synchronized
    fun regs(): MutableList<Registration> {
        val arr = JSONArray(p.getString("regs", "[]"))
        return MutableList(arr.length()) { Registration.fromJson(arr.getJSONObject(it)) }
    }

    @Synchronized
    fun saveRegs(list: List<Registration>) {
        p.edit().putString("regs", JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    @Synchronized
    fun update(pred: (Registration) -> Boolean, f: (Registration) -> Unit): Registration? {
        val l = regs()
        val r = l.find(pred) ?: return null
        f(r); saveRegs(l)
        return r
    }

    /** A fresh registration id + endpoint (if known locally) for the current transport. */
    fun newIdentity(): Pair<String, String?> = when (transport) {
        Transport.AUTOPUSH -> UUID.randomUUID().toString() to null
        Transport.NTFY -> newTopic().let { it to "$server/$it?up=1" }
    }

    companion object {
        @Volatile private var inst: Store? = null
        fun get(ctx: Context): Store = inst ?: synchronized(this) {
            inst ?: Store(ctx.applicationContext).also { inst = it }
        }

        private val rng = SecureRandom()
        private const val ALPHA = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        /** ntfy only treats "up" + exactly 12 chars as a UnifiedPush topic. */
        fun newTopic(): String = "up" + (1..12).map { ALPHA[rng.nextInt(ALPHA.length)] }.joinToString("")
    }
}
