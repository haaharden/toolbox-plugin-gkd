package com.self.gkd

import com.self.gkd.engine.FastQueryHint
import com.self.gkd.engine.GkdSelectorMatcher
import com.self.gkd.engine.GkdSelectorParser
import com.self.gkd.engine.GkdSubscriptionParser
import com.self.gkd.engine.Json5Parser
import com.self.gkd.engine.NodeAdapter
import com.self.gkd.engine.QueryResult
import com.self.gkd.model.BUILTIN_SPLASH_SUB_ID
import com.self.gkd.model.CUSTOM_RULES_SUB_ID
import com.self.gkd.model.GkdGroupPolicy
import com.self.gkd.model.GkdIntRangeFilter
import com.self.gkd.model.GkdOverrideKeys
import com.self.gkd.model.GkdRawSubscription
import com.self.gkd.model.GkdStringSetFilter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GkdEngineUnitTests {
    @Test
    fun json5ConvertsCommentsKeysStringsAndNumbers() {
        val raw = "\uFEFF" + """
            // imported rules
            {
                id: +0x1F, /* numeric fields */
                negative: -0X10,
                ${'$'}foo: .5, _bar: 5., \u006bey: -.2e+2,
                url: 'https://example.test/a/*b*/',
                apostrophe: 'it\'s \\fine', quote: "say \"hi\"",
                escapes: '\n\r\t\b\f\v\0\u8df3\x41',
                continued: 'one\
            two',
                values: [Infinity, -Infinity, +Infinity, NaN, -NaN, true, false, null,],
            }
        """.trimIndent()
        val strict = Json5Parser.toStrictJson(raw)
        val json = Json.parseToJsonElement(strict).jsonObject
        assertEquals("31", json.getValue("id").toString())
        assertEquals("-16", json.getValue("negative").toString())
        assertEquals("0.5", json.getValue("${'$'}foo").toString())
        assertEquals("5.0", json.getValue("_bar").toString())
        assertEquals("-0.2e+2", json.getValue("key").toString())
        assertEquals("https://example.test/a/*b*/", json.getValue("url").jsonPrimitive.content)
        assertEquals("it's \\fine", json.getValue("apostrophe").jsonPrimitive.content)
        assertEquals("say \"hi\"", json.getValue("quote").jsonPrimitive.content)
        assertEquals("\n\r\t\b\u000c\u000b\u0000跳A", json.getValue("escapes").jsonPrimitive.content)
        assertEquals("onetwo", json.getValue("continued").jsonPrimitive.content)
        assertEquals(
            listOf("null", "null", "null", "null", "null", "true", "false", "null"),
            json.getValue("values").jsonArray.map { it.toString() },
        )
    }

    @Test
    fun json5RejectsIncompleteOrInvalidTokens() {
        for (source in listOf("{x: +}", "[.]", "{x: 01}", "{x: 1/* split */2}", "[1, /* broken", "'broken\\")) {
            assertThrows(source, IllegalArgumentException::class.java) { Json5Parser.toStrictJson(source) }
        }
    }

    @Test
    fun gkdSubscriptionParsesFlexibleFieldsAndLegacyKeys() {
        val subscription = GkdSubscriptionParser.parseSubscription(
            """
                {
                    id: 0x100, name: 'AIsouler 风格', version: 23, author: 'Rules',
                    updateUrl: 'https://example.test/rules.json5', checkUpdateUrl: 'https://example.test/check',
                    globalGroups: [{
                        key: 0, name: '开屏广告', quickFind: true, matchTime: 5000,
                        activityIds: 'Main', excludeActivityIds: ['Permission', 'Login'],
                        apps: [{ id: 'com.example.one', enable: false, activityIds: ['Home'], excludeActivityIds: 'Setup' }],
                        rules: [
                            '[text="跳过"]',
                            { key: 2, preKeys: 1, quickFind: true, matches: '[vid="skip"]',
                              excludeMatches: '[text="跳过登录"]', anyMatches: ['[enabled=true]', '[clickable=true]'],
                              activityIds: ['Splash'], excludeActivityIds: 'Agreement',
                              position: { left: 0.5, top: 'height/2', right: 0x10, bottom: -2 },
                              matchRoot: true, actionCdKey: 4, actionMaximumKey: 5, order: 1,
                              priorityTime: 600, forcedTime: 750, resetMatch: 'app' },
                            { preKeys: [1, 2], quickFind: true, fastQuery: false, matches: ['[clickable=true]'] },
                        ],
                    }],
                    apps: [{id: 'com.example.one', groups: [
                        {key: 1, name: '对象', rules: {matches: '[text="关闭"]', anyMatches: '[enabled=true]'}},
                        {key: 2, name: '字符串', rules: '[text="广告"]'},
                    ]}],
                }
            """.trimIndent(),
        ).getOrThrow()
        assertEquals(256L, subscription.id)
        assertEquals(23, subscription.version)
        assertEquals("https://example.test/rules.json5", subscription.updateUrl)
        val global = subscription.globalGroups.single()
        assertEquals(true, global.fastQuery)
        assertEquals(5000L, global.matchTime)
        assertEquals(listOf("Main"), global.activityIds)
        assertEquals(listOf("Permission", "Login"), global.excludeActivityIds)
        assertEquals("com.example.one", global.apps.single().id)
        assertEquals(false, global.apps.single().enable)
        assertEquals(listOf("Home"), global.apps.single().activityIds)
        assertEquals(listOf("Setup"), global.apps.single().excludeActivityIds)
        assertEquals(listOf("[text=\"跳过\"]"), global.rules[0].matches)
        val rule = global.rules[1]
        assertEquals(listOf(1), rule.preKeys)
        assertEquals(listOf("[vid=\"skip\"]"), rule.matches)
        assertEquals(listOf("[text=\"跳过登录\"]"), rule.excludeMatches)
        assertEquals(listOf("[enabled=true]", "[clickable=true]"), rule.anyMatches)
        assertEquals(listOf("Splash"), rule.activityIds)
        assertEquals(listOf("Agreement"), rule.excludeActivityIds)
        assertEquals(true, rule.fastQuery)
        assertEquals(true, rule.matchRoot)
        assertEquals("0.5", rule.position?.left)
        assertEquals("height/2", rule.position?.top)
        assertEquals("16", rule.position?.right)
        assertEquals("-2", rule.position?.bottom)
        assertEquals(4, rule.actionCdKey)
        assertEquals(5, rule.actionMaximumKey)
        assertEquals(600L, rule.priorityTime)
        assertEquals(750L, rule.forcedTime)
        assertEquals(listOf(1, 2), global.rules[2].preKeys)
        assertEquals(false, global.rules[2].fastQuery)
        val appGroups = subscription.apps.single().groups
        assertEquals(listOf("[text=\"关闭\"]"), appGroups[0].rules.single().matches)
        assertEquals(listOf("[enabled=true]"), appGroups[0].rules.single().anyMatches)
        assertEquals(listOf("[text=\"广告\"]"), appGroups[1].rules.single().matches)
        assertEquals(subscription, Json.decodeFromString<GkdRawSubscription>(Json.encodeToString(subscription)))
    }

    @Test
    fun categoryPrefixEnablesAppGroupsWithUserAndGroupOverrides() {
        val sub = GkdSubscriptionParser.parseSubscription(
            """
                {
                    id: 7, name: 'Adpro-style',
                    categories: [
                        {key: 0, name: '', enable: true},
                        {key: 1, name: '功能类', enable: false},
                        {key: 2, name: '功能类-自动', enable: true},
                        {key: 3, name: '默认类'},
                    ],
                    apps: [{id: 'com.example', groups: [
                        {key: 1, name: '功能类-自动关闭'},
                        {key: 2, name: '功能类-自动开启', enable: true},
                        {key: 3, name: '默认类-操作'},
                        {key: 4, name: '未分类'},
                    ]}],
                    globalGroups: [{key: 1, name: '功能类-全局'}, {key: 2, name: '全局禁用', enable: false}],
                }
            """.trimIndent(),
        ).getOrThrow()
        val app = sub.apps.single()
        fun enabled(index: Int, overrides: Map<String, Boolean> = emptyMap()) =
            GkdGroupPolicy.isAppGroupEnabled(sub, app.id, app.groups[index], overrides)
        assertEquals(sub.categories[1], GkdGroupPolicy.findCategory(sub, app.groups[0].name))
        assertNull(GkdGroupPolicy.findCategory(sub, app.groups[3].name))
        assertFalse(enabled(0))
        assertTrue(enabled(0, mapOf(GkdOverrideKeys.groupKey(sub.id, app.id, 1) to true)))
        assertTrue(enabled(1))
        assertFalse(enabled(1, mapOf(GkdOverrideKeys.groupKey(sub.id, app.id, 2) to false)))
        assertTrue(enabled(2))
        assertTrue(enabled(3))
        assertTrue(GkdGroupPolicy.isGlobalGroupEnabled(sub, sub.globalGroups[0], emptyMap()))
        assertFalse(GkdGroupPolicy.isGlobalGroupEnabled(sub, sub.globalGroups[1], emptyMap()))
        val globalOverride = mapOf(GkdOverrideKeys.groupKey(sub.id, null, 2) to true)
        assertTrue(GkdGroupPolicy.isGlobalGroupEnabled(sub, sub.globalGroups[1], globalOverride))
    }

    @Test
    fun parsesGroupAndRuleVersionFiltersExclusionsAppsAndPosition() {
        val sub = GkdSubscriptionParser.parseSubscription(
            """
                {
                    id: 7, name: 'Filters', globalGroups: [{
                        key: 1, name: 'Group', matchAnyApp: false,
                        versionCodes: {minimum: 2980, maximum: 3500, include: [3000, 3100], exclude: [3110]},
                        excludeVersionCode: 3120,
                        versionName: ['1.0', '1.1'], excludeVersionName: '1.1',
                        apps: {id: 'com.example', enable: false, versionCode: 3000, versionName: '1.0'},
                        rules: [{
                            matches: '[text="close"]', excludeAllMatches: '[text="cancel"]',
                            versionCode: 5000000000, excludeVersionCode: [1, 2],
                            versionNames: {include: ['2.0'], exclude: '2.0-beta'},
                            position: {x: 'width/2', y: 12},
                            apps: [{id: 'com.example', enable: true, activityIds: '.Splash', excludeActivityIds: '.Player',
                                    versionCodes: {minimum: 3000}, excludeVersionCode: 3001,
                                    versionNames: {include: ['1.0']}, excludeVersionName: '1.0-beta'}],
                        }, {
                            versionCode: {minimum: 100, maximum: 200}, versionName: '3.0',
                            excludeAllMatches: ['[text="login"]', '[text="backup"]'],
                            position: {right: 10, bottom: 'height/2'},
                        }, {
                            versionCode: [123, 456], versionCodes: {include: [456, 789]},
                            versionNames: ['2.0', '3.0'], versionName: '3.0',
                            position: {x: 12, bottom: 8},
                        }],
                    }],
                    apps: [{id: 'com.example', versionCode: 3000, versionName: '1.0'}],
                }
            """.trimIndent(),
        ).getOrThrow()
        val group = sub.globalGroups.single()
        assertEquals(GkdIntRangeFilter(listOf(3000L, 3100L), listOf(3120L, 3110L), 2980L, 3500L), group.versionCodes)
        assertEquals(GkdStringSetFilter(listOf("1.0", "1.1"), listOf("1.1")), group.versionNames)
        assertFalse(group.matchAnyApp)
        assertFalse(group.hasUnsupportedConstraint)
        val groupApp = group.apps.single()
        assertEquals(false, groupApp.enable)
        assertEquals(GkdIntRangeFilter(include = listOf(3000L)), groupApp.versionCodes)
        assertEquals(GkdStringSetFilter(include = listOf("1.0")), groupApp.versionNames)
        assertFalse(groupApp.hasUnsupportedConstraint)
        val app = sub.apps.single()
        assertEquals(groupApp.versionCodes, app.versionCodes)
        assertEquals(groupApp.versionNames, app.versionNames)
        assertFalse(app.hasUnsupportedConstraint)
        val rule = group.rules.first()
        assertEquals(listOf("[text=\"cancel\"]"), rule.excludeAllMatches)
        assertEquals(GkdIntRangeFilter(listOf(5_000_000_000L), listOf(1L, 2L)), rule.versionCodes)
        assertEquals(GkdStringSetFilter(listOf("2.0"), listOf("2.0-beta")), rule.versionNames)
        assertEquals("width/2", rule.position?.x)
        assertEquals("12", rule.position?.y)
        assertFalse(rule.hasUnsupportedConstraint)
        val ruleApp = rule.apps.single()
        assertEquals("com.example", ruleApp.id)
        assertEquals(true, ruleApp.enable)
        assertEquals(listOf(".Splash"), ruleApp.activityIds)
        assertEquals(listOf(".Player"), ruleApp.excludeActivityIds)
        assertEquals(GkdIntRangeFilter(exclude = listOf(3001L), minimum = 3000L), ruleApp.versionCodes)
        assertEquals(GkdStringSetFilter(listOf("1.0"), listOf("1.0-beta")), ruleApp.versionNames)
        assertFalse(ruleApp.hasUnsupportedConstraint)
        val edgeRule = group.rules[1]
        assertEquals(listOf("[text=\"login\"]", "[text=\"backup\"]"), edgeRule.excludeAllMatches)
        assertEquals(GkdIntRangeFilter(minimum = 100, maximum = 200), edgeRule.versionCodes)
        assertEquals(GkdStringSetFilter(include = listOf("3.0")), edgeRule.versionNames)
        assertEquals("10", edgeRule.position?.right)
        assertEquals("height/2", edgeRule.position?.bottom)
        assertEquals(listOf(456L), group.rules[2].versionCodes?.include)
        assertEquals(listOf("3.0"), group.rules[2].versionNames?.include)
        assertEquals("12", group.rules[2].position?.x)
        assertEquals("8", group.rules[2].position?.bottom)
        assertFalse(group.rules[2].hasUnsupportedConstraint)
        assertEquals(sub, Json.decodeFromString<GkdRawSubscription>(Json.encodeToString(sub)))
    }

    @Test
    fun flagsUnrecognizedVersionAndPositionConstraintsWithoutLosingOtherRules() {
        val group = GkdSubscriptionParser.parseCustomRules(
            """
                {
                    key: 1, name: 'Invalid filters', versionNames: {pattern: '1.*'},
                    rules: [
                        {versionCodes: {minimum: 100, min: 200}},
                        {versionCode: {minimum: 200, maximum: 100}},
                        {versionCodes: {include: [1, '2']}},
                        {versionName: {include: [1]}},
                        {versionCode: [1, 2], versionCodes: [3, 4]},
                        {excludeVersionCode: {minimum: 1}},
                        {versionCode: Infinity},
                        {position: {x: 1}},
                        {position: {left: 1, right: 2}},
                        {position: {x: 1, y: 2, anchor: 'screen'}},
                        {position: {left: 1, top: null}},
                        {position: []},
                        {position: {x: 1, y: 2}},
                    ],
                }
            """.trimIndent(),
        ).getOrThrow().globalGroups.single()
        assertTrue(group.hasUnsupportedConstraint)
        group.rules.dropLast(1).forEachIndexed { index, rule ->
            assertTrue("Malformed constraint on rule at index $index", rule.hasUnsupportedConstraint)
        }
        assertFalse(group.rules.last().hasUnsupportedConstraint)
    }

    @Test
    fun flagsMalformedMatchAnyAppAndAppVersionFilters() {
        val sub = GkdSubscriptionParser.parseSubscription(
            """
                {id: 8, name: 'Malformed app filters', globalGroups: [
                    {key: 1, name: 'Default',
                     apps: [{id: 'com.example', versionCode: {min: 2}}],
                     rules: [{apps: [{id: 'com.example', versionNames: {pattern: '2.*'}}]}]},
                    {key: 2, name: 'Invalid boolean', matchAnyApp: 'false'},
                    {key: 3, name: 'Null boolean', matchAnyApp: null},
                ], apps: [{id: 'com.example', excludeVersionName: 2}]}
            """.trimIndent(),
        ).getOrThrow()
        val group = sub.globalGroups.first()
        assertTrue(group.matchAnyApp)
        assertFalse(group.hasUnsupportedConstraint)
        assertTrue(group.apps.single().hasUnsupportedConstraint)
        assertTrue(group.rules.single().apps.single().hasUnsupportedConstraint)
        assertTrue(sub.globalGroups[1].hasUnsupportedConstraint)
        assertTrue(sub.globalGroups[2].hasUnsupportedConstraint)
        assertTrue(sub.apps.single().hasUnsupportedConstraint)
    }

    @Test
    fun rejectsConflictingPositionAliasesAndIncompatibleActions() {
        val group = GkdSubscriptionParser.parseCustomRules(
            """
                {key: 1, name: 'Positions', action: 'back', rules: [
                    {action: 'click', position: {x: 1, left: 2, y: 3}},
                    {action: 'click', position: {x: 1, y: 2, bottom: 3}},
                    {action: 'clickNode', position: {x: 1, y: 2}},
                    {action: 'longClickNode', position: {x: 1, y: 2}},
                    {action: 'none', position: {x: 1, y: 2}},
                    {position: {x: 1, y: 2}},
                    {action: 'click', position: {x: 1, y: 2}},
                    {matches: '[text="Back"]'},
                ]}
            """.trimIndent(),
        ).getOrThrow().globalGroups.single()
        assertFalse(group.hasUnsupportedConstraint)
        assertEquals(List(6) { true } + listOf(false, false), group.rules.map { it.hasUnsupportedConstraint })
        assertEquals("1", group.rules[6].position?.x)
    }

    @Test
    fun duplicateAppEntriesWithDifferentVersionFiltersHaveUnsupportedConstraints() {
        val sub = GkdSubscriptionParser.parseCustomRules(
            """
                [{id: 'com.example', groups: [{key: 1, name: 'First'}]},
                 {id: 'com.example', versionCode: 2, groups: [{key: 2, name: 'Second'}]}]
            """.trimIndent(),
        ).getOrThrow()
        assertTrue(sub.apps.single().hasUnsupportedConstraint)
        assertEquals(listOf(1, 2), sub.apps.single().groups.map { it.key })
        assertEquals(sub, GkdSubscriptionParser.normalizeSubscription(sub))
    }

    @Test
    fun normalizesDuplicateKeysAndKeepsDistinctGroupsFromDuplicateApps() {
        val first = "{id: 'com.example', groups: [{key: 1, name: 'first'}, {key: 1, name: 'duplicate'}]}"
        val second = "{id: 'com.example', name: 'Example', groups: [{key: 1, name: 'second'}, {key: 2, name: 'kept'}]}"
        val other = "{id: 'com.other', groups: [{key: 1, name: 'independent'}]}"
        val group = "{key: 1, name: 'global'}"
        val duplicateGroup = "{key: 1, name: 'duplicate global'}"
        val source = """
            {id: 7, name: 'Duplicates', apps: [$first, $second, $other],
             globalGroups: [$group, $duplicateGroup, {key: 2, name: 'other global'}],
             categories: [{key: 1, name: 'first'}, {key: 1, name: 'duplicate'}, {key: 2, name: 'second'}]}
        """.trimIndent()
        val imported = GkdSubscriptionParser.parseSubscription(source).getOrThrow()
        assertEquals(listOf("first", "second"), imported.categories.map { it.name })
        assertEquals(listOf("global", "other global"), imported.globalGroups.map { it.name })
        assertEquals(listOf("com.example", "com.other"), imported.apps.map { it.id })
        assertEquals("Example", imported.apps.first().name)
        assertEquals(listOf("first", "kept"), imported.apps.first().groups.map { it.name })
        val custom = GkdSubscriptionParser.parseCustomRules("[$first, $second, $other, $group, $duplicateGroup]").getOrThrow()
        assertEquals(imported.apps, custom.apps)
        assertEquals(listOf("global"), custom.globalGroups.map { it.name })

        val persisted = imported.copy(
            categories = imported.categories + imported.categories,
            globalGroups = imported.globalGroups + imported.globalGroups,
            apps = imported.apps + imported.apps.first().copy(groups = imported.apps.first().groups),
        )
        assertEquals(imported, GkdSubscriptionParser.normalizeSubscription(persisted))
    }

    @Test
    fun customRulesAcceptSubscriptionsAppsGroupsAndArrays() {
        val group = "{key: 3, name: 'group', rules: '[text=\"close\"]'}"
        val app = "{id: 'com.example', groups: [$group]}"
        val subscription = "{id: 42, name: 'original', version: 6, apps: [$app], globalGroups: [$group]}"
        fun parse(source: String) = GkdSubscriptionParser.parseCustomRules(source).getOrThrow().also {
            assertEquals(CUSTOM_RULES_SUB_ID, it.id)
            assertEquals("自定义规则", it.name)
        }
        assertEquals(3, parse(group).globalGroups.single().key)
        assertEquals(3, parse(app).apps.single().groups.single().key)
        assertEquals("com.example", parse("[$app]").apps.single().id)
        assertEquals(3, parse("[$group]").globalGroups.single().key)
        val groupWithApps = "{key: 3, name: 'global', apps: [{id: 'com.example', enable: false}]}"
        assertEquals(false, parse(groupWithApps).globalGroups.single().apps.single().enable)
        assertEquals(1, parse("[$app, $group]").globalGroups.size)
        assertEquals(1, parse("[$app, $group]").apps.size)
        assertEquals(6, parse(subscription).version)
        assertEquals(1, parse(subscription).globalGroups.size)
        assertTrue(GkdSubscriptionParser.parseCustomRules("[{name: 'missing key'}]").isFailure)
        assertTrue(GkdSubscriptionParser.parseSubscription("{name: 'missing id'}").isFailure)
        assertEquals("g:-1:3", GkdOverrideKeys.groupKey(-1, null, 3))
        assertEquals("a:-1:com.example:3", GkdOverrideKeys.groupKey(-1, "com.example", 3))
        assertEquals("ga:-1:3:com.example", GkdOverrideKeys.globalAppKey(-1, 3, "com.example"))
    }

    @Test
    fun builtInSplashV3RequiresCountdownOrExplicitAdLabelByDefault() {
        val subscription = GkdSubscriptionParser.defaultBuiltInSplashSubscription()
        assertEquals(BUILTIN_SPLASH_SUB_ID, subscription.id)
        assertEquals("内置通用开屏跳过", subscription.name)
        assertEquals(3, subscription.version)
        assertEquals("Toolbox", subscription.author)
        assertEquals(listOf(0, 1), subscription.globalGroups.map { it.key })
        val (group, optIn) = subscription.globalGroups
        assertEquals("开屏倒计时跳过", group.name)
        assertEquals(true, group.enable)
        assertEquals(true, group.fastQuery)
        assertEquals(4000L, group.matchTime)
        assertEquals(1, group.actionMaximum)
        assertEquals("app", group.resetMatch)
        assertFalse(group.matchLauncher)
        assertFalse(group.matchSystemApp)
        assertEquals("裸「跳过」按钮（可能误触引导页）", optIn.name)
        assertEquals(false, optIn.enable)
        assertFalse(GkdGroupPolicy.isGlobalGroupEnabled(subscription, optIn, emptyMap()))
        assertEquals(true, optIn.fastQuery)
        assertEquals(3500L, optIn.matchTime)
        assertEquals(1, optIn.actionMaximum)
        assertEquals("app", optIn.resetMatch)

        assertEquals(listOf(0, 1), group.rules.map { it.key })
        val (countdown, closeAd) = group.rules.map { GkdSelectorParser.parse(it.matches.single()) }
        val exclusion = GkdSelectorParser.parse(group.rules.first().excludeMatches.single())
        val bareSkip = GkdSelectorParser.parse(optIn.rules.single().matches.single())
        assertEquals(listOf(FastQueryHint.ByText("跳过")), countdown.fastQueryHints)
        assertEquals(listOf(FastQueryHint.ByText("关闭广告")), closeAd.fastQueryHints)
        val accepted = listOf("跳过 3s", "5s 跳过", "跳过3", "跳过 3秒").map { TestNode(text = it) }
        val ad = TestNode(text = "关闭广告")
        val bare = TestNode(text = "跳过")
        val guarded = listOf("跳过此步", "跳过引导", "跳过登录", "跳过验证", "跳过备份").map { TestNode(text = it) }
        val rejected = guarded + listOf(
            bare,
            TestNode(text = "Skip backup"),
            TestNode(viewIdResourceName = "com.example:id/media_skip"),
            TestNode(text = "跳过 3s", visibleToUser = false),
            TestNode(text = "关闭广告", visibleToUser = false),
            TestNode(text = "请点击按钮关闭广告"),
            TestNode(text = "跳过这个正常的教程说明页面"),
        )
        val root = TestNode().add(*(accepted + ad + rejected).toTypedArray())
        for (node in accepted) {
            root.textResults = listOf(node)
            assertSame(node, GkdSelectorMatcher.match(root, countdown, fastQuery = true))
            assertNull(GkdSelectorMatcher.matchesNode(node, exclusion))
        }
        root.textResults = listOf(ad)
        assertSame(ad, GkdSelectorMatcher.match(root, closeAd, fastQuery = true))
        for (node in rejected) {
            root.textResults = listOf(node)
            assertNull(GkdSelectorMatcher.match(root, countdown, fastQuery = true))
            assertNull(GkdSelectorMatcher.match(root, closeAd, fastQuery = true))
        }
        for (node in guarded) assertSame(node, GkdSelectorMatcher.matchesNode(node, exclusion))
        assertSame(bare, GkdSelectorMatcher.matchesNode(bare, bareSkip))
        assertNull(GkdSelectorMatcher.matchesNode(accepted.first(), bareSkip))
    }

    @Test
    fun ancestorSelectorsHandleDirectExactRangeTupleAndUnboundedOffsets() {
        val leaf = TestNode("Leaf")
        val inner = TestNode("Inner").add(leaf)
        val outer = TestNode("Outer").add(inner)
        val root = TestNode("Root").add(outer)
        assertSame(leaf, anchored(leaf, "Inner > Leaf"))
        assertNull(anchored(leaf, "Outer > Leaf"))
        assertSame(outer, anchored(leaf, "@Outer >2 Leaf"))
        assertSame(outer, anchored(leaf, "@Outer >1-3 Leaf"))
        assertSame(root, anchored(leaf, "@Root >(1, 3) Leaf"))
        assertSame(root, anchored(leaf, "@Root >2+ Leaf"))
        assertSame(root, anchored(leaf, "@Root >> Leaf"))
        assertNull(anchored(leaf, "Root >(1,2) Leaf"))
        assertSame(inner, anchored(leaf, "Root >2 @Inner > Leaf"))
    }

    @Test
    fun childAndDescendantSelectorsUseOneBasedOffsetsAndPreOrder() {
        val nested = TestNode("Nested")
        val first = TestNode("First").add(nested)
        val middle = TestNode("Middle")
        val last = TestNode("Last")
        val parent = TestNode("Parent").add(first, middle, last)
        assertSame(parent, anchored(parent, "First < Parent"))
        assertSame(first, anchored(parent, "@First <1 Parent"))
        assertSame(last, anchored(parent, "@Last <-1 Parent"))
        assertSame(middle, anchored(parent, "@Middle <-2 Parent"))
        assertSame(middle, anchored(parent, "@Middle <2-3 Parent"))
        assertSame(last, anchored(parent, "@Last <(1, -1) Parent"))
        assertSame(nested, anchored(parent, "@Nested << Parent"))
        assertSame(nested, anchored(parent, "@Nested <<2 Parent"))
        assertSame(middle, anchored(parent, "@Middle <<2-3 Parent"))
        assertNull(anchored(parent, "Nested < Parent"))
        assertNull(anchored(parent, "Nested <<1 Parent"))
    }

    @Test
    fun siblingSelectorsNavigateFromTheRightAndBacktrackForLeftSegments() {
        val first = TestNode("First")
        val branch1 = TestNode("Branch").add(TestNode("Leaf", text = "wrong"))
        val branch2 = TestNode("Branch").add(TestNode("Leaf", text = "right"))
        val last = TestNode("Last")
        TestNode("Parent").add(first, branch1, branch2, last)
        assertSame(branch1, anchored(branch2, "@Branch + Branch"))
        assertSame(first, anchored(branch2, "@First +2 Branch"))
        assertSame(first, anchored(last, "@First +2-3 Last"))
        assertSame(first, anchored(last, "@First +(1, 3) Last"))
        assertSame(first, anchored(last, "@First +2+ Last"))
        assertSame(branch2, anchored(branch1, "@Branch - Branch"))
        assertSame(last, anchored(branch1, "@Last -2 Branch"))
        assertSame(last, anchored(first, "@Last -2-3 First"))
        assertSame(last, anchored(first, "@Last -(1,3) First"))
        assertSame(last, anchored(first, "@Last -2+ First"))
        assertNull(anchored(first, "Branch + First"))
        assertNull(anchored(last, "Branch - Last"))
        assertSame(branch1, anchored(branch2, "Leaf[text='wrong'] < @Branch + Branch"))
        assertSame(branch1, anchored(last, "Leaf[text='wrong'] < @Branch +(1,2) Last"))
    }

    @Test
    fun subscriptionSelectorsSupportImplicitAncestorsPolynomialOffsetsAndMatchContext() {
        val leaf = TestNode("Leaf")
        val branch = TestNode("Branch").add(leaf)
        val middle = TestNode("Middle").add(branch)
        val root = TestNode("Root").add(middle)
        assertSame(root, anchored(leaf, "@Root Leaf"))
        assertSame(root, anchored(leaf, "@Root >n Leaf"))
        assertSame(middle, anchored(leaf, "@Middle >2n Leaf"))
        assertSame(root, anchored(leaf, "@Root >(2n+1) Leaf"))
        assertSame(branch, anchored(leaf, "@Branch >(2n-3) Leaf"))
        assertSame(middle, anchored(leaf, "@Middle >(-n+3) Leaf"))
        assertSame(leaf, anchored(root, "@Leaf <<n Root"))
        assertSame(leaf, anchored(leaf, "@Leaf -> Branch > @Leaf"))
        assertSame(middle, anchored(leaf, "@Root > @Middle >2 Leaf"))
        assertNull(anchored(leaf, "Leaf ->2 Branch > Leaf"))
    }

    @Test
    fun groupedSelectorsEvaluateEachBranchAgainstTheSameAnchor() {
        val node = TestNode("Button", "com.example:id/close", "Close")
        val root = TestNode("Layout").add(node)
        assertSame(root, anchored(node, "(@Layout > Button) || ([text='Close'])"))
        assertSame(node, anchored(node, "(@Layout > Button) && ([text='Close'])"))
        assertSame(node, anchored(node, "!([text='Skip']) && (([vid='close']) || ([text='Cancel']))"))
        assertSame(node, anchored(node, "([text='Close']) || ([text='Cancel']) && ([enabled=false])"))
        assertNull(anchored(node, "(([text='Close']) || ([text='Cancel'])) && ([enabled=false])"))
        assertNull(anchored(node, "!([text='Close'])"))

        val either = GkdSelectorParser.parse("([text='Skip']) || ([vid='close'])")
        assertEquals(listOf(FastQueryHint.ByText("Skip"), FastQueryHint.ByVid("close")), either.fastQueryHints)
        root.viewIdResults = listOf(node)
        assertSame(node, GkdSelectorMatcher.match(root, either, fastQuery = true))
        val incomplete = GkdSelectorParser.parse("([text='Skip']) || ([enabled])")
        assertFalse(incomplete.canFastQuery())
        assertSame(root, GkdSelectorMatcher.match(root, incomplete, fastQuery = true))
    }

    @Test
    fun selectorsEvaluateAttributesOperatorsArithmeticAndLogicalPrecedence() {
        val node = TestNode("android.widget.TextView", "com.example:id/banner_skip", "跳过 12秒", "广告按钮")
        val parent = TestNode("Layout").add(TestNode(), node)
        TestNode("Root").add(parent)
        val predicates = listOf(
            """TextView[id="com.example:id/banner_skip"][vid="banner_skip"][name="android.widget.TextView"]""",
            """android.widget.TextView[text^="跳过"][text*="12"][text${'$'}="秒"][text!="跳过"]""",
            """*[desc.length=4][id.length=26][vid.length=11][name.length=23][text.length=6]""",
            """[clickable && enabled && visibleToUser && !focusable && !checkable && !checked && !editable]""",
            """[false || true && !false][!(false || false)][text=null || (text!=null && enabled)]""",
            """[left=10][top=5][right=110][bottom=25][width>height*2][right-left<300]""",
            """[width>=100 && width<=100 && width/3>30 && width%3=1 && height+5=25]""",
            """[parent.childCount=2 && parent.parent.childCount=1 && parent.width=100]""",
            """[parent!=null && index=1 && depth=2 && childCount=0 && parent.text=null]""",
            """[parent.getChild(1).text=text && text.get(0)="跳" && text.get(99)=null]""",
            """[parent.getChild(parent.childCount.minus(1)).text=text && height.div(3)=6 && left.plus(5).times(2)=30]""",
            """[text.at(-1)="秒" && text.substring(0,2)="跳过" && text.substring(2).indexOf("秒")=3]""",
            """[text.substring(3,5).toInt()=12 && 12.toString(16)="c" && text.toInt(1)=null]""",
            """[text!^="秒" && text!*="广告" && name!${'$'}="Button" && parent.text!*="跳过"=false]""",
            """[width/0=null && left>=-1 && width+height*2=140 && (width+height)*2=240]""",
        )
        for (predicate in predicates) assertSame(predicate, node, anchored(node, predicate))
        assertNull(anchored(node, "other.widget.TextView"))
        assertNull(anchored(node, "[true || false][false]"))
        assertNull(anchored(node, "[false && true || false]"))
    }

    @Test
    fun selectorBooleanAttributesAndUnknownMembersUseThreeValuedLogic() {
        val node = TestNode(text = "known", longClickable = true, scrollable = true, selected = true)
        assertSame(node, anchored(node, "[longClickable=true && scrollable && selected]"))
        assertSame(node, anchored(node, "[desc=null && vid=null && id=null]"))
        val defaults = TestNode()
        assertSame(defaults, anchored(defaults, "[!longClickable && !scrollable && !selected]"))
        assertSame(defaults, anchored(defaults, "[text.length=null && parent.text=null && parent.getChild(0).text=null]"))
        assertSame(defaults, anchored(defaults, "[text.at(0)=null && text.toInt()=null && text.length.toString()=null]"))
        assertNull(anchored(node, "[longClickable=null]"))
        assertNull(anchored(defaults, "[longClickable=null]"))

        val comparisons = listOf(
            "longClickble=null", "longClickble!=\"x\"", "longClickble<1", "longClickble<=1",
            "longClickble>1", "longClickble>=1", "longClickble^=\"x\"", "longClickble*=\"x\"",
            "longClickble$=\"x\"", "longClickble~=\"x\"", "longClickble!~=\"x\"",
            "null=longClickble", "longClickble!^=\"x\"", "longClickble!*=\"x\"", "longClickble!$=\"x\"",
            "unknownMethod(0)=null", "text.misspelled()!=\"x\"", "text.misspelled=null", "desc.misspelled=null",
            "desc.misspelled()=null", "parent.misspelled=null", "parent.misspelled()=null",
        )
        for (predicate in comparisons) {
            assertNull(predicate, anchored(node, "[$predicate]"))
            assertNull(predicate, anchored(node, "[!($predicate)]"))
            assertNull(predicate, anchored(node, "!([$predicate])"))
        }
        assertNull(anchored(node, "[!(longClickble=null || false)]"))
        assertNull(anchored(node, "[!(longClickble=null && true)]"))
        assertSame(node, anchored(node, "[longClickble=null || true]"))
        assertSame(node, anchored(node, "[!(longClickble=null && false)]"))
    }

    @Test
    fun invalidOrderedComparisonsRemainUnknownUnderNegation() {
        val node = TestNode(text = "skip")
        TestNode().add(node)
        for (comparison in listOf("text > 5", "clickable >= 0", "parent < 10", "text <= null", "text > 'ad'")) {
            assertNull(comparison, anchored(node, "[$comparison]"))
            assertNull(comparison, anchored(node, "[!($comparison)]"))
            assertNull(comparison, anchored(node, "!([$comparison])"))
        }
        assertSame(node, anchored(node, "!([text.length > 5])"))
    }

    @Test
    fun matchesNodeIdentityAcrossDistinctWrappers() {
        val first = TestNode(identity = "same")
        val second = TestNode(identity = "same")
        val other = TestNode(identity = "other")
        val root = TestNode().add(first, second, other)
        assertSame(root, anchored(root, "[getChild(0)=getChild(1) && getChild(0)!=getChild(2)]"))
    }

    @Test
    fun regexUsesFullMatchAndSupportsFlagsAndNegation() {
        val node = TestNode(text = "Ad\nSKIP 12", desc = "(?is).*skip\\s*\\d+")
        assertSame(node, anchored(node, """[text~="(?is).*skip\\s*\\d+"]"""))
        assertSame(node, anchored(node, """[text !~= "(?i)skip"][text~=desc]"""))
        assertNull(anchored(node, """[text~="(?i)skip"]"""))
        assertNull(anchored(node, """[text!~="(?is).*skip.*"]"""))
        assertNull(GkdSelectorParser.parseOrNull("""[text~="["]"""))
    }

    @Test
    fun fastQueryHintsUseOnlyRightmostConjunctsAndVerifyCandidates() {
        val anchor = TestNode("TextView", "com.example:id/splash", "Skip now")
        val falsePositive = TestNode("Button", "com.example:id/splash", "Skip now")
        val parent = TestNode("Layout").add(falsePositive, anchor)
        val root = TestNode("Root").add(parent)
        root.viewIdResults = listOf(falsePositive, anchor)
        root.textResults = listOf(falsePositive, anchor)
        val selector = GkdSelectorParser.parse(
            """@Layout[text!=null || enabled] > TextView[vid="splash" && text^="Skip"][text*="now"]""",
        )
        assertEquals(
            listOf(FastQueryHint.ByVid("splash"), FastQueryHint.ByText("Skip"), FastQueryHint.ByText("now")),
            selector.fastQueryHints,
        )
        assertSame(parent, GkdSelectorMatcher.match(root, selector, fastQuery = true))
        assertEquals(listOf("com.example:id/splash"), root.idQueries)
        assertEquals(0, root.childReads)
        assertTrue(root.textQueries.isEmpty())
        assertSame(parent, GkdSelectorMatcher.match(root, selector))
        assertTrue(root.childReads > 0)
        assertNull(GkdSelectorMatcher.match(root, selector, matchRoot = true))

        val byId = GkdSelectorParser.parse("""TextView[id="com.example:id/splash"]""")
        assertEquals(listOf(FastQueryHint.ById("com.example:id/splash")), byId.fastQueryHints)
        assertSame(anchor, GkdSelectorMatcher.match(root, byId, fastQuery = true, packageName = null))
        val byText = GkdSelectorParser.parse("""TextView[text${'$'}="now"]""")
        assertSame(anchor, GkdSelectorMatcher.match(root, byText, fastQuery = true))
        assertEquals(listOf("now"), root.textQueries)
        val withoutPackage = GkdSelectorParser.parse("""TextView[vid="splash"]""")
        assertSame(anchor, GkdSelectorMatcher.match(root, withoutPackage, fastQuery = true, packageName = null))

        assertFalse(GkdSelectorParser.parse("""[text="a" || text="b"]""").canFastQuery())
        assertFalse(GkdSelectorParser.parse("""[!(text="a")][text=""][vid*="splash"]""").canFastQuery())
        assertFalse(GkdSelectorParser.parse("""[text="left"] > [parent.text="right"]""").canFastQuery())
    }

    @Test
    fun boundedDfsReturnsIncompleteBeforeReadingBeyondItsVisitCap() {
        val selector = GkdSelectorParser.parse("Unseen")
        val root = TestNode("Root").add(*Array(2_100) { TestNode() }, TestNode("Unseen"))
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, selector))
        assertNull(GkdSelectorMatcher.match(root, selector))
        assertEquals(2 * 1_999, root.childReads)
        assertSame(root, GkdSelectorMatcher.match(root, GkdSelectorParser.parse("Root"), matchRoot = true))
        val exactlyAtCap = TestNode().add(*Array(1_999) { TestNode() })
        assertSame(QueryResult.NotMatched, GkdSelectorMatcher.matchDetailed(exactlyAtCap, selector))
        val fast = GkdSelectorParser.parse("""Unseen[text*="skip"]""")
        root.textResults = List(2_000) { TestNode(text = "skip") } + TestNode("Unseen", text = "skip")
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, fast, fastQuery = true))
    }

    @Test
    fun queryIncompletenessPropagatesFromRootChildrenFastQueriesAndNestedReads() {
        val selector = GkdSelectorParser.parse("""[text="skip"]""")
        val invalid = TestNode(text = "skip", isIncomplete = true)
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(invalid, selector))
        val root = TestNode().add(invalid, TestNode(text = "skip"))
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, selector))
        root.textResults = listOf(invalid)
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, selector, fastQuery = true))
        root.failTextLookup = true
        root.textResults = emptyList()
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, selector, fastQuery = true))
        val nested = GkdSelectorParser.parse("""!([getChild(0).desc="cancel"])""")
        val parent = TestNode().add(TestNode(isIncomplete = true))
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(parent, nested, matchRoot = true))
        assertSame(QueryResult.NotMatched, GkdSelectorMatcher.matchDetailed(TestNode(), selector))
    }

    @Test
    fun depthAndWorkTruncationCannotBecomeMatchesThroughNegation() {
        val root = TestNode("Root")
        var leaf = root
        repeat(260) { leaf = TestNode().also { leaf.add(it) } }
        root.add(TestNode("Sibling"))
        val falseOrdinal = GkdSelectorParser.parse("@Sibling <<257 Root")
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, falseOrdinal, matchRoot = true))
        val descendant = GkdSelectorParser.parse("!(@Unseen <<260 Root)")
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(root, descendant, matchRoot = true))
        val ancestor = GkdSelectorParser.parse("!(@Root >260 Node)")
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(leaf, ancestor, matchRoot = true))

        val workRoot = TestNode("Root")
        var parent = workRoot
        repeat(120) { parent = TestNode().also { parent.add(it) } }
        parent.add(*Array(100) { TestNode() })
        val selector = GkdSelectorParser.parse("Unseen >> Node")
        assertSame(QueryResult.Incomplete, GkdSelectorMatcher.matchDetailed(workRoot, selector))
    }

    @Test
    fun matchRootRemainsAnchoredWhenFastQueryHasHints() {
        val child = TestNode(text = "skip")
        val root = TestNode().add(child).apply { textResults = listOf(child) }
        val selector = GkdSelectorParser.parse("""[text="skip"]""")
        assertSame(QueryResult.NotMatched, GkdSelectorMatcher.matchDetailed(root, selector, fastQuery = true, matchRoot = true))
        assertTrue(root.textQueries.isEmpty())
    }

    @Test
    fun invalidSelectorsFailWithIllegalArgumentException() {
        for (source in listOf("", "[text=]", "A >", "A >0 B", "A +(1,) B", "A >>2 B", "([enabled]) ||")) {
            assertThrows(source, IllegalArgumentException::class.java) { GkdSelectorParser.parse(source) }
            assertNull(source, GkdSelectorParser.parseOrNull(source))
        }
    }

    private fun anchored(node: NodeAdapter, source: String): NodeAdapter? =
        GkdSelectorMatcher.matchesNode(node, GkdSelectorParser.parse(source))

    private class TestNode(
        override val className: String = "Node",
        override val viewIdResourceName: String? = null,
        override val text: String? = null,
        override val desc: String? = null,
        override val visibleToUser: Boolean = true,
        override val longClickable: Boolean = false,
        override val scrollable: Boolean = false,
        override val selected: Boolean = false,
        override var isIncomplete: Boolean = false,
        private val identity: String? = null,
    ) : NodeAdapter {
        private val children = mutableListOf<TestNode>()
        var viewIdResults = emptyList<NodeAdapter>()
        var textResults = emptyList<NodeAdapter>()
        var failTextLookup = false
        val idQueries = mutableListOf<String>()
        val textQueries = mutableListOf<String>()
        var childReads = 0
            private set

        override val packageName = "com.example"
        override val clickable = true
        override val focusable = false
        override val checkable = false
        override val checked = false
        override val editable = false
        override val enabled = true
        override val childCount: Int get() = children.size
        override val index: Int get() = parent?.children?.indexOf(this) ?: 0
        override val depth: Int get() = parent?.let { it.depth + 1 } ?: 0
        override val left = 10
        override val top = 5
        override val right = 110
        override val bottom = 25
        override var parent: TestNode? = null
            private set

        fun add(vararg nodes: TestNode): TestNode = apply {
            for (node in nodes) {
                node.parent = this
                children += node
            }
        }

        override fun sameNode(other: NodeAdapter): Boolean =
            this === other || (identity != null && other is TestNode && identity == other.identity)

        override fun childAt(index: Int): TestNode? {
            childReads++
            return children.getOrNull(index)
        }

        override fun children(): List<TestNode> = children.toList()

        override fun findByViewId(fullId: String): List<NodeAdapter> {
            idQueries += fullId
            return viewIdResults
        }

        override fun findByText(text: String): List<NodeAdapter> {
            textQueries += text
            if (failTextLookup) isIncomplete = true
            return textResults
        }
    }
}
