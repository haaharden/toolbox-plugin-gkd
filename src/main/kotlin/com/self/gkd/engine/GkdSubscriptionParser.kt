package com.self.gkd.engine

import com.self.gkd.model.BUILTIN_SPLASH_SUB_ID
import com.self.gkd.model.CUSTOM_RULES_SUB_ID
import com.self.gkd.model.GkdGlobalGroupAppRule
import com.self.gkd.model.GkdIntRangeFilter
import com.self.gkd.model.GkdRawApp
import com.self.gkd.model.GkdRawCategory
import com.self.gkd.model.GkdRawGroup
import com.self.gkd.model.GkdRawRule
import com.self.gkd.model.GkdRawSubscription
import com.self.gkd.model.GkdRulePosition
import com.self.gkd.model.GkdStringSetFilter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

object GkdSubscriptionParser {
    fun parseSubscription(rawText: String): Result<GkdRawSubscription> = runCatching {
        normalizeSubscription(parseSubscription(readJson(rawText).objectValue("subscription")))
    }

    fun parseCustomRules(rawText: String): Result<GkdRawSubscription> = runCatching {
        val root = readJson(rawText)
        val rootId = (root as? JsonObject)?.value("id") as? JsonPrimitive
        val subscription = if (root is JsonObject &&
            (rootId?.isString == false || ("key" !in root && subscriptionCollectionKeys.any { it in root }))
        ) {
            parseSubscription(root, custom = true)
        } else {
            val apps = mutableListOf<GkdRawApp>()
            val groups = mutableListOf<GkdRawGroup>()
            val entries = if (root is JsonArray) root else listOf(root)
            for (entry in entries) {
                val obj = entry.objectValue("custom rule entry")
                if (obj.value("id") != null) apps += parseApp(obj) else groups += parseGroup(obj)
            }
            GkdRawSubscription(CUSTOM_RULES_SUB_ID, CUSTOM_NAME, globalGroups = groups, apps = apps)
        }
        normalizeSubscription(subscription)
    }

    fun normalizeSubscription(sub: GkdRawSubscription): GkdRawSubscription {
        val apps = sub.apps.groupBy { it.id }.values.map { entries ->
            val first = entries.first()
            first.copy(
                name = entries.firstNotNullOfOrNull { it.name },
                groups = entries.flatMap { it.groups }.distinctBy { it.key },
                // A merged app can only represent one set of app-level version filters.
                hasUnsupportedConstraint = entries.any {
                    it.hasUnsupportedConstraint || it.versionCodes != first.versionCodes || it.versionNames != first.versionNames
                },
            )
        }
        return sub.copy(
            categories = sub.categories.distinctBy { it.key },
            globalGroups = sub.globalGroups.distinctBy { it.key },
            apps = apps,
        )
    }

    fun defaultBuiltInSplashSubscription(): GkdRawSubscription {
        val exclusions = listOf("""[text*="跳过此步" || text*="跳过引导" || text*="跳过登录" || text*="跳过验证" || text*="跳过备份"]""")
        return GkdRawSubscription(
            id = BUILTIN_SPLASH_SUB_ID,
            name = "内置通用开屏跳过",
            version = 3,
            author = "Toolbox",
            globalGroups = listOf(
                GkdRawGroup(
                    key = 0,
                    name = "开屏倒计时跳过",
                    enable = true,
                    matchTime = 4000L,
                    actionMaximum = 1,
                    resetMatch = "app",
                    fastQuery = true,
                    matchLauncher = false,
                    matchSystemApp = false,
                    rules = listOf(
                        GkdRawRule(
                            key = 0,
                            matches = listOf(
                                """[text*="跳过"][text.length<=6][text~="(?is)^\\s*(跳过\\s*\\d+[sS秒]?|\\d+[sS秒]?\\s*跳过)\\s*$"][visibleToUser=true]""",
                            ),
                            excludeMatches = exclusions,
                        ),
                        GkdRawRule(
                            key = 1,
                            matches = listOf("""[text*="关闭广告"][text.length<=6][visibleToUser=true]"""),
                        ),
                    ),
                ),
                GkdRawGroup(
                    key = 1,
                    name = "裸「跳过」按钮（可能误触引导页）",
                    enable = false,
                    matchTime = 3500L,
                    actionMaximum = 1,
                    resetMatch = "app",
                    fastQuery = true,
                    rules = listOf(GkdRawRule(matches = listOf("""[text="跳过"][visibleToUser=true]"""))),
                ),
            ),
        )
    }

