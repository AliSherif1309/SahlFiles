package com.sahl.files

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FilesToolsHubTest {

    private class MemoryPrefStore : FilesBackup.PrefStore {
        val data = LinkedHashMap<String, MutableMap<String, Any>>()
        var writeCount = 0

        fun put(bucket: String, key: String, value: Any) {
            data.getOrPut(bucket) { LinkedHashMap() }[key] = value
        }

        override fun readBucket(bucket: String): Map<String, Any?> =
            data[bucket]?.toMap() ?: emptyMap()

        override fun writeBucket(bucket: String, entries: Map<String, Any>) {
            writeCount++
            val target = data.getOrPut(bucket) { LinkedHashMap() }
            for ((k, v) in entries) {
                target[k] = v
            }
        }
    }

    // ---------------------------------------------------------------- FilesBackup round-trip

    @Test
    fun backupRoundTripPreservesAllSixPrefTypesAndCleanerData() {
        val src = MemoryPrefStore()
        src.put("app", "hidden", true)
        src.put("app", "sizes", false)
        src.put("app", "sort", 2)
        src.put("app", "customLong", 9_876_543_210L)
        src.put("app", "customFloat", 1.75f)
        src.put("app", "customString", "emerald-gold")
        src.put("app", "favs", setOf("/storage/emulated/0/Documents", "/storage/emulated/0/Download"))

        val rulesJson = JSONArray()
            .put(CleanEngine.Rule("Old logs", nameHas = "debug", exts = "log,tmp", pathHas = "Download", olderDays = 14, minMb = 2, on = true, auto = true).json())
            .toString()
        src.put("cleaner", "rules", rulesJson)
        src.put("cleaner", "exclude", setOf("/storage/emulated/0/Important", "/storage/emulated/0/Work"))
        src.put("cleaner", "autoDays", 7)
        src.put("cleaner", "autoCaches", true)

        src.put("share", "alias", "Sahl Pixel")
        src.put("share", "quick", true)
        src.put("share", "webfull", false)

        val json = FilesBackup.exportToJson(src, nowMs = 1_700_000_000_000L)
        val root = JSONObject(json)
        assertEquals(FilesBackup.APP_ID, root.getString("appId"))
        assertEquals(FilesBackup.SCHEMA_VERSION, root.getInt("schemaVersion"))

        val dst = MemoryPrefStore()
        val res = FilesBackup.importFromJson(dst, json)
        assertTrue("Expected Success, got $res", res is FilesBackup.RestoreResult.Success)
        val ok = res as FilesBackup.RestoreResult.Success
        assertEquals(14, ok.restoredCount)
        assertEquals(3, ok.bucketCount)

        assertEquals(true, dst.data["app"]?.get("hidden"))
        assertEquals(false, dst.data["app"]?.get("sizes"))
        assertEquals(2, dst.data["app"]?.get("sort"))
        assertEquals(9_876_543_210L, dst.data["app"]?.get("customLong"))
        assertTrue(dst.data["app"]?.get("customLong") is Long)
        assertEquals(1.75f, dst.data["app"]?.get("customFloat"))
        assertTrue(dst.data["app"]?.get("customFloat") is Float)
        assertEquals("emerald-gold", dst.data["app"]?.get("customString"))
        assertEquals(
            setOf("/storage/emulated/0/Documents", "/storage/emulated/0/Download"),
            dst.data["app"]?.get("favs")
        )

        assertEquals(rulesJson, dst.data["cleaner"]?.get("rules"))
        assertEquals(
            setOf("/storage/emulated/0/Important", "/storage/emulated/0/Work"),
            dst.data["cleaner"]?.get("exclude")
        )
        assertEquals(7, dst.data["cleaner"]?.get("autoDays"))
        assertEquals(true, dst.data["cleaner"]?.get("autoCaches"))

        assertEquals("Sahl Pixel", dst.data["share"]?.get("alias"))
        assertEquals(true, dst.data["share"]?.get("quick"))
        assertEquals(false, dst.data["share"]?.get("webfull"))
    }

    // ---------------------------------------------------------------- Security & Volatility Exclusion

    @Test
    fun exportStrictlyExcludesVaultPrefsAndVolatileKeys() {
        val src = MemoryPrefStore()
        // Legitimate prefs
        src.put("app", "hidden", true)
        src.put("cleaner", "autoDays", 1)
        src.put("share", "alias", "My Phone")

        // Sensitive / volatile buckets (must NEVER be read or exported)
        src.put("vault_prefs", "auto_lock_ms", 60_000L)
        src.put("vault_prefs", "wrong_count", 3)
        src.put("vault_prefs", "lockout_until", 1_700_000_999_000L)
        src.put("sahl_updates", "lastUpdateCheck", 1_700_000_000_000L)
        src.put("sahl_updates", "notifiedCode", 42)

        // Volatile / security keys sitting inside allowed buckets (must be stripped)
        src.put("app", "recent", "/storage/emulated/0/a.pdf\n/storage/emulated/0/b.jpg")
        src.put("app", "pin_hash", "deadbeef")
        src.put("app", "pin_salt", "cafebabe")
        src.put("app", "biometric_enabled", true)
        src.put("app", "cached_count", 99)
        src.put("share", "fp", "device-fingerprint-123")
        src.put("share", "history", "[{\"dir\":\"in\"}]")

        val json = FilesBackup.exportToJson(src)
        val prefs = JSONObject(json).getJSONObject("prefs")

        assertFalse("vault_prefs must never be exported", prefs.has("vault_prefs"))
        assertFalse("sahl_updates must never be exported", prefs.has("sahl_updates"))

        val appObj = prefs.getJSONObject("app")
        assertTrue(appObj.has("hidden"))
        assertFalse(appObj.has("recent"))
        assertFalse(appObj.has("pin_hash"))
        assertFalse(appObj.has("pin_salt"))
        assertFalse(appObj.has("biometric_enabled"))
        assertFalse(appObj.has("cached_count"))

        val shareObj = prefs.getJSONObject("share")
        assertTrue(shareObj.has("alias"))
        assertFalse(shareObj.has("fp"))
        assertFalse(shareObj.has("history"))
    }

    @Test
    fun importRejectsInjectedVaultPrefsOrSecurityKeysWithoutMutatingExisting() {
        val dst = MemoryPrefStore()
        dst.put("app", "sort", 3)
        dst.put("vault_prefs", "wrong_count", 2)

        // 1. Injected vault_prefs bucket
        val injectedVault = JSONObject()
            .put("appId", FilesBackup.APP_ID)
            .put("schemaVersion", FilesBackup.SCHEMA_VERSION)
            .put("prefs", JSONObject()
                .put("app", JSONObject().put("sort", JSONObject().put("type", "int").put("value", 0)))
                .put("vault_prefs", JSONObject().put("wrong_count", JSONObject().put("type", "int").put("value", 0)))
            ).toString()

        val r1 = FilesBackup.importFromJson(dst, injectedVault)
        assertTrue(r1 is FilesBackup.RestoreResult.Error)
        assertEquals("disallowed_bucket", (r1 as FilesBackup.RestoreResult.Error).code)
        assertEquals(0, dst.writeCount)
        assertEquals(3, dst.data["app"]?.get("sort"))
        assertEquals(2, dst.data["vault_prefs"]?.get("wrong_count"))

        // 2. Injected sahl_updates bucket
        val injectedUpdates = JSONObject()
            .put("appId", FilesBackup.APP_ID)
            .put("schemaVersion", FilesBackup.SCHEMA_VERSION)
            .put("prefs", JSONObject()
                .put("sahl_updates", JSONObject().put("lastUpdateCheck", JSONObject().put("type", "long").put("value", 123L)))
            ).toString()

        val r2 = FilesBackup.importFromJson(dst, injectedUpdates)
        assertTrue(r2 is FilesBackup.RestoreResult.Error)
        assertEquals("disallowed_bucket", (r2 as FilesBackup.RestoreResult.Error).code)
        assertEquals(0, dst.writeCount)

        // 3. Injected security / volatile key inside an allowed bucket
        val injectedKey = JSONObject()
            .put("appId", FilesBackup.APP_ID)
            .put("schemaVersion", FilesBackup.SCHEMA_VERSION)
            .put("prefs", JSONObject()
                .put("app", JSONObject()
                    .put("sort", JSONObject().put("type", "int").put("value", 1))
                    .put("pin_hash", JSONObject().put("type", "string").put("value", "forged"))
                )
            ).toString()

        val r3 = FilesBackup.importFromJson(dst, injectedKey)
        assertTrue(r3 is FilesBackup.RestoreResult.Error)
        assertEquals("disallowed_key", (r3 as FilesBackup.RestoreResult.Error).code)
        assertEquals(0, dst.writeCount)
        assertEquals(3, dst.data["app"]?.get("sort"))

        // 4. Injected volatile timestamp key
        val injectedVolatile = JSONObject()
            .put("appId", FilesBackup.APP_ID)
            .put("schemaVersion", FilesBackup.SCHEMA_VERSION)
            .put("prefs", JSONObject()
                .put("app", JSONObject()
                    .put("lastUpdateCheck", JSONObject().put("type", "long").put("value", 999L))
                )
            ).toString()

        val r4 = FilesBackup.importFromJson(dst, injectedVolatile)
        assertTrue(r4 is FilesBackup.RestoreResult.Error)
        assertEquals("disallowed_key", (r4 as FilesBackup.RestoreResult.Error).code)
        assertEquals(0, dst.writeCount)
    }

    // ---------------------------------------------------------------- Import validation guards

    @Test
    fun importRejectsCorruptedWrongAppUnsupportedSchemaAndEmptyPayloads() {
        val dst = MemoryPrefStore()
        dst.put("app", "hidden", true)

        val cases = listOf(
            "" to "empty",
            "{not valid json" to "malformed_json",
            """{"appId":"com.sahl.other","schemaVersion":1,"prefs":{"app":{"hidden":{"type":"boolean","value":false}}}}""" to "wrong_app_id",
            """{"appId":"com.sahl.files","schemaVersion":99,"prefs":{"app":{"hidden":{"type":"boolean","value":false}}}}""" to "unsupported_schema",
            """{"appId":"com.sahl.files","schemaVersion":1,"prefs":{}}""" to "empty_payload",
            """{"appId":"com.sahl.files","schemaVersion":1,"prefs":{"app":{}}}""" to "empty_payload",
            """{"appId":"com.sahl.files","schemaVersion":1,"prefs":{"unknown_bucket":{"k":{"type":"string","value":"v"}}}}""" to "disallowed_bucket",
            """{"appId":"com.sahl.files","schemaVersion":1,"prefs":{"app":{"sort":{"type":"int","value":"not_an_int"}}}}""" to "invalid_value"
        )

        for ((payload, expectedCode) in cases) {
            val res = FilesBackup.importFromJson(dst, payload)
            assertTrue("Payload should fail ($expectedCode): $payload", res is FilesBackup.RestoreResult.Error)
            assertEquals(expectedCode, (res as FilesBackup.RestoreResult.Error).code)
        }
        assertEquals("Existing prefs must never be mutated on invalid import", 0, dst.writeCount)
        assertEquals(true, dst.data["app"]?.get("hidden"))
    }

    // ---------------------------------------------------------------- CleanEngine.Rule.matches

    @Test
    fun cleanEngineRuleMatchesPatternAgeSizeAndRoundTripsJson() {
        val now = 1_700_000_000_000L
        val dayMs = 86_400_000L
        val rule = CleanEngine.Rule(
            name = "Old large download logs",
            nameHas = "report",
            exts = ".log, tmp; BAK",
            pathHas = "Download",
            olderDays = 10,
            minMb = 5,
            on = true,
            auto = true
        )

        val matchingFile = File("/storage/emulated/0/Download/monthly_REPORT_01.LOG")
        assertTrue(rule.matches(matchingFile, size = 6L * 1024 * 1024, mod = now - 12 * dayMs, now = now))

        // Too small
        assertFalse(rule.matches(matchingFile, size = 4L * 1024 * 1024, mod = now - 12 * dayMs, now = now))
        // Too new
        assertFalse(rule.matches(matchingFile, size = 6L * 1024 * 1024, mod = now - 5 * dayMs, now = now))
        // Wrong extension
        assertFalse(rule.matches(File("/storage/emulated/0/Download/monthly_report.pdf"), size = 6L * 1024 * 1024, mod = now - 12 * dayMs, now = now))
        // Wrong path
        assertFalse(rule.matches(File("/storage/emulated/0/Documents/monthly_report.log"), size = 6L * 1024 * 1024, mod = now - 12 * dayMs, now = now))
        // Wrong name
        assertFalse(rule.matches(File("/storage/emulated/0/Download/summary.log"), size = 6L * 1024 * 1024, mod = now - 12 * dayMs, now = now))

        // Disabled rule never matches
        val disabled = CleanEngine.Rule.from(rule.json()).apply { on = false }
        assertFalse(disabled.matches(matchingFile, size = 10L * 1024 * 1024, mod = now - 30 * dayMs, now = now))

        // Empty pattern rule never matches
        val emptyRule = CleanEngine.Rule("Blank", olderDays = 1, minMb = 1, on = true)
        assertTrue(emptyRule.empty())
        assertFalse(emptyRule.matches(matchingFile, size = 10L * 1024 * 1024, mod = now - 30 * dayMs, now = now))

        // JSON serialization round-trip
        val restored = CleanEngine.Rule.from(rule.json())
        assertEquals(rule.name, restored.name)
        assertEquals(rule.nameHas, restored.nameHas)
        assertEquals(rule.exts, restored.exts)
        assertEquals(rule.pathHas, restored.pathHas)
        assertEquals(rule.olderDays, restored.olderDays)
        assertEquals(rule.minMb, restored.minMb)
        assertEquals(rule.on, restored.on)
        assertEquals(rule.auto, restored.auto)
    }

    // ---------------------------------------------------------------- FilesHealth API 30-32 vs API 33+

    @Test
    fun healthEvaluationApi30To32MarksNotificationsReadyAutomatically() {
        val snap = FilesHealth.PermissionSnapshot(
            sdkInt = 31,
            allFilesGranted = true,
            notificationsGranted = false, // irrelevant on API < 33
            installPackagesGranted = false,
            usageStatsGranted = false,
            shizukuInstalled = false,
            shizukuRunning = false,
            shizukuGranted = false
        )
        val items = FilesHealth.evaluate(snap).associateBy { it.id }
        assertEquals(5, items.size)

        assertEquals(FilesHealth.ReadinessState.READY, items[FilesHealth.ID_ALL_FILES]?.state)
        assertFalse(items[FilesHealth.ID_ALL_FILES]!!.hasAction)

        assertEquals(FilesHealth.ReadinessState.READY, items[FilesHealth.ID_NOTIFICATIONS]?.state)
        assertFalse(items[FilesHealth.ID_NOTIFICATIONS]!!.hasAction)

        assertEquals(FilesHealth.ReadinessState.OPTIONAL, items[FilesHealth.ID_INSTALL_APKS]?.state)
        assertTrue(items[FilesHealth.ID_INSTALL_APKS]!!.hasAction)

        assertEquals(FilesHealth.ReadinessState.OPTIONAL, items[FilesHealth.ID_USAGE_ACCESS]?.state)
        assertTrue(items[FilesHealth.ID_USAGE_ACCESS]!!.hasAction)

        assertEquals(FilesHealth.ReadinessState.OPTIONAL, items[FilesHealth.ID_SHIZUKU]?.state)
        assertFalse(items[FilesHealth.ID_SHIZUKU]!!.hasAction)

        assertEquals(2 to 5, FilesHealth.summaryCounts(items.values.toList()))
    }

    @Test
    fun healthEvaluationApi33PlusRequiresNotificationGrantAndHandlesShizukuStates() {
        // API 33 with notifications denied, all-files missing, Shizuku running without permission
        val snap = FilesHealth.PermissionSnapshot(
            sdkInt = 34,
            allFilesGranted = false,
            notificationsGranted = false,
            installPackagesGranted = true,
            usageStatsGranted = true,
            shizukuInstalled = true,
            shizukuRunning = true,
            shizukuGranted = false
        )
        val items = FilesHealth.evaluate(snap).associateBy { it.id }

        assertEquals(FilesHealth.ReadinessState.SETUP, items[FilesHealth.ID_ALL_FILES]?.state)
        assertTrue(items[FilesHealth.ID_ALL_FILES]!!.hasAction)

        assertEquals(FilesHealth.ReadinessState.OPTIONAL, items[FilesHealth.ID_NOTIFICATIONS]?.state)
        assertTrue(items[FilesHealth.ID_NOTIFICATIONS]!!.hasAction)

        assertEquals(FilesHealth.ReadinessState.READY, items[FilesHealth.ID_INSTALL_APKS]?.state)
        assertEquals(FilesHealth.ReadinessState.READY, items[FilesHealth.ID_USAGE_ACCESS]?.state)

        assertEquals(FilesHealth.ReadinessState.SETUP, items[FilesHealth.ID_SHIZUKU]?.state)
        assertTrue(items[FilesHealth.ID_SHIZUKU]!!.hasAction)

        // When Shizuku is granted and all permissions are granted on API 35
        val allReadySnap = snap.copy(
            sdkInt = 35,
            allFilesGranted = true,
            notificationsGranted = true,
            shizukuGranted = true
        )
        val allReady = FilesHealth.evaluate(allReadySnap)
        assertNotNull(allReady)
        assertEquals(5 to 5, FilesHealth.summaryCounts(allReady))
        assertTrue(allReady.all { it.state == FilesHealth.ReadinessState.READY && !it.hasAction })
    }
}
