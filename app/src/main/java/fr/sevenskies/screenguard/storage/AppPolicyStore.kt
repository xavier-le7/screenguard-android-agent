package fr.sevenskies.screenguard.storage

import android.content.Context
import fr.sevenskies.screenguard.enforcement.AppGroupPolicy
import fr.sevenskies.screenguard.enforcement.ParentLockPolicy
import org.json.JSONArray
import fr.sevenskies.screenguard.protocol.ScreenGuardProtocol
import org.json.JSONObject
import java.time.LocalDate

/**
 * Cached v0.10.18 per-profile policy, shared between network and accessibility.
 * The server sends full configuration for local_uid=1000; no server modification.
 */
class AppPolicyStore(context: Context) {
    private val prefs = context.getSharedPreferences("screen_guard_app_policy", Context.MODE_PRIVATE)

    fun config(): AppGroupPolicy.Config? {
        val raw = prefs.getString("user_config", null) ?: return null
        return runCatching {
            // Upgrades from the previous release already have config_received_at.
            // Never reuse yesterday's extra time, positive or negative.
            val receivedAt = prefs.getLong("config_received_at", 0L)
            val date = java.time.Instant.ofEpochMilli(receivedAt)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            val adjustmentApplies = date == LocalDate.now()
            AppGroupPolicy.fromUserConfig(JSONObject(raw), adjustmentApplies)
        }.getOrNull()
    }

    /** Additive parent_lock field from ScreenGuard 0.10.22 config_push. */
    fun parentLock(): ParentLockPolicy.Lock? {
        val raw = prefs.getString("user_config", null) ?: return null
        return runCatching { ParentLockPolicy.fromUserConfig(JSONObject(raw)) }.getOrNull()
    }

    /** Local schedule fallback only when a parent lock expires before reconnect. */
    fun scheduleAllows(day: LocalDate, time: java.time.LocalTime): Boolean {
        val raw = prefs.getString("user_config", null) ?: return true
        return runCatching {
            ParentLockPolicy.scheduleAllows(JSONObject(raw), day, time)
        }.getOrDefault(false)
    }

    fun blockedDomains(): Set<String> {
        val raw = prefs.getString("user_config", null) ?: return emptySet()
        val arr = runCatching { JSONObject(raw).optJSONArray("blocked_domains") }.getOrNull()
            ?: return emptySet()
        return (0 until arr.length()).mapNotNull { index ->
            arr.optString(index).lowercase().trim('.').takeIf {
                it.isNotBlank() && it.length <= 253 &&
                    it.matches(Regex("[a-z0-9.-]+"))
            }
        }.toSet()
    }

    @Synchronized fun applyConfig(message: ScreenGuardProtocol.Incoming) {
        require(message.type == "config_push")
        val users = message.requirePayload().optJSONArray("users") ?: return
        for (i in 0 until users.length()) {
            val user = users.optJSONObject(i) ?: continue
            if (user.optInt("local_uid", -1) == ScreenGuardProtocol.LOCAL_UID) {
                check(prefs.edit().putString("user_config", user.toString())
                    .putLong("config_received_at", System.currentTimeMillis()).commit())
                val config = AppGroupPolicy.fromUserConfig(user)
                // Keep queued requests until the server confirms a decision.
                val outstanding = pendingRequests().filter {
                    val decision = AppGroupPolicy.decide(config, it, emptyMap(), emptyMap())
                    it.id !in config.pending &&
                        (decision.needsApproval || decision.reason == "parent_denied")
                }
                saveRequests(outstanding)
                return
            }
        }
    }

    fun applyRemaining(message: ScreenGuardProtocol.Incoming) {
        require(message.type == "remaining_update")
        val users = message.requirePayload().optJSONArray("users") ?: return
        for (i in 0 until users.length()) {
            val item = users.optJSONObject(i) ?: continue
            if (item.optInt("local_uid", -1) != ScreenGuardProtocol.LOCAL_UID) continue
            val groups = item.optJSONArray("group_usage_elsewhere") ?: org.json.JSONArray()
            val result = JSONObject()
            for (j in 0 until groups.length()) {
                val group = groups.optJSONObject(j) ?: continue
                val id = group.optString("group_id").takeIf { it.isNotBlank() } ?: continue
                result.put(id, group.optLong("used_seconds", 0L).coerceAtLeast(0L))
            }
            check(prefs.edit()
                .putString("elsewhere", result.toString())
                .putString("elsewhere_date", LocalDate.now().toString())
                .commit())
            return
        }
    }

