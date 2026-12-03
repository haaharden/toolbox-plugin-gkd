package com.self.gkd.runtime

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.self.gkd.data.GkdRepository
import com.self.gkd.data.GkdRuleInputs
import com.self.gkd.engine.GkdSelector
import com.self.gkd.engine.GkdSelectorMatcher
import com.self.gkd.engine.GkdSelectorParser
import com.self.gkd.engine.GkdSubscriptionParser
import com.self.gkd.engine.NodeAdapter
import com.self.gkd.engine.QueryResult
import com.self.gkd.model.CUSTOM_RULES_SUB_ID
import com.self.gkd.model.GkdGlobalGroupAppRule
import com.self.gkd.model.GkdGroupPolicy
import com.self.gkd.model.GkdIntRangeFilter
import com.self.gkd.model.GkdOverrideKeys
import com.self.gkd.model.GkdRawApp
import com.self.gkd.model.GkdRawGroup
import com.self.gkd.model.GkdRawRule
import com.self.gkd.model.GkdRawSubscription
import com.self.gkd.model.GkdRulePosition
import com.self.gkd.model.GkdSettings
import com.self.gkd.model.GkdStringSetFilter
import com.self.gkd.model.GkdTriggerLog
import com.self.toolbox.pluginapi.HostAccessibilityBridge
import com.self.toolbox.pluginapi.HostAccessibilityConnectionListener
import com.self.toolbox.pluginapi.HostAccessibilityEventListener
import com.self.toolbox.pluginapi.HostComponentBridge
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class GkdEngineStatus(
    val running: Boolean = false,
    val currentPackage: String = "",
    val currentActivity: String = "",
    val compiledAppCount: Int = 0,
    val compiledRuleCount: Int = 0,
    val lastSkipSummary: String = "",
)

data class RuleValidationReport(
    val validGroupCount: Int,
    val validRuleCount: Int,
    val skippedRuleCount: Int,
    val warnings: List<String>,
)

class GkdRuleEngine(private val app: Application, private val repository: GkdRepository) {
    private val lifecycleLock = Any()
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val mutableStatus = MutableStateFlow(GkdEngineStatus())
    val status: StateFlow<GkdEngineStatus> = mutableStatus.asStateFlow()

    @Volatile private var active: Worker? = null

    fun start() = synchronized(lifecycleLock) {
        if (active != null) return@synchronized
        val worker = Worker()
        active = worker
        mutableStatus.value = GkdEngineStatus(running = true)
        HostAccessibilityBridge.registerConnectionListener(OWNER, worker.connectionListener)
        HostAccessibilityBridge.registerEventListener(OWNER, worker.listener)
        worker.start()
    }

    fun stop() = synchronized(lifecycleLock) {
        val worker = active ?: return@synchronized
        active = null
        HostAccessibilityBridge.unregisterOwnedBy(OWNER)
        worker.stop()
        mutableStatus.update { it.copy(running = false, currentPackage = "", currentActivity = "") }
    }

    fun rebuildRuleIndex() {
        active?.requestRebuild()
    }

    private inner class Worker {
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private val events = Channel<AccessibilityTriggerEvent>(Channel.CONFLATED)
        private val windowTransitions = ConcurrentLinkedQueue<AccessibilityTriggerEvent>()
        private val latestWindow = AtomicReference<AccessibilityTriggerEvent?>()
        private var processedWindow: AccessibilityTriggerEvent? = null
        private var service: AccessibilityService? = null
        private var foreground = GkdForeground()
        private var compiledInputs: GkdRuleInputs? = null
        private var index = CompiledRuleIndex()
        private val state = GkdRuleState()
        private val pending = mutableMapOf<GkdRuleIdentity, PendingAction>()
        private val registeredActivities = lru<Pair<String, String>, Boolean>(512)
        private val appKinds = lru<String, AppKind>(256)
        private val appLabels = lru<String, String>(256)
        private val routedRules = lru<String, List<CompiledRule>>(128)
        private val versions = lru<String, InstalledVersionEntry>(128)
        private val launcherIds by lazy(LazyThreadSafetyMode.NONE) {
            runCatching {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                app.packageManager.queryIntentActivities(intent, 0).mapNotNull { it.activityInfo?.packageName }.toSet()
            }.getOrNull()
        }

        val listener = HostAccessibilityEventListener { service, event ->
            val type = event.eventType
            if (type !in TRIGGER_TYPES || service !== HostAccessibilityBridge.service) return@HostAccessibilityEventListener
            val snapshot = AccessibilityTriggerEvent(
                type, event.packageName?.toString().orEmpty(), event.className?.toString().orEmpty(), event.eventTime, event.windowId,
            )
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                recordTransition(snapshot)
            } else events.trySend(snapshot)
        }

        val connectionListener = object : HostAccessibilityConnectionListener {
            override fun onServiceConnected(service: AccessibilityService) = recordConnectionChange()
            override fun onServiceDisconnected() = recordConnectionChange()
        }

        private fun recordConnectionChange() {
            recordTransition(AccessibilityTriggerEvent(CONNECTION_CHANGED, "", "", SystemClock.uptimeMillis()))
        }

        private fun recordTransition(snapshot: AccessibilityTriggerEvent) {
            // Preserve every transition and invalidate actions before waking the evaluator.
            latestWindow.set(snapshot)
            windowTransitions.add(snapshot)
            events.trySend(snapshot)
        }

