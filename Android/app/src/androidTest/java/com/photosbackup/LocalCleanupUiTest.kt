package com.photosbackup

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.photosbackup.data.*
import com.photosbackup.presentation.MainActivity
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LocalCleanupUiTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun reviewSelectionAndCancelAndroidTrashPrompt() {
        val activity = rule.activity
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Confirmed test photo.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        val bytes = java.io.ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { b ->
                b.compress(Bitmap.CompressFormat.PNG, 100, out)
                b.recycle()
            }
        }.toByteArray()
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val store = Store.get(activity)
        rule.runOnIdle {
            store.update { it.copy(running = false, items = listOf(
                MediaItem("ui-confirmed", uri.toString(), "Confirmed test photo.png", key = "synthetic-key", sha256 = hash,
                    backupGroupId = "today", backupStartedAt = 1795580000000L),
                MediaItem("pending", uri.toString(), "Still uploading.png", backupGroupId = "today", backupStartedAt = 1795580000000L),
                MediaItem("other-group", uri.toString(), "Another backup.png", key = "another-key", sha256 = hash,
                    backupGroupId = "yesterday", backupStartedAt = 1795493600000L)
            )) }
        }
        try {
            assertEquals("Synthetic local cleanup candidate", 1, LocalCleanup(activity).candidates(store.state.value.items).size)
            rule.onNodeWithText("Activity", useUnmergedTree = true).performClick()
            rule.onNodeWithText("1 of 2 uploaded · 1 left · 0 failed").assertIsDisplayed()
            val overview = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            File(activity.getExternalFilesDir(null), "groups-preview.png").outputStream().use {
                overview.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            overview.recycle()
            rule.onNodeWithText("1 of 2 uploaded · 1 left · 0 failed").performClick()
            rule.onNodeWithText("Free up phone space").assertIsEnabled().performClick()
            rule.waitForIdle()
            rule.waitUntil(10000) { rule.onAllNodesWithText("Select all (1)").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("Select all (1)").performClick()
            rule.onNodeWithText("Move 1 to trash").assertIsEnabled()
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val screenshot = automation.takeScreenshot()
            File(activity.getExternalFilesDir(null), "cleanup-preview.png").outputStream().use {
                screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            screenshot.recycle()
            rule.onNodeWithText("Move 1 to trash").performClick()
            rule.waitForIdle()
            rule.waitUntil(10000) {
                automation.rootInActiveWindow?.packageName?.toString()?.contains("providers.media") == true
            }
            // Dismiss Android's prompt; this test never approves a trash operation.
            fun cancelButton(node: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
                if (node.text?.toString()?.lowercase() in listOf("cancel", "deny", "don't allow", "don’t allow")) return node
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    cancelButton(child)?.let { return it }
                }
                return null
            }
            rule.waitUntil(10000) {
                automation.rootInActiveWindow?.let { cancelButton(it) } != null
            }
            val cancel = requireNotNull(cancelButton(requireNotNull(automation.rootInActiveWindow)))
            assertTrue(cancel.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            rule.waitUntil(10000) { store.state.value.notice.contains("cancelled") }
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_TRASHED), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            assertEquals("synthetic-key", store.state.value.items.first().key)
            assertEquals("", store.state.value.items.first().localState)
        } finally { resolver.delete(uri, null, null) }
    }
}
