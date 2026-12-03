package com.self.gkd.model

import kotlinx.serialization.Serializable

const val BUILTIN_SPLASH_SUB_ID = -2L
const val CUSTOM_RULES_SUB_ID = -1L

@Serializable
data class GkdRawCategory(val key: Int, val name: String, val enable: Boolean? = null)

@Serializable
data class GkdIntRangeFilter(
    val include: List<Long> = emptyList(),
    val exclude: List<Long> = emptyList(),
    val minimum: Long? = null,
    val maximum: Long? = null,
)

@Serializable
data class GkdStringSetFilter(
    val include: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
)

@Serializable
data class GkdRulePosition(
    val left: String? = null,
    val top: String? = null,
    val right: String? = null,
    val bottom: String? = null,
    val x: String? = null,
    val y: String? = null,
)

@Serializable
data class GkdRawRule(
    val key: Int? = null,
    val name: String? = null,
    val preKeys: List<Int> = emptyList(),
    val action: String? = null,
    val position: GkdRulePosition? = null,
    val matches: List<String> = emptyList(),
    val excludeMatches: List<String> = emptyList(),
    val anyMatches: List<String> = emptyList(),
    val activityIds: List<String> = emptyList(),
    val excludeActivityIds: List<String> = emptyList(),
    val fastQuery: Boolean? = null,
    val matchRoot: Boolean? = null,
    val matchDelay: Long? = null,
    val matchTime: Long? = null,
    val actionDelay: Long? = null,
    val actionCd: Long? = null,
    val actionMaximum: Int? = null,
    val actionMaximumKey: Int? = null,
    val actionCdKey: Int? = null,
    val order: Int? = null,
    val priorityTime: Long? = null,
    val forcedTime: Long? = null,
    val resetMatch: String? = null,
    val excludeAllMatches: List<String> = emptyList(),
    val apps: List<GkdGlobalGroupAppRule> = emptyList(),
    val versionCodes: GkdIntRangeFilter? = null,
    val versionNames: GkdStringSetFilter? = null,
    val hasUnsupportedConstraint: Boolean = false,
)

@Serializable
data class GkdGlobalGroupAppRule(
    val id: String,
    val enable: Boolean? = null,
    val activityIds: List<String> = emptyList(),
    val excludeActivityIds: List<String> = emptyList(),
    val versionCodes: GkdIntRangeFilter? = null,
    val versionNames: GkdStringSetFilter? = null,
    val hasUnsupportedConstraint: Boolean = false,
)

@Serializable
data class GkdRawGroup(
    val key: Int,
    val name: String,
    val desc: String? = null,
    val enable: Boolean? = null,
    val rules: List<GkdRawRule> = emptyList(),
    val activityIds: List<String> = emptyList(),
    val excludeActivityIds: List<String> = emptyList(),
    val fastQuery: Boolean? = null,
    val matchRoot: Boolean? = null,
    val matchDelay: Long? = null,
    val matchTime: Long? = null,
    val actionDelay: Long? = null,
    val actionCd: Long? = null,
    val actionMaximum: Int? = null,
    val order: Int? = null,
    val action: String? = null,
    val resetMatch: String? = null,
    val matchLauncher: Boolean = false,
    val matchSystemApp: Boolean = false,
    val apps: List<GkdGlobalGroupAppRule> = emptyList(),
    val versionCodes: GkdIntRangeFilter? = null,
    val versionNames: GkdStringSetFilter? = null,
    val hasUnsupportedConstraint: Boolean = false,
    val matchAnyApp: Boolean = true,
)

@Serializable
data class GkdRawApp(
    val id: String,
    val name: String? = null,
    val groups: List<GkdRawGroup> = emptyList(),
    val versionCodes: GkdIntRangeFilter? = null,
    val versionNames: GkdStringSetFilter? = null,
    val hasUnsupportedConstraint: Boolean = false,
)

@Serializable
data class GkdRawSubscription(
    val id: Long,
    val name: String,
    val version: Int = 0,
    val author: String? = null,
    val updateUrl: String? = null,
    val checkUpdateUrl: String? = null,
    val globalGroups: List<GkdRawGroup> = emptyList(),
    val apps: List<GkdRawApp> = emptyList(),
    val categories: List<GkdRawCategory> = emptyList(),
)

@Serializable
data class GkdSubscriptionMeta(
    val id: Long,
    val name: String,
    val version: Int = 0,
    val author: String? = null,
    val url: String? = null,
    val enabled: Boolean = true,
    val isBuiltIn: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val appCount: Int = 0,
    val groupCount: Int = 0,
    val ruleCount: Int = 0,
)

@Serializable
data class GkdTriggerLog(
    val id: String,
    val timestampMs: Long,
    val subscriptionId: Long,
    val subscriptionName: String,
    val appId: String,
    val appName: String,
    val activityId: String,
    val groupKey: Int,
    val groupName: String,
    val ruleKey: Int? = null,
    val ruleName: String? = null,
    val isGlobal: Boolean = false,
    val action: String = "click",
    val matchedText: String = "",
)

@Serializable
data class GkdSettings(
    val enabled: Boolean = true,
    val showSkipToast: Boolean = false,
    val pauseDuringZaiAgent: Boolean = true,
    val autoUpdateSubscriptions: Boolean = true,
    val lastAutoUpdateMs: Long = 0L,
    val excludedAppIds: Set<String> = emptySet(),
    val groupOverrides: Map<String, Boolean> = emptyMap(),
    val customRulesJson5: String = "",
)

object GkdGroupPolicy {
    /** Matches upstream GKD category lookup: first category whose name is a prefix of groupName. */
    fun findCategory(sub: GkdRawSubscription, groupName: String): GkdRawCategory? =
        sub.categories.firstOrNull { it.name.isNotEmpty() && groupName.startsWith(it.name) }

    /** Upstream precedence: user override -> group.enable -> category.enable -> true */
    fun isAppGroupEnabled(
        sub: GkdRawSubscription,
        appId: String,
        group: GkdRawGroup,
        overrides: Map<String, Boolean>,
    ): Boolean {
        overrides[GkdOverrideKeys.groupKey(sub.id, appId, group.key)]?.let { return it }
        group.enable?.let { return it }
        findCategory(sub, group.name)?.enable?.let { return it }
        return true
    }

    /** Upstream precedence: user override -> group.enable -> true */
    fun isGlobalGroupEnabled(
        sub: GkdRawSubscription,
        group: GkdRawGroup,
        overrides: Map<String, Boolean>,
    ): Boolean {
        overrides[GkdOverrideKeys.groupKey(sub.id, null, group.key)]?.let { return it }
        group.enable?.let { return it }
        return true
    }
}

object GkdOverrideKeys {
    fun groupKey(subId: Long, appId: String?, groupKey: Int): String =
        if (appId == null) "g:$subId:$groupKey" else "a:$subId:$appId:$groupKey"

    fun globalAppKey(subId: Long, groupKey: Int, appId: String): String =
        "ga:$subId:$groupKey:$appId"
}
