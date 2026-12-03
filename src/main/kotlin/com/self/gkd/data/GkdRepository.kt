package com.self.gkd.data

import android.content.Context
import com.self.gkd.engine.GkdSubscriptionParser
import com.self.gkd.model.BUILTIN_SPLASH_SUB_ID
import com.self.gkd.model.CUSTOM_RULES_SUB_ID
import com.self.gkd.model.GkdGroupPolicy
import com.self.gkd.model.GkdOverrideKeys
import com.self.gkd.model.GkdRawGroup
import com.self.gkd.model.GkdRawSubscription
import com.self.gkd.model.GkdSettings
import com.self.gkd.model.GkdSubscriptionMeta
import com.self.gkd.model.GkdTriggerLog
import com.self.gkd.runtime.GkdRuleEngine
import com.self.gkd.runtime.RuleValidationReport
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class BatchRefreshSummary(
    val updatedCount: Int,
    val upToDateCount: Int,
    val failedCount: Int,
    val message: String,
)

internal data class GkdRuleInputs(
    val settings: GkdSettings,
    val metas: List<GkdSubscriptionMeta>,
    val subscriptions: Map<Long, GkdRawSubscription>,
)

class GkdRepository private constructor(private val dataDir: File, deferLoad: Boolean) {
    internal constructor(dataDir: File) : this(dataDir, deferLoad = false)
    constructor(context: Context, deferLoad: Boolean = false) : this(File(context.filesDir, "gkd-data"), deferLoad)

    private val lock = Any()
    private val settingsFile = File(dataDir, "settings.json")
    private val metasFile = File(dataDir, "subscriptions_meta.json")
    private val statsFile = File(dataDir, "stats.json")
    private val legacyLogsFile = File(dataDir, "logs.json")
    private val subscriptionsDir = File(dataDir, "subs")
    private val remoteGenerations = mutableMapOf<Long, Any>()
    private val activeNetworkCalls = CopyOnWriteArrayList<Call>()

    private val mutableSettings = MutableStateFlow(GkdSettings(enabled = false))
    private val mutableMetas = MutableStateFlow<List<GkdSubscriptionMeta>>(emptyList())
    private val mutableSubscriptions = MutableStateFlow<Map<Long, GkdRawSubscription>>(emptyMap())
    private val mutableStats = MutableStateFlow(SavedStats())
    private val mutableLogs = MutableStateFlow<List<GkdTriggerLog>>(emptyList())
    private val mutableTotal = MutableStateFlow(0)
    private val mutableRuleInputs = MutableStateFlow(GkdRuleInputs(mutableSettings.value, emptyList(), emptyMap()))
    private val mutableIsLoaded = MutableStateFlow(false)
    private val mutableLoadError = MutableStateFlow<String?>(null)

    internal val ruleInputs: StateFlow<GkdRuleInputs> = mutableRuleInputs.asStateFlow()
    val settings: StateFlow<GkdSettings> = mutableSettings.asStateFlow()
    val subscriptionMetas: StateFlow<List<GkdSubscriptionMeta>> = mutableMetas.asStateFlow()
    val subscriptions: StateFlow<Map<Long, GkdRawSubscription>> = mutableSubscriptions.asStateFlow()
    val triggerLogs: StateFlow<List<GkdTriggerLog>> = mutableLogs.asStateFlow()
    val totalSkipCount: StateFlow<Int> = mutableTotal.asStateFlow()
    val isLoaded: StateFlow<Boolean> = mutableIsLoaded.asStateFlow()
    val loadError: StateFlow<String?> = mutableLoadError.asStateFlow()

    init {
        if (!deferLoad) loadAll()
    }

    suspend fun ensureLoaded() {
        if (!isLoaded.value) withContext(Dispatchers.IO) { loadAll() }
    }