        fun start() {
            scope.launch {
                repository.ruleInputs.collect { refreshIndex(it) }
            }
            scope.launch { consumeEvents() }
        }

        fun stop() {
            events.close()
            scope.cancel()
        }

        fun requestRebuild() {
            scope.launch { refreshIndex(repository.ruleInputs.value, force = true) }
        }

        private fun refreshIndex(inputs: GkdRuleInputs, force: Boolean = false) {
            val previous = compiledInputs
            if (previous === inputs && !force) return
            if (force || previous == null || previous.metas !== inputs.metas || previous.subscriptions !== inputs.subscriptions ||
                previous.settings.groupOverrides != inputs.settings.groupOverrides
            ) {
                index = compileRules(inputs)
                routedRules.clear()
                pending.clear()
                publish { it.copy(compiledAppCount = index.byAppId.size, compiledRuleCount = index.ruleCount) }
            }
            compiledInputs = inputs
        }

        private suspend fun consumeEvents() {
            var last: AccessibilityTriggerEvent? = null
            var retryAt = Long.MAX_VALUE
            while (true) {
                scope.coroutineContext.ensureActive()
                val event = if (retryAt == Long.MAX_VALUE) {
                    events.receiveCatching().getOrNull() ?: break
                } else {
                    val waitMs = retryAt - SystemClock.uptimeMillis()
                    events.tryReceive().getOrNull() ?: if (waitMs <= 0) last else {
                        withTimeoutOrNull(waitMs) { events.receiveCatching().getOrNull() } ?: last
                    }
                } ?: break
                last = event
                retryAt = try {
                    evaluate(event)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(OWNER, "GKD rule evaluation failed", failure)
                    Long.MAX_VALUE
                }
            }
        }

        private suspend fun evaluate(event: AccessibilityTriggerEvent): Long {
            val currentService = HostAccessibilityBridge.service
            if (currentService !== service) {
                service = currentService
                moveForeground(GkdForeground())
            }
            val activeRoot = currentService?.let(::readRoot)
            reconcileWindow(activeRoot)
            while (true) {
                val transition = windowTransitions.poll() ?: break
                when (transition.type) {
                    CONNECTION_CHANGED -> {
                        moveForeground(GkdForeground())
                        reconcileWindow(activeRoot)
                    }
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                        val pkg = foreground.packageName
                        if (activeRoot != null && transition.packageName == pkg &&
                            transition.windowId >= 0 && transition.windowId == foreground.currentWindowId &&
                            isRegisteredActivity(pkg, transition.className)
                        ) {
                            moveForeground(foreground.confirmActivity(pkg, transition.windowId, transition.className, transition.uptimeMs))
                        }
                    }
                }
                processedWindow = transition
            }
            if (currentService == null || activeRoot == null || latestWindow.get() !== processedWindow) return Long.MAX_VALUE
            val pkg = foreground.packageName
            if (pkg.isBlank() || (event.packageName.isNotBlank() && event.packageName != pkg &&
                    event.type != AccessibilityEvent.TYPE_WINDOWS_CHANGED)
            ) return Long.MAX_VALUE
            val inputs = repository.ruleInputs.value
            val settings = inputs.settings
            if (!mayRun(settings, pkg)) {
                pending.clear()
                return Long.MAX_VALUE
            }
            refreshIndex(inputs)
            val candidates = routedRules.getOrPut(pkg) { routeRules(pkg, settings) }
            if (candidates.isEmpty()) return Long.MAX_VALUE

