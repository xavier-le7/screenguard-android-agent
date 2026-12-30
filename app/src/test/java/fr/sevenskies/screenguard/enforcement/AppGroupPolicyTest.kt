package fr.sevenskies.screenguard.enforcement

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class AppGroupPolicyTest {
    private fun config(): AppGroupPolicy.Config =
        AppGroupPolicy.fromUserConfig(JSONObject("""
          {"app_groups":[
            {"id":"games","name":"Games","rules":[
                {"kind":"category","value":"Game"},
                {"kind":"prefix","value":"desktop:android.com.example."}
              ],"daily_limits":[{"day_of_week":0,"allowed_minutes":30}]},
            {"id":"school","name":"School","rules":[
                {"kind":"app_id","value":"desktop:android.com.example.game"},
                {"kind":"app_id","value":"desktop:android.com.example.other","exclude":true}
              ],"daily_limits":[]}
            ],
            "app_approval":{"approved":["desktop:android.com.example.game"],
                            "denied":["desktop:android.com.bad.app"]}
          }
        """.trimIndent()))

    @Test fun androidPackageHasAValidUpstreamAppId() {
        assertEquals("desktop:android.com.example.game", AppGroupPolicy.appId("com.example.game"))
        assertNull(AppGroupPolicy.appId("com/example"))
        assertNull(AppGroupPolicy.appId("com.example.game/SomeActivity"))
        assertNull(AppGroupPolicy.appId("a." + "x".repeat(260)))
    }

    @Test fun explicitRulesOverrideAutoCategories() {
        val app = AppGroupPolicy.App("desktop:android.com.example.game", "Game", listOf("Game"))
        assertEquals("school", AppGroupPolicy.assign(config(), app)?.id)
    }

    @Test fun excludedRulesDoNotMatch() {
        val app = AppGroupPolicy.App("desktop:android.com.example.other", "Other", emptyList())
        assertEquals("games", AppGroupPolicy.assign(config(), app)?.id)
    }

    @Test fun remoteGroupUsageCountsAgainstSharedLimit() {
        val app = AppGroupPolicy.App("desktop:android.com.example.other", "Other", emptyList())
        val result = AppGroupPolicy.decide(config(), app,
            mapOf("games" to 600L), mapOf("games" to 1200L),
            LocalDate.of(2026, 11, 9)) // Monday
        assertTrue(result.blocked)
        assertEquals(0L, result.remainingSeconds)
    }

    @Test fun newAppsAreBlockedOnlyWhenApprovalEnabled() {
        val app = AppGroupPolicy.App("desktop:android.org.example.reader", "Reader", emptyList())
        assertTrue(AppGroupPolicy.decide(config(), app, emptyMap(), emptyMap()).needsApproval)
        val unrestricted = AppGroupPolicy.Config(emptyList(), null, emptySet())
        assertFalse(AppGroupPolicy.decide(unrestricted, app, emptyMap(), emptyMap()).blocked)
    }

    @Test fun builtInBlockedGroupForbidsAppsWithoutWeekdayLimits() {
        val cfg = AppGroupPolicy.fromUserConfig(JSONObject("""
        {"app_groups":[{
          "id":"blocked-123","name":"Blocked","builtin":"blocked",
          "rules":[{"kind":"app_id","value":"desktop:android.org.example.game"}],
          "daily_limits":[],"adjustment_today":60
        }]}
        """.trimIndent()))
        val app = AppGroupPolicy.App("desktop:android.org.example.game",
            "Game", listOf("Game"))
        val result = AppGroupPolicy.decide(cfg, app, emptyMap(), emptyMap())
        assertTrue(result.blocked)
        assertEquals("parent_denied", result.reason)
    }

    @Test fun blockedDayOverridesPositiveAdjustment() {
        val config = AppGroupPolicy.Config(listOf(AppGroupPolicy.Group(
            "blocked", "Blocked", listOf(AppGroupPolicy.Rule("category", "Game", false)),
            mapOf(0 to 0), 60)), null, emptySet())
        val app = AppGroupPolicy.App("desktop:android.com.example.game", "Game", listOf("Game"))
        assertTrue(AppGroupPolicy.decide(config, app, emptyMap(), emptyMap(),
            LocalDate.of(2026, 11, 9)).blocked)
    }
    @Test fun waitingForParentIsBlockedAndDoesNotGenerateAnotherRequest() {
        val app = AppGroupPolicy.App("desktop:android.org.example.reader", "Reader", emptyList())
        val cfg = AppGroupPolicy.Config(emptyList(), setOf(app.id), emptySet(), setOf(app.id))
        val decision = AppGroupPolicy.decide(cfg, app, emptyMap(), emptyMap())
        assertTrue(decision.blocked)
        assertFalse(decision.needsApproval)
        assertEquals("approval_required", decision.reason)
    }

    @Test fun serverNoApprovalGroupStillHonorsExplicitDenialAndLimits() {
        val app = AppGroupPolicy.App("desktop:android.org.example.reader", "Reader", emptyList())
        val group = AppGroupPolicy.Group("tools", "Tools",
            listOf(AppGroupPolicy.Rule("app_id", app.id, false)), mapOf(0 to 1), 0,
            "tools", noApproval = true)
        val day = LocalDate.of(2026, 11, 9)
        val cfg = AppGroupPolicy.Config(listOf(group), emptySet(), emptySet())
        assertFalse(AppGroupPolicy.decide(cfg, app, emptyMap(), emptyMap(), day).blocked)
        assertTrue(AppGroupPolicy.decide(cfg, app, mapOf("tools" to 60L), emptyMap(), day).blocked)
        assertTrue(AppGroupPolicy.decide(cfg.copy(denied = setOf(app.id)),
            app, emptyMap(), emptyMap(), day).blocked)
        assertTrue(AppGroupPolicy.decide(cfg.copy(pending = setOf(app.id)),
            app, emptyMap(), emptyMap(), day).blocked)
        assertTrue(AppGroupPolicy.decide(cfg.copy(groups = listOf(group.copy(builtin = "blocked"))),
            app, emptyMap(), emptyMap(), day).blocked)
        // Older server: the flag is optional, not inferred from group names.
        assertTrue(AppGroupPolicy.decide(cfg.copy(groups = listOf(group.copy(noApproval = false))),
            app, emptyMap(), emptyMap(), day).needsApproval)
    }

    @Test fun positiveAndNegativeAdjustmentsExpireWithTheirReceiptDay() {
        val day = LocalDate.of(2026, 11, 9)
        val app = AppGroupPolicy.App("desktop:android.org.example.reader", "Reader", emptyList())
        for (adjustment in listOf(20, -20)) {
            val user = JSONObject("""
                {"app_groups":[{"id":"g","name":"Reading",
                "rules":[{"kind":"app_id","value":"desktop:android.org.example.reader"}],
                "daily_limits":[{"day_of_week":0,"allowed_minutes":30}],
                "adjustment_today":$adjustment}]}
            """.trimIndent())
            val current = AppGroupPolicy.fromUserConfig(user)
            val expired = AppGroupPolicy.fromUserConfig(user, adjustmentApplies = false)
            assertEquals((30L + adjustment) * 60L, AppGroupPolicy.decide(current, app, emptyMap(), emptyMap(), day).remainingSeconds)
            assertEquals(1800L, AppGroupPolicy.decide(expired, app, emptyMap(), emptyMap(), day).remainingSeconds)
        }
    }

    @Test fun optionalNewFieldsAreParsedFromTheWire() {
        val cfg = AppGroupPolicy.fromUserConfig(JSONObject("""{"app_groups":[
            {"id":"g","name":"Tools","builtin":"tools","no_approval":true}],
            "app_approval":{"approved":["a"],"pending":["a"],"denied":["b"]}}"""))
        assertTrue(cfg.groups.single().noApproval)
        assertEquals(setOf("a"), cfg.pending)
        val old = AppGroupPolicy.fromUserConfig(JSONObject("""{"app_groups":[{"id":"g"}],
            "app_approval":{"approved":[]}}"""))
        assertFalse(old.groups.single().noApproval)
        assertTrue(old.pending.isEmpty())
    }

    @Test fun parentPassRetainsExplicitBlocksButLiftsTimedAndPendingApps() {
        val pending = AppGroupPolicy.App("p", "Pending", emptyList())
        val denied = AppGroupPolicy.App("d", "Denied", emptyList())
        val blocked = AppGroupPolicy.App("b", "Blocked", emptyList())
        val g = AppGroupPolicy.Group("blocked", "Blocked",
            listOf(pending, denied, blocked).map { AppGroupPolicy.Rule("app_id", it.id, false) },
            emptyMap(), 0, "blocked")
        val cfg = AppGroupPolicy.Config(listOf(g), setOf(pending.id), setOf(denied.id), setOf(pending.id))
        assertTrue(AppGroupPolicy.decide(cfg, pending, emptyMap(), emptyMap()).blocked)
        assertFalse(AppGroupPolicy.decide(cfg, pending, emptyMap(), emptyMap(), passActive = true).blocked)
        assertTrue(AppGroupPolicy.decide(cfg, denied, emptyMap(), emptyMap(), passActive = true).blocked)
        assertTrue(AppGroupPolicy.decide(cfg, blocked, emptyMap(), emptyMap(), passActive = true).blocked)
        val unknown = AppGroupPolicy.App("x", "Unknown", emptyList())
        assertFalse(AppGroupPolicy.decide(cfg, unknown, emptyMap(), emptyMap(), passActive = true).blocked)
    }
}
