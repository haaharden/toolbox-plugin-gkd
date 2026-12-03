package com.self.gkd

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.self.gkd.data.GkdRepository
import com.self.gkd.model.GkdSubscriptionMeta
import com.self.gkd.model.GkdTriggerLog
import com.self.gkd.runtime.GkdRuleEngine
import com.self.gkd.ui.GkdHomeScreen
import com.self.gkd.ui.GkdSettingsScreen
import com.self.gkd.ui.GkdSubscriptionsScreen
import com.self.toolbox.coreui.ToolboxPluginTopBar
import com.self.toolbox.coreui.ToolboxSettingsButton
import com.self.toolbox.coreui.ToolboxTheme
import com.self.toolbox.pluginapi.HostAccessibilityBridge
import com.self.toolbox.pluginapi.PluginAction
import com.self.toolbox.pluginapi.PluginShortcut
import com.self.toolbox.pluginapi.PluginSummary
import com.self.toolbox.pluginapi.ToolboxHostContext
import com.self.toolbox.pluginapi.ToolboxPlugin
import com.self.toolbox.pluginapi.ToolboxServiceRegistry
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class GkdPlugin : ToolboxPlugin {
    override val id: String = PLUGIN_ID
    override val displayName: String = "跳广告"
    override val shortLabel: String = "去广告"
    override val subtitle: String = "GKD 订阅规则 · 开屏与弹窗自动跳过"
    override val icon = Icons.Rounded.Bolt
    override val accentColor: Color = Color(0xFF1B8E76)
    override val versionName: String = BuildConfig.PLUGIN_VERSION
    override val minHostApi: Int = 2
    override val order: Int = 30
    override val shortcuts: List<PluginShortcut> = listOf(
        PluginShortcut(
            id = "open_gkd_home",
            shortLabel = "跳广告",
            longLabel = "跳广告",
            extras = mapOf("toolbox_plugin" to PLUGIN_ID),
        ),
    )
    override val actions: List<PluginAction> by lazy { createGkdPluginActions(this) }
    override val isActivated: Boolean get() = activatedFlag

    private data class Runtime(val repository: GkdRepository, val engine: GkdRuleEngine)

    private val runtime = MutableStateFlow<Runtime?>(null)
    private val openHome = MutableStateFlow(false)
    private val pluginScope = CoroutineScope(SupervisorJob())
    private val enableGeneration = AtomicLong(0L)
    private val startupMutex = Mutex()
    private val refreshMutex = Mutex()
    private val activeRefreshJobs = mutableSetOf<Job>()
    private var startupJob: Job? = null
    private var autoUpdateJob: Job? = null

    @Volatile
    private var lastAutoUpdateFailureMs = 0L

    @Volatile
    private var enabledFlag = false

    @Volatile
    private var activatedFlag = false

    internal val repository: GkdRepository get() = checkNotNull(runtime.value).repository
    internal val engine: GkdRuleEngine get() = checkNotNull(runtime.value).engine

    @Synchronized
    override fun onRegisterServices(app: Application, registry: ToolboxServiceRegistry) {
        runCatching {
            val generation = enableGeneration.incrementAndGet()
            enabledFlag = true
            startLoading(initialize(app), generation)
        }.onFailure { Log.w(id, "Unable to register GKD services", it) }
    }

    @Synchronized
    override fun onActivate(app: Application) {
        val currentRuntime = initialize(app)
        activatedFlag = true
        if (!currentRuntime.repository.isLoaded.value && startupJob?.isActive != true) {
            startLoading(currentRuntime, enableGeneration.get())
        }
    }

    @Synchronized
    override fun onEnabledChanged(app: Application, enabled: Boolean, registry: ToolboxServiceRegistry) {
        val generation = enableGeneration.incrementAndGet()
        enabledFlag = enabled
        if (enabled) {
            runCatching { startLoading(initialize(app), generation) }
                .onFailure { Log.w(id, "Unable to enable GKD services", it) }
        } else {
            startupJob?.cancel()
            autoUpdateJob?.cancel()
            activeRefreshJobs.toList().forEach { it.cancel() }
            val currentRuntime = runtime.value
            runCatching {
                try {
                    currentRuntime?.repository?.cancelActiveNetworkCalls()
                } finally {
                    try {
                        currentRuntime?.engine?.stop()
                    } finally {
                        HostAccessibilityBridge.unregisterOwnedBy(id)
                    }
                }
            }.onFailure { Log.w(id, "Unable to stop GKD services", it) }
        }
    }

    override fun onActivityResume(activity: ComponentActivity) {
        scheduleAutoUpdate()
    }

    override fun handleIntent(app: Application, intent: Intent): Boolean {
        if (intent.getStringExtra("toolbox_plugin") != PLUGIN_ID) return false
        onActivate(app)
        openHome.value = true
        return true
    }

    private fun initialize(app: Application): Runtime {
        runtime.value?.let { return it }
        val repository = GkdRepository(app, deferLoad = true)
        return Runtime(repository, GkdRuleEngine(app, repository)).also { runtime.value = it }
    }

    private fun startLoading(currentRuntime: Runtime, generation: Long) {
        startupJob?.cancel()
        startupJob = pluginScope.launch(Dispatchers.IO) {
            runGkdOperation {
                startupMutex.withLock {
                    val (repository, engine) = currentRuntime
                    repository.ensureLoaded()
                    synchronized(this@GkdPlugin) {
                        if (enableGeneration.get() == generation && enabledFlag && repository.isLoaded.value) {
                            if (repository.settings.value.enabled) engine.start()
                            scheduleAutoUpdate()
                        }
                    }
                }
            }.onFailure { Log.w(id, "Unable to start GKD services", it) }
        }
    }

    internal fun setAdSkippingEnabled(enabled: Boolean) {
        repository.setEnabled(enabled).getOrThrow()
        synchronized(this) {
            if (enabledFlag && repository.settings.value.enabled) engine.start() else engine.stop()
        }
    }

    internal fun disableRule(subscriptionId: Long, appId: String?, groupKey: Int, isGlobal: Boolean): Boolean {
        if ((!isGlobal && appId == null) || appId?.isBlank() == true) return false
        val subscription = repository.subscriptions.value[subscriptionId] ?: return false
        val groups = if (isGlobal) subscription.globalGroups else {
            subscription.apps.firstOrNull { it.id == appId }?.groups.orEmpty()
        }
        if (groups.none { it.key == groupKey }) return false
        if (isGlobal && appId != null) {
            repository.setGlobalGroupEnabledForApp(subscriptionId, groupKey, appId, false).getOrThrow()
        } else {
            repository.setGroupEnabled(subscriptionId, appId, groupKey, false).getOrThrow()
        }
        return true
    }

    internal suspend fun refreshSubscriptions(): Result<String> = refresh { refreshAllRemoteSubscriptions() }

    private suspend fun refreshSubscription(subId: Long): Result<GkdSubscriptionMeta> =
        refresh { refreshSubscriptionById(subId) }

    private suspend fun addRemoteSubscription(url: String): Result<GkdSubscriptionMeta> =
        refresh { addOrUpdateSubscriptionFromUrl(url) }

    private suspend fun <T> refresh(operation: suspend GkdRepository.() -> Result<T>): Result<T> =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext().job
            synchronized(this@GkdPlugin) {
                if (!enabledFlag) {
                    return@withContext Result.failure(IllegalStateException("跳广告插件已停用"))
                }
                activeRefreshJobs.add(job)
            }
            try {
                runGkdOperation {
                    refreshMutex.withLock {
                        repository.ensureLoaded()
                        check(repository.isLoaded.value) { repository.loadError.value ?: "无法加载跳广告数据" }
                        ensureActive()
                        repository.operation().getOrThrow()
                    }
                }
            } finally {
                synchronized(this@GkdPlugin) { activeRefreshJobs.remove(job) }
            }
        }

    @Synchronized
    private fun scheduleAutoUpdate() {
        val repository = runtime.value?.repository ?: return
        if (!enabledFlag || autoUpdateJob?.isActive == true || !isAutoUpdateDue(repository)) return
        autoUpdateJob = pluginScope.launch(Dispatchers.IO) {
            runGkdOperation {
                refreshMutex.withLock {
                    if (!enabledFlag || !isAutoUpdateDue(repository)) return@withLock
                    ensureActive()
                    val summary = repository.refreshAllRemoteSubscriptionsDetailed().getOrThrow()
                    ensureActive()
                    if (summary.failedCount > 0) {
                        lastAutoUpdateFailureMs = SystemClock.elapsedRealtime()
                        return@withLock
                    }
                    repository.updateSettings { it.copy(lastAutoUpdateMs = System.currentTimeMillis()) }.getOrThrow()
                    lastAutoUpdateFailureMs = 0L
                }
            }.onFailure {
                if (isActive) lastAutoUpdateFailureMs = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun isAutoUpdateDue(repository: GkdRepository): Boolean {
        if (!repository.isLoaded.value) return false
        val lastFailureMs = lastAutoUpdateFailureMs
        if (lastFailureMs != 0L && SystemClock.elapsedRealtime() - lastFailureMs < AUTO_UPDATE_RETRY_MS) return false
        val settings = repository.settings.value
        return settings.autoUpdateSubscriptions &&
            System.currentTimeMillis() - settings.lastAutoUpdateMs >= AUTO_UPDATE_INTERVAL_MS &&
            repository.subscriptionMetas.value.any { !it.isBuiltIn && !it.url.isNullOrBlank() }
    }

    @Composable
    override fun rememberSummary(): PluginSummary {
        val currentRuntime = runtime.collectAsState().value ?: return PluginSummary(statusText = subtitle)
        val repository = currentRuntime.repository
        val loaded by repository.isLoaded.collectAsState()
        val settings by repository.settings.collectAsState()
        val connected by HostAccessibilityBridge.isConnected.collectAsState()
        val engineStatus by currentRuntime.engine.status.collectAsState()
        val logs by repository.triggerLogs.collectAsState()
        val today = rememberTodaySkipCount(repository, logs)
        if (!loaded) return PluginSummary(statusText = subtitle)
        val status = if (connected && engineStatus.running) "运行中" else "未启用"
        return PluginSummary(
            statusText = "今日已跳过 $today 次 · $status",
            hasAlertDot = settings.enabled && !connected,
        )
    }

    @Composable
    override fun Content(host: ToolboxHostContext, activity: ComponentActivity) {
        if (!isActivated) onActivate(activity.application)
        val repository = repository
        val hostTheme by host.themeMode.collectAsState()
        val connected by HostAccessibilityBridge.isConnected.collectAsState()
        val engineStatus by engine.status.collectAsState()
        val logs by repository.triggerLogs.collectAsState()
        val total by repository.totalSkipCount.collectAsState()
        val settings by repository.settings.collectAsState()
        val loaded by repository.isLoaded.collectAsState()
        val loadError by repository.loadError.collectAsState()
        val today = rememberTodaySkipCount(repository, logs)
        val recentLogs = remember(logs) { logs.sortedByDescending { it.timestampMs } }
        val stateHolder = rememberSaveableStateHolder()
        var subscriptionsSelected by rememberSaveable { mutableStateOf(false) }
        var showSettings by rememberSaveable { mutableStateOf(false) }
        val openHomeRequested by openHome.collectAsState()

        LaunchedEffect(openHomeRequested) {
            if (openHomeRequested) {
                subscriptionsSelected = false
                showSettings = false
                openHome.value = false
            }
        }
        BackHandler(enabled = showSettings || subscriptionsSelected) {
            if (showSettings) showSettings = false else subscriptionsSelected = false
        }

        ToolboxTheme(themeMode = hostTheme) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                if (showSettings) {
                    GkdSettingsScreen(
                        settings = settings,
                        recentLogs = recentLogs,
                        repository = repository,
                        onMessage = host::showToast,
                        onBack = { showSettings = false },
                    )
                } else {
                    ToolboxPluginTopBar(
                        title = displayName,
                        subtitle = when {
                            !loaded && loadError != null -> "无法加载跳广告数据"
                            !loaded -> "正在加载跳广告数据"
                            !connected -> "请开启无障碍服务"
                            !settings.enabled -> "已暂停 · 今日跳过 $today 次"
                            engineStatus.running -> "运行中 · 今日跳过 $today 次"
                            else -> "未运行 · 今日跳过 $today 次"
                        },
                        highlightSubtitle = !connected,
                        onOpenSwitcher = host::openPluginSwitcher,
                        actions = {
                            if (loaded) ToolboxSettingsButton(onClick = { showSettings = true })
                        },
                    )
                    if (!loaded && loadError == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        return@Column
                    }
                    GkdSectionTabs(
                        subscriptionsSelected,
                        onSelectSubscriptions = { subscriptionsSelected = it },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    if (subscriptionsSelected) {
                        stateHolder.SaveableStateProvider("subscriptions") {
                            GkdSubscriptionsScreen(
                                repository = repository,
                                onRefreshAll = ::refreshSubscriptions,
                                onRefreshSubscription = ::refreshSubscription,
                                onAddRemote = ::addRemoteSubscription,
                                onMessage = host::showToast,
                            )
                        }
                    } else {
                        stateHolder.SaveableStateProvider("home") {
                            GkdHomeScreen(
                                settings = settings,
                                accessibilityConnected = connected,
                                todaySkipCount = today,
                                totalSkipCount = total,
                                compiledRuleCount = engineStatus.compiledRuleCount,
                                logs = recentLogs,
                                loadError = loadError,
                                onEnabledChange = { enabled ->
                                    repository.launchMutation(pluginScope, host::showToast, "无法更改跳广告开关") {
                                        setAdSkippingEnabled(enabled)
                                        null
                                    }
                                },
                                onOpenAccessibilitySettings = {
                                    try {
                                        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    } catch (_: ActivityNotFoundException) {
                                        host.showToast("无法打开无障碍设置")
                                    }
                                },
                                onOpenSubscriptions = { subscriptionsSelected = true },
                                onClearLogs = {
                                    repository.launchMutation(pluginScope, host::showToast, "无法清空跳过记录") {
                                        repository.clearTriggerLogs().getOrThrow()
                                        null
                                    }
                                },
                                onDisableRule = { log ->
                                    if (log.appId.isBlank()) {
                                        host.showToast(
                                            if (log.isGlobal) "该记录缺少应用包名，无法按应用禁用全局规则"
                                            else "该记录缺少应用包名，无法禁用应用规则",
                                        )
                                    } else {
                                        repository.launchMutation(pluginScope, host::showToast, "无法禁用规则") {
                                            check(disableRule(log.subscriptionId, log.appId, log.groupKey, log.isGlobal)) {
                                                "该规则组已不存在"
                                            }
                                            if (log.isGlobal) {
                                                "已在 ${log.appName.ifBlank { log.appId }} 中禁用「${log.groupName}」"
                                            } else {
                                                "已禁用「${log.groupName}」"
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val PLUGIN_ID = "gkd"
        const val AUTO_UPDATE_INTERVAL_MS = 24 * 60 * 60 * 1000L
        const val AUTO_UPDATE_RETRY_MS = 30 * 60 * 1000L
    }
}

internal inline fun <T> runGkdOperation(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }

internal fun GkdRepository.launchMutation(
    scope: CoroutineScope,
    onMessage: (String) -> Unit,
    failureMessage: String,
    mutation: () -> String?,
) {
    scope.launch(Dispatchers.IO) {
        val message = runGkdOperation {
            ensureLoaded()
            check(isLoaded.value) { loadError.value ?: "无法加载跳广告数据" }
            ensureActive()
            mutation()
        }.getOrElse { it.message ?: failureMessage }
        if (message != null) withContext(Dispatchers.Main) { onMessage(message) }
    }
}

@Composable
private fun rememberTodaySkipCount(repository: GkdRepository, logs: List<GkdTriggerLog>): Int {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(60_000 - value % 60_000)
            value = System.currentTimeMillis()
        }
    }
    return remember(repository, logs, now) { repository.todaySkipCount(now) }
}

@Composable
private fun GkdSectionTabs(
    subscriptionsSelected: Boolean,
    onSelectSubscriptions: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val segmentColors = SegmentedButtonDefaults.colors(
        activeContainerColor = colors.primaryContainer,
        activeContentColor = colors.onPrimaryContainer,
        inactiveContainerColor = colors.surface,
        inactiveContentColor = colors.onSurfaceVariant,
    )
    SingleChoiceSegmentedButtonRow(modifier = modifier.fillMaxWidth()) {
        listOf("主页", "订阅与规则").forEachIndexed { index, label ->
            val selected = subscriptionsSelected == (index == 1)
            SegmentedButton(
                selected = selected,
                onClick = { onSelectSubscriptions(index == 1) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                border = BorderStroke(1.dp, colors.outlineVariant),
                colors = segmentColors,
                icon = {},
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