            val now = SystemClock.uptimeMillis()
            var retryAt = Long.MAX_VALUE
            val version by lazy(LazyThreadSafetyMode.NONE) { installedVersion(pkg) }
            for (rule in candidates) {
                val identity = rule.identity(pkg)
                val unconfirmedWindow = foreground.activityId.isBlank() && (rule.timing.matchTime ?: 0) > 0
                val hasVersionFilters = rule.hasVersionFilters(pkg)
                if (unconfirmedWindow || !rule.matchesActivity(pkg, foreground.activityId) ||
                    (hasVersionFilters && !rule.matchesVersion(pkg, version))
                ) {
                    pending.remove(identity)
                    continue
                }
                val wait = state.waitBeforeMatch(identity, rule.timing, foreground, now)
                if (wait == null || wait > 0) {
                    pending.remove(identity)
                    if (wait != null) retryAt = minOf(retryAt, deadline(now, wait))
                    continue
                }
                val root = activeRoot.takeIf { it.packageName == pkg } ?: return retryAt
                val target = selectTarget(root, rule, pkg) as? AccessibilityNodeAdapter
                if (target == null) {
                    pending.remove(identity)
                    continue
                }
                if (rule.actionDelay > 0) {
                    val actionNow = SystemClock.uptimeMillis()
                    val windowId = root.rawNode.windowId
                    val existing = pending[identity]?.takeIf {
                        it.node.sameNode(target) && it.windowId == windowId && it.windowEvent === processedWindow
                    }
                    val scheduled = existing ?: PendingAction(target, windowId, processedWindow, deadline(actionNow, rule.actionDelay))
                    if (actionNow < scheduled.dueAt) {
                        pending[identity] = scheduled
                        retryAt = minOf(retryAt, scheduled.dueAt)
                        continue
                    }
                }
                pending.remove(identity)
                val activity = foreground.activityId
                fun stillEligible() = state.waitBeforeMatch(identity, rule.timing, foreground, SystemClock.uptimeMillis()) == 0L &&
                    (!hasVersionFilters || rule.matchesVersion(pkg, installedVersion(pkg)))
                if (execute(currentService, root, target, rule, inputs, pkg, ::stillEligible)) {
                    state.recordTrigger(identity, rule.timing, SystemClock.uptimeMillis())
                    recordTrigger(rule, pkg, activity, target, settings.showSkipToast)
                    if (rule.action != RuleAction.NONE) return retryAt
                }
            }
            return retryAt
        }

        private fun routeRules(pkg: String, settings: GkdSettings): List<CompiledRule> {
            val appRules = index.byAppId[pkg].orEmpty()
            if (index.globalRules.isEmpty()) return appRules
            val kind = appKinds.getOrPut(pkg) { appKind(pkg) }
            val globals = index.globalRules.filter { it.appliesToGlobalApp(pkg, kind, settings) }
            return when {
                globals.isEmpty() -> appRules
                appRules.isEmpty() -> globals
                else -> (appRules + globals).sortedBy { it.order }
            }
        }

        private fun reconcileWindow(root: AccessibilityNodeAdapter?) {
            val pkg = root?.packageName?.takeIf { it.isNotBlank() } ?: return
            moveForeground(foreground.reconcileWindow(pkg, root.rawNode.windowId, SystemClock.uptimeMillis()))
        }

        private fun moveForeground(next: GkdForeground) {
            if (next == foreground) return
            state.onForegroundChanged(foreground, next)
            if (next.packageName != foreground.packageName) versions.remove(next.packageName)
            foreground = next
            pending.clear()
            publish { it.copy(currentPackage = next.packageName, currentActivity = next.activityId) }
        }

        private fun isRegisteredActivity(pkg: String, className: String): Boolean {
            if (pkg.isBlank() || className.isBlank()) return false
            val name = expandedActivityId(pkg, className)
            return registeredActivities.getOrPut(pkg to name) {
                runCatching { app.packageManager.getActivityInfo(ComponentName(pkg, name), 0) }.isSuccess
            }
        }

        private fun appKind(pkg: String): AppKind = AppKind(
            launcher = launcherIds?.contains(pkg),
            system = runCatching {
                val flags = app.packageManager.getApplicationInfo(pkg, 0).flags
                flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            }.getOrNull(),
        )

        private fun mayRun(settings: GkdSettings, pkg: String): Boolean =
            settings.enabled && pkg != app.packageName && pkg !in settings.excludedAppIds &&
                (!settings.pauseDuringZaiAgent || HostComponentBridge.getOrNull()?.zaiAgentServiceInstance == null)

        private fun installedVersion(pkg: String): InstalledVersion? {
            val now = SystemClock.uptimeMillis()
            versions[pkg]?.takeIf { now - it.checkedAt < VERSION_CACHE_MS }?.let { return it.version }
            val version = runCatching {
                val info = app.packageManager.getPackageInfo(pkg, 0)
                InstalledVersion(info.longVersionCode, info.versionName)
            }.getOrNull()
            versions[pkg] = InstalledVersionEntry(now, version)
            return version
        }

        private fun readRoot(service: AccessibilityService): AccessibilityNodeAdapter? =
            runCatching { service.rootInActiveWindow }.getOrNull()?.let(::AccessibilityNodeAdapter)

        private suspend fun execute(
            service: AccessibilityService,
            root: AccessibilityNodeAdapter,
            target: AccessibilityNodeAdapter,
            rule: CompiledRule,
            inputs: GkdRuleInputs,
            pkg: String,
            stillEligible: () -> Boolean,
        ): Boolean {
            val windowId = root.rawNode.windowId
            fun stillCurrent(): Boolean = active === this && latestWindow.get() === processedWindow &&
                HostAccessibilityBridge.service === service && repository.ruleInputs.value === inputs &&
                mayRun(inputs.settings, pkg) && stillEligible()
            fun activeWindow(): Boolean {
                if (!stillCurrent()) return false
                val currentRoot = readRoot(service) ?: return false
                return currentRoot.rawNode.windowId == windowId && currentRoot.packageName == pkg && stillCurrent()
            }
            fun confirmTarget(): AccessibilityNodeInfo? {
                if (!stillCurrent()) return null
                val freshRoot = service.rootInActiveWindow ?: return null
                if (freshRoot.windowId != windowId || !freshRoot.refresh() || freshRoot.packageName?.toString() != pkg) return null
                val confirmed = selectTarget(AccessibilityNodeAdapter(freshRoot), rule, pkg) as? AccessibilityNodeAdapter ?: return null
                val node = confirmed.rawNode
                return node.takeIf { windowId == it.windowId && confirmed.sameNode(target) && stillCurrent() }
            }

            return try {
                var node = confirmTarget() ?: return false
                if (!activeWindow()) return false
                when (rule.action) {
                    RuleAction.NONE -> return true
                    RuleAction.BACK -> return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    else -> Unit
                }
                fun isActionable(node: AccessibilityNodeInfo): Boolean =
                    node.packageName?.toString() == pkg && node.isVisibleToUser && node.isEnabled
                if (!isActionable(node)) return false
                val nodeAction = if (rule.action.longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                if (rule.action.nodeOnly) return activeWindow() && node.performAction(nodeAction)
                if (!rule.action.centerOnly && rule.position == null) {
                    val clickable = if (rule.action.longPress) node.isLongClickable else node.isClickable
                    if (clickable) {
                        if (!activeWindow()) return false
                        if (node.performAction(nodeAction)) return true
                        node = confirmTarget()?.takeIf(::isActionable) ?: return false
                    }
                }
                val bounds = Rect().also(node::getBoundsInScreen)
                val point = evaluatePosition(rule.position, bounds.left, bounds.top, bounds.right, bounds.bottom) ?: return false
                // Dispatch uses Float coordinates, so check the same rounded point Android will receive.
                val gesturePoint = GkdPositionPoint(point.x.toFloat().toDouble(), point.y.toFloat().toDouble())
                val window = node.window?.takeIf { it.id == windowId } ?: return false
                val displayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.displayId else Display.DEFAULT_DISPLAY
                val windowBounds = Rect().also(window::getBoundsInScreen)
                val metrics = displayMetrics(displayId) ?: return false
                val nodeArea = GkdScreenBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
                val windowArea = GkdScreenBounds(windowBounds.left, windowBounds.top, windowBounds.right, windowBounds.bottom)
                if (!isGesturePointWithinBounds(gesturePoint, nodeArea, windowArea, metrics.widthPixels, metrics.heightPixels)) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    !Region().also(window::getRegionInScreen).contains(gesturePoint.x.toInt(), gesturePoint.y.toInt())
                ) return false
                if (!activeWindow()) return false
                dispatchGesture(service, gesturePoint, displayId, rule.action.longPress)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                false
            }
        }

        @Suppress("DEPRECATION")
        private fun displayMetrics(displayId: Int): DisplayMetrics? {
            if (displayId == Display.DEFAULT_DISPLAY) return app.resources.displayMetrics
            val displayManager = app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
            val display = displayManager.getDisplay(displayId) ?: return null
            return DisplayMetrics().also(display::getRealMetrics)
        }

        private suspend fun recordTrigger(rule: CompiledRule, pkg: String, activity: String, target: AccessibilityNodeAdapter?, showToast: Boolean) {
            val appName = rule.appName ?: appLabels.getOrPut(pkg) {
                runCatching {
                    val pm = app.packageManager
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
            }
            val log = GkdTriggerLog(
                id = UUID.randomUUID().toString(),
                timestampMs = System.currentTimeMillis(),
                subscriptionId = rule.subId,
                subscriptionName = rule.subName,
                appId = pkg,
                appName = appName,
                activityId = activity,
                groupKey = rule.group.key,
                groupName = rule.group.name,
                ruleKey = rule.ruleKey,
                ruleName = rule.ruleName,
                isGlobal = rule.isGlobal,
                action = rule.action.value,
                matchedText = (target?.text ?: target?.desc).orEmpty().take(300),
            )
            val summary = "$appName · ${rule.ruleName ?: rule.group.name}"
            publish { it.copy(lastSkipSummary = summary) }
            if (showToast) scope.launch(Dispatchers.Main) { Toast.makeText(app, summary, Toast.LENGTH_SHORT).show() }
            try {
                withContext(Dispatchers.IO + NonCancellable) { repository.recordTriggerLog(log).getOrThrow() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(OWNER, "GKD trigger log could not be saved", failure)
            }
        }

        private fun publish(transform: (GkdEngineStatus) -> GkdEngineStatus) {
            mutableStatus.update { if (active === this) transform(it) else it }
        }
    }

    companion object {
        fun validateSubscription(sub: GkdRawSubscription): RuleValidationReport = validateRules(sub)

        private const val OWNER = "gkd"
        private const val CONNECTION_CHANGED = 0
        private const val VERSION_CACHE_MS = 30_000L
        private val TRIGGER_TYPES = setOf(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
        )
    }
}

