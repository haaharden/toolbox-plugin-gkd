package com.self.gkd.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.self.gkd.data.GkdRepository
import com.self.gkd.launchMutation
import com.self.gkd.model.CUSTOM_RULES_SUB_ID
import com.self.gkd.model.GkdSettings
import com.self.gkd.model.GkdTriggerLog
import com.self.gkd.runGkdOperation
import com.self.toolbox.coreui.ToolboxHeaderIconButton
import com.self.toolbox.coreui.ToolboxSettingsGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GkdSettingsScreen(
    settings: GkdSettings,
    recentLogs: List<GkdTriggerLog>,
    repository: GkdRepository,
    onMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val hasCustomOverrides = remember(settings.groupOverrides) {
        settings.groupOverrides.keys.any { key ->
            key.startsWith("g:$CUSTOM_RULES_SUB_ID:") || key.startsWith("a:$CUSTOM_RULES_SUB_ID:") ||
                key.startsWith("ga:$CUSTOM_RULES_SUB_ID:")
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ToolboxHeaderIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", onClick = onBack)
            Text("跳广告设置", style = MaterialTheme.typography.headlineMedium)
        }
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            ToolboxSettingsGroup(title = "跳过行为") {
                GkdSettingToggle("跳过时轻提示 Toast", settings.showSkipToast) { value ->
                    repository.launchMutation(scope, onMessage, "无法保存跳过行为设置") {
                        repository.updateSettings { it.copy(showSkipToast = value) }.getOrThrow()
                        null
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                GkdSettingToggle("Zai 自动操作时暂停跳过", settings.pauseDuringZaiAgent) { value ->
                    repository.launchMutation(scope, onMessage, "无法保存跳过行为设置") {
                        repository.updateSettings { it.copy(pauseDuringZaiAgent = value) }.getOrThrow()
                        null
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                GkdSettingToggle("每日自动检查订阅更新", settings.autoUpdateSubscriptions) { value ->
                    repository.launchMutation(scope, onMessage, "无法保存自动更新设置") {
                        repository.updateSettings { it.copy(autoUpdateSubscriptions = value) }.getOrThrow()
                        null
                    }
                }
            }
            ExcludedAppsSection(settings.excludedAppIds, recentLogs) { id, excluded ->
                repository.launchMutation(scope, onMessage, "无法保存应用白名单") {
                    repository.updateSettings { current ->
                        val apps = current.excludedAppIds
                        current.copy(excludedAppIds = if (excluded) apps + id else apps - id)
                    }.getOrThrow()
                    null
                }
            }
            CustomRulesSection(settings.customRulesJson5, hasCustomOverrides, repository, onMessage)
        }
    }
}

@Composable
private fun GkdSettingToggle(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onCheckedChange, modifier = Modifier.semantics { contentDescription = label })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExcludedAppsSection(
    excludedAppIds: Set<String>,
    recentLogs: List<GkdTriggerLog>,
    onExcludedChange: (String, Boolean) -> Unit,
) {
    var packageId by rememberSaveable { mutableStateOf("") }
    var packageError by rememberSaveable { mutableStateOf(false) }
    val suggestions = remember(recentLogs, excludedAppIds) {
        recentLogs.asSequence()
            .filter { it.appId.isNotBlank() && it.appId !in excludedAppIds }
            .distinctBy { it.appId }
            .take(6)
            .toList()
    }
    fun addInputPackage() {
        val trimmed = packageId.trim()
        packageError = !AndroidPackageName.matches(trimmed)
        if (!packageError) {
            onExcludedChange(trimmed, true)
            packageId = ""
        }
    }

    ToolboxSettingsGroup(title = "应用白名单", caption = "在以下应用内暂停跳广告。") {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (excludedAppIds.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    excludedAppIds.sorted().forEach { id ->
                        InputChip(
                            selected = false,
                            onClick = { onExcludedChange(id, false) },
                            label = { Text(id, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { Icon(Icons.Rounded.Close, null, modifier = Modifier.size(16.dp)) },
                            modifier = Modifier.semantics { contentDescription = "移除 $id" },
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = packageId,
                    onValueChange = {
                        packageId = it
                        packageError = false
                    },
                    modifier = Modifier.weight(1f),
                    label = { Text("应用包名") },
                    singleLine = true,
                    isError = packageError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { addInputPackage() }),
                )
                Button(onClick = ::addInputPackage, enabled = packageId.isNotBlank()) { Text("添加") }
            }
            if (packageError) {
                Text(
                    "请输入有效的应用包名，例如 com.example.app。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (suggestions.isNotEmpty()) {
                Text("最近触发的应用", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    suggestions.forEach { log ->
                        AssistChip(
                            onClick = { onExcludedChange(log.appId, true) },
                            label = {
                                Text(log.appName.ifBlank { log.appId }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            modifier = Modifier.semantics { contentDescription = "排除 ${log.appId}" },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomRulesSection(
    savedRules: String,
    hasOverrides: Boolean,
    repository: GkdRepository,
    onMessage: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(savedRules) }
    var message by remember { mutableStateOf<String?>(null) }
    var hasError by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    ToolboxSettingsGroup(title = "自定义 GKD 规则（JSON5）") {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    message = null
                    hasError = false
                },
                label = { Text("JSON5 规则") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 5,
                maxLines = 10,
                isError = hasError,
                readOnly = saving,
            )
            Button(
                enabled = !saving,
                onClick = {
                    saving = true
                    message = null
                    hasError = false
                    val input = draft
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                runGkdOperation {
                                    if (input.isBlank()) {
                                        repository.saveCustomRules(input).getOrThrow()
                                        "已清除自定义规则"
                                    } else {
                                        val report = repository.saveCustomRulesWithReport(input).getOrThrow()
                                        buildString {
                                            append("已加载 ${report.validGroupCount} 组 / ${report.validRuleCount} 条规则")
                                            if (report.skippedRuleCount > 0) {
                                                append("\n已跳过 ${report.skippedRuleCount} 条规则")
                                            }
                                            report.warnings.forEach { append("\n• ").append(it) }
                                        }
                                    }
                                }
                            }
                            result.fold(
                                onSuccess = { message = it },
                                onFailure = { error ->
                                    hasError = true
                                    val failure = error.message ?: "保存自定义规则失败"
                                    message = failure
                                    onMessage(failure)
                                },
                            )
                        } finally {
                            saving = false
                        }
                    }
                },
            ) {
                if (saving) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Text("校验并保存")
                }
            }
            if (hasOverrides) {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        repository.launchMutation(scope, onMessage, "无法重置自定义规则屏蔽") {
                            repository.clearGroupOverridesForSubscription(CUSTOM_RULES_SUB_ID).getOrThrow()
                            "已重置自定义规则屏蔽"
                        }
                    },
                ) { Text("重置自定义规则屏蔽") }
            }
            message?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

private val AndroidPackageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