    private fun readJson(rawText: String): JsonElement = Json.parseToJsonElement(Json5Parser.toStrictJson(rawText))

    private fun parseSubscription(obj: JsonObject, custom: Boolean = false) = GkdRawSubscription(
        id = if (custom) CUSTOM_RULES_SUB_ID else obj.long("id") ?: invalid("id", "an integer"),
        name = if (custom) CUSTOM_NAME else obj.string("name") ?: invalid("name", "a string"),
        version = obj.int("version") ?: 0,
        author = obj.string("author"),
        updateUrl = obj.string("updateUrl"),
        checkUpdateUrl = obj.string("checkUpdateUrl"),
        globalGroups = obj.objects("globalGroups", ::parseGroup),
        apps = obj.objects("apps", ::parseApp),
        categories = obj.objects("categories", ::parseCategory),
    )

    private fun parseCategory(obj: JsonObject) = GkdRawCategory(
        key = obj.int("key") ?: invalid("category.key", "an integer"),
        name = obj.string("name") ?: invalid("category.name", "a string"),
        enable = obj.bool("enable"),
    )

    private fun parseApp(obj: JsonObject): GkdRawApp {
        val constraints = parseConstraints(obj)
        return GkdRawApp(
            id = obj.string("id") ?: invalid("app.id", "a string"),
            name = obj.string("name"),
            groups = obj.objects("groups", ::parseGroup),
            versionCodes = constraints.versionCodes,
            versionNames = constraints.versionNames,
            hasUnsupportedConstraint = constraints.unsupported,
        )
    }

    private fun parseGroup(obj: JsonObject): GkdRawGroup {
        val constraints = parseConstraints(obj)
        val action = obj.string("action")
        val matchAnyApp = parseOptionalConstraint { obj.bool("matchAnyApp") }
        return GkdRawGroup(
            key = obj.int("key") ?: invalid("group.key", "an integer"),
            name = obj.string("name") ?: invalid("group.name", "a string"),
            desc = obj.string("desc"),
            enable = obj.bool("enable"),
            rules = obj.values("rules").map { parseRule(it, action) },
            activityIds = obj.strings("activityIds"),
            excludeActivityIds = obj.strings("excludeActivityIds"),
            fastQuery = obj.fastQuery(),
            matchRoot = obj.bool("matchRoot"),
            matchDelay = obj.long("matchDelay"),
            matchTime = obj.long("matchTime"),
            actionDelay = obj.long("actionDelay"),
            actionCd = obj.long("actionCd"),
            actionMaximum = obj.int("actionMaximum"),
            order = obj.int("order"),
            action = action,
            resetMatch = obj.string("resetMatch"),
            matchLauncher = obj.bool("matchLauncher") ?: false,
            matchSystemApp = obj.bool("matchSystemApp") ?: false,
            apps = obj.objects("apps", ::parseGlobalApp),
            versionCodes = constraints.versionCodes,
            versionNames = constraints.versionNames,
            hasUnsupportedConstraint = constraints.unsupported || "position" in obj ||
                ("matchAnyApp" in obj && matchAnyApp == null),
            matchAnyApp = matchAnyApp ?: true,
        )
    }

    private fun parseGlobalApp(obj: JsonObject): GkdGlobalGroupAppRule {
        val constraints = parseConstraints(obj)
        return GkdGlobalGroupAppRule(
            id = obj.string("id") ?: invalid("global group app.id", "a string"),
            enable = obj.bool("enable"),
            activityIds = obj.strings("activityIds"),
            excludeActivityIds = obj.strings("excludeActivityIds"),
            versionCodes = constraints.versionCodes,
            versionNames = constraints.versionNames,
            hasUnsupportedConstraint = constraints.unsupported,
        )
    }