    fun elsewhere(): Map<String, Long> = elsewhereForDay(LocalDate.now()).orEmpty()

    /** Empty is a valid zero-use server receipt; null is no receipt for the day. */
    fun elsewhereForDay(day: LocalDate): Map<String, Long>? {
        val fields = prefs.all
        if (fields["elsewhere_date"] != day.toString()) return null
        val raw = runCatching { JSONObject(fields["elsewhere"] as? String ?: "{}") }
            .getOrNull() ?: return null
        return raw.keys().asSequence().associateWith { raw.optLong(it, 0L).coerceAtLeast(0L) }
    }

    /** A local daily list of actually blocked apps, not a notification to parents. */
    data class ClosedApp(val app: AppGroupPolicy.App, val reason: String)

    @Synchronized fun noteClosed(app: AppGroupPolicy.App, reason: String) {
        if (app.id.isBlank() || reason !in setOf("approval_required", "parent_denied", "group_limit")) return
        val existing = closedApps()
        if (existing.any { it.app.id == app.id && it.reason == reason }) return
        val old = existing.filterNot { it.app.id == app.id }
        val next = (old + ClosedApp(app, reason)).takeLast(50)
        val rows = JSONArray()
        next.forEach { rows.put(encode(it.app).put("reason", it.reason)) }
        check(prefs.edit().putString("closed_date", LocalDate.now().toString())
            .putString("closed_apps", rows.toString()).commit())
    }

    @Synchronized fun closedApps(): List<ClosedApp> {
        if (prefs.getString("closed_date", null) != LocalDate.now().toString()) return emptyList()
        val raw = runCatching { JSONArray(prefs.getString("closed_apps", "[]")) }.getOrDefault(JSONArray())
        return (0 until minOf(raw.length(), 50)).mapNotNull { i ->
            val item = raw.optJSONObject(i) ?: return@mapNotNull null
            val app = decode(item) ?: return@mapNotNull null
            ClosedApp(app, item.optString("reason"))
        }
    }

    /** Only an explicit child action may call this, never foreground detection. */
    @Synchronized fun queueApproval(app: AppGroupPolicy.App): Boolean {
        val cfg = config() ?: return false
        if (app.id.isBlank() || app.id in cfg.pending) return false
        val decision = AppGroupPolicy.decide(cfg, app, emptyMap(), emptyMap())
        if (!decision.needsApproval && decision.reason != "parent_denied") return false
        val old = pendingRequests()
        if (old.any { it.id == app.id }) return true
        if (old.size >= 50) return false
        saveRequests(old + app)
        return true
    }

    /** A socket enqueue is not a server ACK. Never reopen an old refusal by
     * automatic retransmission; the child can deliberately retry if needed. */
    @Synchronized fun markRequestQueued(id: String) {
        saveRequests(pendingRequests().filterNot { it.id == id })
    }

    @Synchronized fun pendingRequests(): List<AppGroupPolicy.App> {
        // Old releases queued automatically. Only this release's explicitly
        // dated requests may reach the parents, and they expire at midnight.
        if (prefs.getString("explicit_requests_date", null) != LocalDate.now().toString()) return emptyList()
        val raw = runCatching { JSONArray(prefs.getString("requests", "[]")) }
            .getOrDefault(JSONArray())
        return (0 until minOf(raw.length(), 50)).mapNotNull { i ->
            raw.optJSONObject(i)?.let(::decode)
        }
    }

    private fun decode(item: JSONObject): AppGroupPolicy.App? {
        val id = item.optString("id")
        if (id.isBlank() || id.length > 255) return null
        val categories = item.optJSONArray("categories") ?: JSONArray()
        return AppGroupPolicy.App(id, item.optString("name").take(128),
            (0 until categories.length()).map { categories.optString(it) }
                .filter { it.isNotBlank() }.take(12))
    }

    private fun encode(app: AppGroupPolicy.App) = JSONObject().put("id", app.id)
        .put("name", app.displayName.take(128)).put("categories", JSONArray().apply {
            app.categories.take(12).forEach { put(it) }
        })

    private fun saveRequests(requests: List<AppGroupPolicy.App>) {
        val result = JSONArray()
        for (app in requests.take(50)) result.put(encode(app))
        check(prefs.edit().putString("explicit_requests_date", LocalDate.now().toString())
            .putString("requests", result.toString()).commit())
    }

    fun clear() { check(prefs.edit().clear().commit()) }
}
