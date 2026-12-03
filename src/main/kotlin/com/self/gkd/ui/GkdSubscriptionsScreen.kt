package com.self.gkd.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.self.gkd.data.GkdRepository
import com.self.gkd.launchMutation
import com.self.gkd.model.GkdGroupPolicy
import com.self.gkd.model.GkdRawApp
import com.self.gkd.model.GkdRawGroup
import com.self.gkd.model.GkdRawSubscription
import com.self.gkd.model.GkdSubscriptionMeta
import com.self.gkd.runGkdOperation
import com.self.toolbox.coreui.ToolboxHeaderIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GkdSubscriptionsScreen(
    repository: GkdRepository,
    onRefreshAll: suspend () -> Result<String>,
    onRefreshSubscription: suspend (Long) -> Result<GkdSubscriptionMeta>,
    onAddRemote: suspend (String) -> Result<GkdSubscriptionMeta>,
    onMessage: (String) -> Unit,
) {
    val metas by repository.subscriptionMetas.collectAsState()
    val subscriptions by repository.subscriptions.collectAsState()
    val scope = rememberCoroutineScope()
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    var refreshingAll by remember { mutableStateOf(false) }
    var refreshingId by remember { mutableStateOf<Long?>(null) }
    val updating = refreshingAll || refreshingId != null
    val selectedSubscription = selectedId?.let(subscriptions::get)

    if (selectedSubscription != null) {
        BackHandler { selectedId = null }
        RuleManagerScreen(selectedSubscription, repository, onMessage, onBack = { selectedId = null })
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { showAdd = true },
                    enabled = !updating,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.padding(end = 4.dp).size(18.dp))
                    Text("添加订阅")
                }
                OutlinedButton(
                    onClick = {
                        refreshingAll = true
                        scope.launch {
                            try {
                                onMessage(onRefreshAll().getOrElse { it.message ?: "订阅更新失败" })
                            } finally {
                                refreshingAll = false
                            }
                        }
                    },
                    enabled = !updating && metas.any { !it.url.isNullOrBlank() },
                    modifier = Modifier.weight(1f),
                ) {
                    if (refreshingAll) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(18.dp))
                    }
                    Text("全部更新", modifier = Modifier.padding(start = 4.dp))
                }
            }
        }
        items(metas, key = { it.id }) { meta ->
            SubscriptionCard(
                meta = meta,
                canManageRules = meta.id in subscriptions,
                refreshing = refreshingId == meta.id,
                canModifyList = !updating,
                onEnabledChange = { enabled ->
                    repository.launchMutation(scope, onMessage, "无法更改订阅开关") {
                        repository.setSubscriptionEnabled(meta.id, enabled).getOrThrow()
                        null
                    }
                },
                onManage = { selectedId = meta.id },
                onRefresh = {
                    refreshingId = meta.id
                    scope.launch {
                        try {
                            val result = onRefreshSubscription(meta.id)
                            onMessage(result.fold(
                                onSuccess = { "已刷新「${it.name}」v${it.version}" },
                                onFailure = { it.message ?: "订阅更新失败" },
                            ))
                        } finally {
                            refreshingId = null
                        }
                    }
                },
                onDelete = { deleteId = meta.id },
            )
        }
    }

    if (showAdd) {
        AddSubscriptionDialog(
            onDismiss = { showAdd = false },
            onAdd = { remote, raw ->
                if (remote) onAddRemote(raw.trim()) else {
                    withContext(Dispatchers.IO) {
                        repository.ensureLoaded()
                        check(repository.isLoaded.value) { repository.loadError.value ?: "无法加载跳广告数据" }
                        repository.importSubscriptionJson(raw)
                    }
                }
            },
            onMessage = onMessage,
            onAdded = { meta ->
                showAdd = false
                onMessage("已添加「${meta.name}」v${meta.version}")
            },
        )
    }
    metas.firstOrNull { it.id == deleteId }?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text("删除订阅？") },
            text = { Text("「${target.name}」中的规则将停止使用。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteId = null
                    repository.launchMutation(scope, onMessage, "无法删除此订阅") {
                        check(repository.removeSubscription(target.id).getOrThrow()) { "无法删除此订阅" }
                        "已删除「${target.name}」"
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun SubscriptionCard(
    meta: GkdSubscriptionMeta,
    canManageRules: Boolean,
    refreshing: Boolean,
    canModifyList: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onManage: () -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 14.dp, top = 12.dp, end = 12.dp, bottom = 4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(meta.name, style = MaterialTheme.typography.titleMedium)
                    val author = meta.author?.takeIf { it.isNotBlank() }
                    Text(
                        text = if (author != null) "v${meta.version} · $author" else "v${meta.version}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Switch(meta.enabled, onEnabledChange, modifier = Modifier.semantics { contentDescription = meta.name })
            }
            Text(
                text = "${meta.appCount} 个应用 · ${meta.groupCount} 组 · ${meta.ruleCount} 条规则",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onManage, enabled = canManageRules) { Text("管理规则") }
                Spacer(Modifier.weight(1f))
                if (!meta.url.isNullOrBlank()) {
                    IconButton(onClick = onRefresh, enabled = canModifyList) {
                        if (refreshing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Refresh, "刷新 ${meta.name}")
                        }
                    }
                }
                if (!meta.isBuiltIn) {
                    IconButton(onClick = onDelete, enabled = canModifyList) {
                        Icon(Icons.Rounded.DeleteOutline, "删除 ${meta.name}")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddSubscriptionDialog(
    onDismiss: () -> Unit,
    onAdd: suspend (isRemote: Boolean, raw: String) -> Result<GkdSubscriptionMeta>,
    onMessage: (String) -> Unit,
    onAdded: (GkdSubscriptionMeta) -> Unit,
) {
    var remote by rememberSaveable { mutableStateOf(true) }
    var url by rememberSaveable { mutableStateOf("") }
    var rawJson by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var errorText by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val input = if (remote) url else rawJson

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = !adding, dismissOnClickOutside = !adding),
        title = { Text("添加订阅") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = remote,
                        onClick = {
                            remote = true
                            errorText = null
                        },
                        label = { Text("URL 订阅链接") },
                        enabled = !adding,
                    )
                    FilterChip(
                        selected = !remote,
                        onClick = {
                            remote = false
                            errorText = null
                        },
                        label = { Text("粘贴本地 JSON5") },
                        enabled = !adding,
                    )
                }
                if (remote) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SubscriptionPresets.forEach { (name, presetUrl) ->
                            AssistChip(
                                onClick = {
                                    url = presetUrl
                                    errorText = null
                                },
                                label = { Text(name) },
                                enabled = !adding,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            errorText = null
                        },
                        label = { Text("订阅 URL") },
                        singleLine = true,
                        readOnly = adding,
                        isError = errorText != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = rawJson,
                        onValueChange = {
                            rawJson = it
                            errorText = null
                        },
                        label = { Text("订阅 JSON5") },
                        minLines = 4,
                        maxLines = 8,
                        readOnly = adding,
                        isError = errorText != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = input.isNotBlank() && !adding,
                onClick = {
                    adding = true
                    errorText = null
                    val addRemote = remote
                    scope.launch {
                        try {
                            runGkdOperation { onAdd(addRemote, input).getOrThrow() }.fold(
                                onSuccess = onAdded,
                                onFailure = {
                                    val message = it.message ?: "添加订阅失败"
                                    errorText = message
                                    onMessage(message)
                                },
                            )
                        } finally {
                            adding = false
                        }
                    }
                },
            ) {
                if (adding) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(if (remote) "正在下载…" else "正在导入…", Modifier.padding(start = 8.dp))
                } else {
                    Text("添加")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !adding) { Text("取消") } },
    )
}

private val SubscriptionPresets = listOf(
    "id667 订阅" to "https://gkd-subscription-667.pages.dev/gkd.json5",
    "甘霖订阅" to "https://registry.npmmirror.com/@ganlinte/gkd-subscription/latest/files/dist/ganlin_gkd.json5",
    "奥怪订阅" to "https://raw.githubusercontent.com/aoguai/subscription/custom/dist/aoguai_gkd.json5",
)

private sealed interface RuleListRow {
    val key: String

    data class SectionHeader(override val key: String, val title: String) : RuleListRow
    data class GlobalGroupItem(override val key: String, val group: GkdRawGroup) : RuleListRow
    data class AppHeaderItem(
        override val key: String,
        val app: GkdRawApp,
        val groupCount: Int,
        val expanded: Boolean,
    ) : RuleListRow
    data class AppGroupItem(override val key: String, val appId: String, val group: GkdRawGroup) : RuleListRow
    data class Empty(val searching: Boolean) : RuleListRow {
        override val key = "empty"
    }
}

@Composable
private fun RuleManagerScreen(
    subscription: GkdRawSubscription,
    repository: GkdRepository,
    onMessage: (String) -> Unit,
    onBack: () -> Unit,
) {
    var search by rememberSaveable(subscription.id) { mutableStateOf("") }
    val query = search.trim()
    val settings by repository.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var expandedAppIds by remember(subscription.id) { mutableStateOf<Set<String>>(emptySet()) }
    var collapsedAppIds by remember(subscription.id) { mutableStateOf<Set<String>>(emptySet()) }
    var debouncedQuery by remember(subscription.id) { mutableStateOf(query) }
    var rows by remember(subscription.id) { mutableStateOf<List<RuleListRow>?>(null) }

    LaunchedEffect(query) {
        delay(180)
        debouncedQuery = query
    }
    LaunchedEffect(debouncedQuery, subscription, expandedAppIds, collapsedAppIds) {
        val filter = debouncedQuery
        val expandedIds = expandedAppIds
        val collapsedIds = collapsedAppIds
        rows = withContext(Dispatchers.Default) {
            buildList {
                subscription.globalGroups.forEachIndexed { index, group ->
                    ensureActive()
                    if (group.name.contains(filter, ignoreCase = true)) {
                        if (isEmpty()) add(RuleListRow.SectionHeader("globals", "全局规则组"))
                        add(RuleListRow.GlobalGroupItem("global_${group.key}_$index", group))
                    }
                }
                var hasApps = false
                subscription.apps.forEachIndexed { index, app ->
                    ensureActive()
                    val appMatches = app.id.contains(filter, ignoreCase = true) ||
                        app.name.orEmpty().contains(filter, ignoreCase = true)
                    val groups = app.groups.withIndex().filter { (_, group) ->
                        appMatches || group.name.contains(filter, ignoreCase = true)
                    }
                    if (groups.isEmpty()) return@forEachIndexed
                    if (!hasApps) {
                        add(RuleListRow.SectionHeader("apps", "应用规则组"))
                        hasApps = true
                    }
                    val expanded = app.id in expandedIds || (filter.isNotEmpty() && app.id !in collapsedIds)
                    add(RuleListRow.AppHeaderItem("app_header_${app.id}_$index", app, groups.size, expanded))
                    if (expanded) {
                        groups.forEach { (groupIndex, group) ->
                            add(RuleListRow.AppGroupItem("app_group_${app.id}_${index}_${group.key}_$groupIndex", app.id, group))
                        }
                    }
                }
                if (isEmpty()) add(RuleListRow.Empty(filter.isNotEmpty()))
            }
        }
    }

    val changeGroup: (String?, GkdRawGroup, Boolean) -> Unit = { appId, group, enabled ->
        repository.launchMutation(scope, onMessage, "无法更改规则开关") {
            repository.setGroupEnabled(subscription.id, appId, group.key, enabled).getOrThrow()
            null
        }
    }
    val colors = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolboxHeaderIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回订阅列表", onClick = onBack)
            Column(Modifier.weight(1f)) {
                Text("管理规则", style = MaterialTheme.typography.titleMedium)
                Text(
                    subscription.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text("搜索应用、包名或规则组") },
            singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        val visibleRows = rows
        if (visibleRows == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp))
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(visibleRows, key = { it.key }) { row ->
                when (row) {
                    is RuleListRow.SectionHeader -> RuleSectionHeading(row.title)
                    is RuleListRow.GlobalGroupItem -> RuleGroupCard(
                        row.group,
                        GkdGroupPolicy.isGlobalGroupEnabled(subscription, row.group, settings.groupOverrides),
                    ) { changeGroup(null, row.group, it) }
                    is RuleListRow.AppHeaderItem -> AppGroupsHeader(row.app, row.groupCount, row.expanded) {
                        val appId = row.app.id
                        if (row.expanded) {
                            expandedAppIds -= appId
                            collapsedAppIds += appId
                        } else {
                            expandedAppIds += appId
                            collapsedAppIds -= appId
                        }
                    }
                    is RuleListRow.AppGroupItem -> RuleGroupCard(
                        row.group,
                        GkdGroupPolicy.isAppGroupEnabled(subscription, row.appId, row.group, settings.groupOverrides),
                        modifier = Modifier.padding(start = 12.dp),
                    ) { changeGroup(row.appId, row.group, it) }
                    is RuleListRow.Empty -> Text(
                        if (row.searching) "找不到符合条件的规则组" else "此订阅没有规则组",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun RuleSectionHeading(title: String) {
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
}

@Composable
private fun AppGroupsHeader(app: GkdRawApp, groupCount: Int, expanded: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起规则" else "展开规则", onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val name = app.name.orEmpty().ifBlank { app.id }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                if (name != app.id) {
                    Text(app.id, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            Text("$groupCount 组", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
        }
    }
}

@Composable
private fun RuleGroupCard(
    group: GkdRawGroup,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.outlineVariant),
    ) {
        GroupToggle(group, enabled, onCheckedChange)
    }
}

@Composable
private fun GroupToggle(group: GkdRawGroup, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(group.name, style = MaterialTheme.typography.bodyMedium)
            group.desc?.takeIf { it.isNotBlank() }?.let { description ->
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(enabled, onCheckedChange, modifier = Modifier.semantics { contentDescription = group.name })
    }
}
