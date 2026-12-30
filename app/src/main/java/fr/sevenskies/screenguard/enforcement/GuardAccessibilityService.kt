package fr.sevenskies.screenguard.enforcement

import fr.sevenskies.screenguard.compat.AndroidCompat
import fr.sevenskies.screenguard.compat.CompactLayout
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.app.KeyguardManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import fr.sevenskies.screenguard.R
import fr.sevenskies.screenguard.i18n.ScreenGuardI18n
import fr.sevenskies.screenguard.storage.AgentStore
import fr.sevenskies.screenguard.storage.AppPolicyStore
import fr.sevenskies.screenguard.usage.AppUsageLedger
import fr.sevenskies.screenguard.usage.AppCollectionPolicy
import fr.sevenskies.screenguard.storage.TrackingStatus
import fr.sevenskies.screenguard.security.ParentPin
import fr.sevenskies.screenguard.tracking.AgentDiagnostics
import fr.sevenskies.screenguard.tracking.ProtectionHealthReporter
import fr.sevenskies.screenguard.usage.UsageLedger
import fr.sevenskies.screenguard.usage.OverlayUsageGate

/**
 * Blocks nonessential foreground applications via TYPE_ACCESSIBILITY_OVERLAY.
 * Deliberately leaves system navigation, launcher, dialer, emergency and
 * settings reachable: this is app blocking, never a device/kiosk lock.
 */