private data class AccessibilityTriggerEvent(
    val type: Int,
    val packageName: String,
    val className: String,
    val uptimeMs: Long,
    val windowId: Int = -1,
)
private data class PendingAction(
    val node: AccessibilityNodeAdapter,
    val windowId: Int,
    val windowEvent: AccessibilityTriggerEvent?,
    val dueAt: Long,
)
private data class InstalledVersionEntry(val checkedAt: Long, val version: InstalledVersion?)
internal data class AppKind(val launcher: Boolean?, val system: Boolean?)
internal data class InstalledVersion(val code: Long, val name: String?)

internal data class CompiledRuleIndex(
    val byAppId: Map<String, List<CompiledRule>> = emptyMap(),
    val globalRules: List<CompiledRule> = emptyList(),
) {
    val ruleCount: Int = byAppId.values.sumOf { it.size } + globalRules.size
}

internal data class CompiledRule(
    val subId: Long,
    val subName: String,
    val appId: String?,
    val appName: String?,
    val group: GkdRawGroup,
    val appVersionCodes: GkdIntRangeFilter?,
    val appVersionNames: GkdStringSetFilter?,
    val globalApps: Map<String, GkdGlobalGroupAppRule>,
    val ruleApps: Map<String, GkdGlobalGroupAppRule>,
    val ruleIndex: Int,
    val ruleKey: Int?,
    val ruleName: String?,
    val matches: List<GkdSelector>,
    val excludeMatches: List<GkdSelector>,
    val excludeAllMatches: List<GkdSelector>,
    val anyMatches: List<GkdSelector>,
    val activityIds: List<String>,
    val excludeActivityIds: List<String>,
    val versionCodes: GkdIntRangeFilter?,
    val versionNames: GkdStringSetFilter?,
    val order: Int,
    val fastQuery: Boolean,
    val matchRoot: Boolean,
    val timing: GkdRuleTiming,
    val actionDelay: Long,
    val action: RuleAction,
    val position: GkdRulePosition?,
) {
    val isGlobal: Boolean get() = appId == null

    fun hasVersionFilters(pkg: String): Boolean {
        val groupApp = globalApps[pkg]
        val ruleApp = ruleApps[pkg]
        return versionCodes != null || versionNames != null || group.versionCodes != null || group.versionNames != null ||
            appVersionCodes != null || appVersionNames != null || groupApp?.versionCodes != null || groupApp?.versionNames != null ||
            ruleApp?.versionCodes != null || ruleApp?.versionNames != null
    }

    fun identity(pkg: String) = GkdRuleIdentity(GkdRuleScope(subId, pkg, group.key, isGlobal), ruleIndex, ruleKey)

    fun appliesToGlobalApp(pkg: String, kind: AppKind, settings: GkdSettings): Boolean {
        if (!group.matchLauncher && kind.launcher != false || !group.matchSystemApp && kind.system != false) return false
        val groupApp = globalApps[pkg]
        val ruleApp = ruleApps[pkg]
        if (ruleApp?.enable == false || groupApp?.hasUnsupportedConstraint == true || ruleApp?.hasUnsupportedConstraint == true) return false
        if (!group.matchAnyApp && groupApp?.enable != true && ruleApp?.enable != true) return false
        val perAppOverride = settings.groupOverrides[GkdOverrideKeys.globalAppKey(subId, group.key, pkg)]
        return perAppOverride ?: groupApp?.enable ?: true
    }

    fun matchesActivity(pkg: String, activity: String): Boolean {
        val groupApp = globalApps[pkg]
        val ruleApp = ruleApps[pkg]
        val allowed = ruleApp?.activityIds.orEmpty().ifEmpty { groupApp?.activityIds.orEmpty() }.ifEmpty { activityIds }
        val excluded = excludeActivityIds + groupApp?.excludeActivityIds.orEmpty() + ruleApp?.excludeActivityIds.orEmpty()
        return activityMatches(pkg, activity, allowed, excluded)
    }

    fun matchesVersion(pkg: String, version: InstalledVersion?): Boolean {
        if (version == null) return !hasVersionFilters(pkg)
        val groupApp = globalApps[pkg]
        val ruleApp = ruleApps[pkg]
        val (code, name) = version
        return group.versionCodes.allows(code) && group.versionNames.allows(name) &&
            versionCodes.allows(code) && versionNames.allows(name) &&
            appVersionCodes.allows(code) && appVersionNames.allows(name) &&
            groupApp?.versionCodes.allows(code) && groupApp?.versionNames.allows(name) &&
            ruleApp?.versionCodes.allows(code) && ruleApp?.versionNames.allows(name)
    }
}