    private fun loadAll() = synchronized(lock) {
        if (isLoaded.value) return@synchronized
        runCatching {
            val savedSettings = read<GkdSettings>(settingsFile) ?: if (hasStoredFile(settingsFile)) {
                mutableLoadError.value = "无法读取 GKD 设置，已暂停跳广告"
                GkdSettings(enabled = false)
            } else GkdSettings()
            val savedMetas = read<List<GkdSubscriptionMeta>>(metasFile).orEmpty()
            val loaded = linkedMapOf<Long, GkdRawSubscription>()
            val defaultSplash = GkdSubscriptionParser.defaultBuiltInSplashSubscription()
            val metas = savedMetas.filter { it.id != CUSTOM_RULES_SUB_ID }.distinctBy { it.id }.mapNotNull { meta ->
                val stored = readSubscription(meta.id)
                val sub = (if (meta.id == BUILTIN_SPLASH_SUB_ID) {
                    if (stored == null || stored.version < defaultSplash.version) persistSplash(defaultSplash)
                    else stored
                } else stored) ?: return@mapNotNull null
                loaded[sub.id] = sub
                subscriptionMeta(sub, meta, meta.url, meta.updatedAt)
            }.toMutableList()
            if (savedMetas.none { it.id == BUILTIN_SPLASH_SUB_ID }) {
                val stored = readSubscription(BUILTIN_SPLASH_SUB_ID)
                val splash = if (stored != null && stored.version >= defaultSplash.version) stored
                    else persistSplash(defaultSplash)
                loaded[splash.id] = splash
                metas.add(0, subscriptionMeta(splash, null, null))
            }
            if (metas != savedMetas) {
                runCatching { writeAtomically(metasFile, metas) }.onFailure(::reportLoadError)
            }
            parseCustomRules(savedSettings.customRulesJson5)
                .onSuccess { custom -> if (custom != null) loaded[custom.id] = custom }
                .onFailure(::reportLoadError)

            val storedStats = read<SavedStats>(statsFile)
            val stats = storedStats ?: read<SavedStats>(legacyLogsFile) ?: SavedStats()
            val entries = stats.entries.sortedByDescending { it.timestampMs }.take(MAX_LOGS)
            val dailyCounts = stats.dailyCounts.ifEmpty { stats.entries.groupingBy { dateKey(it.timestampMs) }.eachCount() }
            val normalizedStats = stats.copy(
                entries = entries,
                totalSkipCount = stats.totalSkipCount.coerceAtLeast(entries.size),
                dailyCounts = keepRecentDates(dailyCounts),
            )
            if (normalizedStats != storedStats && (storedStats != null || hasStoredFile(legacyLogsFile))) {
                runCatching { writeAtomically(statsFile, normalizedStats) }.onFailure(::reportLoadError)
            }
            publishStats(normalizedStats)
            publishRuleInputs(settings = savedSettings, metas = metas.toList(), subscriptions = loaded.toMap())
        }.onFailure(::reportLoadError)
        mutableIsLoaded.value = true
    }

    fun updateSettings(transform: (GkdSettings) -> GkdSettings): Result<Unit> = mutate {
        val previous = mutableSettings.value
        val next = transform(previous)
        if (next == previous) return@mutate
        val custom = if (next.customRulesJson5 == previous.customRulesJson5) {
            mutableSubscriptions.value[CUSTOM_RULES_SUB_ID]
        } else {
            parseCustomRules(next.customRulesJson5).getOrThrow()?.also(::requireValidCustomRules)
        }
        persistSettings(next, custom)
    }

    fun setEnabled(enabled: Boolean) = updateSettings { it.copy(enabled = enabled) }

    fun setGroupEnabled(subId: Long, appId: String?, groupKey: Int, enabled: Boolean) = updateSettings {
        it.copy(groupOverrides = it.groupOverrides + (GkdOverrideKeys.groupKey(subId, appId, groupKey) to enabled))
    }

    fun setGlobalGroupEnabledForApp(subId: Long, groupKey: Int, appId: String, enabled: Boolean) = updateSettings {
        it.copy(groupOverrides = it.groupOverrides + (GkdOverrideKeys.globalAppKey(subId, groupKey, appId) to enabled))
    }

    fun clearGroupOverridesForSubscription(subId: Long) = updateSettings {
        val prefixes = listOf("g:$subId:", "ga:$subId:", "a:$subId:")
        it.copy(groupOverrides = it.groupOverrides.filterKeys { key -> prefixes.none { prefix -> key.startsWith(prefix) } })
    }

    fun isGroupEffectiveEnabled(subId: Long, appId: String?, group: GkdRawGroup): Boolean {
        val inputs = ruleInputs.value
        val overrides = inputs.settings.groupOverrides
        val sub = inputs.subscriptions[subId]
            ?: return overrides[GkdOverrideKeys.groupKey(subId, appId, group.key)] ?: group.enable ?: true
        return if (appId == null) GkdGroupPolicy.isGlobalGroupEnabled(sub, group, overrides)
        else GkdGroupPolicy.isAppGroupEnabled(sub, appId, group, overrides)
    }

