package com.todo.android.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.todo.android.core.sync.AccountSnapshot

@Composable
internal fun RecoveryDialog(
    account: AccountSnapshot,
    review: SettingsViewModel.RecoveryUi?,
    busy: Boolean,
    error: String?,
    confirmCloud: Boolean,
    onDismiss: () -> Unit,
    onRelogin: (String) -> Unit,
    onCloudRequested: () -> Unit,
    onCloudConfirmed: (String) -> Unit,
    onChoice: (String, String) -> Unit,
    onSubmit: () -> Unit,
) {
    var password by remember(account) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (confirmCloud) "确认放弃本地修改？" else if (review == null) "重新登录" else "逐条处理冲突") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${account.username} · ${account.serverUrl}")
                if (confirmCloud || review == null) {
                    if (confirmCloud) Text("完整下载云端数据后，将替换本机数据，尚未同步的本地修改不会保留。")
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        enabled = !busy,
                        label = { Text("原账号密码") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                } else {
                    Text("已选择 ${review.choices.size} / ${review.conflicts.size} 条")
                    LazyColumn(Modifier.heightIn(max = 350.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(review.conflicts, key = { it.id }) { conflict ->
                            Column {
                                Text("${conflict.entityName ?: conflict.entityId} · ${conflict.field}")
                                Text("冲突原因：${conflict.reason}")
                                Text("本机：${conflict.localValue ?: "无"}")
                                Text("云端：${conflict.cloudValue ?: "无"}")
                                Row {
                                    TextButton(enabled = !busy && conflict.canKeepLocal,
                                        onClick = { onChoice(conflict.id, "local") }) {
                                        Text(if (review.choices[conflict.id] == "local") "✓ 本机" else "选本机")
                                    }
                                    TextButton(enabled = !busy, onClick = { onChoice(conflict.id, "cloud") }) {
                                        Text(if (review.choices[conflict.id] == "cloud") "✓ 云端" else "选云端")
                                    }
                                }
                            }
                        }
                    }
                }
                if (!confirmCloud) TextButton(enabled = !busy, onClick = onCloudRequested) { Text("放弃本地，使用云端") }
                if (busy) Text("正在恢复，请稍候…")
                else if (error != null) Text(error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && (if (confirmCloud || review == null) password.isNotBlank() else review.complete),
                onClick = {
                    when {
                        confirmCloud -> { onCloudConfirmed(password); password = "" }
                        review == null -> { onRelogin(password); password = "" }
                        else -> onSubmit()
                    }
                },
            ) { Text(if (confirmCloud) "确认替换" else if (review == null) "重新登录" else "提交选择") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}
