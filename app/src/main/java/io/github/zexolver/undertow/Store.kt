package io.github.zexolver.undertow

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

enum class Mode { NONE, SHIZUKU, ROOT }

data class Registration(
    val token: String,
    val pkg: String,
    val topic: String,
    val description: String,
    /** Background-restrict the app; it only runs when a push wakes it. */
    var strict: Boolean = false,
    var count: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("token", token).put("pkg", pkg).put("topic", topic)
        .put("desc", description).put("strict", strict).put("count", count)

    companion object {
        fun fromJson(o: JSONObject) = Registration(
            o.getString("token"), o.getString("pkg"), o.getString("topic"),
            o.optString("desc"), o.optBoolean("strict"), o.optLong("count"),
        )
    }
}

/** All persistent state. Synchronised because receivers and UI share it. */
class Store private constructor(private val ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("undertow", Context.MODE_PRIVATE)

    var mode: Mode
        get() = runCatching { Mode.valueOf(p.getString("mode", "NONE")!!) }.getOrDefault(Mode.NONE)
        set(v) = p.edit().putString("mode", v.name).apply()

    var server: String
        get() = p.getString("server", DEFAULT_SERVER)!!
        set(v) = p.edit().putString("server", v.trim().trimEnd('/')).apply()

    /** Full Authorization header value, e.g. "Bearer tk_..." (optional). */
    var auth: String
        get() = p.getString("auth", "")!!
        set(v) = p.edit().putString("auth", v.trim()).apply()

    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()

    /** Unix time of the newest delivered message; daemon resumes from here. */
    var since: Long
        get() = p.getLong("since", 0)
        set(v) = p.edit().putLong("since", v).apply()

    var status: String
        get() = p.getString("status", "")!!
        set(v) = p.edit().putString("status", v).putLong("statusAt", System.currentTimeMillis()).apply()
    val statusAt: Long get() = p.getLong("statusAt", 0)

    /** Boot count at which the daemon was last started / last heard from. */
    var daemonBoot: Int
        get() = p.getInt("daemonBoot", -1)
        set(v) = p.edit().putInt("daemonBoot", v).apply()

    fun bootCount(): Int = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)

    val ready: Boolean get() = enabled && mode != Mode.NONE && server.startsWith("http")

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
    fun update(token: String, f: (Registration) -> Unit) {
        val l = regs()
        l.find { it.token == token }?.let { f(it); saveRegs(l) }
    }

    fun endpoint(r: Registration) = "$server/${r.topic}?up=1"

    companion object {
        const val DEFAULT_SERVER = "https://ntfy.sh"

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
