package com.photosbackup

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.photosbackup.data.*
import androidx.test.core.app.ApplicationProvider
import android.provider.MediaStore
import android.content.ContentValues
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalCleanupTest {
    @Test fun localTrashHistorySurvivesSerializationWithoutLosingGoogleConfirmation() {
        val json = MediaItem("id", "content://media/external/images/media/1", "photo.jpg",
            key = "confirmed-key", sha256 = "hash").json().put("localState", "In phone trash")
        val restored = MediaItem.from(json)
        assertEquals("In phone trash", restored.json().optString("localState"))
        assertEquals("confirmed-key", restored.key)
    }
    @Test fun onlyUnchangedConfirmedLocalFilesCanBeTrashedAndHistoryIsRetained() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "cleanup-test.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        val bytes = byteArrayOf(1, 2, 3, 4)
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val item = MediaItem("confirmed", uri.toString(), "cleanup-test.png", key = "google-key", sha256 = hash)
        val cleanup = LocalCleanup(context)
        val store = Store.get(context)
        store.update { it.copy(items = listOf(item)) }
        val generation = store.state.value.generation
        try {
            val pending = item.copy(id = "pending", key = "")
            val cloud = item.copy(id = "cloud", uri = "content://media/picker/0/com.google.android.apps.photos.cloudpicker/media/1")
            val missingFingerprint = item.copy(id = "old", sha256 = "")
            assertEquals(listOf("confirmed"), cleanup.candidates(listOf(pending, cloud, missingFingerprint, item)).map { it.item.id })
            assertEquals(1, cleanup.verified(listOf(item), setOf("confirmed")).size)
            val otherGroup = item.copy(id = "outside-group")
            assertEquals("confirmed", cleanup.candidates(listOf(otherGroup, item), setOf("confirmed")).single().item.id)
            assertTrue(cleanup.verified(listOf(item), setOf("confirmed"), emptySet()).isEmpty())
            assertTrue(cleanup.verified(listOf(item.copy(sha256 = "changed")), setOf("confirmed")).isEmpty())
            assertTrue(cleanup.verified(listOf(item), setOf("different-id")).isEmpty())
            cleanup.recordResult(store, generation, setOf(item.id))
            assertEquals("", store.state.value.items.single().localState)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_TRASHED, 1)
            resolver.update(uri, values, null, null)
            cleanup.recordResult(store, generation, setOf(item.id))
            val saved = MediaItem.from(store.state.value.items.single().json())
            assertEquals("In phone trash", saved.localState)
            assertEquals("google-key", saved.key)
            assertTrue(cleanup.candidates(listOf(item)).isEmpty())
            cleanup.recordResult(store, "stale-account", setOf(item.id))
            assertEquals("google-key", store.state.value.items.single().key)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

}