    fun toggleExcludedApp(appId: String) = updateSettings {
        val excluded = it.excludedAppIds
        it.copy(excludedAppIds = if (appId in excluded) excluded - appId else excluded + appId)
    }

    fun saveCustomRules(rawJson5: String): Result<GkdRawSubscription?> = runCatching {
        val custom = parseCustomRules(rawJson5).getOrThrow()
        custom?.let(::requireValidCustomRules)
        storeCustomRules(rawJson5, custom).getOrThrow()
        custom
    }

    fun saveCustomRulesWithReport(rawJson5: String): Result<RuleValidationReport> = runCatching {
        val custom = requireNotNull(parseCustomRules(rawJson5).getOrThrow()) { "没有可运行的自定义规则" }
        val report = requireValidCustomRules(custom)
        storeCustomRules(rawJson5, custom).getOrThrow()
        report
    }

    private fun requireValidCustomRules(custom: GkdRawSubscription): RuleValidationReport {
        val report = GkdRuleEngine.validateSubscription(custom)
        require(report.validRuleCount > 0) { report.warnings.joinToString("；").ifBlank { "没有可运行的自定义规则" } }
        return report
    }

    private fun storeCustomRules(rawJson5: String, custom: GkdRawSubscription?): Result<Unit> = mutate {
        val next = mutableSettings.value.copy(customRulesJson5 = rawJson5)
        if (next != mutableSettings.value) persistSettings(next, custom)
    }