private fun GkdIntRangeFilter?.allows(code: Long): Boolean = this == null || (
    code !in exclude && (include.isEmpty() || code in include) &&
        (minimum == null || code >= minimum) && (maximum == null || code <= maximum)
    )

private fun GkdStringSetFilter?.allows(name: String?): Boolean = this == null || (
    name != null && name !in exclude && (include.isEmpty() || name in include)
    )

internal enum class RuleAction(val value: String, val nodeOnly: Boolean = false, val centerOnly: Boolean = false, val longPress: Boolean = false) {
    CLICK("click"),
    CLICK_NODE("clickNode", nodeOnly = true),
    CLICK_CENTER("clickCenter", centerOnly = true),
    LONG_CLICK("longClick", longPress = true),
    LONG_CLICK_NODE("longClickNode", nodeOnly = true, longPress = true),
    LONG_CLICK_CENTER("longClickCenter", centerOnly = true, longPress = true),
    BACK("back"),
    NONE("none"),
}

internal fun compileRules(inputs: GkdRuleInputs): CompiledRuleIndex {
    val enabled = inputs.metas.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
    enabled.add(CUSTOM_RULES_SUB_ID)
    val byApp = linkedMapOf<String, MutableList<CompiledRule>>()
    val globals = mutableListOf<CompiledRule>()
    for ((id, sub) in inputs.subscriptions) {
        if (id !in enabled) continue
        fun addGroups(groups: List<GkdRawGroup>, app: GkdRawApp?, add: (CompiledRule) -> Unit) {
            val appId = app?.id
            val overrides = inputs.settings.groupOverrides
            for (group in groups) {
                val enabledGroup = if (appId == null) GkdGroupPolicy.isGlobalGroupEnabled(sub, group, overrides)
                else GkdGroupPolicy.isAppGroupEnabled(sub, appId, group, overrides)
                if (!enabledGroup || group.hasUnsupportedConstraint) continue
                group.rules.forEachIndexed { index, rule ->
                    compileRule(sub, app, group, index, rule)?.let(add)
                }
            }
        }
        addGroups(sub.globalGroups, null) { globals.add(it) }
        for (entry in sub.apps) {
            addGroups(entry.groups, entry) { byApp.getOrPut(entry.id) { mutableListOf() }.add(it) }
        }
    }
    return CompiledRuleIndex(byApp.mapValues { (_, rules) -> rules.sortedBy { it.order } }, globals.sortedBy { it.order })
}