    private fun parseRule(value: JsonElement, groupAction: String?): GkdRawRule {
        if (value is JsonPrimitive && value.isString) return GkdRawRule(matches = listOf(value.content))
        val obj = value.objectValue("rule")
        val constraints = parseConstraints(obj)
        val action = obj.string("action")
        val position = obj["position"]?.let {
            parseOptionalConstraint { parsePosition(it.objectValue("position")) }
        }
        val unsupportedPosition = "position" in obj &&
            (position == null || (action ?: groupAction) in positionlessActions)
        return GkdRawRule(
            key = obj.int("key"),
            name = obj.string("name"),
            preKeys = obj.values("preKeys").map { it.integer("preKeys") },
            action = action,
            position = position,
            matches = obj.strings("matches"),
            excludeMatches = obj.strings("excludeMatches"),
            anyMatches = obj.strings("anyMatches"),
            activityIds = obj.strings("activityIds"),
            excludeActivityIds = obj.strings("excludeActivityIds"),
            fastQuery = obj.fastQuery(),
            matchRoot = obj.bool("matchRoot"),
            matchDelay = obj.long("matchDelay"),
            matchTime = obj.long("matchTime"),
            actionDelay = obj.long("actionDelay"),
            actionCd = obj.long("actionCd"),
            actionMaximum = obj.int("actionMaximum"),
            actionMaximumKey = obj.int("actionMaximumKey"),
            actionCdKey = obj.int("actionCdKey"),
            order = obj.int("order"),
            priorityTime = obj.long("priorityTime"),
            forcedTime = obj.long("forcedTime"),
            resetMatch = obj.string("resetMatch"),
            excludeAllMatches = obj.strings("excludeAllMatches"),
            apps = obj.objects("apps", ::parseGlobalApp),
            versionCodes = constraints.versionCodes,
            versionNames = constraints.versionNames,
            hasUnsupportedConstraint = constraints.unsupported || unsupportedPosition,
        )
    }

    private data class VersionConstraints(
        val versionCodes: GkdIntRangeFilter?,
        val versionNames: GkdStringSetFilter?,
        val unsupported: Boolean,
    )

    private fun parseConstraints(obj: JsonObject): VersionConstraints {
        val hasCodes = versionCodeKeys.any { it in obj }
        val hasNames = versionNameKeys.any { it in obj }
        val codes = if (hasCodes) parseOptionalConstraint { parseVersionCodes(obj) } else null
        val names = if (hasNames) parseOptionalConstraint { parseVersionNames(obj) } else null
        return VersionConstraints(codes, names, (hasCodes && codes == null) || (hasNames && names == null))
    }

    private fun parseVersionCodes(obj: JsonObject): GkdIntRangeFilter {
        var include = emptyList<Long>()
        val exclude = obj.filterValues("excludeVersionCode", ::versionCode).toMutableList()
        var minimum: Long? = null
        var maximum: Long? = null
        for (key in listOf("versionCode", "versionCodes")) {
            when (val value = obj[key]) {
                is JsonObject -> {
                    require(value.isNotEmpty() && value.keys.all { it in versionRangeKeys })
                    include = intersectIncludes(include, value.filterValues("include", ::versionCode))
                    exclude += value.filterValues("exclude", ::versionCode)
                    value["minimum"]?.let(::versionCode)?.let { minimum = maxOf(minimum ?: it, it) }
                    value["maximum"]?.let(::versionCode)?.let { maximum = minOf(maximum ?: it, it) }
                }
                null -> Unit
                else -> include = intersectIncludes(include, value.filterValues(::versionCode))
            }
        }
        val min = minimum
        val max = maximum
        require(min == null || max == null || min <= max)
        return GkdIntRangeFilter(include, exclude.distinct(), min, max)
    }

    private fun parseVersionNames(obj: JsonObject): GkdStringSetFilter {
        var include = emptyList<String>()
        val exclude = obj.filterValues("excludeVersionName", ::versionName).toMutableList()
        for (key in listOf("versionName", "versionNames")) {
            when (val value = obj[key]) {
                is JsonObject -> {
                    require(value.isNotEmpty() && value.keys.all { it == "include" || it == "exclude" })
                    include = intersectIncludes(include, value.filterValues("include", ::versionName))
                    exclude += value.filterValues("exclude", ::versionName)
                }
                null -> Unit
                else -> include = intersectIncludes(include, value.filterValues(::versionName))
            }
        }
        return GkdStringSetFilter(include, exclude.distinct())
    }

