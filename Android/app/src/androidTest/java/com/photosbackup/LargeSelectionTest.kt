package com.photosbackup

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.photosbackup.data.BackupSelection
import com.photosbackup.data.BackupWorker
import com.photosbackup.data.MediaItem
import com.photosbackup.data.Store
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only in the separate .debug app with synthetic account data. */
@RunWith(AndroidJUnit4::class)
class LargeSelectionTest {
    @Test
    fun schedules587SelectedItemsWithoutExceedingWorkManagerInputLimit() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        val store = Store.get(context)
        store.disconnect()
        store.connect("Email=synthetic%40example.test&Token=synthetic-test-only")
        val items = (1..587).map {
            MediaItem(UUID.randomUUID().toString(), "content://synthetic/$it", "$it.jpg")
        }
        store.update { it.copy(items = items) }
        try {
            BackupWorker.start(context)
            assertTrue(store.state.value.notice, store.state.value.running)
            assertEquals(1, store.state.value.items.map { it.backupGroupId }.distinct().size)
            assertTrue(store.state.value.items.all { it.backupGroupId.isNotBlank() && it.backupStartedAt > 0 })
            val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork("backup").get()
            assertEquals(1, work.size)
            assertEquals(WorkInfo.State.ENQUEUED, work.single().state)
            val snapshot = BackupSelection(context)
            val generation = store.state.value.generation
            store.update { it.copy(items = it.items + MediaItem("later", "content://synthetic/later", "later.jpg")) }
            assertEquals(items.map { it.id }.toSet(), snapshot.read(work.single().id, generation))
            try {
                snapshot.read(work.single().id, "another-account")
                fail("A different account must not read the selection")
            } catch (_: IllegalArgumentException) {
                // Expected: selections stay bound to the account which scheduled them.
            }
            snapshot.delete(work.single().id)
        } finally {
            WorkManager.getInstance(context).cancelUniqueWork("backup").result.get()
            store.update { it.copy(running = false) }
            store.disconnect()
        }
    }
}
