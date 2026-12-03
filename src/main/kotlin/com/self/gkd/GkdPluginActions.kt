package com.self.gkd

import com.self.gkd.model.GkdTriggerLog
import com.self.toolbox.pluginapi.HostAccessibilityBridge
import com.self.toolbox.pluginapi.PluginAction
import com.self.toolbox.pluginapi.PluginActionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal fun createGkdPluginActions(plugin: GkdPlugin): List<PluginAction> = listOf(
    GkdAction(
        plugin = plugin,
        id = "gkd_status",
        title = "查看跳广告状态",
        description = "查看跳广告开关、无障碍连接、跳过次数、启用的订阅和最近十条记录。",
        paramsSchemaJson = """{"type":"object","properties":{"include_matched_text":{"type":"boolean","default":false}}}""",
    ) { args ->
        val includeMatchedText = (args.opt("include_matched_text") as? Boolean) == true
        val repository = plugin.repository
        val enabled = repository.settings.value.enabled
        val connected = HostAccessibilityBridge.isConnected.value
        val today = repository.todaySkipCount()
        val total = repository.totalSkipCount.value
        val engine = plugin.engine.status.value
        val activeMetas = repository.subscriptionMetas.value.filter { it.enabled }
        val subscriptions = JSONArray()
        activeMetas.forEach { meta ->
            subscriptions.put(
                JSONObject()
                    .put("id", meta.id)
                    .put("name", meta.name)
                    .put("version", meta.version)
                    .put("app_count", meta.appCount)
                    .put("group_count", meta.groupCount)
                    .put("rule_count", meta.ruleCount),
            )
        }
        val logs = JSONArray()
        repository.triggerLogs.value.sortedByDescending { it.timestampMs }.take(10).forEach { log ->
            logs.put(log.toActionJson(includeMatchedText))
        }
        val payload = JSONObject()
            .put("enabled", enabled)
            .put("accessibility_connected", connected)
            .put("running", engine.running && enabled && connected)
            .put("today_skip_count", today)
            .put("total_skip_count", total)
            .put("active_subscription_count", activeMetas.size)
            .put("active_subscriptions", subscriptions)
            .put("compiled_app_count", engine.compiledAppCount)
            .put("compiled_rule_count", engine.compiledRuleCount)
            .put("recent_trigger_logs", logs)
        PluginActionResult(
            ok = true,
            summary = "今日跳过 $today 次，累计 $total 次，已加载 ${engine.compiledRuleCount} 条规则",
            payloadJson = payload.toString(),
        )
    },
    GkdAction(
        plugin = plugin,
        id = "gkd_toggle",
        title = "开启或暂停跳广告",
        description = "设置跳广告总开关。开启后需要 Toolbox 无障碍服务才能自动跳过。",
        paramsSchemaJson = """{"type":"object","properties":{"enabled":{"type":"boolean"}},"required":["enabled"]}""",
    ) { args ->
        val enabled = args.opt("enabled") as? Boolean
            ?: return@GkdAction invalidArgs("enabled 必须是布尔值")
        plugin.setAdSkippingEnabled(enabled)
        PluginActionResult(
            ok = true,
            summary = if (enabled) "已开启跳广告" else "已暂停跳广告",
            payloadJson = JSONObject().put("enabled", enabled).toString(),
        )
    },
    GkdAction(
        plugin = plugin,
        id = "gkd_update_subscriptions",
        title = "更新 GKD 订阅",
        description = "检查所有远程 GKD 订阅并返回更新结果。",
    ) {
        plugin.refreshSubscriptions().fold(
            onSuccess = { summary ->
                PluginActionResult(true, summary, JSONObject().put("summary", summary).toString())
            },
            onFailure = { PluginActionResult(false, it.message ?: "订阅更新失败") },
        )
    },
    GkdAction(
        plugin = plugin,
        id = "gkd_disable_rule",
        title = "禁用 GKD 规则组",
        description = "按订阅和规则组编号禁用规则。默认需要 app_id。禁用整个全局规则组需指定 is_global=true 和 global_scope=all。",
        paramsSchemaJson = """{
            "type":"object",
            "properties":{
                "subscription_id":{"type":"integer","description":"订阅编号"},
                "app_id":{"type":"string","description":"应用包名"},
                "group_key":{"type":"integer","description":"规则组编号"},
                "is_global":{"type":"boolean","default":false,"description":"是否为全局规则组"},
                "global_scope":{"type":"string","enum":["app","all"],"description":"全局规则的禁用范围，默认为 app"}
            },
            "required":["subscription_id","group_key"]
        }""".trimIndent(),
    ) { args ->
        val subscriptionId = args.opt("subscription_id").asJsonInteger()
            ?: return@GkdAction invalidArgs("subscription_id 必须是整数")
        val groupKey = args.opt("group_key").asJsonInteger()
            ?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
            ?: return@GkdAction invalidArgs("group_key 必须是有效的整数编号")
        val appId = if (args.isNull("app_id")) null else {
            (args.opt("app_id") as? String)?.trim()
                ?: return@GkdAction invalidArgs("app_id 必须是应用包名")
        }
        val isGlobal = if (args.isNull("is_global")) false else {
            args.opt("is_global") as? Boolean ?: return@GkdAction invalidArgs("is_global 必须是布尔值")
        }
        val globalScope = if (args.isNull("global_scope")) null else {
            args.opt("global_scope") as? String
                ?: return@GkdAction invalidArgs("global_scope 必须为 app 或 all")
        }
        disableGkdRuleAction(subscriptionId, groupKey, appId, isGlobal, globalScope, plugin::disableRule)
    },
)