    private fun <T> intersectIncludes(current: List<T>, next: List<T>): List<T> {
        if (next.isEmpty()) return current
        if (current.isEmpty()) return next.distinct()
        // The model uses an empty include list for an unrestricted filter.
        return current.intersect(next.toSet()).also { require(it.isNotEmpty()) }.toList()
    }

    private fun versionCode(value: JsonElement): Long =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: invalid("versionCode", "an integer")

    private fun versionName(value: JsonElement): String = value.stringValue("versionName")

    private fun <T> JsonObject.filterValues(key: String, parse: (JsonElement) -> T): List<T> =
        this[key]?.filterValues(parse).orEmpty()

    private fun <T> JsonElement.filterValues(parse: (JsonElement) -> T): List<T> =
        if (this is JsonArray) map(parse) else listOf(parse(this))

    private fun parsePosition(obj: JsonObject): GkdRulePosition {
        require(obj.keys.all { it in positionKeys })
        val position = GkdRulePosition(
            left = obj.positionExpression("left"),
            top = obj.positionExpression("top"),
            right = obj.positionExpression("right"),
            bottom = obj.positionExpression("bottom"),
            x = obj.positionExpression("x"),
            y = obj.positionExpression("y"),
        )
        require(position.x == null || (position.left == null && position.right == null))
        require(position.y == null || (position.top == null && position.bottom == null))
        require((position.left ?: position.x ?: position.right) != null)
        require((position.top ?: position.y ?: position.bottom) != null)
        return position
    }

    private inline fun <T> parseOptionalConstraint(parse: () -> T): T? = try {
        parse()
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun JsonObject.fastQuery(): Boolean? = bool(if ("fastQuery" in this) "fastQuery" else "quickFind")

    private fun JsonObject.positionExpression(key: String): String? = this[key]?.let { value ->
        if (value is JsonPrimitive && (value.isString || value.doubleOrNull?.isFinite() == true) && value.content.isNotBlank()) {
            value.content
        } else {
            invalid("position.$key", "a number or string expression")
        }
    }

    private fun JsonObject.value(key: String): JsonElement? = this[key]?.takeUnless { it === JsonNull }

    private fun JsonObject.values(key: String): List<JsonElement> = when (val value = value(key)) {
        null -> emptyList()
        is JsonArray -> value
        else -> listOf(value)
    }

    private fun <T> JsonObject.objects(key: String, parse: (JsonObject) -> T): List<T> =
        values(key).map { parse(it.objectValue(key)) }

    private fun JsonObject.strings(key: String): List<String> = values(key).map { it.stringValue(key) }
    private fun JsonObject.string(key: String): String? = value(key)?.stringValue(key)
    private fun JsonObject.int(key: String): Int? = value(key)?.integer(key)

    private fun JsonObject.long(key: String): Long? = value(key)?.let {
        (it as? JsonPrimitive)?.takeUnless { primitive -> primitive.isString }?.longOrNull
            ?: invalid(key, "an integer")
    }

    private fun JsonObject.bool(key: String): Boolean? = value(key)?.let {
        (it as? JsonPrimitive)?.takeUnless { primitive -> primitive.isString }?.booleanOrNull
            ?: invalid(key, "a boolean")
    }

    private fun JsonElement.integer(key: String): Int =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid(key, "an integer")

    private fun JsonElement.stringValue(key: String): String =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid(key, "a string")

    private fun JsonElement.objectValue(key: String): JsonObject = this as? JsonObject ?: invalid(key, "an object")

    private fun invalid(key: String, expected: String): Nothing =
        throw IllegalArgumentException("Expected $expected for $key")

    private val subscriptionCollectionKeys = listOf("apps", "globalGroups", "categories")
    private val versionCodeKeys = listOf("versionCode", "excludeVersionCode", "versionCodes")
    private val versionNameKeys = listOf("versionName", "excludeVersionName", "versionNames")
    private val versionRangeKeys = setOf("minimum", "maximum", "include", "exclude")
    private val positionKeys = setOf("left", "top", "right", "bottom", "x", "y")
    private val positionlessActions = setOf("clickNode", "longClickNode", "back", "none")

    private const val CUSTOM_NAME = "自定义规则"
}