class GuardAccessibilityService : AccessibilityService() {
    private fun loc(s: String): String = ScreenGuardI18n.text(this, s)
    private lateinit var state: TrackingStatus
    private lateinit var ledger: UsageLedger
    private lateinit var appPolicies: AppPolicyStore
    private lateinit var appLedger: AppUsageLedger
    private lateinit var windows: WindowManager
    private lateinit var power: PowerManager
    private lateinit var keyguard: KeyguardManager
    private val handler = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var currentPackage: String? = null
    private var lastWasLock = false
    private var appBlockStartedAt: Long = 0L
    private var appBlockPackage: String? = null
    private var lastDiagnostic: String? = null
    private var lastFallbackElapsed = 0L
    private var lastAppFallbackElapsed = 0L
    private var overlayKind: String? = null
    private var overlayAppReason: String? = null
    private var overlayAppId: String? = null
    private var quotaOverlayWasParentLock: Boolean? = null
    private var settingsActivity: String? = null
    private var lastSettingsEventElapsed = 0L
    private lateinit var parentPin: ParentPin
    private var wakeReceiverRegistered = false
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT ||
                intent?.action == Intent.ACTION_SCREEN_ON) reevaluate()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            reevaluate()
            if (overlayKind == "quota" || overlayKind == "app") {
                if (overlay?.isAttachedToWindow == true) OverlayUsageGate.confirm(this@GuardAccessibilityService)
                else OverlayUsageGate.end(this@GuardAccessibilityService)
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        state = TrackingStatus(this)
        ledger = UsageLedger(this)
        appPolicies = AppPolicyStore(this)
        appLedger = AppUsageLedger(this)
        parentPin = ParentPin(this)
        state.accessibilityServiceConnected = true
        AgentDiagnostics(this).record(AgentDiagnostics.Event.ACCESSIBILITY_CONNECTED)
        Log.i("ScreenGuardGuard", "Accessibility service connected")
        windows = getSystemService(WindowManager::class.java)
        power = getSystemService(PowerManager::class.java)
        keyguard = getSystemService(KeyguardManager::class.java)
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            notificationTimeout = 100
        }
        // React immediately to wake/unlock, with the existing poll as fallback.
        if (!wakeReceiverRegistered) {
            wakeReceiverRegistered = runCatching {
                AndroidCompat.registerWakeReceiver(this, wakeReceiver)
                true
            }.onFailure { Log.w("ScreenGuardGuard", "Wake receiver unavailable; using poll", it) }
                .getOrDefault(false)
        }
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Content updates are needed on One UI where a nested Settings page
        // can reuse SubSettings without generating a new window-state event.
        val pkg = event.packageName?.toString()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (pkg != "com.android.settings" &&
                pkg != "com.samsung.android.settings") return
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastSettingsEventElapsed < 350L) return
            lastSettingsEventElapsed = nowElapsed
        }
        if (pkg == "com.android.settings" || pkg == "com.samsung.android.settings") {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val activity = event.className?.toString()
                settingsActivity = if (
                    activity?.startsWith("com.android.settings") == true ||
                    activity?.startsWith("com.samsung.android.settings") == true
                ) activity else null
            }
        } else if (pkg != null && !isKeyboardPackage(pkg)) {
            settingsActivity = null
        }
        // When PIN entry opens the Samsung keyboard, the underlying protected
        // Settings activity is still visible; do not hide our overlay.
        if (overlayKind == "settings" && pkg != null &&
            (isKeyboardPackage(pkg) || pkg == packageName)) return
        if (!pkg.isNullOrEmpty() && pkg != packageName) currentPackage = pkg
        reevaluate()
    }

    private fun reevaluate() {
        if (!::state.isInitialized) return
        val now = System.currentTimeMillis()
        val rootPkg = rootInActiveWindow?.packageName?.toString()
        // Only a live, unlocked, unobstructed accessibility root can seed the
        // next application interval. A keyboard or our own overlay is not evidence.
        if (state.trackingEnabled && power.isInteractive && !keyguard.isKeyguardLocked &&
            overlayKind == null && !rootPkg.isNullOrBlank() && !isKeyboardPackage(rootPkg)) {
            AppUsageLedger.observeForeground(rootPkg, now)
        } else {
            AppUsageLedger.observeForeground(null)
        }
        // An Accessibility overlay may become the active root while the PIN
        // keyboard is displayed. Keep the parent prompt in front until
        // approval or the Home action, rather than clearing it every
        // second because we can no longer read the Settings toolbar.
        if (overlayKind == "settings" &&
            (rootPkg == packageName ||
                (rootPkg != null && isKeyboardPackage(rootPkg)))) {
            return
        }
        val candidatePkg = if (rootPkg == "com.android.settings" ||
            rootPkg == "com.samsung.android.settings") rootPkg else currentPackage
        // The flag and device administrator are independent: owning the admin
        // status alone is not evidence that Settings interception is enabled.
        val settingsPackage = candidatePkg == "com.android.settings" ||
            candidatePkg == "com.samsung.android.settings"
        val settingsGuard = state.settingsGuardEnabled && parentPin.isConfigured()
        val sensitive = settingsPackage && isSensitiveSettingsScreen(candidatePkg)
        if (settingsPackage) {
            val diagnosis = when {
                !state.settingsGuardEnabled -> "Filtre désactivé dans ScreenGuard"
                !parentPin.isConfigured() -> "Code parent absent : filtre non actif"
                now < state.settingsAuthorizedUntilMillis ->
                    "Dérogation parentale de 15 minutes toujours active"
                sensitive -> "Écran sensible reconnu par le filtre"
                else -> "Écran Samsung non reconnu comme sensible"
            }
            if (diagnosis != state.lastSettingsGuardDiagnostic ||
                now - state.lastSettingsGuardCheckedAt >= 5000L) {
                state.lastSettingsGuardDiagnostic = diagnosis
                state.lastSettingsGuardCheckedAt = now
                if (diagnosis == "Écran Samsung non reconnu comme sensible") {
                    Log.w("ScreenGuardGuard", diagnosis)
                }
            }
        }
        if (settingsGuard && power.isInteractive && !keyguard.isKeyguardLocked &&
            now >= state.settingsAuthorizedUntilMillis && sensitive) {
            publishDiagnostic("Réglages sensibles protégés", candidatePkg)
            showSettingsOverlay()
            return
        }
        if (overlayKind == "settings") hideOverlay()
        // Independent fallback checks: a fresh screen counter does not imply
        // a fresh application counter. Both reuse their one process-wide ledger
        // locks and persisted checkpoints; no second counter or duplicate upload.
        val nearPassExpiry = state.passRemainingSeconds() in 1L..15L
        val screenFallback = AppCollectionPolicy.fallbackNeeded(
            state.serviceRunning, now, state.lastCollectionMillis) || nearPassExpiry
        val appFallback = AppCollectionPolicy.fallbackNeeded(
            state.serviceRunning, now, appLedger.lastCheckpointMillis())
        val elapsed = SystemClock.elapsedRealtime()
        if (state.trackingEnabled && ledger.hasPermission() &&
            power.isInteractive && !keyguard.isKeyguardLocked) {
            if (screenFallback && elapsed - lastFallbackElapsed >=
                (if (nearPassExpiry) 1_000L else 10_000L)) {
                lastFallbackElapsed = elapsed
                val recovered = runCatching { ledger.collect() }.getOrDefault(false)
                if (recovered) {
                    state.lastCollectionMillis = System.currentTimeMillis()
                    state.lastFallbackCollectionMillis = state.lastCollectionMillis
                }
            }
            if (appFallback && elapsed - lastAppFallbackElapsed >= 10_000L) {
                lastAppFallbackElapsed = elapsed
                runCatching {
                    appLedger.collect(appPolicies.config() ?: AppGroupPolicy.Config(
                        emptyList(), null, emptySet()))
                }.onFailure { Log.w("ScreenGuardApps", "Fallback app sample unavailable", it) }
            }
        }
        // Known global/group locks must not disappear merely because collection
        // failed. Do not invent elapsed time or a restriction from unknown usage.
        val decisionAt = System.currentTimeMillis()
        val mode = state.policyAt(ledger.todaySeconds()).mode
        val usageFresh = AppCollectionPolicy.fresh(decisionAt, state.lastCollectionMillis)
        val appFresh = AppCollectionPolicy.fresh(decisionAt, appLedger.lastCheckpointMillis())
        val reason = when {
            !state.restrictionsEnabled -> "Restrictions non activées"
            !state.trackingEnabled -> "Suivi désactivé"
            !ledger.hasPermission() -> "Statistiques d'utilisation non autorisées"
            !power.isInteractive -> "Écran éteint"
            keyguard.isKeyguardLocked -> "Tablette verrouillée"
            else -> null
        }
        ProtectionHealthReporter.check(this, state, ledger.hasPermission())
        if (reason != null) {
            publishDiagnostic(reason, currentPackage)
            hideOverlay()
            return
        }

        // When the underlying app changes while the overlay exists, the root
        // window may remain that app; the accessibility overlay is not part
        // of the app's accessible hierarchy.
        val rootPackage = rootInActiveWindow?.packageName?.toString()
        if (!rootPackage.isNullOrBlank() && rootPackage != packageName) {
            currentPackage = rootPackage
        }
        val pkg = currentPackage ?: run {
            publishDiagnostic("Application au premier plan non détectée", null)
            hideOverlay()
            return
        }
        val locallyTestLocked = usageFresh && decisionAt < state.testLockUntilMillis
        val essential = isEssentialPackage(pkg)
        // The recorded same-day totals are a lower bound when stale. Explicit
        // denials/approvals and an already exhausted group remain enforceable.
        // Missing minutes are never fabricated to infer a new timed restriction.
        val appPolicy = if (!essential && state.restrictionsEnabled) {
            val config = appPolicies.config()
            if (config != null) {
                val app = appLedger.info(pkg)
                if (app.id.isNotBlank()) AppGroupPolicy.decide(
                    config, app, appLedger.todayGroupSeconds(), appPolicies.elsewhere(),
                    passActive = state.passRemainingSeconds() > 0)
                else null
            } else null
        } else null
        val appDenied = appPolicy?.blocked == true
        // Linux can terminate a process; Android cannot terminate arbitrary apps.
        // Give an exhausted time-limit 10 seconds, then cover only that app
        // with an Accessibility overlay. Approvals/blocked-group take effect now.
        if (appDenied && appBlockPackage != pkg) {
            appBlockPackage = pkg
            appBlockStartedAt = now
            if (appPolicy?.reason == "group_limit") {
                Toast.makeText(this,
                    loc("Quota de cette application épuisé : blocage dans 10 secondes."),
                    Toast.LENGTH_LONG).show()
            }
        } else if (!appDenied) {
            appBlockPackage = null
            appBlockStartedAt = 0L
        }
        val appGrace = appPolicy?.reason == "group_limit" &&
            (now - appBlockStartedAt < 10_000L)
        val blockApp = appDenied && !appGrace
        val block = ForegroundBlockPolicy.shouldBlock(essential, mode, locallyTestLocked, blockApp)
        val diagnosis = when {
            isEssentialPackage(pkg) -> "Application protégée : $pkg"
            locallyTestLocked -> if (block) "TEST : blocage demandé pour $pkg"
                else "TEST : application ignorée"
            mode == EnforcementPolicy.Mode.LOCK -> "Quota épuisé : blocage demandé pour $pkg"
            blockApp -> "Limite applicative : blocage demandé pour $pkg"
            appGrace -> "Limite applicative : fermeture dans 10 secondes pour $pkg"
            !ForegroundBlockPolicy.collectionAllowsEvaluation(usageFresh, mode) ->
                "Compteur écran indisponible, vérifier le suivi Android"
            !appFresh -> "Compteur applications indisponible, vérifier le suivi Android"
            else -> "Quota autorisé pour $pkg"
        }
        publishDiagnostic(diagnosis, pkg)
        if (block != lastWasLock) {
            Log.i("ScreenGuardGuard", if (block) "Application blocked by active quota policy"
                else "Application access restored or essential app opened")
            lastWasLock = block
        }
        if (block) {
            if (blockApp && mode != EnforcementPolicy.Mode.LOCK && !locallyTestLocked) {
                val app = appLedger.info(pkg)
                val reason = appPolicy?.reason ?: "group_limit"
                appPolicies.noteClosed(app, reason)
                showAppOverlay(reason, app)
            } else showOverlay()
        } else hideOverlay()
    }

    private fun isKeyboardPackage(pkg: String): Boolean =
        pkg.contains("inputmethod") || pkg.contains("honeyboard") ||
            pkg.contains("keyboard") || pkg == "com.google.android.inputmethod.latin"

    private fun isSensitiveSettingsScreen(pkg: String?): Boolean {
        if (pkg != "com.android.settings" && pkg != "com.samsung.android.settings")
            return false
        val toolbarTitle = readSettingsToolbarTitle(rootInActiveWindow)
        val isAppInfo = SensitiveSettingsPolicy.isAppDetails(settingsActivity, toolbarTitle)
        val ownAppInfo = isAppInfo && hasOwnAppLabelOnDetails(rootInActiveWindow)
        return SensitiveSettingsPolicy.shouldRequireParent(
            pkg, settingsActivity, toolbarTitle, ownAppInfo
        )
    }

    /**
     * Inspect only the header of a per-application details screen, not the
     * installed-applications list. Other app detail screens stay available.
     * An OEM may change its accessibility hierarchy: unknown screens are
     * left accessible rather than preventing ordinary installations.
     */
    private fun hasOwnAppLabelOnDetails(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        val displayName = "ScreenGuard"
        while (queue.isNotEmpty() && visited++ < 65) {
            val node = queue.removeFirst()
            val label = node.text?.toString()?.trim()
            val description = node.contentDescription?.toString()?.trim()
            if (label == displayName || description == displayName) return true
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return false
    }

    /**
     * Only read the top toolbar title, never editable fields, lists,
     * notifications, Wi-Fi network names or personal data in Settings.
     * Settings OEM changes may leave the title undetected; this blocker is
     * an additional deterrent, not an enterprise-managed restriction.
     */
    private fun readSettingsToolbarTitle(root: AccessibilityNodeInfo?): String? {
        if (root == null) return null
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 100) {
            val node = queue.removeFirst()
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val inHeader = bounds.top >= 0 &&
                bounds.top < resources.displayMetrics.heightPixels * 0.30f
            val isTitle = id.contains("action_bar_title") ||
                id.contains("toolbar_title") ||
                id.contains("collapsing_toolbar_title") ||
                id.contains("expanded_title") ||
                (id.endsWith(":id/title") && inHeader)
            val samsungAdminHeading = inHeader &&
                SensitiveSettingsPolicy.isDeviceAdminTitle(node.text?.toString())
            if (isTitle || samsungAdminHeading) {
                val title = node.text?.toString()
                    ?: node.contentDescription?.toString()
                if (!title.isNullOrBlank()) return title
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return null
    }

    private val compactLayout: Boolean
        get() = resources.configuration.let { CompactLayout.isCompact(it.screenWidthDp, it.screenHeightDp) }

    // Keep an opaque, full-window blocking surface even when the controls
    // need to scroll (including when the keyboard reduces the available height).
    private fun overlaySurface(content: LinearLayout, color: Int): View =
        if (!compactLayout) content else ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(color)
            addView(content, android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

    private fun showSettingsOverlay() {
        if (overlayKind == "settings" && overlay != null) return
        hideOverlay()
        val scale = resources.displayMetrics.density
        val padding = ((if (compactLayout) 12 else 24) * scale).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(Color.rgb(18, 30, 49))
        }
        content.addView(TextView(this).apply {
            text = loc("Réglage protégé")
            textSize = if (compactLayout) 22f else 27f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        })
        content.addView(TextView(this).apply {
            text = loc("Ce réglage peut modifier la protection ScreenGuard. ") +
                loc("Le code parent autorise les réglages sensibles pendant 15 minutes.")
            textSize = if (compactLayout) 15f else 17f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, padding / 2, 0, padding)
        })
        val pin = EditText(this).apply {
            hint = loc("Code parent (6 chiffres)")
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
            isSingleLine = true
        }
        content.addView(pin, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT
        ))
        val message = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.rgb(255, 193, 180))
            setPadding(0, padding / 3, 0, padding / 3)
        }
        content.addView(message)
        content.addView(Button(this).apply {
            text = loc("Déverrouiller 15 minutes")
            setOnClickListener {
                val accepted = parentPin.verify(pin.text.toString())
                pin.text?.clear()
                if (accepted) {
                    state.settingsAuthorizedUntilMillis = System.currentTimeMillis() +
                        SensitiveSettingsPolicy.PARENT_ACCESS_MILLIS
                    hideOverlay()
                    reevaluate()
                } else {
                    message.text = loc("Code incorrect ou temporairement bloqué.")
                }
            }
        })
        content.addView(Button(this).apply {
            text = loc("Retour à l'accueil")
            setOnClickListener {
                performGlobalAction(GLOBAL_ACTION_HOME)
                hideOverlay()
            }
        })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            title = "ScreenGuard - autorisation parentale"
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        val surface = overlaySurface(content, Color.rgb(18, 30, 49))
        runCatching {
            windows.addView(surface, params)
            overlay = surface
            overlayKind = "settings"
        }.onFailure {
            state.message = "Protection des paramètres indisponible : " +
                it.javaClass.simpleName
            Log.e("ScreenGuardGuard", "Settings overlay impossible", it)
        }
    }

    private fun publishDiagnostic(reason: String, pkg: String?) {
        // Persist a heartbeat even when the reason is unchanged: parent
        // diagnostics can detect a disabled or dead accessibility service.
        val now = System.currentTimeMillis()
        if (reason == lastDiagnostic && now - state.lastGuardEvaluatedAt < 20_000L) return
        val changed = reason != lastDiagnostic
        lastDiagnostic = reason
        state.lastGuardReason = reason
        state.lastGuardPackage = pkg ?: "aucune"
        state.lastGuardEvaluatedAt = now
        if (changed) Log.i("ScreenGuardGuard", reason)
    }

    private fun isEssentialPackage(pkg: String): Boolean {
        if (pkg == packageName) return true
        if (pkg in ESSENTIAL_PACKAGES) return true
        // Resolve any user-selected HOME app, not only Samsung's default.
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = packageManager.resolveActivity(
            home, PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
        return pkg == resolved
    }

    private fun showAppOverlay(reason: String, app: AppGroupPolicy.App) {
        val pending = app.id in (appPolicies.config()?.pending ?: emptySet())
        val displayReason = if (pending) "pending" else reason
        if (overlayKind == "app" && overlay != null && overlayAppReason == displayReason &&
            overlayAppId == app.id) return
        hideOverlay()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val padding = if (compactLayout) (12 * resources.displayMetrics.density).toInt() else 36
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(Color.rgb(18, 26, 42))
        }
        content.addView(TextView(this).apply {
            text = loc("Application protégée")
            textSize = if (compactLayout) 22f else 27f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        content.addView(TextView(this).apply {
            text = when (reason) {
                "approval_required" -> getString(if (pending) R.string.child_request_waiting else R.string.child_app_ask_instruction)
                "parent_denied" -> loc("Cette application est bloquée par les parents.")
                else -> loc("Le temps autorisé pour cette application est terminé.")
            }
            textSize = if (compactLayout) 15f else 17f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, if (compactLayout) 10 else 22, 0, if (compactLayout) 14 else 30)
        })
        if (reason != "group_limit" && !pending) content.addView(Button(this).apply {
            text = getString(R.string.child_ask_app)
            setOnClickListener {
                if (appPolicies.queueApproval(app)) {
                    isEnabled = false
                    text = getString(R.string.child_request_queued)
                    runCatching {
                        startService(Intent(this@GuardAccessibilityService, fr.sevenskies.screenguard.tracking.TrackingService::class.java)
                            .setAction(fr.sevenskies.screenguard.tracking.TrackingService.ACTION_REQUEST_APP)
                            .putExtra("app_id", app.id))
                    }
                }
            }
        })
        content.addView(Button(this).apply {
            text = loc("Retour à l'accueil")
            setOnClickListener {
                performGlobalAction(GLOBAL_ACTION_HOME)
                hideOverlay()
            }
        })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER; title = "ScreenGuard - application restreinte" }
        val surface = overlaySurface(content, Color.rgb(18, 26, 42))
        runCatching {
            windows.addView(surface, params)
            overlay = surface
            overlayKind = "app"
            overlayAppReason = displayReason
            overlayAppId = app.id
            OverlayUsageGate.begin(this)
        }.onFailure {
            Log.e("ScreenGuardGuard", "App overlay unavailable", it)
        }
    }

    private fun showOverlay() {
        val parentLocked = state.parentLockActive()
        if (overlayKind == "quota" && overlay != null &&
            quotaOverlayWasParentLock == parentLocked) return
        hideOverlay()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val padding = if (compactLayout) (12 * resources.displayMetrics.density).toInt() else 36
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(Color.rgb(18, 26, 42))
        }
        val heading = TextView(this).apply {
            text = if (parentLocked) loc("Verrouillé par un parent")
                else loc("Temps d'écran terminé")
            textSize = if (compactLayout) 22f else 27f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val description = TextView(this).apply {
            text = if (parentLocked) {
                loc("Les applications sont temporairement suspendues. Le temps restant est conservé.")
            } else {
                loc("Le quota ou la plage horaire du profil ") +
                    AgentStore(this@GuardAccessibilityService).child +
                    loc(" sont épuisés. ") +
                    loc("Les applications restent fermées jusqu'à autorisation.")
            }
            textSize = if (compactLayout) 15f else 17f
            gravity = Gravity.CENTER
            setPadding(0, if (compactLayout) 10 else 22, 0, if (compactLayout) 14 else 30)
            setTextColor(Color.WHITE)
        }
        val home = Button(this).apply {
            text = loc("Retour à l'accueil")
            setOnClickListener {
                performGlobalAction(GLOBAL_ACTION_HOME)
                hideOverlay()
            }
        }
        content.addView(heading)
        content.addView(description)
        content.addView(home)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER; title = "ScreenGuard - blocage applications" }
        val surface = overlaySurface(content, Color.rgb(18, 26, 42))
        runCatching {
            windows.addView(surface, params)
            overlay = surface
            overlayKind = "quota"
            quotaOverlayWasParentLock = parentLocked
            OverlayUsageGate.begin(this)
        }.onFailure {
            val reason = "Impossible d'afficher le blocage : " + it.javaClass.simpleName
            state.message = reason
            publishDiagnostic(reason, currentPackage)
            Log.e("ScreenGuardGuard", reason, it)
        }
    }

    private fun hideOverlay() {
        val view = overlay ?: return
        val wasUsageBlock = overlayKind == "quota" || overlayKind == "app"
        overlay = null
        overlayKind = null
        overlayAppReason = null
        overlayAppId = null
        quotaOverlayWasParentLock = null
        runCatching { windows.removeView(view) }
        if (wasUsageBlock) OverlayUsageGate.end(this)
    }

    override fun onInterrupt() {
        AppUsageLedger.observeForeground(null)
        hideOverlay()
    }

    override fun onDestroy() {
        AppUsageLedger.observeForeground(null)
        AgentDiagnostics(this).record(AgentDiagnostics.Event.ACCESSIBILITY_STOPPED)
        if (::state.isInitialized) {
            state.accessibilityServiceConnected = false
            state.lastGuardReason = "Service d'accessibilité arrêté"
        }
        handler.removeCallbacks(poll)
        if (wakeReceiverRegistered) {
            unregisterReceiver(wakeReceiver)
            wakeReceiverRegistered = false
        }
        hideOverlay()
        super.onDestroy()
    }

    companion object {
        private val ESSENTIAL_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.settings",
            "com.samsung.android.settings",
            "com.sec.android.app.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.android.phone",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.google.android.dialer",
            "com.android.emergency",
            "com.samsung.android.emergency",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.samsung.android.app.telephonyui"
        )
    }
}
