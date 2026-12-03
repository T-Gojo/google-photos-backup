package com.photosbackup.presentation

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.photosbackup.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CleanupDialog(store: Store, cleanup: LocalCleanup, allowedIds: Set<String>, onClose: () -> Unit,
    onTrash: (List<CleanupItem>, String) -> Unit) {
    val scope = rememberCoroutineScope()
    val generation = remember { store.state.value.generation }
    val groupIds = remember { allowedIds.toSet() }
    var rows by remember { mutableStateOf<List<CleanupItem>>(emptyList()) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var loading by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { cleanup.candidates(store.state.value.items, groupIds) }
        withContext(Dispatchers.Main) {
            rows = loaded
            loading = false
        }
    }
    AlertDialog(
        onDismissRequest = { if (!checking) onClose() },
        title = { Text("Free up phone space") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Choose confirmed backups to move their local originals to phone trash. Google Photos copies and backup history are kept.")
                if (loading || checking) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (checking) "Verifying selected files against their backups…" else "Checking local originals…")
                }
                if (!loading && rows.isEmpty()) Text("No confirmed local originals are available. Items need a saved backup fingerprint and library access. Cloud-only items are excluded.")
                if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
                if (rows.isNotEmpty()) {
                    TextButton(enabled = !checking, onClick = {
                        selected = if (selected.size == rows.size) emptySet() else rows.map { it.item.id }.toSet()
                    }) { Text(if (selected.size == rows.size) "Deselect all" else "Select all (${rows.size})") }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        items(rows, key = { it.item.id }) { row ->
                            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
                                value = row.item.id in selected, enabled = !checking, role = Role.Checkbox,
                                onValueChange = { checked -> selected = if (checked) selected + row.item.id else selected - row.item.id }
                            ), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Checkbox(checked = row.item.id in selected, onCheckedChange = null)
                                Spacer(Modifier.width(8.dp))
                                Text(row.item.name, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty() && !checking && !loading && Build.VERSION.SDK_INT >= 30,
                onClick = {
                    checking = true
                    message = ""
                    val ids = selected
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { cleanup.verified(store.state.value.items, ids, groupIds) }
                        }
                        withContext(Dispatchers.Main) {
                            checking = false
                            val verified = result.getOrNull()
                            if (store.state.value.generation != generation) {
                                message = "The connected account changed. Close and reopen cleanup."
                            } else if (verified == null || verified.size != ids.size) {
                                message = "Some selected files changed or are no longer accessible. Nothing was moved. Close and reopen cleanup to review them."
                            } else onTrash(verified, generation)
                        }
                    }
                }) { Text("Move ${selected.size} to trash") }
        },
        dismissButton = { TextButton(enabled = !checking, onClick = onClose) { Text("Cancel") } },
    )
}
