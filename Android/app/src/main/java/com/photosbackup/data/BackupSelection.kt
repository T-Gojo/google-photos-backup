package com.photosbackup.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** A frozen, account-bound selection, kept outside WorkManager's 10 KB input Data. */
internal class BackupSelection(context: Context) {
    private val directory = File(context.noBackupFilesDir, "backup-selections")

    private fun file(workId: UUID) = AtomicFile(File(directory, "$workId.json"))

    fun save(workId: UUID, generation: String, ids: Collection<String>) {
        check(directory.isDirectory || directory.mkdirs()) { "Could not create selection directory" }
        val bytes = JSONObject().put("generation", generation)
            .put("selection", JSONArray(ids)).toString().toByteArray()
        val target = file(workId)
        val out = target.startWrite()
        try {
            out.write(bytes)
            target.finishWrite(out)
        } catch (error: Exception) {
            target.failWrite(out)
            throw error
        }
    }

    fun read(workId: UUID, generation: String): Set<String> {
        val snapshot = JSONObject(String(file(workId).readFully()))
        require(snapshot.getString("generation") == generation) { "Selection belongs to another account" }
        val ids = snapshot.getJSONArray("selection")
        return (0 until ids.length()).map { ids.getString(it) }.toSet()
    }

    fun delete(workId: UUID) = file(workId).delete()
}