private fun validateRules(input: GkdRawSubscription): RuleValidationReport {
    val sub = GkdSubscriptionParser.normalizeSubscription(input)
    var validGroups = 0
    var validRules = 0
    var skippedRules = 0
    val warnings = mutableListOf<String>()
    fun validateGroups(groups: List<GkdRawGroup>, app: GkdRawApp?) {
        for (group in groups) {
            val label = if (app == null) group.name else "${app.id} · ${group.name}"
            if (group.rules.isEmpty()) warnings.add("$label：没有规则")
            var hasValidRule = false
            group.rules.forEachIndexed { index, rule ->
                val compiled = compileRule(sub, app, group, index, rule) { reason ->
                    warnings.add("$label · 规则 ${rule.key ?: index + 1}：$reason")
                }
                if (compiled == null) skippedRules++ else {
                    validRules++
                    hasValidRule = true
                }
            }
            if (hasValidRule) validGroups++
        }
    }
    validateGroups(sub.globalGroups, null)
    for (entry in sub.apps) validateGroups(entry.groups, entry)
    return RuleValidationReport(validGroups, validRules, skippedRules, warnings)
}

private fun compileRule(
    sub: GkdRawSubscription,
    app: GkdRawApp?,
    group: GkdRawGroup,
    index: Int,
    rule: GkdRawRule,
    onSkipped: ((String) -> Unit)? = null,
): CompiledRule? {
    fun skip(reason: String): CompiledRule? {
        onSkipped?.invoke(reason)
        return null
    }
    if (app?.hasUnsupportedConstraint == true || group.hasUnsupportedConstraint || rule.hasUnsupportedConstraint) {
        return skip("存在无法验证的约束")
    }
    if (app != null && (group.apps.isNotEmpty() || rule.apps.isNotEmpty())) {
        return skip("应用规则不支持嵌套 apps 约束")
    }
    if (rule.matches.isEmpty() && rule.anyMatches.isEmpty()) return skip("需要至少一个 matches 或 anyMatches 选择器")
    val matches = compileSelectors(rule.matches) ?: return skip("matches 选择器无法解析")
    val excludes = compileSelectors(rule.excludeMatches) ?: return skip("excludeMatches 选择器无法解析")
    val excludesAll = compileSelectors(rule.excludeAllMatches) ?: return skip("excludeAllMatches 选择器无法解析")
    val alternatives = compileSelectors(rule.anyMatches) ?: return skip("anyMatches 选择器无法解析")
    val actionName = rule.action ?: group.action ?: RuleAction.CLICK.value
    val action = RuleAction.entries.firstOrNull { it.value == actionName } ?: return skip("不支持的动作 $actionName")
    val position = rule.position
    if (position != null) {
        if (action.nodeOnly || action == RuleAction.BACK || action == RuleAction.NONE) return skip("动作 $actionName 不支持点击位置")
        if (position.hasConflictingAliases()) return skip("点击位置包含冲突的坐标表达式")
        if (!position.isValid()) return skip("点击位置需要有效的水平和垂直表达式")
    }
    val globalApps = group.apps.indexAppConstraints()
    val ruleApps = rule.apps.indexAppConstraints()
    return CompiledRule(
        sub.id, sub.name, app?.id, app?.name, group, app?.versionCodes, app?.versionNames,
        globalApps, ruleApps, index, rule.key, rule.name,
        matches, excludes, excludesAll, alternatives,
        rule.activityIds.ifEmpty { group.activityIds }, rule.excludeActivityIds + group.excludeActivityIds,
        rule.versionCodes, rule.versionNames,
        rule.order ?: group.order ?: 0,
        rule.fastQuery ?: group.fastQuery ?: false, rule.matchRoot ?: group.matchRoot ?: false,
        GkdRuleTiming(
            preKeys = rule.preKeys,
            matchTime = rule.matchTime ?: group.matchTime,
            matchDelay = rule.matchDelay ?: group.matchDelay,
            actionCd = rule.actionCd ?: group.actionCd ?: 1000,
            actionCdKey = rule.actionCdKey,
            actionMaximum = rule.actionMaximum ?: group.actionMaximum,
            actionMaximumKey = rule.actionMaximumKey,
            resetMatch = rule.resetMatch ?: group.resetMatch,
        ),
        rule.actionDelay ?: group.actionDelay ?: 0, action, rule.position,
    )
}

private fun List<GkdGlobalGroupAppRule>.indexAppConstraints(): Map<String, GkdGlobalGroupAppRule> =
    groupBy { it.id }.mapValues { (_, entries) ->
        val first = entries.first()
        if (entries.size == 1) first else first.copy(hasUnsupportedConstraint = true)
    }

private fun compileSelectors(sources: List<String>): List<GkdSelector>? =
    sources.map { GkdSelectorParser.parseOrNull(it) ?: return null }

