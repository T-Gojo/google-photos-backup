package com.photosbackup.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.MediaStore
import java.security.MessageDigest

internal data class CleanupItem(val item: MediaItem, val uri: Uri)

/** Local-only cleanup. A Google confirmation never changes or gets deleted here. */
internal class LocalCleanup(private val context: Context) {
    private val resolver get() = context.contentResolver

    private fun localUri(uri: Uri): Uri? {
        if (uri.scheme != "content" || uri.authority != "media") return null
        val p = uri.pathSegments
        if (p.size == 5 && p[0] == "picker" &&
            p[1] == (Process.myUid() / 100_000).toString() &&
            p[2] == "com.android.providers.media.photopicker" && p[3] == "media") {
            val id = p[4].toLongOrNull()?.takeIf { it > 0 } ?: return null
            return ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id)
        }
        return uri.takeIf {
            (p.size == 3 && p[1] == "file" ||
                p.size == 4 && p[1] in listOf("images", "video") && p[2] == "media") &&
                p.last().toLongOrNull()?.let { it > 0 } == true &&
                (p[0] == "external" || p[0] == "external_primary" ||
                    p[0].matches(Regex("[0-9a-fA-F]{4}-[0-9a-fA-F]{4}")))
        }?.let { ContentUris.withAppendedId(MediaStore.Files.getContentUri(p[0]), ContentUris.parseId(it)) }
    }

    private fun inspect(item: MediaItem, includeTrashed: Boolean = false): Pair<Uri, Boolean>? {
        if (Build.VERSION.SDK_INT < 30 || item.key.isBlank() || item.sha256.isBlank()) return null
        val uri = localUri(Uri.parse(item.uri)) ?: return null
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        return resolver.query(uri, arrayOf("_id", "media_type", "volume_name", "is_trashed"), args, null)?.use { row ->
            if (!row.moveToFirst()) return@use null
            val trashed = row.getInt(3) != 0
            if (trashed && !includeTrashed) return@use null
            val collection = when (row.getInt(1)) {
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.getContentUri(row.getString(2))
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.getContentUri(row.getString(2))
                else -> return@use null
            }
            ContentUris.withAppendedId(collection, row.getLong(0)) to trashed
        }
    }

    fun candidates(items: List<MediaItem>, allowedIds: Set<String>? = null): List<CleanupItem> = items.filter {
        allowedIds == null || it.id in allowedIds
    }.mapNotNull { item ->
        runCatching { inspect(item)?.let { CleanupItem(item, it.first) } }.getOrNull()
    }.distinctBy { it.uri }

    /** Recheck both the live queue's confirmation and the actual bytes before requesting trash. */
    fun verified(items: List<MediaItem>, ids: Set<String>, allowedIds: Set<String>? = null): List<CleanupItem> =
        candidates(items.filter { it.id in ids }, allowedIds).filter { candidate ->
            runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                val uri = if (Build.VERSION.SDK_INT >= 29 &&
                    context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
                ) MediaStore.setRequireOriginal(candidate.uri) else candidate.uri
                requireNotNull(resolver.openInputStream(uri)).use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        digest.update(buffer, 0, size)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) } == candidate.item.sha256
            }.getOrDefault(false)
        }

    /** Query Android after its result; never infer trash success from a button press. */
    fun recordResult(store: Store, generation: String, ids: Set<String>) {
        if (store.state.value.generation != generation) return
        val states = store.state.value.items.filter { it.id in ids }.mapNotNull { item ->
            runCatching { inspect(item, true)?.let { item.id to if (it.second) "In phone trash" else "" } }.getOrNull()
        }.toMap()
        store.updateFor(generation) { state ->
            state.copy(items = state.items.map { item ->
                states[item.id]?.let { item.copy(localState = it) } ?: item
            }, notice = "${states.values.count { it == "In phone trash" }} local originals are in phone trash. Backup history is kept.")
        }
    }
}
