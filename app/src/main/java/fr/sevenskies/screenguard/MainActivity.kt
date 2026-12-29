package fr.sevenskies.screenguard

import fr.sevenskies.screenguard.compat.AndroidCompat
import fr.sevenskies.screenguard.compat.CompactLayout
import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.net.Uri
import android.net.VpnService
import fr.sevenskies.screenguard.network.DnsVpnService
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import fr.sevenskies.screenguard.i18n.ScreenGuardI18n
import fr.sevenskies.screenguard.i18n.BuiltinGroupLabel
import fr.sevenskies.screenguard.enforcement.EnforcementPolicy
import fr.sevenskies.screenguard.enforcement.QuotaDashboard
import fr.sevenskies.screenguard.storage.AppPolicyStore
import fr.sevenskies.screenguard.enforcement.SensitiveSettingsPolicy
import fr.sevenskies.screenguard.enforcement.GuardAccessibilityService
import fr.sevenskies.screenguard.network.ScreenGuardClient
import fr.sevenskies.screenguard.usage.AppUsageLedger
import fr.sevenskies.screenguard.security.ParentPin
import fr.sevenskies.screenguard.security.ScreenGuardDeviceAdminReceiver
import fr.sevenskies.screenguard.storage.AgentStore
import fr.sevenskies.screenguard.storage.TrackingStatus
import fr.sevenskies.screenguard.tracking.TrackingService
import fr.sevenskies.screenguard.usage.UsageLedger
import java.util.concurrent.TimeUnit
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Parent dashboard; the ScreenGuard protocol and counters are untouched. */
class MainActivity : Activity(), ScreenGuardClient.Events {
    private lateinit var store: AgentStore
    private lateinit var pairingClient: ScreenGuardClient
    private lateinit var state: TrackingStatus
    private lateinit var ledger: UsageLedger
    private lateinit var appLedger: AppUsageLedger
    private lateinit var appPolicies: AppPolicyStore
    private lateinit var parentPin: ParentPin

    private lateinit var statusTitle: TextView
    private lateinit var statusDescription: TextView
    private lateinit var connectionChip: TextView
    private lateinit var protectionChip: TextView
    private lateinit var quotaTitle: TextView
    private lateinit var quotaFigure: TextView
    private lateinit var groupQuotaPanel: LinearLayout
    private var lastGroupQuotaView: GroupQuotaView? = null

    private data class GroupQuotaView(
        val rows: List<QuotaDashboard.GroupRow>, val pass: Boolean, val globallyLocked: Boolean
    )
    private lateinit var quotaNote: TextView
    private lateinit var tabletFigure: TextView
    private lateinit var syncFigure: TextView
    private lateinit var serverHealth: TextView
    private lateinit var trackingHealth: TextView
    private lateinit var guardHealth: TextView
    private lateinit var settingsHealth: TextView
    private lateinit var dnsHealth: TextView
    private lateinit var infoNotice: TextView
    private lateinit var setupPanel: LinearLayout
    private lateinit var controlPanel: LinearLayout
    private lateinit var diagnosticPanel: LinearLayout
    private lateinit var setupToggle: TextView
    private lateinit var controlToggle: TextView
    private lateinit var diagnosticToggle: TextView
    private lateinit var pairingPanel: LinearLayout
    private lateinit var serverAddress: EditText
    private lateinit var profileNameInput: EditText
    private lateinit var setupText: TextView
    private lateinit var statsAction: TextView
    private lateinit var accessAction: TextView
    private lateinit var trackingAction: TextView
    private lateinit var restrictAction: TextView
    private lateinit var sensitiveAction: TextView
    private lateinit var dnsStatusView: TextView
    private lateinit var dnsEnableAction: TextView
    private lateinit var dnsDisableAction: TextView
    private lateinit var notificationAction: TextView
    private var pendingAdminRequest = false
    private lateinit var diagnosticText: TextView