internal fun disableGkdRuleAction(
    subscriptionId: Long,
    groupKey: Int,
    appId: String?,
    isGlobal: Boolean,
    globalScope: String?,
    disable: (Long, String?, Int, Boolean) -> Boolean,
): PluginActionResult {
    if (!isGlobal && appId.isNullOrBlank()) {
        return invalidArgs("禁用应用规则必须提供 app_id（若要禁用全局规则请传入 is_global=true）")
    }
    if (globalScope != null && globalScope != "app" && globalScope != "all") {
        return invalidArgs("global_scope 必须为 app 或 all")
    }
    val targetApp = when {
        isGlobal && globalScope == "all" -> null
        appId.isNullOrBlank() -> return invalidArgs("按应用禁用全局规则必须提供 app_id")
        else -> appId
    }
    if (!disable(subscriptionId, targetApp, groupKey, isGlobal)) {
        return PluginActionResult(false, "找不到对应的规则组")
    }
    return PluginActionResult(
        ok = true,
        summary = "已禁用规则组 $groupKey",
        payloadJson = JSONObject()
            .put("subscription_id", subscriptionId)
            .put("app_id", targetApp ?: JSONObject.NULL)
            .put("group_key", groupKey)
            .put("is_global", isGlobal)
            .put("enabled", false)
            .toString(),
    )
}

private class GkdAction(
    private val plugin: GkdPlugin,
    override val id: String,
    override val title: String,
    override val description: String,
    override val paramsSchemaJson: String = """{"type":"object","properties":{}}""",
    private val run: suspend (JSONObject) -> PluginActionResult,
) : PluginAction {
    override suspend fun execute(argsJson: String): PluginActionResult {
        val args = try {
            if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        } catch (_: JSONException) {
            return invalidArgs("参数 JSON 无效")
        }
        return withContext(Dispatchers.IO) {
            runGkdOperation {
                val repository = plugin.repository
                repository.ensureLoaded()
                check(repository.isLoaded.value) { repository.loadError.value ?: "无法加载跳广告数据" }
                run(args)
            }.getOrElse { PluginActionResult(false, it.message ?: "插件动作执行失败") }
        }
    }
}

private fun invalidArgs(message: String) = PluginActionResult(ok = false, summary = message)

private fun Any?.asJsonInteger(): Long? = when (this) {
    is Int -> toLong()
    is Long -> this
    else -> null
}

private fun GkdTriggerLog.toActionJson(includeMatchedText: Boolean): JSONObject = JSONObject()
    .put("timestamp_ms", timestampMs)
    .put("subscription_id", subscriptionId)
    .put("subscription_name", subscriptionName)
    .put("app_id", appId)
    .put("app_name", appName)
    .put("activity_id", activityId)
    .put("group_key", groupKey)
    .put("group_name", groupName)
    .put("rule_key", ruleKey ?: JSONObject.NULL)
    .put("rule_name", ruleName ?: JSONObject.NULL)
    .put("is_global", isGlobal)
    .put("action", action)
    .apply { if (includeMatchedText) put("matched_text", matchedText.take(60)) }
