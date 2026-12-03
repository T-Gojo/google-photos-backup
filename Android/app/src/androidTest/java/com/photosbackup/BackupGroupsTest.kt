package com.photosbackup

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.photosbackup.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupGroupsTest {
    @Test fun backupDatesAndMembershipSurvivePersistence() {
        val json = MediaItem("id", "content://media/external/file/1", "photo.jpg").json()
            .put("backupGroupId", "run-1").put("backupStartedAt", 1795580000000L)
            .put("confirmedAt", 1795580005000L)
        val restored = MediaItem.from(json).json()
        assertEquals("run-1", restored.optString("backupGroupId"))
        assertEquals(1795580000000L, restored.optLong("backupStartedAt"))
        assertEquals(1795580005000L, restored.optLong("confirmedAt"))
    }
    @Test fun retriesKeepTheirGroupAndNewSelectionsGetANewGroup() {
        val first = MediaItem("first", "content://synthetic/1", "first.jpg")
        val old = BackupGroups.assign(listOf(first), setOf("first"), "run-1", 1000L)
        val next = MediaItem("next", "content://synthetic/2", "next.jpg")
        val retried = BackupGroups.assign(old + next, setOf("first", "next"), "run-2", 2000L)
        assertEquals("run-1", retried[0].backupGroupId)
        assertEquals(1000L, retried[0].backupStartedAt)
        assertEquals("run-2", retried[1].backupGroupId)
        assertEquals(listOf("run-2", "run-1"), BackupGroups.of(retried).map { it.id })
    }

    @Test fun groupCountsStaySeparateAndLegacyDatesRemainUnknown() {
        val items = listOf(
            MediaItem("done", "u1", "done.jpg", key = "google", backupGroupId = "a", backupStartedAt = 1000L),
            MediaItem("failed", "u2", "failed.jpg", status = "Could not upload. Check connection and sign-in.", backupGroupId = "a", backupStartedAt = 1000L),
            MediaItem("waiting", "u3", "waiting.jpg", backupGroupId = "a", backupStartedAt = 1000L),
            MediaItem("other", "u4", "other.jpg", key = "google2", backupGroupId = "b", backupStartedAt = 2000L),
            MediaItem("legacy", "u5", "legacy.jpg", key = "old-key"),
        )
        val groups = BackupGroups.of(items)
        val a = groups.single { it.id == "a" }
        assertEquals(1, a.uploaded)
        assertEquals(2, a.remaining)
        assertEquals(1, a.failed)
        assertEquals(listOf("b", "a", BackupGroups.EARLIER), groups.map { it.id })
        assertEquals(0L, groups.last().startedAt)
        assertEquals("old-key", groups.last().items.single().key)
    }

    @Test fun confirmationRecordsTimeOnceAndRetainsRunMembership() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = Store.get(context)
        val item = MediaItem("timed", "u1", "timed.jpg", backupGroupId = "run", backupStartedAt = 1000L)
        store.update { it.copy(items = listOf(item)) }
        EventListener(store, item.id, store.state.value.generation).event("""{"type":"item","id":"timed","media_key":"google"}""")
        val confirmed = store.state.value.items.single()
        assertTrue(confirmed.confirmedAt > 0)
        assertEquals("run", confirmed.backupGroupId)
        EventListener(store, item.id, store.state.value.generation).event("""{"type":"item","id":"timed","media_key":"google"}""")
        assertEquals(confirmed.confirmedAt, store.state.value.items.single().confirmedAt)
    }

    @Test fun folderRefreshKeepsConfirmedHistoryWhenLocalOriginalIsGone() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = Store.get(context)
        val item = MediaItem("folder-item", "content://media/external/file/1", "photo.jpg", key = "google-key",
            folderId = "folder", backupGroupId = "run-1", backupStartedAt = 1000L)
        store.update { it.copy(items = listOf(item)) }
        store.replaceFolderFor(store.state.value.generation, DeviceFolder("folder", "Camera", 0), emptyList())
        assertEquals("google-key", store.state.value.items.single().key)
        assertEquals("run-1", store.state.value.items.single().backupGroupId)
    }

}