internal fun selectTarget(root: NodeAdapter, rule: CompiledRule, pkg: String): NodeAdapter? {
    fun match(selector: GkdSelector): NodeAdapter? = (
        GkdSelectorMatcher.matchDetailed(root, selector, rule.fastQuery, rule.matchRoot, pkg) as? QueryResult.Matched
    )?.node
    var target: NodeAdapter? = null
    for (selector in rule.matches) target = match(selector) ?: return null
    if (rule.anyMatches.isNotEmpty()) {
        val alternative = rule.anyMatches.firstNotNullOfOrNull(::match) ?: return null
        if (target == null) target = alternative
    }

    fun queryExclusion(selector: GkdSelector): QueryResult = GkdSelectorMatcher.matchDetailed(
        root, selector, fastQuery = false, matchRoot = false, packageName = pkg,
    )
    if (rule.excludeMatches.any { queryExclusion(it) != QueryResult.NotMatched }) return null
    if (rule.excludeAllMatches.isNotEmpty()) {
        var allMatched = true
        for (selector in rule.excludeAllMatches) {
            when (queryExclusion(selector)) {
                QueryResult.Incomplete -> return null
                QueryResult.NotMatched -> allMatched = false
                is QueryResult.Matched -> Unit
            }
        }
        if (allMatched) return null
    }
    return target
}

private suspend fun dispatchGesture(service: AccessibilityService, point: GkdPositionPoint, displayId: Int, longPress: Boolean): Boolean {
    val duration = if (longPress) 600L else 40L
    val path = Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }
    val builder = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setDisplayId(displayId)
    val completed = CompletableDeferred<Boolean>()
    val callback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription) { completed.complete(true) }
        override fun onCancelled(gestureDescription: GestureDescription) { completed.complete(false) }
    }
    if (!service.dispatchGesture(builder.build(), callback, null)) return false
    return withTimeoutOrNull(duration + 1000) { completed.await() } == true
}

private fun <K, V> lru(limit: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > limit
}

internal fun expandedActivityId(pkg: String, id: String): String {
    val owner = id.substringBefore('/', pkg)
    val name = id.substringAfter('/')
    return if (name.startsWith('.')) owner + name else name
}

internal fun activityMatches(pkg: String, current: String, allowed: List<String>, excluded: List<String>): Boolean {
    if (allowed.isEmpty() && excluded.isEmpty()) return true
    if (current.isBlank() || current.substringBefore('/', pkg) != pkg) return false
    val activity = expandedActivityId(pkg, current)
    fun matchesPrefix(id: String): Boolean = id.isNotBlank() && id.substringBefore('/', pkg) == pkg &&
        activity.startsWith(expandedActivityId(pkg, id))
    if (excluded.any(::matchesPrefix)) return false
    return allowed.isEmpty() || allowed.any(::matchesPrefix)
}

internal data class GkdForeground(
    val packageName: String = "",
    val activityId: String = "",
    val appEnterUptimeMs: Long = 0,
    val activityEnterUptimeMs: Long = 0,
    val currentWindowId: Int = -1,
) {
    fun reconcileWindow(pkg: String, windowId: Int, uptimeMs: Long): GkdForeground = when {
        pkg != packageName -> GkdForeground(pkg, "", uptimeMs, uptimeMs, windowId)
        windowId != currentWindowId -> copy(activityId = "", activityEnterUptimeMs = uptimeMs, currentWindowId = windowId)
        else -> this
    }

    fun confirmActivity(pkg: String, windowId: Int, activity: String, uptimeMs: Long): GkdForeground {
        if (pkg != packageName || windowId < 0 || windowId != currentWindowId) return this
        val activityId = expandedActivityId(pkg, activity)
        return if (activityId == this.activityId) this else {
            copy(activityId = activityId, activityEnterUptimeMs = maxOf(appEnterUptimeMs, uptimeMs))
        }
    }
}

internal data class GkdRuleScope(val subId: Long, val appId: String, val groupKey: Int, val isGlobal: Boolean)
internal data class GkdRuleIdentity(val scope: GkdRuleScope, val ruleIndex: Int, val ruleKey: Int?)
internal data class GkdRuleTiming(
    val preKeys: List<Int> = emptyList(),
    val matchTime: Long? = null,
    val matchDelay: Long? = null,
    val actionCd: Long = 1000,
    val actionCdKey: Int? = null,
    val actionMaximum: Int? = null,
    val actionMaximumKey: Int? = null,
    val resetMatch: String? = null,
)

internal class GkdRuleState {
    private val cooldowns = mutableMapOf<CounterKey, Long>()
    private val appWindow = MatchWindow()
    private val activityWindow = MatchWindow()

    fun onForegroundChanged(previous: GkdForeground, next: GkdForeground) {
        if (previous.packageName != next.packageName) appWindow.clear()
        if (previous != next) activityWindow.clear()
    }

    /** Returns zero when ready, a positive match delay, or null when ineligible. */
    fun waitBeforeMatch(identity: GkdRuleIdentity, timing: GkdRuleTiming, foreground: GkdForeground, now: Long): Long? {
        val resetInApp = timing.resetMatch == "app"
        val entered = if (resetInApp) foreground.appEnterUptimeMs else foreground.activityEnterUptimeMs
        val elapsed = (now - entered).coerceAtLeast(0)
        val window = if (resetInApp) appWindow else activityWindow
        val maxTime = timing.matchTime ?: 0
        if (maxTime > 0 && elapsed > maxTime) return null
        val matchDelay = timing.matchDelay ?: 0
        if (matchDelay > elapsed) return (matchDelay - elapsed).takeIf { maxTime <= 0 || matchDelay <= maxTime }
        if (timing.preKeys.isNotEmpty() && window.lastKeys[identity.scope] !in timing.preKeys) return null
        val count = window.counts[identity.counter(timing.actionMaximumKey)] ?: 0
        if (timing.actionMaximum != null && count >= timing.actionMaximum) return null
        val triggeredAt = cooldowns[identity.counter(timing.actionCdKey)]
        if (triggeredAt != null && timing.actionCd > 0 && now - triggeredAt < timing.actionCd) return null
        return 0
    }

