package com.self.gkd.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.self.gkd.model.GkdSettings
import com.self.gkd.model.GkdTriggerLog

@Composable
internal fun GkdHomeScreen(
    settings: GkdSettings,
    accessibilityConnected: Boolean,
    todaySkipCount: Int,
    totalSkipCount: Int,
    compiledRuleCount: Int,
    logs: List<GkdTriggerLog>,
    loadError: String?,
    onEnabledChange: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenSubscriptions: () -> Unit,
    onClearLogs: () -> Unit,
    onDisableRule: (GkdTriggerLog) -> Unit,
) {
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var loadErrorDismissed by rememberSaveable(loadError) { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (loadError != null && !loadErrorDismissed) {
            item { LoadErrorBanner(loadError, onDismiss = { loadErrorDismissed = true }) }
        }
        if (!accessibilityConnected) {
            item { AccessibilityBanner(onOpenAccessibilitySettings) }
        }
        item {
            SkipControlCard(
                enabled = settings.enabled,
                connected = accessibilityConnected,
                today = todaySkipCount,
                total = totalSkipCount,
                rules = compiledRuleCount,
                onEnabledChange = onEnabledChange,
            )
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "最近跳过记录",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (logs.isNotEmpty()) {
                    TextButton(onClick = { confirmClear = true }) { Text("清空") }
                }
            }
        }
        if (logs.isEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("还没有跳过记录", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "规则触发后，应用和规则名称会显示在这里。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = onOpenSubscriptions) { Text("去添加 GKD 订阅") }
                    }
                }
            }
        }
        items(logs, key = { it.id }) { log ->
            TriggerLogCard(log) { onDisableRule(log) }
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空跳过记录？") },
            confirmButton = {
                TextButton(onClick = {
                    onClearLogs()
                    confirmClear = false
                }) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun LoadErrorBanner(message: String, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceVariant,
        contentColor = colors.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    }
}

@Composable
private fun AccessibilityBanner(onOpenSettings: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.secondary.copy(alpha = 0.6f)),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.AccessibilityNew,
                contentDescription = null,
                tint = colors.secondary,
                modifier = Modifier.size(22.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("无障碍服务未连接", style = MaterialTheme.typography.titleMedium)
                Text(
                    "复用 Toolbox 无障碍服务即可，无需开启第二个服务。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Button(onClick = onOpenSettings) { Text("打开无障碍设置") }
            }
        }
    }
}

@Composable
private fun SkipControlCard(
    enabled: Boolean,
    connected: Boolean,
    today: Int,
    total: Int,
    rules: Int,
    onEnabledChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val status = when {
        !enabled -> "已暂停"
        !connected -> "无障碍未连接"
        else -> "运行中"
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("自动跳过广告", style = MaterialTheme.typography.titleMedium)
                    StatusBadge(status, highlighted = enabled && connected)
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = onEnabledChange,
                    modifier = Modifier.semantics { contentDescription = "自动跳过广告" },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricPill("今日跳过", today, Modifier.weight(1f))
                MetricPill("累计跳过", total, Modifier.weight(1f))
                MetricPill("已加载规则", rules, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun MetricPill(label: String, count: Int, modifier: Modifier) {
    Surface(modifier = modifier, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(count.toString(), style = MaterialTheme.typography.titleMedium)
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TriggerLogCard(log: GkdTriggerLog, onDisableRule: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.5.dp, colors.outlineVariant),
        color = colors.surface,
    ) {
        Column(
            modifier = Modifier.padding(start = 14.dp, top = 12.dp, end = 12.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = log.appName.ifBlank { log.appId },
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                )
                val timePattern = if (DateUtils.isToday(log.timestampMs)) "HH:mm:ss" else "MM-dd HH:mm"
                Text(
                    text = DateFormat.format(timePattern, log.timestampMs).toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Text(log.groupName, style = MaterialTheme.typography.bodyMedium)
            if (log.matchedText.isNotBlank()) {
                Text(
                    text = "匹配文本：${log.matchedText}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusBadge(actionLabel(log.action))
                TextButton(onClick = onDisableRule) {
                    Text(if (log.isGlobal) "在此应用禁用" else "禁用规则")
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(label: String, highlighted: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = if (highlighted) colors.primary else colors.surfaceVariant,
        contentColor = if (highlighted) colors.onPrimary else colors.onSurface,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
    }
}

private fun actionLabel(action: String): String = when (action) {
    "click", "clickNode", "clickCenter" -> "点击"
    "longClick", "longClickNode", "longClickCenter" -> "长按"
    "back", "backPress" -> "返回"
    else -> action
}
