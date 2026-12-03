package com.photosbackup.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal data class BackupGroup(val id: String, val startedAt: Long, val items: List<MediaItem>) {
    val uploaded get() = items.count { it.key.isNotBlank() }
    val remaining get() = items.size - uploaded
    val failed get() = items.count { it.key.isBlank() && (it.status.startsWith("Could not") || it.status.startsWith("Upload failed")) }
    val day: String get() = if (startedAt == 0L) "Earlier backups" else
        Instant.ofEpochMilli(startedAt).atZone(ZoneId.systemDefault()).toLocalDate()
            .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))
    val title: String get() = if (startedAt == 0L) "Earlier backups" else "Backup at " +
        Instant.ofEpochMilli(startedAt).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    val counts get() = "$uploaded of ${items.size} uploaded · $remaining left · $failed failed"
}

internal object BackupGroups {
    const val EARLIER = "earlier-backups"
    const val PENDING = "not-started"

    fun of(items: List<MediaItem>): List<BackupGroup> = items.groupBy {
        it.backupGroupId.ifBlank { if (it.key.isNotBlank()) EARLIER else PENDING }
    }.map { (id, rows) -> BackupGroup(id, rows.minOf { it.backupStartedAt }, rows) }
        .sortedWith(compareByDescending<BackupGroup> { it.id == PENDING }.thenByDescending { it.startedAt })

    /** A retry keeps its original group. Only newly started items receive a new run ID. */
    fun assign(items: List<MediaItem>, selection: Set<String>, runId: String, now: Long) = items.map {
        if (it.id in selection && it.key.isBlank() && it.backupGroupId.isBlank())
            it.copy(backupGroupId = runId, backupStartedAt = now)
        else it
    }
}