    private var setupExpanded = false
    private var controlsExpanded = false
    private var diagnosticsExpanded = false
    private var manuallyOpenedSetup = false
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (::statusTitle.isInitialized) updateDashboard()
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = AgentStore(this)
        state = TrackingStatus(this)
        ledger = UsageLedger(this)
        appLedger = AppUsageLedger(this)
        appPolicies = AppPolicyStore(this)
        parentPin = ParentPin(this)
        pairingClient = ScreenGuardClient(store, this)
        window.statusBarColor = NAVY
        window.navigationBarColor = BACKGROUND
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        val scroll = ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            isFillViewport = true
        }
        val frame = FrameLayout(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (compactLayout) setPadding(dp(8), dp(10), dp(8), dp(16))
            else setPadding(dp(18), dp(22), dp(18), dp(36))
        }
        frame.addView(column, FrameLayout.LayoutParams(
            if (!compactLayout && resources.configuration.smallestScreenWidthDp >= 600) dp(620)
            else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ))
        scroll.addView(frame)
        setContentView(scroll)

        buildHeader(column)
        space(column, 16)
        buildStatus(column)
        space(column, 13)
        buildQuota(column)
        space(column, 13)
        buildHealth(column)
        space(column, 16)

        infoNotice = label("", 13f, NAVY).apply {
            background = rounded(Color.rgb(218, 243, 241), 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        column.addView(infoNotice, full(-2))
        space(column, 12)
        buildSetup(column)
        space(column, 10)
        buildControls(column)
        space(column, 10)
        buildDiagnostics(column)
        space(column, 18)
        column.addView(label("ScreenGuard " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")",
            12f, MUTED).apply { gravity = Gravity.CENTER })

        setupExpanded = store.loadToken() == null || !ledger.hasPermission() ||
            !state.trackingEnabled || !state.restrictionsEnabled || !accessibilityGranted()
        panels()
        updateDashboard()
        showParentNotificationIfPresent(intent)
    }

    private val compactLayout: Boolean
        get() = resources.configuration.let { CompactLayout.isCompact(it.screenWidthDp, it.screenHeightDp) }

    private fun buildHeader(root: LinearLayout) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(NAVY, 15)
            contentDescription = "ScreenGuard"
        }, LinearLayout.LayoutParams(dp(if (compactLayout) 38 else 50), dp(if (compactLayout) 38 else 50)))
        val names = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (compactLayout) 8 else 13), 0, 0, 0)
        }
        names.addView(label("ScreenGuard", if (compactLayout) 20f else 24f, NAVY, true))
        names.addView(label(
            if (store.child.isBlank()) Build.MODEL
            else "Tablette de ${store.child}  ·  ${Build.MODEL}",
            12f, MUTED
        ))
        if (compactLayout) header.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        else header.addView(names)
        root.addView(header)
    }

    private fun buildStatus(root: LinearLayout) {
        val c = card(NAVY)
        c.addView(label("ÉTAT DE LA PROTECTION", 11f, Color.rgb(166, 219, 215), true))
        space(c, 10)
        statusTitle = label("Analyse…", if (compactLayout) 21f else 25f, Color.WHITE, true)
        statusDescription = label("", 14f, Color.rgb(214, 228, 239))
        c.addView(statusTitle)
        space(c, 5)
        c.addView(statusDescription)
        space(c, 15)
        val chips = LinearLayout(this).apply {
            orientation = if (compactLayout) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        connectionChip = label("", 11f, Color.WHITE, true)
        protectionChip = label("", 11f, Color.WHITE, true)
        chips.addView(connectionChip, LinearLayout.LayoutParams(-2, -2))
        chips.addView(protectionChip, LinearLayout.LayoutParams(-2, -2).apply {
            if (compactLayout) topMargin = dp(5) else marginStart = dp(8)
        })
        c.addView(chips)
        root.addView(c, full(-2))
    }

    private fun buildQuota(root: LinearLayout) {
        val c = card(Color.WHITE)
        quotaTitle = label("", 12f, MUTED, true)
        quotaTitle.setText(R.string.quota_dashboard_global_title)
        c.addView(quotaTitle)
        space(c, 4)
        quotaFigure = label("—", if (compactLayout) 32f else 44f, NAVY, true)
        c.addView(quotaFigure)
        quotaNote = label("", 13f, MUTED)
        c.addView(quotaNote)
        groupQuotaPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        c.addView(groupQuotaPanel, full(-2))
        space(c, 17)
        c.addView(View(this).apply { setBackgroundColor(DIVIDER) },
            LinearLayout.LayoutParams(-1, dp(1)))
        space(c, 15)
        val row = LinearLayout(this).apply {
            orientation = if (compactLayout) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(label("TABLETTE AUJOURD'HUI", 10f, MUTED, true))
        space(left, 5)
        tabletFigure = label("—", 18f, NAVY, true)
        left.addView(tabletFigure)
        if (compactLayout) row.addView(left, full(-2))
        else row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        right.addView(label("DERNIÈRE SYNCHRO", 10f, MUTED, true))
        space(right, 5)
        syncFigure = label("—", 16f, NAVY, true)
        right.addView(syncFigure)
        if (compactLayout) {
            space(row, 8)
            row.addView(right, full(-2))
        } else row.addView(right, LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(row)
        c.addView(Button(this).apply {
            text = getString(R.string.child_ask_time)
            setOnClickListener { chooseTimeRequest() }
        }, full(-2))
        c.addView(Button(this).apply {
            text = getString(R.string.child_closed_apps)
            setOnClickListener { showClosedApps() }
        }, full(-2))
        c.addView(Button(this).apply {
            text = getString(R.string.local_history_title)
            setOnClickListener { showLocalHistory() }
        }, full(-2))
        root.addView(c, full(-2))
    }

    /** Read-only group meters. Rebuild only when a displayed value changes. */
    private fun renderGroupQuotas(view: GroupQuotaView) {
        if (lastGroupQuotaView == view) return
        lastGroupQuotaView = view
        groupQuotaPanel.removeAllViews()
        groupQuotaPanel.visibility = if (view.rows.isEmpty()) View.GONE else View.VISIBLE
        if (view.rows.isEmpty()) return
        space(groupQuotaPanel, 16)
        groupQuotaPanel.addView(View(this).apply { setBackgroundColor(DIVIDER) },
            LinearLayout.LayoutParams(-1, dp(1)))
        space(groupQuotaPanel, 12)
        groupQuotaPanel.addView(label("", 12f, MUTED, true).apply {
            setText(R.string.quota_dashboard_groups_title)
        })
        space(groupQuotaPanel, 4)
        groupQuotaPanel.addView(label("", 12f, MUTED).apply {
            setText(R.string.quota_dashboard_shared)
        })
        if (view.pass || view.globallyLocked) {
            space(groupQuotaPanel, 4)
            groupQuotaPanel.addView(label("", 12f, AMBER).apply {
                setText(if (view.pass) R.string.quota_dashboard_paused
                    else R.string.quota_dashboard_global_blocked)
            })
        }
        for (row in view.rows) {
            space(groupQuotaPanel, 12)
            val line = LinearLayout(this).apply {
                orientation = if (compactLayout) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (compactLayout) Gravity.START else Gravity.CENTER_VERTICAL
            }
            line.addView(label("", 15f, NAVY, true).apply {
                text = groupLabel(row.name, row.builtin)
            }, if (compactLayout) full(-2) else LinearLayout.LayoutParams(0, -2, 1f))
            val remaining = row.remainingSeconds
            val figure = when (remaining) {
                null -> "—"
                0L -> getString(R.string.quota_dashboard_spent)
                else -> remainingDuration(remaining)
            }
            line.addView(label("", 16f, when {
                row.quality != QuotaDashboard.Quality.CURRENT -> MUTED
                remaining == 0L -> RED
                else -> TEAL
            }, true).apply {
                text = figure
                gravity = if (compactLayout) Gravity.START else Gravity.END
                if (!compactLayout) setPadding(dp(10), 0, 0, 0)
            }, if (compactLayout) full(-2) else LinearLayout.LayoutParams(-2, -2))
            groupQuotaPanel.addView(line, full(-2))
            space(groupQuotaPanel, 4)
            groupQuotaPanel.addView(label("", 12f, MUTED).apply {
                text = getString(R.string.quota_dashboard_budget, minutes(row.budgetSeconds / 60L))
            })
            if (remaining != null && row.budgetSeconds > 0) {
                space(groupQuotaPanel, 4)
                groupQuotaPanel.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progress = ((row.budgetSeconds - remaining).coerceIn(0L, row.budgetSeconds) *
                        max / row.budgetSeconds).toInt()
                    progressTintList = ColorStateList.valueOf(if (remaining == 0L) RED else TEAL)
                    progressBackgroundTintList = ColorStateList.valueOf(DIVIDER)
                    contentDescription = getString(R.string.quota_dashboard_budget, minutes(row.budgetSeconds / 60L))
                }, full(6))
            }
            if (row.quality != QuotaDashboard.Quality.CURRENT) {
                space(groupQuotaPanel, 3)
                groupQuotaPanel.addView(label("", 12f, AMBER).apply {
                    setText(if (row.quality == QuotaDashboard.Quality.UNKNOWN)
                        R.string.quota_dashboard_waiting else R.string.quota_dashboard_estimate)
                })
            }
        }
    }

    private fun remainingDuration(value: Long): String =
        if (value in 1L..59L) getString(R.string.quota_dashboard_under_minute)
        else minutes(value / 60L)

    private fun groupLabel(name: String, builtin: String?): String =
        when (BuiltinGroupLabel.key(builtin, name)) {
            BuiltinGroupLabel.Key.GAMES -> getString(R.string.app_group_games)
            BuiltinGroupLabel.Key.BROWSERS -> getString(R.string.app_group_browsers)
            BuiltinGroupLabel.Key.TOOLS -> getString(R.string.app_group_tools)
            BuiltinGroupLabel.Key.SYSTEM -> getString(R.string.app_group_system)
            BuiltinGroupLabel.Key.BLOCKED -> getString(R.string.quota_dashboard_blocked)
            null -> name.ifBlank { getString(R.string.quota_dashboard_group) }
        }

    /** Time requests never grant time locally. Only an authenticated server reply can do so. */
    private fun chooseTimeRequest(preselectedGroup: String? = null) {
        val request = state.currentTimeRequest()
        if (request?.status == "pending") {
            AlertDialog.Builder(this).setMessage(getString(R.string.child_request_waiting))
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        if (!state.serviceRunning || store.loadToken() == null) {
            AlertDialog.Builder(this).setMessage(R.string.child_request_offline)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val policies = fr.sevenskies.screenguard.storage.AppPolicyStore(this)
        val weekday = java.time.LocalDate.now().dayOfWeek.value - 1
        val groups = policies.config()?.groups.orEmpty().filter {
            it.builtin != "blocked" && (it.dailyLimits[weekday] ?: 0) > 0
        }
        val names = listOf(getString(R.string.local_history_total)) + groups.map { groupLabel(it.name, it.builtin) }
        val ids = listOf<String?>(null) + groups.map { it.id }
        fun amount(group: String?) {
            val minutes = listOf(15, 30, 45, 60)
            AlertDialog.Builder(this).setTitle(R.string.child_ask_time)
                .setItems(minutes.map { "$it min" }.toTypedArray()) { _, index ->
                    val intent = Intent(this, TrackingService::class.java)
                        .setAction(TrackingService.ACTION_REQUEST_TIME).putExtra("minutes", minutes[index])
                    if (group != null) intent.putExtra("group_id", group)
                    runCatching { startService(intent) }.onSuccess {
                        android.widget.Toast.makeText(this, R.string.child_request_queued,
                            android.widget.Toast.LENGTH_LONG).show()
                    }.onFailure {
                        android.widget.Toast.makeText(this, R.string.child_request_offline,
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
        if (preselectedGroup != null && preselectedGroup in ids) amount(preselectedGroup)
        else AlertDialog.Builder(this).setTitle(R.string.child_ask_time)
            .setItems(names.toTypedArray()) { _, index -> amount(ids[index]) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun showClosedApps() {
        val policies = fr.sevenskies.screenguard.storage.AppPolicyStore(this)
        val cfg = policies.config()
        val appLedger = AppUsageLedger(this)
        val rows = if (cfg == null) emptyList() else policies.closedApps().mapNotNull { item ->
            val decision = fr.sevenskies.screenguard.enforcement.AppGroupPolicy.decide(
                cfg, item.app, appLedger.todayGroupSeconds(), policies.elsewhere(),
                passActive = state.passRemainingSeconds() > 0)
            if (decision.blocked) item to decision else null
        }
        if (rows.isEmpty()) {
            AlertDialog.Builder(this).setTitle(R.string.child_closed_apps)
                .setMessage(R.string.child_no_closed_apps)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.child_closed_apps)
            .setItems(rows.map { (item, decision) ->
                item.app.displayName + " — " + getString(when {
                    item.app.id in cfg!!.pending -> R.string.child_request_waiting
                    decision.reason == "group_limit" -> R.string.child_ask_time
                    else -> R.string.child_ask_app
                })
            }.toTypedArray()) { _, index ->
                val (item, decision) = rows[index]
                if (item.app.id in cfg!!.pending) {
                    android.widget.Toast.makeText(this, R.string.child_request_waiting,
                        android.widget.Toast.LENGTH_SHORT).show()
                } else if (decision.reason == "group_limit") chooseTimeRequest(decision.groupId)
                else AlertDialog.Builder(this).setTitle(item.app.displayName)
                    .setMessage(R.string.child_app_ask_instruction)
                    .setPositiveButton(R.string.child_ask_app) { _, _ ->
                        if (policies.queueApproval(item.app)) {
                            if (state.serviceRunning) runCatching {
                                startService(Intent(this, TrackingService::class.java)
                                    .setAction(TrackingService.ACTION_REQUEST_APP)
                                    .putExtra("app_id", item.app.id))
                            }
                            android.widget.Toast.makeText(this, R.string.child_request_queued,
                                android.widget.Toast.LENGTH_LONG).show()
                        }
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    /** Read-only view of existing local ledgers: no new access or upload. */
    private fun showLocalHistory() {
        val today = java.time.LocalDate.now()
        val snapshot = AppUsageLedger(this).snapshot()
        val groups = fr.sevenskies.screenguard.storage.AppPolicyStore(this).config()
            ?.groups.orEmpty().filter { it.builtin != "blocked" }
        val choices = mutableListOf(getString(R.string.local_history_total))
        val records = mutableListOf(ledger.usageSnapshot())
        groups.forEach { group ->
            choices.add(getString(R.string.local_history_group, groupLabel(group.name, group.builtin)))
            records.add(snapshot.groups.filter { it.groupId == group.id }
                .associate { it.date to it.seconds })
        }
        snapshot.apps.filter { it.date >= today.minusDays(6).toString() }
            .groupBy { it.app.id }.values.sortedByDescending { rows -> rows.sumOf { it.seconds } }
            .take(30).forEach { rows ->
                choices.add(getString(R.string.local_history_app, rows.last().app.displayName))
                records.add(rows.associate { it.date to it.seconds })
            }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        layout.addView(label(getString(R.string.local_history_explanation), 13f, MUTED))
        val picker = android.widget.Spinner(this)
        picker.adapter = android.widget.ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, choices)
        layout.addView(picker, full(-2))
        val bars = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(bars, full(-2))

        fun render(index: Int) {
            bars.removeAllViews()
            val days = fr.sevenskies.screenguard.usage.UsageHistory.lastSevenDays(records[index], today)
            val maxSeconds = days.mapNotNull { it.seconds }.maxOrNull()?.coerceAtLeast(1L) ?: 1L
            val dateFormat = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM",
                resources.configuration.locales[0])
            days.forEach { day ->
                val value = day.seconds?.let { minutes(it / 60L) } ?: "—"
                bars.addView(label(day.date.format(dateFormat) + "   " + value, 14f, NAVY))
                val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                bar.max = 100
                bar.progress = ((day.seconds ?: 0L).toDouble() / maxSeconds * 100)
                    .toInt().coerceIn(0, 100)
                bars.addView(bar, LinearLayout.LayoutParams(-1, dp(12)))
            }
        }
        picker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                render(position)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        render(0)
        val scroll = ScrollView(this).apply { addView(layout) }
        AlertDialog.Builder(this).setTitle(R.string.local_history_title).setView(scroll)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun buildHealth(root: LinearLayout) {
        val c = card(Color.WHITE)
        c.addView(label("État du système", 18f, NAVY, true))
        space(c, 12)
        serverHealth = healthRow(c, "Serveur")
        trackingHealth = healthRow(c, "Suivi du temps")
        guardHealth = healthRow(c, "Blocage des applications")
        settingsHealth = healthRow(c, "Réglages sensibles")
        dnsHealth = healthRow(c, "Filtrage DNS")
        root.addView(c, full(-2))
    }

    private fun healthRow(parent: LinearLayout, name: String): TextView {
        val line = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = if (compactLayout) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        line.addView(label(name, 14f, TEXT), if (compactLayout) full(-2)
            else LinearLayout.LayoutParams(0, -2, 1f))
        val status = label("…", 12f, MUTED, true).apply {
            gravity = if (compactLayout) Gravity.START else Gravity.END
            if (!compactLayout) maxLines = 2
        }
        line.addView(status, if (compactLayout) full(-2)
            else LinearLayout.LayoutParams(dp(174), -2))
        parent.addView(line)
        return status
    }

    private fun loc(message: String): String = ScreenGuardI18n.text(this, message)

    private fun openLanguageSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            inform("Sur Android 12, ScreenGuard utilise la langue du système.")
            return
        }
        runCatching {
            startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }.onFailure { inform("Réglages de langue indisponibles.") }
    }

    private fun buildSetup(root: LinearLayout) {
        setupToggle = section(root, "Configuration", "Association et autorisations") {
            setupExpanded = !setupExpanded
            manuallyOpenedSetup = true
            panels()
        }
        setupPanel = card(Color.WHITE)
        setupPanel.addView(action("Langue de l'application", false) {
            openLanguageSettings()
        }, full(48))
        space(setupPanel, 12)
        setupText = label("", 13f, MUTED)
        setupPanel.addView(setupText)
        pairingPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        space(pairingPanel, 12)
        pairingPanel.addView(label("SERVEUR", 11f, MUTED, true))
        serverAddress = EditText(this).apply {
            setSingleLine(true)
            textSize = 14f
            setTextColor(NAVY)
            setText(store.serverUrl)
            hint = "wss://example.org/ws"
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(BACKGROUND, 12)
        }
        pairingPanel.addView(serverAddress, full(-2))
        space(pairingPanel, 9)
        pairingPanel.addView(label("PROFIL", 11f, MUTED, true))
        profileNameInput = EditText(this).apply {
            setSingleLine(true)
            textSize = 14f
            setTextColor(NAVY)
            setText(store.child)
            hint = loc("Nom du profil enfant")
            filters = arrayOf(InputFilter.LengthFilter(64))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(BACKGROUND, 12)
        }
        pairingPanel.addView(profileNameInput, full(-2))
        space(pairingPanel, 9)
        pairingPanel.addView(action("Demander un code d'appairage", false) {
            if (store.loadToken() != null) {
                inform("Tablette déjà associée.")
            } else {
                val name = profileNameInput.text.toString().trim()
                if (name.isBlank()) {
                    profileNameInput.error = loc("Saisis un nom de profil.")
                } else {
                    pairingClient.pair(serverAddress.text.toString().trim(), name)
                }
            }
        }, full(48))
        setupPanel.addView(pairingPanel)
        space(setupPanel, 13)
        statsAction = action("Autoriser les statistiques", false) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        setupPanel.addView(statsAction, full(48))
        space(setupPanel, 8)
        accessAction = action("Autoriser l'accessibilité", false) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        setupPanel.addView(accessAction, full(48))
        space(setupPanel, 8)
        trackingAction = action("Démarrer / reprendre le suivi", false) { startTracking() }
        setupPanel.addView(trackingAction, full(48))
        space(setupPanel, 8)
        notificationAction = action("Autoriser les notifications", false) {
            if (AndroidCompat.notificationsEnabled(this)) {
                inform("✓ Notifications autorisées")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 12)
            } else {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        }
        setupPanel.addView(notificationAction, full(48))
        space(setupPanel, 8)
        restrictAction = action("Activer les restrictions", false) {
            requireParent {
                when {
                    store.loadToken() == null -> inform("Associe d'abord cette tablette.")
                    !ledger.hasPermission() || !state.trackingEnabled ->
                        inform("Autorise les statistiques et démarre le suivi.")
                    !accessibilityGranted() -> inform("Active ScreenGuard dans Accessibilité.")
                    else -> {
                        state.restrictionsEnabled = true
                        inform("Protection activée : les limites ScreenGuard s'appliquent.")
                    }
                }
            }
        }
        setupPanel.addView(restrictAction, full(48))
        space(setupPanel, 8)
        setupPanel.addView(label("FILTRAGE WEB (EXPÉRIMENTAL)", 11f, MUTED, true))
        space(setupPanel, 6)
        setupPanel.addView(label(
            "Le VPN DNS local applique les domaines interdits du serveur. Il ne bloque pas " +
                "les navigateurs qui utilisent leur propre DNS chiffré (DoH/DoT). " +
                "Il peut entrer en conflit avec un autre VPN.", 12f, MUTED
        ))
        space(setupPanel, 9)
        dnsStatusView = label("", 14f, NAVY, true)
        setupPanel.addView(dnsStatusView)
        space(setupPanel, 8)
        dnsEnableAction = action("Activer le filtrage DNS", false) {
            requireParent {
                if (DnsVpnService.isRunning) {
                    inform("Filtrage DNS déjà actif.")
                } else {
                    val permission = VpnService.prepare(this)
                    if (permission != null) {
                        @Suppress("DEPRECATION")
                        startActivityForResult(permission, 42)
                    } else {
                        startForegroundService(Intent(this, DnsVpnService::class.java)
                            .setAction(DnsVpnService.ACTION_START))
                        inform("Démarrage du VPN DNS demandé.")
                    }
                }
                updateDnsControls()
            }
        }
        setupPanel.addView(dnsEnableAction, full(48))
        space(setupPanel, 7)
        dnsDisableAction = action("Désactiver le filtrage DNS", false, true) {
            requireParent {
                // Intentional independent STOP, not a toggle based on a
                // potentially stale in-memory service flag.
                DnsVpnService.requestStop(this)
                runCatching {
                    startService(Intent(this, DnsVpnService::class.java)
                        .setAction(DnsVpnService.ACTION_STOP))
                }.onFailure {
                    // Preserve explicit parent choice even when Android rejects
                    // an on-demand service start from an activity.
                    stopService(Intent(this, DnsVpnService::class.java))
                }
                inform("Arrêt du filtrage DNS demandé ; le VPN doit disparaître.")
                updateDnsControls()
            }
        }
        setupPanel.addView(dnsDisableAction, full(48))
        space(setupPanel, 8)
        setupPanel.addView(label("PROTECTION DES RÉGLAGES", 11f, MUTED, true))
        space(setupPanel, 6)
        setupPanel.addView(label(
            "Wi-Fi, Bluetooth, son et affichage restent accessibles. " +
                "L'installation et la suppression des autres applications restent libres. " +
                "Les réglages permettant de désactiver ScreenGuard demandent le code parent.",
            12f, MUTED
        ))
        space(setupPanel, 9)
        sensitiveAction = action("Protéger les réglages sensibles", false) {
            requestSensitiveSettingsProtection()
        }
        setupPanel.addView(sensitiveAction, full(48))
        root.addView(setupPanel, full(-2))
    }

    private fun buildControls(root: LinearLayout) {
        controlToggle = section(root, "Actions parentales", "Test et commandes protégées") {
            controlsExpanded = !controlsExpanded
            panels()
        }
        controlPanel = card(Color.WHITE)
        controlPanel.addView(label(
            "Le code parent protège ces actions. Le test local n'affecte pas le quota.",
            13f, MUTED
        ))
        space(controlPanel, 12)
        controlPanel.addView(action("Tester le blocage 60 secondes", false) {
            beginTest()
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Définir / modifier le code parent", false) {
            if (parentPin.isConfigured()) changeParentPin()
            else requireParent { inform("Code parent créé : protection facultative disponible.") }
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Autoriser les réglages sensibles (15 min)", false) {
            if (!parentPin.isConfigured()) {
                inform("Crée d'abord un code parent.")
            } else {
                requireParent {
                    state.settingsAuthorizedUntilMillis = System.currentTimeMillis() + SensitiveSettingsPolicy.PARENT_ACCESS_MILLIS
                    inform("Réglages sensibles autorisés pendant 15 minutes.")
                }
            }
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Désactiver le filtre des réglages", false, true) {
            if (!parentPin.isConfigured()) inform("Code parent non configuré.")
            else requireParent {
                state.settingsGuardEnabled = false
                state.settingsAuthorizedUntilMillis = 0L
                inform("Filtrage des réglages désactivé. Le statut administrateur reste actif.")
            }
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Retirer le statut administrateur", false, true) {
            if (!parentPin.isConfigured()) inform("Code parent non configuré.")
            else requireParent {
                AlertDialog.Builder(this)
                    .setTitle(loc("Retirer la protection de désinstallation ?"))
                    .setMessage(loc("ScreenGuard pourra alors être désinstallé depuis Android."))
                    .setNegativeButton(loc("Annuler"), null)
                    .setPositiveButton(loc("Retirer")) { _, _ ->
                        val admin = deviceAdmin()
                        if (adminIsActive()) {
                            getSystemService(DevicePolicyManager::class.java)
                                .removeActiveAdmin(admin)
                        }
                        state.settingsGuardEnabled = false
                        state.settingsAuthorizedUntilMillis = 0L
                        inform("Statut administrateur retiré par le parent.")
                    }.show()
            }
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Annuler le test", false) {
            requireParent {
                state.testLockUntilMillis = 0L
                inform("Test annulé.")
            }
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Désactiver les restrictions", false, true) {
            requireParent {
                state.restrictionsEnabled = false
                state.testLockUntilMillis = 0L
                inform("Restrictions désactivées ; le suivi continue.")
            }
        }, full(48))
        space(controlPanel, 8)
        controlPanel.addView(action("Arrêter le suivi", false, true) {
            requireParent {
                AlertDialog.Builder(this)
                    .setTitle(loc("Arrêter le suivi ?"))
                    .setMessage(loc("Le comptage et le blocage seront interrompus."))
                    .setNegativeButton(loc("Annuler"), null)
                    .setPositiveButton(loc("Arrêter")) { _, _ ->
                        state.restrictionsEnabled = false
                        state.testLockUntilMillis = 0L
                        state.trackingEnabled = false
                        stopService(Intent(this, TrackingService::class.java))
                        inform("Suivi arrêté par le parent.")
                    }.show()
            }
        }, full(48))
        root.addView(controlPanel, full(-2))
    }

    private fun buildDiagnostics(root: LinearLayout) {
        diagnosticToggle = section(root, "Diagnostic avancé", "Services et horodatages") {
            diagnosticsExpanded = !diagnosticsExpanded
            panels()
        }
        diagnosticPanel = card(Color.WHITE)
        diagnosticText = label("", 12f, TEXT).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        diagnosticPanel.addView(diagnosticText)
        space(diagnosticPanel, 12)
        diagnosticPanel.addView(action("Copier le diagnostic", false) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(
                ClipData.newPlainText("ScreenGuard", diagnosticText.text)
            )
            inform("Diagnostic copié sans jeton ni code parent.")
        }, full(48))
        root.addView(diagnosticPanel, full(-2))
    }

    private fun section(parent: LinearLayout, title: String, help: String,
                        onclick: () -> Unit): TextView {
        val toggle = action(loc(title) + "  ⌄", false) { onclick() }
        parent.addView(toggle, full(46))
        parent.addView(label(help, 12f, MUTED).apply {
            setPadding(dp(9), 0, 0, 0)
        })
        space(parent, 7)
        return toggle
    }

    private fun panels() {
        setupPanel.visibility = if (setupExpanded) View.VISIBLE else View.GONE
        controlPanel.visibility = if (controlsExpanded) View.VISIBLE else View.GONE
        diagnosticPanel.visibility = if (diagnosticsExpanded) View.VISIBLE else View.GONE
        setupToggle.text = loc("Configuration") + "  " + if (setupExpanded) "⌃" else "⌄"
        controlToggle.text = loc("Actions parentales") + "  " + if (controlsExpanded) "⌃" else "⌄"
        diagnosticToggle.text = loc("Diagnostic avancé") + "  " + if (diagnosticsExpanded) "⌃" else "⌄"
    }

    private fun updateDnsControls() {
        if (!::dnsStatusView.isInitialized) return
        val mode = DnsVpnService.status(this)
        dnsStatusView.text = loc("Filtrage DNS : $mode")
        dnsStatusView.setTextColor(if (DnsVpnService.isRunning) TEAL else MUTED)
        if (::dnsEnableAction.isInitialized) {
            dnsEnableAction.isEnabled = !DnsVpnService.isRunning
            dnsEnableAction.alpha = if (dnsEnableAction.isEnabled) 1f else 0.45f
        }
        // Always permit explicit STOP, including stale/inconsistent VPN state.
        if (::dnsDisableAction.isInitialized) {
            dnsDisableAction.isEnabled = true
        }
    }

    private fun updateDashboard() {
        updateDnsControls()
        val now = System.currentTimeMillis()
        val paired = store.loadToken() != null
        val statsAllowed = ledger.hasPermission()
        val usedSeconds = ledger.todaySeconds()
        val policy = state.policyAt(usedSeconds)
        val syncAge = age(now, state.lastServerUpdateMillis)
        val sampleAge = age(now, state.lastCollectionMillis)
        val guardAge = age(now, state.lastGuardEvaluatedAt)
        val online = paired && syncAge < 90L
        val trackingOk = statsAllowed && sampleAge < 50L
        val accessAllowed = accessibilityGranted()
        val guardOk = accessAllowed && guardAge < 60L
        val restrictOn = state.restrictionsEnabled
        val ready = paired && trackingOk && guardOk && restrictOn
        val locked = policy.mode == EnforcementPolicy.Mode.LOCK
        val adminMissing = state.settingsGuardEnabled && !adminIsActive()

        val headline: String
        val subtitle: String
        when {
            adminMissing -> {
                headline = "Protection incomplète"
                subtitle = "Statut administrateur à réactiver dans ScreenGuard."
            }
            !paired -> {
                headline = "Configuration nécessaire"
                subtitle = "Associe la tablette à un profil ScreenGuard."
            }
            locked && guardOk && restrictOn -> {
                headline = "Temps d'écran terminé"
                subtitle = "Les applications de loisirs sont bloquées."
            }
            ready && !state.settingsGuardEnabled -> {
                headline = "Quota actif"
                subtitle = "Le filtre des réglages sensibles n'est pas activé."
            }
            !ready -> {
                headline = "Protection à vérifier"
                subtitle = "Une autorisation ou un service doit être réactivé."
            }
            !online -> {
                headline = "Protection locale active"
                subtitle = "Hors ligne : dernière limite connue appliquée."
            }
            policy.mode == EnforcementPolicy.Mode.UNKNOWN -> {
                headline = "En attente du quota"
                subtitle = "Le serveur n'a pas encore confirmé la limite du jour."
            }
            else -> {
                headline = "Protection active"
                subtitle = "Quota partagé et restrictions opérationnels."
            }
        }
        statusTitle.text = loc(headline)
        statusDescription.text = loc(subtitle)
        chip(connectionChip, if (online) "● Serveur actif" else "● Hors ligne", online)
        chip(protectionChip, when {
            adminMissing -> "● Admin inactif"
            locked && guardOk && restrictOn -> "● Bloqué"
            ready -> "● Protégé"
            else -> "● À vérifier"
        }, ready && !locked && !adminMissing)

        val today = LocalDate.now()
        val pass = state.passRemainingSeconds()
        val global = QuotaDashboard.global(state.dashboardReceipt(today), policy, LocalTime.now(), pass)
        quotaTitle.setText(when (global.kind) {
            QuotaDashboard.GlobalKind.WINDOW -> R.string.quota_dashboard_window_title
            QuotaDashboard.GlobalKind.PASS -> R.string.quota_dashboard_pass_title
            else -> R.string.quota_dashboard_global_title
        })
        quotaFigure.textSize = if (global.kind == QuotaDashboard.GlobalKind.UNLIMITED ||
            global.kind == QuotaDashboard.GlobalKind.BLOCKED) {
            if (compactLayout) 24f else 30f
        } else if (compactLayout) 32f else 44f
        quotaFigure.text = when (global.kind) {
            QuotaDashboard.GlobalKind.UNLIMITED -> getString(R.string.quota_dashboard_unlimited)
            QuotaDashboard.GlobalKind.BLOCKED -> getString(R.string.quota_dashboard_blocked)
            else -> global.seconds?.let(::remainingDuration) ?: "—"
        }
        quotaFigure.setTextColor(if (locked) RED else NAVY)
        val windowEnd = global.windowEnd?.format(DateTimeFormatter.ofPattern("HH:mm"))
        val quotaLabel = when (global.kind) {
            QuotaDashboard.GlobalKind.PASS -> getString(R.string.child_parent_pass)
            QuotaDashboard.GlobalKind.UNLIMITED -> getString(R.string.quota_dashboard_no_daily_limit)
            QuotaDashboard.GlobalKind.WINDOW -> getString(R.string.quota_dashboard_until, windowEnd ?: "—")
            QuotaDashboard.GlobalKind.BLOCKED -> if (state.parentLockActive())
                getString(R.string.quota_dashboard_parent_lock)
                else loc("Quota épuisé ou horaire terminé")
            QuotaDashboard.GlobalKind.UNKNOWN -> loc("Décision du jour indisponible")
            QuotaDashboard.GlobalKind.BUDGET -> listOfNotNull(
                loc(if (policy.mode == EnforcementPolicy.Mode.WARN)
                    "Le temps autorisé touche à sa fin" else "Temps restant sur PC et tablette"),
                windowEnd?.let { getString(R.string.quota_dashboard_until, it) }
            ).joinToString("\n")
        }
        val reading = appLedger.dashboardGroupReading(today)
        val groupRows = QuotaDashboard.groups(
            if (paired) appPolicies.config() else null, today, now,
            reading?.seconds, if (statsAllowed) reading?.checkpointMillis ?: 0L else 0L,
            appPolicies.elsewhereForDay(today), state.lastServerUpdateMillis
        )
        renderGroupQuotas(GroupQuotaView(groupRows, pass > 0L && !locked, locked))
        val requestLabel = state.currentTimeRequest()?.let {
            getString(when (it.status) {
                "pending" -> R.string.child_request_waiting
                "approved" -> R.string.child_request_approved
                else -> R.string.child_request_declined
            })
        }
        quotaNote.text = listOfNotNull(quotaLabel, requestLabel).joinToString("\n")
        tabletFigure.text = minutes(usedSeconds / 60L)
        syncFigure.text = if (online) ago(syncAge) else
            if (syncAge == Long.MAX_VALUE) "Jamais" else "Hors ligne · " + ago(syncAge)

        health(serverHealth, if (online) "● Connecté" else "● Hors ligne",
            online, if (online) GREEN else AMBER)
        health(trackingHealth, when {
            !statsAllowed -> "● Permission manquante"
            trackingOk -> "● Actif"
            else -> "● Suspendu"
        }, trackingOk, if (trackingOk) GREEN else RED)
        health(guardHealth, when {
            !restrictOn -> "● Désactivé"
            !accessAllowed -> "● Permission manquante"
            !guardOk -> "● Service inactif"
            locked -> "● Blocage actif"
            else -> "● Activé"
        }, guardOk && restrictOn, if (guardOk && restrictOn) GREEN else AMBER)
        val parentalSettingsOpen = now < state.settingsAuthorizedUntilMillis
        val settingsSummary = when {
            !parentPin.isConfigured() -> "● Code non défini"
            !state.settingsGuardEnabled -> "● Non activé"
            !adminIsActive() -> "● Admin retiré"
            !accessAllowed || !guardOk -> "● Accessibilité inactive"
            parentalSettingsOpen -> "● Parent autorisé"
            else -> "● Filtre activé"
        }
        health(settingsHealth, settingsSummary,
            state.settingsGuardEnabled && adminIsActive() && guardOk &&
                !parentalSettingsOpen,
            if (state.settingsGuardEnabled && adminIsActive() && guardOk &&
                !parentalSettingsOpen) GREEN else AMBER)
        val vpnRunning = DnsVpnService.isActive(this)
        health(dnsHealth, when {
            vpnRunning -> "● Actif (DNS)"
            DnsVpnService.isRunning -> "● Arrêt en cours"
            DnsVpnService.isOptedIn(this) -> "● Démarrage requis"
            else -> "● Désactivé"
        }, vpnRunning, if (vpnRunning) GREEN else AMBER)

        setupText.text = loc(if (paired)
            "✓ Appareil lié au profil ${store.child}. Aucun nouvel appairage nécessaire."
        else "Associe la tablette au profil de l'enfant.")
        pairingPanel.visibility = if (paired) View.GONE else View.VISIBLE
        statsAction.text = loc(if (statsAllowed) "✓ Statistiques autorisées" else
            "1 · Autoriser les statistiques")
        accessAction.text = loc(if (accessAllowed) "✓ Accessibilité autorisée" else
            "2 · Autoriser l'accessibilité")
        trackingAction.text = loc(if (trackingOk) "✓ Suivi actif" else
            "3 · Démarrer / reprendre le suivi")
        restrictAction.text = loc(if (restrictOn && guardOk) "✓ Restrictions activées" else
            "4 · Activer les restrictions")
        notificationAction.text = if (AndroidCompat.notificationsEnabled(this))
            loc("✓ Notifications autorisées") else loc("Autoriser les notifications")
        sensitiveAction.text = loc(when {
            adminMissing -> "⚠ Réactiver administrateur Android"
            !parentPin.isConfigured() -> "Code parent nécessaire avant activation"
            state.settingsGuardEnabled && adminIsActive() ->
                "✓ Réglages sensibles protégés"
            adminIsActive() -> "Activer le filtre des réglages sensibles"
            else -> "Activer la protection contre la désinstallation"
        })

        val testSeconds = ((state.testLockUntilMillis - now).coerceAtLeast(0L) + 999L) / 1000L
        diagnosticText.text = loc(buildString {
            appendLine("Profil : ${store.child}")
            appendLine("Appairage : ${if (paired) "OK" else "ABSENT"}")
            appendLine("Serveur : ${if (online) "CONNECTÉ" else "NON CONFIRMÉ"}")
            appendLine("Réponse quota : ${ago(syncAge)}")
            appendLine("Service suivi : ${state.serviceRunning}")
            appendLine("Dernier relevé : ${ago(sampleAge)}")
            appendLine("Utilisation applications : " +
                AppUsageLedger(this@MainActivity).diagnosticSummary())
            appendLine("Filtrage DNS : " +
                DnsVpnService.diagnosticSummary(this@MainActivity))
            appendLine("Accès statistiques : $statsAllowed")
            appendLine("Accessibilité : $accessAllowed")
            appendLine("Service accessibilité : ${state.accessibilityServiceConnected}")
            appendLine("Dernière évaluation : ${ago(guardAge)}")
            appendLine("Restrictions : $restrictOn")
            appendLine("Administrateur Android : ${adminIsActive()}")
            appendLine("Filtre réglages sensibles : ${state.settingsGuardEnabled}")
            appendLine("Dernier contrôle Paramètres : ${state.lastSettingsGuardDiagnostic}")
            appendLine("Contrôle Paramètres effectué : ${ago(age(now, state.lastSettingsGuardCheckedAt))}")
            appendLine("Accès temporaire aux réglages : ${if (now <
                state.settingsAuthorizedUntilMillis) "accordé" else "inactif"}")
            appendLine("Décision : ${policy.mode}")
            appendLine("Test local : ${if (testSeconds > 0L) "$testSeconds s" else "inactif"}")
            appendLine("Collecte de secours : ${ago(age(now, state.lastFallbackCollectionMillis))}")
            appendLine("Application : ${state.lastGuardPackage}")
            appendLine("Bloqueur : ${state.lastGuardReason}")
            appendLine("Santé : ${state.lastHealthIssue.ifEmpty { "OK" }}")
            append("Message : ${state.message}")
        })
        if (ready && setupExpanded && !manuallyOpenedSetup) {
            setupExpanded = false
            panels()
        }
    }

    private fun health(view: TextView, value: String, good: Boolean, color: Int) {
        view.text = loc(value)
        view.setTextColor(color)
    }

    private fun deviceAdmin(): ComponentName =
        ComponentName(this, ScreenGuardDeviceAdminReceiver::class.java)

    private fun adminIsActive(): Boolean =
        getSystemService(DevicePolicyManager::class.java).isAdminActive(deviceAdmin())

    /**
     * Security invariant: administrative protection is impossible to enable
     * before a PIN already exists AND is verified. No automatic PIN creation
     * is triggered by this button.
     */
    private fun requestSensitiveSettingsProtection() {
        if (!parentPin.isConfigured()) {
            inform("Définis d'abord ton code dans Actions parentales.")
            return
        }
        if (!accessibilityGranted() || !state.accessibilityServiceConnected) {
            inform("Le service d'accessibilité doit être activé avant cette protection.")
            return
        }
        requireParent {
            if (adminIsActive()) {
                state.settingsGuardEnabled = true
                state.settingsAuthorizedUntilMillis = 0L
                inform("Réglages ScreenGuard protégés. Wi-Fi et autres applications restent libres.")
            } else {
                pendingAdminRequest = true
                // Only lifecycle Device Administrator is requested, no wipe
                // or password policies. Android obtains explicit consent.
                state.settingsAuthorizedUntilMillis = System.currentTimeMillis() + SensitiveSettingsPolicy.PARENT_ACCESS_MILLIS
                val request = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, deviceAdmin())
                    putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        getString(R.string.device_admin_explanation))
                }
                @Suppress("DEPRECATION")
                startActivityForResult(request, 41)
            }
        }
    }

    @Deprecated("Android framework activity result, no AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42) {
            if (resultCode == Activity.RESULT_OK) {
                startForegroundService(Intent(this, DnsVpnService::class.java)
                    .setAction(DnsVpnService.ACTION_START))
                inform("Autorisation VPN accordée : démarrage du filtre DNS.")
            } else inform("Autorisation VPN refusée : filtrage non activé.")
            return
        }
        if (requestCode != 41 || !pendingAdminRequest) return
        pendingAdminRequest = false
        val activated = parentPin.isConfigured() && adminIsActive() &&
            accessibilityGranted()
        state.settingsGuardEnabled = activated
        state.settingsAuthorizedUntilMillis = 0L
        inform(if (activated)
            "Protection activée. Wi-Fi et gestion des autres applications restent libres."
        else "Statut administrateur non activé : aucun filtrage ajouté.")
        updateDashboard()
    }

    private fun startTracking() {
        when {
            store.loadToken() == null -> inform("Associe d'abord cette tablette.")
            !ledger.hasPermission() -> inform("Autorise les statistiques d'utilisation.")
            else -> {
                startForegroundService(
                    Intent(this, TrackingService::class.java)
                        .setAction(TrackingService.ACTION_START)
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 12)
                }
                inform("Suivi demandé, synchronisation automatique activée.")
            }
        }
    }

    private fun beginTest() {
        requireParent {
            val issue = when {
                !state.restrictionsEnabled -> "Active d'abord les restrictions."
                !accessibilityGranted() -> "Autorise le service d'accessibilité."
                !state.accessibilityServiceConnected -> "L'accessibilité ne répond pas."
                !state.trackingEnabled || !state.serviceRunning ->
                    "Démarre d'abord le suivi permanent."
                !ledger.hasPermission() -> "Autorise les statistiques d'utilisation."
                age(System.currentTimeMillis(), state.lastCollectionMillis) > 120L ->
                    "Le suivi est suspendu."
                else -> null
            }
            if (issue != null) {
                inform(issue)
                AlertDialog.Builder(this).setTitle(loc("Test indisponible"))
                    .setMessage(issue).setPositiveButton(loc("OK"), null).show()
            } else {
                state.testLockUntilMillis = System.currentTimeMillis() + 60_000L
                AlertDialog.Builder(this)
                    .setTitle(loc("Blocage activé pour 60 secondes"))
                    .setMessage(loc("Ouvre un jeu pour afficher le blocage. ") +
                        loc("Les applications essentielles restent accessibles. ") +
                        loc("Le quota du serveur ne change pas."))
                    .setNegativeButton(loc("Rester ici"), null)
                    .setPositiveButton(loc("Aller à l'accueil")) { _, _ ->
                        startActivity(Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.show()
                inform("Test local activé pour 60 secondes.")
            }
        }
    }

    private fun accessibilityGranted(): Boolean =
        getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any {
                it.resolveInfo.serviceInfo.packageName == packageName &&
                    it.resolveInfo.serviceInfo.name ==
                        GuardAccessibilityService::class.java.name
            }

    private fun pinField() = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        filters = arrayOf(InputFilter.LengthFilter(6))
        hint = loc("Code parent · 6 chiffres")
    }

    /**
     * Change the parent credential only after verifying the existing PIN.
     * A new random salt is generated; neither PIN is stored or logged.
     */
    private fun changeParentPin() {
        if (!parentPin.isConfigured()) {
            inform("Aucun code parent configuré. Active d'abord les restrictions.")
            return
        }
        val current = pinField().apply { hint = loc("Code parent actuel") }
        val replacement = pinField().apply { hint = loc("Nouveau code (6 chiffres)") }
        val confirmation = pinField().apply { hint = loc("Confirmer le nouveau code") }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(4))
            addView(current)
            addView(replacement)
            addView(confirmation)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(loc("Modifier le code parent"))
            .setMessage(loc("Le code actuel est obligatoire. Les restrictions restent actives."))
            .setView(fields)
            .setNegativeButton(loc("Annuler"), null)
            .setPositiveButton(loc("Enregistrer"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val old = current.text.toString()
                val next = replacement.text.toString()
                val confirm = confirmation.text.toString()
                when {
                    !ParentPin.isValid(next) -> {
                        replacement.error = loc("Le nouveau code doit contenir 6 chiffres.")
                    }
                    next != confirm -> {
                        confirmation.error = loc("Les codes ne correspondent pas.")
                    }
                    next == old -> {
                        replacement.error = loc("Choisis un nouveau code différent.")
                    }
                    else -> runCatching {
                        parentPin.changePin(old, next)
                    }.onSuccess { changed ->
                        if (changed) {
                            dialog.dismiss()
                            inform("Code parent modifié. Le nouveau code est déjà actif.")
                        } else {
                            current.error = loc("Code actuel incorrect ou temporairement bloqué.")
                            current.text.clear()
                        }
                    }.onFailure { error ->
                        inform("Impossible de modifier le code : ${error.message}")
                    }
                }
            }
        }
        dialog.show()
    }

    private fun requireParent(action: () -> Unit) {
        if (!parentPin.isConfigured()) {
            val first = pinField()
            val confirm = pinField().apply { hint = loc("Confirmer le code") }
            val group = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(8), dp(22), dp(8))
                addView(first)
                addView(confirm)
            }
            AlertDialog.Builder(this)
                .setTitle(loc("Créer le code parent"))
                .setMessage(loc("Choisis six chiffres distincts du code Android de l'enfant. ") +
                    loc("Ce code sera demandé pour arrêter la protection."))
                .setView(group)
                .setNegativeButton(loc("Annuler"), null)
                .setPositiveButton(loc("Enregistrer")) { _, _ ->
                    val p1 = first.text.toString()
                    if (!ParentPin.isValid(p1) || p1 != confirm.text.toString()) {
                        inform("Les deux codes doivent être identiques (six chiffres).")
                    } else {
                        runCatching {
                            parentPin.setNew(p1)
                            action()
                        }.onFailure { inform("Code parent : ${it.message}") }
                    }
                }.show()
        } else {
            val field = pinField()
            AlertDialog.Builder(this).setTitle(loc("Autorisation parentale"))
                .setMessage(loc("Saisis le code ScreenGuard."))
                .setView(field)
                .setNegativeButton(loc("Annuler"), null)
                .setPositiveButton(loc("Valider")) { _, _ ->
                    if (parentPin.verify(field.text.toString())) action()
                    else inform("Code incorrect ou temporairement bloqué.")
                }.show()
        }
    }

    override fun status(text: String) {
        runOnUiThread { if (::infoNotice.isInitialized) inform(text) }
    }
    private fun inform(message: String) {
        if (!::infoNotice.isInitialized) return
        infoNotice.text = loc(message)
        infoNotice.visibility = View.VISIBLE
    }
    override fun paired() {
        runOnUiThread {
            inform("Appairage accepté. Configure maintenant les autorisations.")
            updateDashboard()
        }
    }
    override fun remaining(minutes: Int, enforce: String) {
        status("Quota reçu : $minutes min · $enforce")
    }
    private fun showParentNotificationIfPresent(openIntent: Intent?) {
        if (openIntent == null ||
            !openIntent.hasExtra(EXTRA_PARENT_MESSAGE_BODY)) return
        val title = openIntent.getStringExtra(EXTRA_PARENT_MESSAGE_TITLE)
            ?.take(160)?.ifBlank { loc("Message du parent") }
            ?: loc("Message du parent")
        val body = openIntent.getStringExtra(EXTRA_PARENT_MESSAGE_BODY)
            ?.take(4096).orEmpty()
        // Consumed once; rotation must not re-open the same message.
        openIntent.removeExtra(EXTRA_PARENT_MESSAGE_TITLE)
        openIntent.removeExtra(EXTRA_PARENT_MESSAGE_BODY)
        if (body.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(loc("Fermer"), null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showParentNotificationIfPresent(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 12 && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            inform("Les notifications sont nécessaires pour afficher les messages parentaux.")
        }
        if (::notificationAction.isInitialized) updateDashboard()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }
    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }
    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        pairingClient.close()
        super.onDestroy()
    }

    private fun card(color: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = dp(if (compactLayout) 10 else 20)
        setPadding(padding, padding, padding, padding)
        background = rounded(color, if (compactLayout) 14 else 20)
        elevation = dp(2).toFloat()
    }

    private fun action(name: String, primary: Boolean, destructive: Boolean = false,
                       onClick: () -> Unit): TextView {
        val backgroundColor = when {
            primary -> TEAL
            destructive -> Color.rgb(255, 239, 239)
            else -> Color.rgb(234, 244, 247)
        }
        val foreground = when {
            primary -> Color.WHITE
            destructive -> RED
            else -> NAVY
        }
        return label(name, 14f, foreground, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
            if (compactLayout) minHeight = dp(48)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(if (primary) Color.WHITE else TEAL),
                rounded(backgroundColor, 13), null
            )
            setOnClickListener {
                runCatching { onClick() }.onFailure {
                    inform("Action impossible : ${it.message ?: it.javaClass.simpleName}")
                }
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: android.view.accessibility.AccessibilityNodeInfo
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
        }
    }

    private fun chip(view: TextView, name: String, good: Boolean) {
        view.text = loc(name)
        view.setTextColor(if (good) Color.rgb(183, 255, 229)
            else Color.rgb(255, 226, 180))
        view.background = rounded(if (good) Color.rgb(26, 83, 88)
            else Color.rgb(87, 75, 73), 20)
        view.setPadding(dp(10), dp(7), dp(10), dp(7))
    }

    private fun label(name: String, size: Float, color: Int,
                      bold: Boolean = false) = TextView(this).apply {
        text = loc(name)
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun full(height: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        if (height == -2 || (compactLayout && height in setOf(46, 48, 50, 52, 54)))
            ViewGroup.LayoutParams.WRAP_CONTENT else dp(height)
    )
    private fun space(parent: LinearLayout, height: Int) {
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(height)))
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun age(now: Long, epoch: Long): Long =
        if (epoch <= 0L) Long.MAX_VALUE
        else TimeUnit.MILLISECONDS.toSeconds((now - epoch).coerceAtLeast(0L))
    private fun ago(seconds: Long): String = when {
        seconds == Long.MAX_VALUE -> loc("jamais")
        seconds < 5L -> loc("à l'instant")
        seconds < 60L -> when (resources.configuration.locales[0].language) {
            "en" -> "${seconds}s ago"
            "pl" -> "${seconds} s temu"
            else -> loc("il y a ") + "${seconds} s"
        }
        seconds < 3_600L -> when (resources.configuration.locales[0].language) {
            "en" -> "${seconds / 60L}m ago"
            "pl" -> "${seconds / 60L} min temu"
            else -> loc("il y a ") + "${seconds / 60L} min"
        }
        else -> when (resources.configuration.locales[0].language) {
            "en" -> "${seconds / 3_600L}h ago"
            "pl" -> "${seconds / 3_600L} godz. temu"
            else -> loc("il y a ") + "${seconds / 3_600L} h"
        }
    }
    private fun minutes(value: Long): String =
        if (value < 60L) "$value min"
        else "${value / 60L} h ${(value % 60L).toString().padStart(2, '0')}"

    companion object {
        const val EXTRA_PARENT_MESSAGE_TITLE =
            "fr.sevenskies.screenguard.parent_message_title"
        const val EXTRA_PARENT_MESSAGE_BODY =
            "fr.sevenskies.screenguard.parent_message_body"

        private val NAVY = Color.rgb(24, 43, 65)
        private val TEAL = Color.rgb(9, 126, 122)
        private val BACKGROUND = Color.rgb(244, 247, 250)
        private val TEXT = Color.rgb(42, 55, 69)
        private val MUTED = Color.rgb(104, 120, 138)
        private val DIVIDER = Color.rgb(231, 236, 242)
        private val GREEN = Color.rgb(14, 121, 90)
        private val AMBER = Color.rgb(157, 103, 34)
        private val RED = Color.rgb(184, 47, 62)
    }
}