    suspend fun addOrUpdateSubscriptionFromUrl(url: String): Result<GkdSubscriptionMeta> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val parsed = runCatching { downloadSubscription(url) }
        ensureActive()
        val sub = parsed.getOrElse { return@withContext Result.failure(it) }
        mutate {
            ensureActive()
            saveSubscription(sub, url)
        }
    }

    fun importSubscriptionJson(rawText: String, sourceUrl: String? = null): Result<GkdSubscriptionMeta> {
        val sub = runCatching {
            checkInputSize(rawText)
            GkdSubscriptionParser.parseSubscription(rawText).getOrThrow()
        }.getOrElse { return Result.failure(it) }
        return mutate { saveSubscription(sub, sourceUrl) }
    }

    fun setSubscriptionEnabled(subId: Long, enabled: Boolean): Result<Unit> = mutate {
        val previous = mutableMetas.value
        val next = previous.map { if (it.id == subId) it.copy(enabled = enabled) else it }
        if (next == previous) return@mutate
        writeAtomically(metasFile, next)
        publishRuleInputs(metas = next)
    }

    fun removeSubscription(subId: Long): Result<Boolean> = mutate {
        if (subId == BUILTIN_SPLASH_SUB_ID || subId == CUSTOM_RULES_SUB_ID) return@mutate false
        val previous = mutableMetas.value
        val next = previous.filterNot { it.id == subId }
        if (next == previous) return@mutate false
        writeAtomically(metasFile, next)
        remoteGenerations.remove(subId)
        publishRuleInputs(metas = next, subscriptions = mutableSubscriptions.value - subId)
        val file = subscriptionFile(subId)
        // The metadata commit makes any leftover file unreachable on reload.
        runCatching {
            file.delete()
            backupOf(file).delete()
        }
        true
    }

    suspend fun refreshSubscriptionById(subId: Long): Result<GkdSubscriptionMeta> =
        refreshRemoteSubscription(subId).map { it.meta }

    private suspend fun refreshRemoteSubscription(subId: Long): Result<RemoteRefresh> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val start = synchronized(lock) {
            val meta = mutableMetas.value.firstOrNull { it.id == subId && !it.isBuiltIn && !it.url.isNullOrBlank() }
                ?: return@withContext Result.failure(IllegalArgumentException("没有可刷新的远程订阅：$subId"))
            meta to remoteGenerations.getOrPut(subId) { Any() }
        }
        val (original, generation) = start
        val url = requireNotNull(original.url)
        val parsed = runCatching { downloadSubscription(url) }
        ensureActive()
        val sub = parsed.getOrElse { return@withContext Result.failure(it) }
        if (sub.id != subId) {
            return@withContext Result.failure(IllegalArgumentException("订阅 ID 已更改：$subId → ${sub.id}"))
        }
        mutate {
            ensureActive()
            val latest = mutableMetas.value.firstOrNull { it.id == subId }
            check(latest != null && latest.url == url && remoteGenerations[subId] === generation) { "订阅已移除或地址已更改" }
            require(sub.version >= latest.version) { "订阅版本降级：${latest.version} → ${sub.version}" }
            if (sub.version == latest.version) RemoteRefresh(latest, updated = false)
            else RemoteRefresh(saveSubscription(sub, url), updated = true)
        }
    }

    fun cancelActiveNetworkCalls() {
        activeNetworkCalls.forEach(Call::cancel)
    }

    suspend fun refreshAllRemoteSubscriptions(): Result<String> = refreshAllRemoteSubscriptionsDetailed().mapCatching { summary ->
        if (summary.failedCount > 0) throw IOException(summary.message)
        summary.message
    }

    suspend fun refreshAllRemoteSubscriptionsDetailed(): Result<BatchRefreshSummary> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val remote = subscriptionMetas.value.filter { !it.isBuiltIn && !it.url.isNullOrBlank() }
        var updated = 0
        var current = 0
        var failed = 0
        var firstError: String? = null
        for (meta in remote) {
            ensureActive()
            refreshRemoteSubscription(meta.id).onSuccess {
                if (it.updated) updated++ else current++
            }.onFailure {
                failed++
                if (firstError == null) firstError = it.localizedMessage
            }
        }
        val summary = "已更新 $updated 个订阅，$current 个已是最新"
        val message = if (failed == 0) summary else "$summary，$failed 个更新失败" +
            firstError?.let { "：$it" }.orEmpty()
        Result.success(BatchRefreshSummary(updated, current, failed, message))
    }

    fun recordTriggerLog(log: GkdTriggerLog): Result<Unit> = mutate {
        val old = mutableStats.value
        val entries = (listOf(log) + old.entries).sortedByDescending { it.timestampMs }.take(MAX_LOGS)
        val key = dateKey(log.timestampMs)
        val dailyCounts = keepRecentDates(old.dailyCounts + (key to increment(old.dailyCounts[key] ?: 0)))
        persistStats(SavedStats(entries, increment(old.totalSkipCount), dailyCounts))
    }

    fun clearTriggerLogs(): Result<Unit> = mutate {
        val old = mutableStats.value
        if (old.entries.isNotEmpty()) persistStats(old.copy(entries = emptyList()))
    }

    fun todaySkipCount(nowMs: Long = System.currentTimeMillis()): Int = mutableStats.value.dailyCounts[dateKey(nowMs)] ?: 0

    private fun dateKey(nowMs: Long): String = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    private fun keepRecentDates(counts: Map<String, Int>): Map<String, Int> {
        val dates = counts.keys.mapNotNull { key -> runCatching { LocalDate.parse(key) }.getOrNull() }
        val earliest = dates.maxOrNull()?.minusDays(DAILY_RETENTION_DAYS - 1) ?: return emptyMap()
        return dates.filter { it >= earliest }.associate { it.toString() to counts.getValue(it.toString()) }
    }

    private fun increment(count: Int): Int = if (count == Int.MAX_VALUE) count else count + 1

    private fun persistStats(next: SavedStats) {
        writeAtomically(statsFile, next)
        publishStats(next)
    }

    private fun publishStats(stats: SavedStats) {
        mutableStats.value = stats
        mutableTotal.value = stats.totalSkipCount
        mutableLogs.value = stats.entries
    }

    private fun persistSettings(next: GkdSettings, custom: GkdRawSubscription?) {
        writeAtomically(settingsFile, next)
        val subscriptions = mutableSubscriptions.value
        val nextSubscriptions = when {
            subscriptions[CUSTOM_RULES_SUB_ID] == custom -> subscriptions
            custom == null -> subscriptions - CUSTOM_RULES_SUB_ID
            else -> subscriptions + (custom.id to custom)
        }
        publishRuleInputs(settings = next, subscriptions = nextSubscriptions)
    }

    private fun publishRuleInputs(
        settings: GkdSettings = mutableSettings.value,
        metas: List<GkdSubscriptionMeta> = mutableMetas.value,
        subscriptions: Map<Long, GkdRawSubscription> = mutableSubscriptions.value,
    ) {
        mutableRuleInputs.value = GkdRuleInputs(settings, metas, subscriptions)
        mutableSettings.value = settings
        mutableMetas.value = metas
        mutableSubscriptions.value = subscriptions
    }

    private fun saveSubscription(input: GkdRawSubscription, sourceUrl: String?): GkdSubscriptionMeta {
        val sub = GkdSubscriptionParser.normalizeSubscription(input)
        require(sub.id != BUILTIN_SPLASH_SUB_ID && sub.id != CUSTOM_RULES_SUB_ID) { "订阅 ID ${sub.id} 为保留 ID" }
        val previous = mutableMetas.value
        val existing = previous.firstOrNull { it.id == sub.id }
        val originalUrl = sourceUrl ?: existing?.url
        val updateUrl = safeUpdateUrl(originalUrl, sub.updateUrl)
        val meta = subscriptionMeta(sub, existing, updateUrl)
        val file = subscriptionFile(sub.id)
        val hadPrimary = file.exists()
        writeAtomically(file, sub)
        val next = if (existing == null) previous + meta else previous.map { if (it.id == sub.id) meta else it }
        try {
            writeAtomically(metasFile, next)
        } catch (failure: Exception) {
            runCatching {
                if (hadPrimary) moveReplacing(backupOf(file), file)
                else Files.deleteIfExists(file.toPath())
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        if (existing?.url != meta.url) remoteGenerations.remove(sub.id)
        publishRuleInputs(metas = next, subscriptions = mutableSubscriptions.value + (sub.id to sub))
        return meta
    }

    private fun safeUpdateUrl(original: String?, declared: String?): String? {
        val candidate = declared?.toHttpUrlOrNull() ?: return original
        val base = original?.toHttpUrlOrNull() ?: return original
        return if (candidate.hasSameOriginAs(base)) candidate.toString() else original
    }

    private fun HttpUrl.hasSameOriginAs(other: HttpUrl): Boolean =
        scheme == other.scheme && host.equals(other.host, ignoreCase = true) && port == other.port

    private fun readSubscription(id: Long): GkdRawSubscription? =
        read<GkdRawSubscription>(subscriptionFile(id)) { it.id == id }?.let(GkdSubscriptionParser::normalizeSubscription)

    private fun persistSplash(default: GkdRawSubscription): GkdRawSubscription {
        runCatching { writeAtomically(subscriptionFile(default.id), default) }.onFailure(::reportLoadError)
        return default
    }

    private fun subscriptionFile(id: Long) = File(subscriptionsDir, "sub_$id.json")

    private fun subscriptionMeta(
        sub: GkdRawSubscription,
        previous: GkdSubscriptionMeta?,
        sourceUrl: String?,
        updatedAt: Long = System.currentTimeMillis(),
    ): GkdSubscriptionMeta {
        val groups = sub.globalGroups + sub.apps.flatMap { it.groups }
        val builtIn = sub.id == BUILTIN_SPLASH_SUB_ID
        return GkdSubscriptionMeta(
            id = sub.id,
            name = sub.name,
            version = sub.version,
            author = sub.author,
            url = if (builtIn) null else sourceUrl,
            enabled = previous?.enabled ?: true,
            isBuiltIn = builtIn,
            updatedAt = updatedAt,
            appCount = sub.apps.size,
            groupCount = groups.size,
            ruleCount = groups.sumOf { it.rules.size },
        )
    }

    private fun parseCustomRules(rawText: String): Result<GkdRawSubscription?> = runCatching {
        checkInputSize(rawText)
        if (rawText.isBlank()) null else GkdSubscriptionParser.parseCustomRules(rawText).getOrThrow()
            .let(GkdSubscriptionParser::normalizeSubscription)
    }

    private fun checkInputSize(rawText: String) {
        require(rawText.length <= MAX_RESPONSE_BYTES && rawText.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BYTES) {
            "订阅内容超过 12 MB"
        }
    }

    private suspend fun downloadSubscription(url: String): GkdRawSubscription {
        val originUrl = requireNotNull(url.toHttpUrlOrNull()) { "请输入 http:// 或 https:// 订阅地址" }
        var currentUrl = originUrl
        var redirectCount = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = request(currentUrl) { response ->
                if (response.code !in REDIRECT_CODES) {
                    DownloadStep.Body(readResponse(response))
                } else {
                    val nextUrl = response.header("Location")?.let(currentUrl::resolve)
                        ?: throw IOException("订阅重定向地址无效")
                    if (!nextUrl.hasSameOriginAs(originUrl)) throw IOException("拒绝跨源重定向")
                    if (redirectCount == MAX_REDIRECTS) throw IOException("订阅重定向次数过多")
                    DownloadStep.Redirect(nextUrl)
                }
            }
            when (step) {
                is DownloadStep.Body -> {
                    currentCoroutineContext().ensureActive()
                    return GkdSubscriptionParser.parseSubscription(step.text).getOrThrow()
                }
                is DownloadStep.Redirect -> {
                    currentUrl = step.url
                    redirectCount++
                }
            }
        }
    }

    private suspend fun <T> request(url: HttpUrl, handler: (Response) -> T): T {
        val call = httpClient.newCall(Request.Builder().url(url).build())
        activeNetworkCalls.add(call)
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        continuation.resumeWith(runCatching { response.use(handler) })
                    }
                })
            }
        } finally {
            activeNetworkCalls.remove(call)
        }
    }

    private fun readResponse(response: Response): String {
        if (!response.isSuccessful) throw IOException("下载订阅失败（HTTP ${response.code}）")
        val body = response.body ?: throw IOException("订阅响应为空")
        val source = body.source()
        if (body.contentLength() > MAX_RESPONSE_BYTES || source.request(MAX_RESPONSE_BYTES + 1)) {
            throw IOException("订阅响应超过 12 MB")
        }
        return source.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private inline fun <T> mutate(action: () -> T): Result<T> {
        if (!isLoaded.value) return Result.failure(IllegalStateException("GKD 设置正在加载"))
        return synchronized(lock) { runCatching(action) }
    }

    private fun reportLoadError(error: Throwable) {
        if (mutableLoadError.value == null) mutableLoadError.value = error.localizedMessage ?: "无法读取 GKD 数据"
    }

    private fun hasStoredFile(file: File): Boolean = !Files.notExists(file.toPath()) || !Files.notExists(backupOf(file).toPath())

    private inline fun <reified T> read(file: File, valid: (T) -> Boolean = { true }): T? {
        val primary = runCatching { json.decodeFromString<T>(file.readText()).takeIf(valid) }.getOrNull()
        if (primary != null) return primary
        val backup = backupOf(file)
        val recovered = runCatching { json.decodeFromString<T>(backup.readText()).takeIf(valid) }.getOrNull() ?: return null
        runCatching { moveReplacing(backup, file) }.onFailure(::reportLoadError)
        return recovered
    }

    private inline fun <reified T> writeAtomically(file: File, value: T) {
        val directory = requireNotNull(file.parentFile)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Cannot create $directory")
        }
        val temp = File(directory, "${file.name}.tmp")
        val backup = backupOf(file)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(json.encodeToString(value).toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            val movedPrimary = file.exists()
            if (movedPrimary) moveReplacing(file, backup)
            try {
                moveReplacing(temp, file)
            } catch (failure: Exception) {
                if (movedPrimary) {
                    runCatching { moveReplacing(backup, file) }.exceptionOrNull()?.let(failure::addSuppressed)
                }
                throw failure
            }
        } finally {
            runCatching { Files.deleteIfExists(temp.toPath()) }
        }
    }

    private fun moveReplacing(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), REPLACE_EXISTING)
        }
    }

    private fun backupOf(file: File) = File(file.parentFile, "${file.name}.bak")

    private data class RemoteRefresh(val meta: GkdSubscriptionMeta, val updated: Boolean)

    private sealed interface DownloadStep {
        data class Body(val text: String) : DownloadStep
        data class Redirect(val url: HttpUrl) : DownloadStep
    }

    @Serializable
    private data class SavedStats(
        val entries: List<GkdTriggerLog> = emptyList(),
        val totalSkipCount: Int = 0,
        val dailyCounts: Map<String, Int> = emptyMap(),
    )

    private companion object {
        const val MAX_LOGS = 200
        const val DAILY_RETENTION_DAYS = 30L
        const val MAX_RESPONSE_BYTES = 12L * 1024 * 1024
        const val MAX_REDIRECTS = 5
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val json = Json { ignoreUnknownKeys = true }
        val httpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }
}
