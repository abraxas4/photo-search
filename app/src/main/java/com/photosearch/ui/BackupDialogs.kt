
package com.photosearch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.photosearch.utils.DbBackup

fun backupSize(bytes: Long): String =
    if (bytes < 1048576L) "${bytes / 1024} KB" else mb(bytes)

/** v1.0.27: hosted by the People screen, so it appears over the list, the legacy review and a person's detail. */
@Composable
fun BackupDialogsHost(vm: PeopleViewModel) {
    val ctx = LocalContext.current.applicationContext
    val req by DbBackup.consentRequest.collectAsState()
    DisposableEffect(Unit) {
        DbBackup.consentUiAvailable = true
        onDispose {
            DbBackup.consentUiAvailable = false
            DbBackup.consentRequest.value?.answer?.complete(DbBackup.Consent.CANCEL)
        }
    }
    req?.let { r ->
        var refresh by remember(r) { mutableStateOf(0) }
        val backups = remember(r, refresh) { DbBackup.listBackups(ctx) }
        var confirmDelete by remember(r) { mutableStateOf<java.io.File?>(null) }
        var changed by remember(r) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { r.answer.complete(DbBackup.Consent.CANCEL) },
            title = { Text("저장 공간이 부족해요") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("DB를 백업할 저장 공간이 부족해요. 아래 백업을 지운 뒤 다시 시도하거나, 백업 없이 이번 작업만 진행할 수 있어요. 백업 없이 진행하면 이번 변경을 백업으로 되돌릴 수 없어요.")
                    Text("백업 ${backups.size}개 · 전체 ${backupSize(backups.sumOf { it.length() })}", style = MaterialTheme.typography.labelMedium)
                    LazyColumn(Modifier.heightIn(max = 220.dp)) {
                        items(backups, key = { it.name }) { f ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(f.name, style = MaterialTheme.typography.bodySmall)
                                    Text(backupSize(f.length()), style = MaterialTheme.typography.labelSmall)
                                }
                                TextButton(onClick = { confirmDelete = f }) { Text("삭제") }
                            }
                        }
                    }
                    if (changed) TextButton(onClick = { r.answer.complete(DbBackup.Consent.RETRY) }) { Text("백업 다시 시도") }
                }
            },
            confirmButton = { TextButton(onClick = { r.answer.complete(DbBackup.Consent.PROCEED_WITHOUT_BACKUP) }) { Text("백업 없이 진행") } },
            dismissButton = { TextButton(onClick = { r.answer.complete(DbBackup.Consent.CANCEL) }) { Text("취소") } }
        )
        confirmDelete?.let { f ->
            DeleteBackupDialog(f, onCancel = { confirmDelete = null }, onDelete = {
                confirmDelete = null
                if (DbBackup.deleteBackup(ctx, f)) changed = true
                refresh++
            })
        }
    }
    if (vm.backupFailedNotice) {
        AlertDialog(
            onDismissRequest = { vm.backupFailedNotice = false },
            title = { Text("백업 실패") },
            text = { Text("DB 백업에 실패해서 아무것도 바꾸지 않았어요. 로그를 확인해 주세요.") },
            confirmButton = { TextButton(onClick = { vm.backupFailedNotice = false }) { Text("확인") } }
        )
    }
}

@Composable
fun DeleteBackupDialog(file: java.io.File, onCancel: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("이 백업을 지울까요?") },
        text = { Text("${file.name} (${backupSize(file.length())})\n지우면 이 백업으로는 복원할 수 없어요. 현재 데이터는 바뀌지 않아요.") },
        confirmButton = { TextButton(onClick = onDelete) { Text("삭제") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("취소") } }
    )
}
