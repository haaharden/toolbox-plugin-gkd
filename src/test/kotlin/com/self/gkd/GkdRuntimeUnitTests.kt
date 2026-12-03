package com.self.gkd

import com.self.gkd.data.GkdRepository
import com.self.gkd.engine.GkdSelectorMatcher
import com.self.gkd.engine.GkdSelectorParser
import com.self.gkd.engine.GkdSubscriptionParser
import com.self.gkd.engine.NodeAdapter
import com.self.gkd.engine.QueryResult
import com.self.gkd.model.BUILTIN_SPLASH_SUB_ID
import com.self.gkd.model.CUSTOM_RULES_SUB_ID
import com.self.gkd.model.GkdRawGroup
import com.self.gkd.model.GkdRawRule
import com.self.gkd.model.GkdRawSubscription
import com.self.gkd.model.GkdRulePosition
import com.self.gkd.model.GkdTriggerLog
import com.self.gkd.runtime.AppKind
import com.self.gkd.runtime.GkdForeground
import com.self.gkd.runtime.GkdPositionPoint
import com.self.gkd.runtime.GkdRuleEngine
import com.self.gkd.runtime.GkdRuleIdentity
import com.self.gkd.runtime.GkdRuleScope
import com.self.gkd.runtime.GkdRuleState
import com.self.gkd.runtime.GkdRuleTiming
import com.self.gkd.runtime.GkdScreenBounds
import com.self.gkd.runtime.InstalledVersion
import com.self.gkd.runtime.activityMatches
import com.self.gkd.runtime.compileRules
import com.self.gkd.runtime.evaluatePosition
import com.self.gkd.runtime.evaluatePositionExpression
import com.self.gkd.runtime.isGesturePointWithinBounds
import com.self.gkd.runtime.selectTarget
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GkdRuntimeUnitTests {
    @get:Rule val storage = TemporaryFolder()

    @Test fun subscriptionCrudPersistsStrictJsonAndPreservesEnabledOnUpdate() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        val original = repository.importSubscriptionJson(subscription(1), "https://example.com/sub.json5").getOrThrow()
        assertEquals(17L, original.id)
        assertEquals(1, original.appCount)
        assertEquals(1, original.groupCount)
        assertEquals(1, original.ruleCount)
        assertEquals("https://example.com/sub.json5", original.url)
        repository.setSubscriptionEnabled(original.id, false).getOrThrow()

        val reloaded = GkdRepository(directory)
        val updated = reloaded.importSubscriptionJson(subscription(2, "https://example.com/next.json5")).getOrThrow()
        assertFalse(updated.enabled)
        assertEquals(2, updated.version)
        assertEquals("https://example.com/next.json5", updated.url)
        Json.parseToJsonElement(File(directory, "subs/sub_17.json").readText())
        assertEquals(updated, GkdRepository(directory).subscriptionMetas.value.single { it.id == original.id })

        assertTrue(reloaded.removeSubscription(original.id).getOrThrow())
        assertFalse(reloaded.removeSubscription(original.id).getOrThrow())
        assertFalse(File(directory, "subs/sub_17.json").exists())
        assertFalse(original.id in GkdRepository(directory).subscriptions.value)
        assertTrue(reloaded.importSubscriptionJson("{id: -2, name: 'replacement'}").isFailure)
        assertTrue(reloaded.importSubscriptionJson("{id: -1, name: 'replacement'}").isFailure)
    }

    @Test fun builtinSplashIsSeededAndCanBeDisabledAcrossReloads() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        assertTrue(repository.subscriptionMetas.value.single().isBuiltIn)
        assertTrue(repository.subscriptionMetas.value.single().enabled)
        assertEquals(BUILTIN_SPLASH_SUB_ID, repository.subscriptions.value.values.single().id)
        assertTrue(File(directory, "subs/sub_-2.json").isFile)
        assertFalse(repository.removeSubscription(BUILTIN_SPLASH_SUB_ID).getOrThrow())
        repository.setSubscriptionEnabled(BUILTIN_SPLASH_SUB_ID, false).getOrThrow()

        val reloaded = GkdRepository(directory)
        assertFalse(reloaded.subscriptionMetas.value.single().enabled)
        assertNotNull(reloaded.subscriptions.value[BUILTIN_SPLASH_SUB_ID])
        assertFalse(reloaded.removeSubscription(BUILTIN_SPLASH_SUB_ID).getOrThrow())
        reloaded.setSubscriptionEnabled(BUILTIN_SPLASH_SUB_ID, true).getOrThrow()
        assertTrue(GkdRepository(directory).subscriptionMetas.value.single().enabled)
    }

    @Test fun builtinSplashMigratesFromVersionOneAndPreservesEnabledToggle() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        repository.setSubscriptionEnabled(BUILTIN_SPLASH_SUB_ID, false).getOrThrow()
        val current = GkdSubscriptionParser.defaultBuiltInSplashSubscription()
        val older = current.copy(version = 1, globalGroups = emptyList())
        File(directory, "subs/sub_-2.json").writeText(Json.encodeToString(older))
        val reloaded = GkdRepository(directory)
        assertEquals(3, reloaded.subscriptionMetas.value.single().version)
        assertFalse(reloaded.subscriptionMetas.value.single().enabled)
        assertEquals(current, reloaded.subscriptions.value[BUILTIN_SPLASH_SUB_ID])
        assertEquals(current, GkdRepository(directory).subscriptions.value[BUILTIN_SPLASH_SUB_ID])
    }

    @Test fun failedBuiltinMigrationUsesSafeRulesInMemoryAndReportsError() {
        val directory = storage.newFolder()
        GkdRepository(directory)
        val safe = GkdSubscriptionParser.defaultBuiltInSplashSubscription()
        val older = safe.copy(version = 1, globalGroups = safe.globalGroups.map { it.copy(enable = true) })
        val file = File(directory, "subs/sub_-2.json")
        file.writeText(Json.encodeToString(older))
        assertTrue(File(file.parentFile, "sub_-2.json.tmp").mkdir())

        val repository = GkdRepository(directory)
        assertNotNull(repository.loadError.value)
        assertEquals(older, Json.decodeFromString<GkdRawSubscription>(file.readText()))
        assertEquals(3, repository.subscriptionMetas.value.single().version)
        assertEquals(safe, repository.subscriptions.value[BUILTIN_SPLASH_SUB_ID])
        val rules = compileRules(repository.ruleInputs.value).globalRules.filter { it.subId == BUILTIN_SPLASH_SUB_ID }
        assertEquals(setOf(0), rules.map { it.group.key }.toSet())
    }

    @Test fun subscriptionBackupWinsWhenPrimaryHasTheWrongId() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        repository.importSubscriptionJson(subscription(1)).getOrThrow()
        repository.importSubscriptionJson(subscription(2)).getOrThrow()
        val wrong = GkdSubscriptionParser.parseSubscription(subscription(3, id = 18)).getOrThrow()
        File(directory, "subs/sub_17.json").writeText(Json.encodeToString(wrong))
        val reloaded = GkdRepository(directory)
        assertEquals(17L, reloaded.subscriptions.value.getValue(17).id)
        assertEquals(1, reloaded.subscriptions.value.getValue(17).version)
        assertFalse(18L in reloaded.subscriptions.value)
    }

    @Test fun settingsRecoverFromBackupAndPublishGroupOverridesAndExclusions() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        val group = GkdRawGroup(3, "Test group", enable = false)
        assertFalse(repository.isGroupEffectiveEnabled(17, APP, group))
        assertTrue(repository.isGroupEffectiveEnabled(17, APP, group.copy(enable = null)))

        repository.setEnabled(false).getOrThrow()
        repository.setGroupEnabled(17, APP, group.key, true).getOrThrow()
        repository.setGroupEnabled(17, null, group.key, false).getOrThrow()
        repository.toggleExcludedApp(APP).getOrThrow()
        val reloaded = GkdRepository(directory)
        assertTrue(reloaded.isGroupEffectiveEnabled(17, APP, group))
        assertFalse(reloaded.isGroupEffectiveEnabled(17, null, group.copy(enable = true)))
        assertFalse(reloaded.settings.value.enabled)
        assertEquals(setOf(APP), reloaded.settings.value.excludedAppIds)

        File(directory, "settings.json").writeText("{incomplete")
        val recovered = GkdRepository(directory)
        assertFalse(recovered.settings.value.enabled)
        assertTrue(recovered.isGroupEffectiveEnabled(17, APP, group))
        assertTrue(recovered.settings.value.excludedAppIds.isEmpty())
        recovered.toggleExcludedApp(APP).getOrThrow()
        recovered.toggleExcludedApp(APP).getOrThrow()
        assertTrue(GkdRepository(directory).settings.value.excludedAppIds.isEmpty())
        assertFalse(File(directory, "settings.json.tmp").exists())
    }

    @Test fun corruptSettingsDisarmAndFailedWritesLeavePublishedStateIntact() {
        val directory = storage.newFolder()
        File(directory, "settings.json").writeText("{broken")
        File(directory, "settings.json.bak").writeText("{also broken")
        val repository = GkdRepository(directory)
        assertTrue(repository.isLoaded.value)
        assertFalse(repository.settings.value.enabled)
        assertNotNull(repository.loadError.value)

        assertTrue(File(directory, "settings.json.tmp").mkdir())
        val failed = repository.setEnabled(true)
        assertTrue(failed.isFailure)
        assertFalse(repository.settings.value.enabled)
        assertTrue(repository.setEnabled(true).isSuccess)
        assertTrue(failed.isFailure)
        assertTrue(GkdRepository(directory).settings.value.enabled)
    }

    @Test fun repositoryAndCompilerApplyCategoryAndScopedGroupOverrides() {
        val repository = GkdRepository(storage.newFolder())
        repository.importSubscriptionJson("""
            { id: 17, name: 'Scopes', categories: [{key: 1, name: 'Category', enable: false}],
              apps: [{id: '$APP', groups: [
                {key: 2, name: 'Category Default', rules: ['[text="Skip"]']},
                {key: 3, name: 'Category Explicit', enable: true, rules: ['[text="Skip"]']},
              ]}],
              globalGroups: [{key: 2, name: 'Category Global', rules: ['[text="Skip"]']}] }
        """.trimIndent()).getOrThrow()
        val sub = repository.subscriptions.value.getValue(17)
        val (categoryDefault, explicit) = sub.apps.single().groups
        val global = sub.globalGroups.single()
        fun appKeys() = compileRules(repository.ruleInputs.value).byAppId.getValue(APP).map { it.group.key }
        fun globals() = compileRules(repository.ruleInputs.value).globalRules.filter { it.subId == 17L }
        val appKind = AppKind(launcher = false, system = false)

        assertFalse(repository.isGroupEffectiveEnabled(17, APP, categoryDefault))
        assertTrue(repository.isGroupEffectiveEnabled(17, APP, explicit))
        assertTrue(repository.isGroupEffectiveEnabled(17, null, global))
        assertEquals(listOf(3), appKeys())
        assertTrue(globals().single().appliesToGlobalApp(APP, appKind, repository.settings.value))

        repository.setGroupEnabled(17, APP, 2, true).getOrThrow()
        repository.setGlobalGroupEnabledForApp(17, 2, APP, false).getOrThrow()
        assertEquals(listOf(2, 3), appKeys())
        assertFalse(globals().single().appliesToGlobalApp(APP, appKind, repository.settings.value))
        assertTrue(globals().single().appliesToGlobalApp("other.app", appKind, repository.settings.value))
        repository.setGroupEnabled(17, null, 2, false).getOrThrow()
        repository.setGlobalGroupEnabledForApp(17, 2, APP, true).getOrThrow()
        assertFalse(repository.isGroupEffectiveEnabled(17, null, global))
        assertTrue(globals().isEmpty())
        assertEquals(listOf(2, 3), appKeys())

        repository.setGroupEnabled(170, null, 2, false).getOrThrow()
        repository.clearGroupOverridesForSubscription(17).getOrThrow()
        assertEquals(mapOf("g:170:2" to false), repository.settings.value.groupOverrides)
        assertEquals(listOf(3), appKeys())
        assertTrue(globals().single().appliesToGlobalApp(APP, appKind, repository.settings.value))
    }

    @Test fun customRulesParsePersistAndClearWithoutReplacingValidRulesOnFailure() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        val customJson5 = "{key: 12, name: 'Custom', rules: ['[text=\"Skip\"]'],}"
        val custom = repository.saveCustomRules(customJson5).getOrThrow()
        assertEquals(CUSTOM_RULES_SUB_ID, custom?.id)
        assertEquals(12, custom?.globalGroups?.single()?.key)
        assertEquals(custom, repository.subscriptions.value[CUSTOM_RULES_SUB_ID])
        assertTrue(repository.saveCustomRules("{key: ").isFailure)
        assertEquals(customJson5, repository.settings.value.customRulesJson5)
        assertEquals(null, repository.subscriptionMetas.value.firstOrNull { it.id == CUSTOM_RULES_SUB_ID })

        val reloaded = GkdRepository(directory)
        assertEquals(custom, reloaded.subscriptions.value[CUSTOM_RULES_SUB_ID])
        assertNull(reloaded.saveCustomRules("").getOrThrow())
        assertFalse(CUSTOM_RULES_SUB_ID in reloaded.subscriptions.value)
        assertFalse(CUSTOM_RULES_SUB_ID in GkdRepository(directory).subscriptions.value)
    }

    @Test fun customRuleValidationRejectsSelectorlessBackAndReportsSkippedConstraints() {
        val repository = GkdRepository(storage.newFolder())
        val invalid = """{key: 12, name: 'Custom', rules: [{action:'back'}, {action:'none'}]}"""
        assertTrue(repository.saveCustomRulesWithReport(invalid).isFailure)
        assertTrue(repository.saveCustomRules(invalid).isFailure)
        assertTrue(repository.saveCustomRulesWithReport("[]").isFailure)
        assertTrue(repository.saveCustomRulesWithReport("").isFailure)
        val report = repository.saveCustomRulesWithReport("""
            [ {key: 12, name: 'Custom', rules: [
                {key: 1, action:'back'},
                {key: 2, action:'none'},
                {key: 3, action:'back', anyMatches: ['[text="Skip"]']},
                {key: 4, matches: ['[text="Skip"]'], versionCode: 'unknown'},
              ]},
              {key: 13, name:'Unsupported', versionName: 1, rules:['[text="Skip"]']},
              {key: 14, name:'Empty', rules:[]} ]
        """.trimIndent()).getOrThrow()
        assertEquals(1, report.validGroupCount)
        assertEquals(1, report.validRuleCount)
        assertEquals(4, report.skippedRuleCount)
        assertEquals(5, report.warnings.size)
        val rules = compileRules(repository.ruleInputs.value).globalRules.filter { it.subId == CUSTOM_RULES_SUB_ID }
        assertEquals(listOf(3), rules.map { it.ruleKey })
    }

    @Test fun localInputSizeIsCheckedBeforeParsingAndBeforePublishing() {
        val repository = GkdRepository(storage.newFolder())
        val tooManyBytes = "中".repeat(4 * 1024 * 1024 + 1)
        assertTrue(repository.importSubscriptionJson(tooManyBytes).exceptionOrNull()?.message.orEmpty().contains("12 MB"))
        val tooManyCharacters = " ".repeat(12 * 1024 * 1024 + 1)
        assertTrue(repository.saveCustomRules(tooManyCharacters).exceptionOrNull()?.message.orEmpty().contains("12 MB"))
        assertTrue(repository.settings.value.customRulesJson5.isEmpty())
    }

    @Test fun triggerLogsKeepNewest200AndLifetimeAndDailyTotalsAcrossClearAndReload() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        val today = LocalDate.of(2025, 2, 12)
        val midnight = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val yesterday = midnight - 1
        repository.recordTriggerLog(trigger(0, yesterday)).getOrThrow()
        for (index in 1..205) repository.recordTriggerLog(trigger(index, midnight + index)).getOrThrow()
        repository.recordTriggerLog(trigger(206, yesterday - 1)).getOrThrow()
        val reloaded = GkdRepository(directory)
        assertEquals(207, reloaded.totalSkipCount.value)
        assertEquals(200, reloaded.triggerLogs.value.size)
        assertEquals("205", reloaded.triggerLogs.value.first().id)
        assertEquals("6", reloaded.triggerLogs.value.last().id)
        assertEquals(205, reloaded.todaySkipCount(midnight))
        assertEquals(2, reloaded.todaySkipCount(yesterday))
        reloaded.clearTriggerLogs().getOrThrow()
        val cleared = GkdRepository(directory)
        assertTrue(cleared.triggerLogs.value.isEmpty())
        assertEquals(207, cleared.totalSkipCount.value)
        assertEquals(205, cleared.todaySkipCount(midnight))
        assertEquals(2, cleared.todaySkipCount(yesterday))
        cleared.recordTriggerLog(trigger(207, yesterday)).getOrThrow()
        cleared.recordTriggerLog(trigger(208, midnight)).getOrThrow()
        assertEquals(206, cleared.todaySkipCount(midnight))
        assertEquals(3, cleared.todaySkipCount(yesterday))
    }

    @Test fun remoteSubscriptionRejectsUnsupportedSchemesAndRefreshHandlesNoRemotes() = runBlocking {
        val repository = GkdRepository(storage.newFolder())
        assertTrue(repository.addOrUpdateSubscriptionFromUrl("file:///tmp/sub.json5").isFailure)
        assertEquals("已更新 0 个订阅，0 个已是最新", repository.refreshAllRemoteSubscriptions().getOrThrow())
    }

    @Test fun remoteRefreshUpdatesDisabledSubscriptionsAndLeavesCurrentVersionsAlone() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val source = AtomicReference(subscription(1))
        val requests = AtomicInteger()
        server.createContext("/subscription") { exchange ->
            requests.incrementAndGet()
            val body = source.get().toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val directory = storage.newFolder()
            val repository = GkdRepository(directory)
            val url = "http://127.0.0.1:${server.address.port}/subscription"
            val original = repository.addOrUpdateSubscriptionFromUrl(url).getOrThrow()
            assertEquals(url, original.url)
            repository.setSubscriptionEnabled(original.id, false).getOrThrow()

            source.set(subscription(2))
            assertEquals("已更新 1 个订阅，0 个已是最新", repository.refreshAllRemoteSubscriptions().getOrThrow())
            val updated = GkdRepository(directory).subscriptionMetas.value.single { it.id == original.id }
            assertEquals(2, updated.version)
            assertFalse(updated.enabled)
            assertEquals("已更新 0 个订阅，1 个已是最新", repository.refreshAllRemoteSubscriptions().getOrThrow())
            assertEquals(3, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun remoteRefreshRejectsMismatchedIdsAndDowngradesAndKeepsTrustedUpdateOrigin() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val source = AtomicReference(subscription(2))
        server.createContext("/") { exchange ->
            val body = source.get().toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val directory = storage.newFolder()
            val repository = GkdRepository(directory)
            val url = "http://127.0.0.1:${server.address.port}/subscription"
            val original = repository.addOrUpdateSubscriptionFromUrl(url).getOrThrow()
            source.set(subscription(3, id = 18))
            assertTrue(repository.refreshSubscriptionById(17).isFailure)
            assertTrue(repository.refreshAllRemoteSubscriptions().isFailure)
            assertFalse(18L in repository.subscriptions.value)
            source.set(subscription(1))
            assertTrue(repository.refreshSubscriptionById(17).isFailure)
            assertEquals(original, repository.subscriptionMetas.value.single { it.id == 17L })
            source.set(subscription(3, "http://localhost:${server.address.port}/hijack"))
            assertEquals(url, repository.refreshSubscriptionById(17).getOrThrow().url)
            source.set(subscription(4, "https://127.0.0.1:${server.address.port}/hijack"))
            assertEquals(url, repository.refreshSubscriptionById(17).getOrThrow().url)
            val differentPort = if (server.address.port == 65535) 65534 else 65535
            source.set(subscription(5, "http://127.0.0.1:$differentPort/hijack"))
            assertEquals(url, repository.refreshSubscriptionById(17).getOrThrow().url)
            val safeUrl = "http://127.0.0.1:${server.address.port}/safe"
            source.set(subscription(6, safeUrl))
            assertEquals(safeUrl, repository.refreshSubscriptionById(17).getOrThrow().url)
            assertEquals(safeUrl, GkdRepository(directory).subscriptionMetas.value.single { it.id == 17L }.url)
        } finally {
            server.stop(0)
        }
    }

    @Test fun partialBatchRefreshReportsUpdatedCurrentAndFailedSubscriptions() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/updated") { exchange ->
            val body = subscription(2).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/current") { exchange ->
            val body = subscription(1, id = 18).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/failed") { exchange ->
            exchange.use { it.sendResponseHeaders(503, -1) }
        }
        server.start()
        try {
            val repository = GkdRepository(storage.newFolder())
            val origin = "http://127.0.0.1:${server.address.port}"
            repository.importSubscriptionJson(subscription(1), "$origin/updated").getOrThrow()
            repository.importSubscriptionJson(subscription(1, id = 18), "$origin/current").getOrThrow()
            repository.importSubscriptionJson(subscription(1, id = 19), "$origin/failed").getOrThrow()

            val summary = repository.refreshAllRemoteSubscriptionsDetailed().getOrThrow()
            assertEquals(1, summary.updatedCount)
            assertEquals(1, summary.upToDateCount)
            assertEquals(1, summary.failedCount)
            assertTrue(summary.message.contains("503"))
            assertEquals(2, repository.subscriptions.value.getValue(17).version)
            assertEquals(1, repository.subscriptions.value.getValue(19).version)
            assertTrue(repository.refreshAllRemoteSubscriptions().isFailure)
        } finally {
            server.stop(0)
        }
    }

    @Test fun everyRedirectHopMustStayOnTheOriginalOrigin() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${server.address.port}"
        val crossOriginRequests = AtomicInteger()
        server.createContext("/start") { exchange ->
            exchange.use {
                it.responseHeaders.set("Location", "./safe")
                it.sendResponseHeaders(302, -1)
            }
        }
        server.createContext("/safe") { exchange ->
            val body = subscription(1).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/chain") { exchange ->
            exchange.use {
                it.responseHeaders.set("Location", "/redirect")
                it.sendResponseHeaders(307, -1)
            }
        }
        server.createContext("/redirect") { exchange ->
            exchange.use {
                it.responseHeaders.set("Location", "http://localhost:${server.address.port}/cross-origin")
                it.sendResponseHeaders(308, -1)
            }
        }
        server.createContext("/cross-origin") { exchange ->
            crossOriginRequests.incrementAndGet()
            exchange.use {
                it.responseHeaders.set("Location", "$origin/safe")
                it.sendResponseHeaders(301, -1)
            }
        }
        server.start()
        try {
            val repository = GkdRepository(storage.newFolder())
            assertEquals(17L, repository.addOrUpdateSubscriptionFromUrl("$origin/start").getOrThrow().id)
            val blocked = repository.addOrUpdateSubscriptionFromUrl("$origin/chain")
            assertEquals("拒绝跨源重定向", blocked.exceptionOrNull()?.message)
            assertEquals(0, crossOriginRequests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun remoteRefreshCannotResurrectDeletedSubscription() = runBlocking {
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                requestStarted.countDown()
                if (releaseResponse.await(5, TimeUnit.SECONDS)) {
                    val body = subscription(2).toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
        }
        server.start()
        try {
            val directory = storage.newFolder()
            val repository = GkdRepository(directory)
            val url = "http://127.0.0.1:${server.address.port}/subscription"
            repository.importSubscriptionJson(subscription(1), url).getOrThrow()
            val refresh = async(Dispatchers.IO) { repository.refreshSubscriptionById(17) }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            assertTrue(repository.removeSubscription(17).getOrThrow())
            releaseResponse.countDown()
            assertTrue(refresh.await().isFailure)
            assertFalse(17L in GkdRepository(directory).subscriptions.value)
        } finally {
            releaseResponse.countDown()
            server.stop(0)
        }
    }

    @Test fun ruleEngineAppliesInstalledVersionFiltersAtBothScopes() {
        val repository = GkdRepository(storage.newFolder())
        repository.saveCustomRules("""
            {key: 1, name: 'Versions', versionCodes: {minimum: 10, maximum: 20, exclude: [12]},
             versionNames: ['stable', 'rc'], rules: [
               {matches: ['[text="Skip"]'], versionCode: [11, 12, 21], excludeVersionName: 'rc'},
             ]}
        """.trimIndent()).getOrThrow()
        val rule = compileRules(repository.ruleInputs.value).globalRules.single { it.subId == CUSTOM_RULES_SUB_ID }
        assertTrue(rule.matchesVersion(APP, InstalledVersion(11, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(11, "rc")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(11, "unknown")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(11, null)))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(12, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(19, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(21, "stable")))
        assertFalse(rule.matchesVersion(APP, null))
    }

    @Test fun globalAllowlistAndGroupAndRuleAppVersionFiltersAreEnforced() {
        val repository = GkdRepository(storage.newFolder())
        repository.saveCustomRules("""
            {key: 1, name: 'Scoped', matchAnyApp: false,
             apps: [{id: '$APP', enable: true, versionCodes: {minimum: 10}},
                    {id: 'unsupported.app', enable: true, versionCodes: 'unknown'}],
             rules: [{matches: ['[text="Skip"]'],
                      apps: [{id: '$APP', enable: true, versionNames: ['stable']},
                             {id: 'rule.app', enable: true, versionCodes: [12]}]}]}
        """.trimIndent()).getOrThrow()
        val rule = compileRules(repository.ruleInputs.value).globalRules.single { it.subId == CUSTOM_RULES_SUB_ID }
        val kind = AppKind(launcher = false, system = false)
        repository.setGlobalGroupEnabledForApp(CUSTOM_RULES_SUB_ID, 1, "unlisted.app", true).getOrThrow()
        val settings = repository.settings.value
        assertFalse(rule.appliesToGlobalApp("unlisted.app", kind, settings))
        assertFalse(rule.appliesToGlobalApp("unsupported.app", kind, settings))
        assertTrue(rule.appliesToGlobalApp(APP, kind, settings))
        assertTrue(rule.appliesToGlobalApp("rule.app", kind, settings))
        assertTrue(rule.matchesVersion(APP, InstalledVersion(10, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(9, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(10, "beta")))
        assertFalse(rule.matchesVersion(APP, null))
        assertTrue(rule.matchesVersion("rule.app", InstalledVersion(12, null)))
        assertFalse(rule.matchesVersion("rule.app", InstalledVersion(10, null)))
    }

    @Test fun duplicateGlobalAppEntriesVetoTheAffectedAppsAfterReload() {
        val directory = storage.newFolder()
        val repository = GkdRepository(directory)
        repository.saveCustomRules("""
            {key: 1, name: 'Duplicate app constraints',
             apps: [{id: '$APP', versionCodes: {minimum: 10}}, {id: '$APP', enable: true}],
             rules: [{matches: ['[text="Skip"]'],
                      apps: [{id: 'rule.app', versionCodes: 'unknown'}, {id: 'rule.app', enable: true}]}]}
        """.trimIndent()).getOrThrow()
        repository.setGlobalGroupEnabledForApp(CUSTOM_RULES_SUB_ID, 1, APP, true).getOrThrow()
        repository.setGlobalGroupEnabledForApp(CUSTOM_RULES_SUB_ID, 1, "rule.app", true).getOrThrow()

        val inputs = GkdRepository(directory).ruleInputs.value
        val rule = compileRules(inputs).globalRules.single { it.subId == CUSTOM_RULES_SUB_ID }
        val kind = AppKind(launcher = false, system = false)
        assertFalse(rule.appliesToGlobalApp(APP, kind, inputs.settings))
        assertFalse(rule.appliesToGlobalApp("rule.app", kind, inputs.settings))
        assertTrue(rule.appliesToGlobalApp("other.app", kind, inputs.settings))
    }

    @Test fun appRulesEnforceAppVersionFiltersAndSkipUnsupportedAppConstraints() {
        val repository = GkdRepository(storage.newFolder())
        repository.importSubscriptionJson("""
            {id: 17, name: 'App versions', apps: [
              {id: '$APP', versionCodes: [12], versionNames: ['stable'], groups: [
                {key: 1, name: 'Scoped', rules: ['[text="Skip"]']},
              ]},
              {id: 'unsupported.app', versionNames: 1, groups: [
                {key: 2, name: 'Unsupported', rules: ['[text="Skip"]']},
              ]},
            ]}
        """.trimIndent()).getOrThrow()
        val rules = compileRules(repository.ruleInputs.value).byAppId
        val rule = rules.getValue(APP).single()
        assertTrue(rule.matchesVersion(APP, InstalledVersion(12, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(11, "stable")))
        assertFalse(rule.matchesVersion(APP, InstalledVersion(12, "beta")))
        assertFalse(rule.matchesVersion(APP, null))
        assertFalse("unsupported.app" in rules)
    }

    @Test fun compilerAndValidatorSkipNestedAppsInAppScopedGroupsAndRules() {
        val repository = GkdRepository(storage.newFolder())
        repository.importSubscriptionJson("""
            {id: 17, name: 'Nested apps', apps: [{id: '$APP', groups: [
              {key: 1, name: 'Group constraint', apps: [{id: '$APP', enable: false}], rules: [
                {key: 1, matches: ['[text="Skip"]']},
              ]},
              {key: 2, name: 'Rule constraint', rules: [
                {key: 2, matches: ['[text="Skip"]'], apps: [{id: '$APP', enable: false}]},
                {key: 3, matches: ['[text="Skip"]']},
              ]},
            ]}]}
        """.trimIndent()).getOrThrow()
        val report = GkdRuleEngine.validateSubscription(repository.subscriptions.value.getValue(17L))
        assertEquals(1, report.validGroupCount)
        assertEquals(1, report.validRuleCount)
        assertEquals(2, report.skippedRuleCount)
        assertEquals(2, report.warnings.count { "不支持嵌套 apps" in it })
        val rules = compileRules(repository.ruleInputs.value).byAppId.getValue(APP)
        assertEquals(listOf(3), rules.map { it.ruleKey })
    }

    @Test fun appRuleDisableRequiresAnAppAndNeverWritesAGlobalOverride() {
        val repository = GkdRepository(storage.newFolder())
        val disable: (Long, String?, Int, Boolean) -> Boolean = { subId, appId, key, _ ->
            repository.setGroupEnabled(subId, appId, key, false).getOrThrow()
            false
        }
        for (appId in listOf(null, "", "   ")) {
            for (globalScope in listOf(null, "all")) {
                val result = disableGkdRuleAction(BUILTIN_SPLASH_SUB_ID, 0, appId, false, globalScope, disable)
                assertFalse(result.ok)
                assertEquals("禁用应用规则必须提供 app_id（若要禁用全局规则请传入 is_global=true）", result.summary)
            }
        }
        assertTrue(repository.settings.value.groupOverrides.isEmpty())
    }

    @Test fun globalAppDisableRequiresAnAppAndNeverWritesAGlobalOverride() {
        val repository = GkdRepository(storage.newFolder())
        val disable: (Long, String?, Int, Boolean) -> Boolean = { subId, appId, key, _ ->
            repository.setGroupEnabled(subId, appId, key, false).getOrThrow()
            false
        }
        for (appId in listOf(null, "", "   ")) {
            for (globalScope in listOf(null, "app")) {
                val result = disableGkdRuleAction(BUILTIN_SPLASH_SUB_ID, 0, appId, true, globalScope, disable)
                assertFalse(result.ok)
                assertEquals("按应用禁用全局规则必须提供 app_id", result.summary)
            }
        }
        assertFalse(disableGkdRuleAction(BUILTIN_SPLASH_SUB_ID, 0, APP, true, "unknown", disable).ok)
        assertTrue(repository.settings.value.groupOverrides.isEmpty())
    }

    @Test fun ruleAppVetoAndActivityExclusionsApplyAlongsideGroupAndUserOverrides() {
        val repository = GkdRepository(storage.newFolder())
        repository.saveCustomRules("""
            {key: 1, name: 'Scope', excludeActivityIds: ['.GlobalBlock'],
             apps: [{id: '$APP', enable: false, excludeActivityIds: ['.GroupAppBlock']}],
             rules: [
               {key: 1, matches: ['[text="Skip"]'], apps: [{id: '$APP', enable: false}]},
               {key: 2, matches: ['[text="Skip"]'], apps: [{id: '$APP', enable: true, excludeActivityIds: ['.RuleAppBlock']}]},
             ]}
        """.trimIndent()).getOrThrow()
        val (blocked, scoped) = compileRules(repository.ruleInputs.value).globalRules.filter { it.subId == CUSTOM_RULES_SUB_ID }
        val kind = AppKind(launcher = false, system = false)
        assertFalse(scoped.appliesToGlobalApp(APP, kind, repository.settings.value))
        repository.setGlobalGroupEnabledForApp(CUSTOM_RULES_SUB_ID, 1, APP, true).getOrThrow()
        assertFalse(blocked.appliesToGlobalApp(APP, kind, repository.settings.value))
        assertTrue(scoped.appliesToGlobalApp(APP, kind, repository.settings.value))
        assertFalse(scoped.matchesActivity(APP, "$APP/.GroupAppBlock"))
        assertFalse(scoped.matchesActivity(APP, "$APP/.RuleAppBlockExtra"))
        assertFalse(scoped.matchesActivity(APP, "$APP/.GlobalBlock"))
        assertTrue(scoped.matchesActivity(APP, "$APP/.Allowed"))
    }

    @Test fun selectorExclusionsVetoOnMatchOrIncompleteSearch() {
        val repository = GkdRepository(storage.newFolder())
        repository.saveCustomRules("""
            {key: 1, name: 'Exclusions', fastQuery: true, rules: [
              {key: 1, matches: ['[text="Skip"]'], excludeAllMatches: ['[text="A"]', '[text="B"]']},
              {key: 2, matches: ['[text="Skip"]'], excludeAllMatches: ['[text="A"]', '[text="Missing"]']},
              {key: 3, matches: ['[text="Skip"]'], excludeAllMatches: ['[text="Missing"]', '[text="Unknown"]']},
              {key: 4, matches: ['[text="Skip"]'], excludeMatches: ['[text="Unknown"]']},
              {key: 5, matches: ['[text="Skip"]'], excludeMatches: ['[text="A"]']},
            ]}
        """.trimIndent()).getOrThrow()
        val rules = compileRules(repository.ruleInputs.value).globalRules.filter { it.subId == CUSTOM_RULES_SUB_ID }
        val skip = LookupNode("Skip")
        val lookup = mapOf("Skip" to skip)
        val tree = LookupNode(null, lookup = lookup, descendants = listOf(skip, LookupNode("A"), LookupNode("B")))
        val incompleteTree = LookupNode(null, lookup = lookup, descendants = listOf(skip, LookupNode(null, isIncomplete = true)))
        val a = requireNotNull(GkdSelectorParser.parseOrNull("[text=\"A\"]"))
        assertEquals(QueryResult.NotMatched, GkdSelectorMatcher.matchDetailed(tree, a, fastQuery = true))
        assertNull(selectTarget(tree, rules[0], APP))
        assertEquals(skip, selectTarget(tree, rules[1], APP))
        assertEquals(skip, selectTarget(tree, rules[3], APP))
        assertNull(selectTarget(incompleteTree, rules[2], APP))
        assertNull(selectTarget(incompleteTree, rules[3], APP))
        assertNull(selectTarget(tree, rules[4], APP))
    }

    @Test fun rootMatchingRulesStillVetoDescendantExclusions() {
        val repository = GkdRepository(storage.newFolder())
        repository.saveCustomRules("""
            {key: 1, name: 'Root matches', fastQuery: true, matchRoot: true, rules: [
              {key: 1, matches: ['[text="Skip"]'], excludeMatches: ['[text="A"]']},
              {key: 2, matches: ['[text="Skip"]'], excludeAllMatches: ['[text="A"]', '[text="B"]']},
            ]}
        """.trimIndent()).getOrThrow()
        val (excludeAny, excludeAll) = compileRules(repository.ruleInputs.value).globalRules
            .filter { it.subId == CUSTOM_RULES_SUB_ID }
        val clear = LookupNode("Skip")
        val partial = LookupNode("Skip", descendants = listOf(LookupNode("A")))
        val vetoed = LookupNode("Skip", descendants = listOf(LookupNode("A"), LookupNode("B")))
        val incomplete = LookupNode("Skip", descendants = listOf(LookupNode(null, isIncomplete = true)))
        assertEquals(clear, selectTarget(clear, excludeAny, APP))
        assertEquals(partial, selectTarget(partial, excludeAll, APP))
        assertNull(selectTarget(partial, excludeAny, APP))
        assertNull(selectTarget(vetoed, excludeAll, APP))
        assertNull(selectTarget(incomplete, excludeAny, APP))
        assertNull(selectTarget(incomplete, excludeAll, APP))
    }

    @Test fun activityIdsSupportFullAndShortNamesAndExclusionsTakePrecedence() {
        val activity = "$APP.ShortActivity"
        assertTrue(activityMatches(APP, activity, listOf(".ShortActivity"), emptyList()))
        assertTrue(activityMatches(APP, ".ShortActivity", listOf(activity), emptyList()))
        assertTrue(activityMatches(APP, "$APP/.ShortActivity", listOf(".Short"), emptyList()))
        assertTrue(activityMatches(APP, "$activity\$Dialog", listOf("$APP/.ShortActivity"), emptyList()))
        assertFalse(activityMatches(APP, activity, listOf("other.app/$activity"), emptyList()))
        assertFalse(activityMatches(APP, activity, listOf(".OtherActivity"), emptyList()))
        assertFalse(activityMatches(APP, activity, listOf(activity), listOf(".ShortActivity")))
        assertFalse(activityMatches(APP, activity, listOf(activity), listOf("$APP/.Short")))
        assertTrue(activityMatches(APP, activity, emptyList(), listOf(".OtherActivity")))
        assertFalse(activityMatches(APP, "", emptyList(), listOf(".OtherActivity")))
        assertTrue(activityMatches(APP, "", emptyList(), emptyList()))
    }

    @Test fun positionComputesBothEdgesAndRejectsInvalidOrOffNodeCoordinates() {
        assertEquals(GkdPositionPoint(200.0, 240.0), evaluatePosition(null, 100, 200, 300, 280))
        assertEquals(GkdPositionPoint(200.0, 240.0), evaluatePosition(GkdRulePosition(left = "width * 0.5", top = "height / 2"), 100, 200, 300, 280))
        assertEquals(GkdPositionPoint(280.0, 260.0), evaluatePosition(GkdRulePosition(right = "width * 0.1", bottom = "height * 0.25"), 100, 200, 300, 280))
        assertEquals(45.0, evaluatePositionExpression("(width - height) / 4 + 20 - -5", 120.0, 40.0)!!, 0.0)
        assertNull(evaluatePositionExpression("width / 0", 20.0, 10.0))
        assertNull(evaluatePositionExpression("height by 2", 20.0, 10.0))
        assertNull(evaluatePosition(GkdRulePosition(left = "-1", top = "1"), 100, 200, 300, 280))
        assertNull(evaluatePosition(GkdRulePosition(right = "0", top = "1"), 100, 200, 300, 280))
        assertNull(evaluatePosition(GkdRulePosition(x = "5"), 100, 200, 300, 280))
        assertNull(evaluatePosition(GkdRulePosition(bottom = "5"), 100, 200, 300, 280))
        assertEquals(GkdPositionPoint(115.0, 220.0), evaluatePosition(GkdRulePosition(x = "15", y = "height / 4"), 100, 200, 300, 280))
        assertEquals(GkdPositionPoint(115.0, 260.0), evaluatePosition(GkdRulePosition(x = "15", bottom = "height / 4"), 100, 200, 300, 280))
        assertNull(evaluatePosition(null, 100, 200, 100, 280))
    }

    @Test fun compilerAndValidatorRejectIncompatiblePositionsEvenInStoredRules() {
        val repository = GkdRepository(storage.newFolder())
        val offset = GkdRulePosition(x = "1", y = "1")
        val rule = GkdRawRule(action = "click", position = offset, matches = listOf("[text=\"Skip\"]"))
        val rules = listOf(
            rule.copy(action = "clickNode"),
            rule.copy(action = "longClickNode"),
            rule.copy(action = "back"),
            rule.copy(action = "none"),
            rule.copy(position = offset.copy(left = "1")),
            rule.copy(position = offset.copy(bottom = "1")),
            rule,
        ).mapIndexed { index, raw -> raw.copy(key = index) }
        val builtIn = repository.subscriptions.value.getValue(BUILTIN_SPLASH_SUB_ID)
        val subscription = builtIn.copy(globalGroups = listOf(GkdRawGroup(0, "Positions", rules = rules)))
        val inputs = repository.ruleInputs.value.copy(subscriptions = mapOf(subscription.id to subscription))
        val report = GkdRuleEngine.validateSubscription(subscription)
        assertEquals(1, report.validRuleCount)
        assertEquals(6, report.skippedRuleCount)
        assertEquals(listOf(6), compileRules(inputs).globalRules.map { it.ruleKey })
    }

    @Test fun gestureTargetMustBeInsideNodeWindowAndDisplayAtTheSameTime() {
        val node = GkdScreenBounds(20, -10, 120, 120)
        val window = GkdScreenBounds(10, -5, 110, 80)
        fun canDispatch(x: Double, y: Double) = isGesturePointWithinBounds(GkdPositionPoint(x, y), node, window, 100, 100)
        assertTrue(canDispatch(20.0, 0.0))
        assertTrue(canDispatch(99.5, 79.5))
        assertFalse(canDispatch(19.0, 15.0))
        assertFalse(canDispatch(35.0, 80.0))
        assertFalse(canDispatch(100.0, 15.0))
        assertFalse(canDispatch(50.0, -0.5))
    }

    @Test fun matchDelayAndMatchTimeUseInclusiveBoundsAndTheSelectedResetWindow() {
        val state = GkdRuleState()
        val first = GkdForeground().reconcileWindow(APP, 1, 100).confirmActivity(APP, 1, ".First", 100)
        val second = first.confirmActivity(APP, 1, ".Second", 160)
        val timing = GkdRuleTiming(matchDelay = 50, matchTime = 100)
        assertEquals(1L, state.waitBeforeMatch(rule(1), timing, first, 149))
        assertEquals(0L, state.waitBeforeMatch(rule(1), timing, first, 150))
        assertEquals(0L, state.waitBeforeMatch(rule(1), timing, first, 200))
        assertNull(state.waitBeforeMatch(rule(1), timing, first, 201))
        assertEquals(40L, state.waitBeforeMatch(rule(1), timing, second, 170))
        assertEquals(0L, state.waitBeforeMatch(rule(1), timing.copy(resetMatch = "app"), second, 170))
        assertNull(state.waitBeforeMatch(rule(1), timing.copy(matchDelay = 101), first, 150))
        assertEquals(0L, state.waitBeforeMatch(rule(1), timing.copy(matchTime = 0), first, 300))
        assertEquals(first.appEnterUptimeMs, second.appEnterUptimeMs)
        assertEquals(160, second.activityEnterUptimeMs)
        assertEquals(second, second.confirmActivity(APP, 1, "$APP.Second", 175))
        val otherApp = second.reconcileWindow("other.app", 2, 180).confirmActivity("other.app", 2, ".First", 180)
        assertEquals(180, otherApp.appEnterUptimeMs)
        assertEquals(180, otherApp.activityEnterUptimeMs)
    }

    @Test fun samePackageWindowChangeClearsActivityAndRestartsOnlyActivityWindow() {
        val state = GkdRuleState()
        val first = GkdForeground().reconcileWindow(APP, 1, 100).confirmActivity(APP, 1, ".First", 100)
        val counter = GkdRuleTiming(actionCd = 0, actionMaximum = 1, resetMatch = "activity")
        state.recordTrigger(rule(1), counter, 110)
        assertNull(state.waitBeforeMatch(rule(1), counter, first, 111))

        val second = first.reconcileWindow(APP, 2, 140)
        state.onForegroundChanged(first, second)
        assertEquals(2, second.currentWindowId)
        assertEquals("", second.activityId)
        assertEquals(100L, second.appEnterUptimeMs)
        assertEquals(140L, second.activityEnterUptimeMs)
        assertFalse(activityMatches(APP, second.activityId, listOf(".First"), emptyList()))
        assertEquals(second, second.confirmActivity(APP, 1, ".First", 145))
        assertEquals(second, second.confirmActivity(APP, -1, ".First", 145))
        assertEquals(0L, state.waitBeforeMatch(rule(1), counter, second, 149))
        assertNull(state.waitBeforeMatch(rule(1), counter.copy(resetMatch = "app"), second, 149))
        assertEquals(1L, state.waitBeforeMatch(rule(1), counter.copy(matchDelay = 10), second, 149))

        val confirmed = second.confirmActivity(APP, 2, ".First", 155)
        assertEquals("$APP.First", confirmed.activityId)
        assertEquals(155L, confirmed.activityEnterUptimeMs)
    }

    @Test fun cooldownSharesConfiguredKeysAndSurvivesActivityAndAppTransitions() {
        val state = GkdRuleState()
        val first = GkdForeground().reconcileWindow(APP, 1, 100).confirmActivity(APP, 1, ".First", 100)
        val second = first.confirmActivity(APP, 1, ".Second", 120)
        val timing = GkdRuleTiming(actionCdKey = 7)
        state.recordTrigger(rule(1), timing, 110)
        state.onForegroundChanged(first, second)
        assertNull(state.waitBeforeMatch(rule(2), timing, second, 1109))
        assertEquals(0L, state.waitBeforeMatch(rule(2), timing, second, 1110))
        assertEquals(0L, state.waitBeforeMatch(rule(2), timing.copy(actionCdKey = null), second, 130))
        assertEquals(0L, state.waitBeforeMatch(rule(2), timing.copy(actionCd = 0), second, 130))
        val other = second.reconcileWindow("other.app", 2, 140).confirmActivity("other.app", 2, ".Home", 140)
        val returned = other.reconcileWindow(APP, 3, 150).confirmActivity(APP, 3, ".Second", 150)
        state.onForegroundChanged(second, other)
        state.onForegroundChanged(other, returned)
        assertNull(state.waitBeforeMatch(rule(2), timing, returned, 150))
    }

    @Test fun actionMaximumSharesKeysAndResetsAtTheConfiguredBoundary() {
        val state = GkdRuleState()
        val first = GkdForeground().reconcileWindow(APP, 1, 100).confirmActivity(APP, 1, ".First", 100)
        val activityTiming = GkdRuleTiming(actionCd = 0, actionMaximum = 2, actionMaximumKey = 7)
        val appTiming = activityTiming.copy(resetMatch = "app")
        state.recordTrigger(rule(1), activityTiming, 110)
        assertEquals(0L, state.waitBeforeMatch(rule(2), activityTiming, first, 111))
        state.recordTrigger(rule(2), activityTiming, 111)
        assertNull(state.waitBeforeMatch(rule(1), appTiming, first, 112))
        assertEquals(0L, state.waitBeforeMatch(rule(1), activityTiming.copy(actionMaximumKey = 8), first, 112))
        val second = first.confirmActivity(APP, 1, ".Second", 120)
        state.onForegroundChanged(first, second)
        assertEquals(0L, state.waitBeforeMatch(rule(1), activityTiming, second, 120))
        assertNull(state.waitBeforeMatch(rule(1), appTiming, second, 120))
        val other = second.reconcileWindow("other.app", 2, 140).confirmActivity("other.app", 2, ".Home", 140)
        val returned = other.reconcileWindow(APP, 3, 150).confirmActivity(APP, 3, ".Second", 150)
        state.onForegroundChanged(second, other)
        state.onForegroundChanged(other, returned)
        assertEquals(0L, state.waitBeforeMatch(rule(1), appTiming, returned, 150))

        val unkeyed = GkdRuleTiming(actionCd = 0, actionMaximum = 1)
        state.recordTrigger(GkdRuleIdentity(SCOPE, 0, null), unkeyed, 170)
        assertNull(state.waitBeforeMatch(GkdRuleIdentity(SCOPE, 1, null), unkeyed, returned, 175))
    }

    @Test fun preKeysRequireTheLastTriggerInTheSameGroupAndResetWindow() {
        val state = GkdRuleState()
        val first = GkdForeground().reconcileWindow(APP, 1, 100).confirmActivity(APP, 1, ".First", 100)
        val any = GkdRuleTiming(actionCd = 0)
        val depends = any.copy(preKeys = listOf(1, 3))
        assertNull(state.waitBeforeMatch(rule(2), depends, first, 110))
        state.recordTrigger(rule(1).copy(scope = SCOPE.copy(isGlobal = true)), any, 110)
        assertNull(state.waitBeforeMatch(rule(2), depends, first, 111))
        state.recordTrigger(rule(1), any, 111)
        assertEquals(0L, state.waitBeforeMatch(rule(2), depends, first, 112))
        state.recordTrigger(rule(2), depends, 112)
        assertNull(state.waitBeforeMatch(rule(2), depends, first, 113))
        state.recordTrigger(rule(3), any, 113)
        val second = first.confirmActivity(APP, 1, ".Second", 120)
        state.onForegroundChanged(first, second)
        assertNull(state.waitBeforeMatch(rule(2), depends, second, 120))
        assertEquals(0L, state.waitBeforeMatch(rule(2), depends.copy(resetMatch = "app"), second, 120))
        state.recordTrigger(GkdRuleIdentity(SCOPE, 4, null), any, 121)
        assertNull(state.waitBeforeMatch(rule(2), depends.copy(resetMatch = "app"), second, 122))
    }

    private fun subscription(version: Int, updateUrl: String? = null, id: Long = 17): String {
        val url = updateUrl?.let { "updateUrl: '$it'," }.orEmpty()
        return "{id: $id, name: 'Test subscription', version: $version, $url apps: [{id: '$APP', groups: [{key: 1, name: 'Group', rules: ['[text=\"Skip\"]']}]}],}"
    }

    private class LookupNode(
        override val text: String?,
        override val isIncomplete: Boolean = false,
        private val lookup: Map<String, LookupNode> = emptyMap(),
        private val descendants: List<LookupNode> = emptyList(),
    ) : NodeAdapter {
        override val packageName = APP
        override val className = "android.widget.TextView"
        override val viewIdResourceName = null
        override val desc = null
        override val clickable = true
        override val focusable = false
        override val checkable = false
        override val checked = false
        override val editable = false
        override val enabled = true
        override val visibleToUser = true
        override val childCount = descendants.size
        override val index = 0
        override val depth = 0
        override val parent = null
        override val left = 0
        override val top = 0
        override val right = 1
        override val bottom = 1

        override fun childAt(index: Int): NodeAdapter? = descendants.getOrNull(index)
        override fun children(): List<NodeAdapter> = descendants
        override fun findByText(text: String): List<NodeAdapter> = listOfNotNull(lookup[text])
    }

    private fun trigger(id: Int, timestamp: Long) = GkdTriggerLog(
        id = id.toString(), timestampMs = timestamp, subscriptionId = 17, subscriptionName = "Test",
        appId = APP, appName = "Example", activityId = "$APP.Main", groupKey = 1, groupName = "Splash",
    )

    private fun rule(key: Int) = GkdRuleIdentity(SCOPE, key, key)

    private companion object {
        const val APP = "example.app"
        val SCOPE = GkdRuleScope(17, APP, 1, isGlobal = false)
    }
}
