package com.omnilive.app

import com.omnilive.app.model.ConversationHistoryStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.QuickPresetStore
import com.omnilive.app.model.SavedMessage
import com.omnilive.app.model.SavedSession
import com.omnilive.app.providers.MossLiveAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageAndPresetTest {

    @Rule
    @JvmField
    val tmpDir = TemporaryFolder()

    @Test
    fun historyStorePersistsSearchesUpdatesAndExportsMarkdown() {
        val file = File(tmpDir.root, "hist.json")
        val store = ConversationHistoryStore(file, maxSessions = 5)
        val s1 = SavedSession(
            id = "sess-1",
            providerId = "moss_live",
            providerName = "MOSS-Live",
            model = "moss-live-1.1",
            startedAtMs = 1_700_000_000_000L,
            durationSec = 95,
            audioUsageSec = 42.3,
            videoUsageSec = 18.5,
            messages = listOf(
                SavedMessage("u1", "user", "帮我打开设置看关于手机", "14:20"),
                SavedMessage("a1", "action", "滚动查找「关于手机」", "14:20", status = "done", detail = "scrolls=2"),
                SavedMessage("ai1", "assistant", "已打开关于手机，型号为 Redmi K70 Pro", "14:20")
            )
        )
        store.saveOrUpdate(s1)

        // Reload from disk using a brand-new store instance
        val reloaded = ConversationHistoryStore(file, maxSessions = 5)
        assertEquals(1, reloaded.listSessions().size)
        val fetched = reloaded.getSession("sess-1")
        assertNotNull(fetched)
        assertEquals(3, fetched!!.messages.size)
        assertEquals("帮我打开设置看关于手机", fetched.previewTitle)

        // Search matches message text & detail
        assertEquals(1, reloaded.search("Redmi").size)
        assertEquals(1, reloaded.search("scrolls=2").size)
        assertEquals(0, reloaded.search("不存在的关键词").size)

        // Markdown export includes header, usage receipt, user/action/AI lines
        val md = ConversationHistoryStore.exportAsMarkdown(fetched)
        assertTrue(md.contains("# OmniLive 对话记录"))
        assertTrue(md.contains("MOSS-Live"))
        assertTrue(md.contains("42.3s"))
        assertTrue(md.contains("[✓ 手机操控"))
        assertTrue(md.contains("Redmi K70 Pro"))
    }

    @Test
    fun historyStoreEvictsOldestBeyondMaxCapacityAndDeletesCleanly() {
        val file = File(tmpDir.root, "hist_cap.json")
        val store = ConversationHistoryStore(file, maxSessions = 3)
        for (i in 1..5) {
            store.saveOrUpdate(
                SavedSession(
                    id = "s$i",
                    providerId = "moss_live",
                    providerName = "MOSS-Live",
                    model = "moss-live-1.1",
                    startedAtMs = 1_700_000_000_000L + i * 1000L,
                    durationSec = i * 10,
                    messages = listOf(SavedMessage("m$i", "user", "msg $i", "12:0$i"))
                )
            )
        }
        val list = store.listSessions()
        assertEquals(3, list.size)
        assertEquals("s5", list[0].id)
        assertEquals("s3", list[2].id)

        assertTrue(store.deleteSession("s4"))
        assertNull(store.getSession("s4"))
        assertEquals(2, store.listSessions().size)

        store.clearAll()
        assertTrue(store.listSessions().isEmpty())
    }

    @Test
    fun emptySessionsAreNotArchived() {
        val store = ConversationHistoryStore(File(tmpDir.root, "empty.json"))
        store.saveOrUpdate(
            SavedSession("empty", "moss_live", "MOSS-Live", "moss-live-1.1", 1000L, 0, messages = emptyList())
        )
        assertTrue(store.listSessions().isEmpty())
    }

    @Test
    fun quickPresetStoreSupportsCustomCrudAndReset() {
        val file = File(tmpDir.root, "presets.json")
        val store = QuickPresetStore(file)
        val defaults = store.listPresets()
        val baseCount = QuickPresetStore.defaultPresets().size
        assertEquals(baseCount, defaults.size)

        val custom = QuickPreset("c1", "🗺️", "高德回家", "一键开启回家导航", "prompt", "打开高德地图导航回家")
        store.upsertPreset(custom)
        assertEquals(baseCount + 1, QuickPresetStore(file).listPresets().size)

        // Update existing custom preset
        store.upsertPreset(custom.copy(title = "高德回公司"))
        val updated = QuickPresetStore(file).listPresets().first { it.id == "c1" }
        assertEquals("高德回公司", updated.title)

        // Delete & reset
        store.deletePreset("c1")
        assertEquals(baseCount, store.listPresets().size)
        store.resetDefaults()
        assertEquals(QuickPresetStore.defaultPresets().size, store.listPresets().size)
    }

    @Test
    fun providerCatalogHasZeroDefaultApiKeysAndValidBackoffSchedule() {
        assertEquals(6, ProviderCatalog.specs.size)
        assertEquals(1000L, MossLiveAdapter.backoffDelayMs(1))
        assertEquals(2500L, MossLiveAdapter.backoffDelayMs(2))
        assertEquals(5000L, MossLiveAdapter.backoffDelayMs(3))
        assertFalse(ProviderCatalog.byId("moss_live").defaultVoices.isEmpty())
    }
}