    fun recordTrigger(identity: GkdRuleIdentity, timing: GkdRuleTiming, now: Long) {
        cooldowns[identity.counter(timing.actionCdKey)] = now
        val key = identity.counter(timing.actionMaximumKey)
        appWindow.record(identity, key)
        activityWindow.record(identity, key)
    }

    private fun GkdRuleIdentity.counter(override: Int?): CounterKey = CounterKey(scope, override ?: ruleKey)

    private data class CounterKey(val scope: GkdRuleScope, val key: Int?)

    private class MatchWindow {
        val counts = mutableMapOf<CounterKey, Int>()
        val lastKeys = mutableMapOf<GkdRuleScope, Int>()

        fun clear() {
            counts.clear()
            lastKeys.clear()
        }

        fun record(identity: GkdRuleIdentity, key: CounterKey) {
            val count = counts[key] ?: 0
            counts[key] = if (count == Int.MAX_VALUE) count else count + 1
            val ruleKey = identity.ruleKey
            if (ruleKey == null) lastKeys.remove(identity.scope) else lastKeys[identity.scope] = ruleKey
        }
    }
}

internal data class GkdPositionPoint(val x: Double, val y: Double)

internal data class GkdScreenBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal fun isGesturePointWithinBounds(
    point: GkdPositionPoint,
    node: GkdScreenBounds,
    window: GkdScreenBounds,
    displayWidth: Int,
    displayHeight: Int,
): Boolean = point.x >= maxOf(node.left, window.left, 0) && point.x < minOf(node.right, window.right, displayWidth) &&
    point.y >= maxOf(node.top, window.top, 0) && point.y < minOf(node.bottom, window.bottom, displayHeight)

private fun GkdRulePosition.hasConflictingAliases(): Boolean =
    x != null && (left != null || right != null) || y != null && (top != null || bottom != null)

private fun GkdRulePosition.isValid(): Boolean {
    if ((left ?: x ?: right) == null || (top ?: y ?: bottom) == null) return false
    return listOfNotNull(left, top, right, bottom, x, y).all { expression ->
        expression.length <= 256 && runCatching { PositionExpression(expression, 1.0, 1.0).parse(requireFinite = false) }.isSuccess
    }
}

internal fun evaluatePosition(position: GkdRulePosition?, left: Int, top: Int, right: Int, bottom: Int): GkdPositionPoint? {
    val width = right.toDouble() - left
    val height = bottom.toDouble() - top
    if (width <= 0 || height <= 0) return null
    if (position == null) return GkdPositionPoint(left + width / 2, top + height / 2)
    fun coordinate(fromStart: String?, fromEnd: String?, start: Int, end: Int): Double? = when {
        fromStart != null -> evaluatePositionExpression(fromStart, width, height)?.let { start + it }
        fromEnd != null -> evaluatePositionExpression(fromEnd, width, height)?.let { end - it }
        else -> null
    }
    val x = coordinate(position.left ?: position.x, position.right, left, right) ?: return null
    val y = coordinate(position.top ?: position.y, position.bottom, top, bottom) ?: return null
    return GkdPositionPoint(x, y).takeIf { x >= left && x < right && y >= top && y < bottom }
}

internal fun evaluatePositionExpression(expression: String, width: Double, height: Double): Double? {
    if (expression.length > 256) return null
    return runCatching { PositionExpression(expression, width, height).parse() }.getOrNull()
}

private class PositionExpression(private val text: String, private val width: Double, private val height: Double) {
    private var offset = 0

    fun parse(requireFinite: Boolean = true): Double {
        val value = sum()
        whitespace()
        require(offset == text.length && (!requireFinite || value.isFinite()))
        return value
    }

    private fun sum(): Double {
        var value = product()
        while (true) {
            value = when {
                take('+') -> value + product()
                take('-') -> value - product()
                else -> return value
            }
        }
    }

    private fun product(): Double {
        var value = atom()
        while (true) {
            value = when {
                take('*') -> value * atom()
                take('/') -> value / atom()
                else -> return value
            }
        }
    }

    private fun atom(): Double {
        if (take('+')) return atom()
        if (take('-')) return -atom()
        if (take('(')) {
            val value = sum()
            require(take(')'))
            return value
        }
        if (text.startsWith("width", offset)) {
            offset += 5
            return width
        }
        if (text.startsWith("height", offset)) {
            offset += 6
            return height
        }
        val start = offset
        while (offset < text.length && (text[offset] in '0'..'9' || text[offset] == '.')) offset++
        return text.substring(start, offset).toDouble()
    }

    private fun take(char: Char): Boolean {
        whitespace()
        if (text.getOrNull(offset) != char) return false
        offset++
        return true
    }

    private fun whitespace() {
        while (text.getOrNull(offset)?.isWhitespace() == true) offset++
    }
}

private fun deadline(now: Long, delay: Long): Long = if (delay > Long.MAX_VALUE - now) Long.MAX_VALUE else now + delay
