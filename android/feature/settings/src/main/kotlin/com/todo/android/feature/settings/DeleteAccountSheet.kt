package com.todo.android.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.network.wire.DeletePreflightResponse
import kotlinx.coroutines.delay

/** 第一阶段强制停留的秒数。删号不可撤销，先让人把后果读完。 */
private const val WARNING_SECONDS = 8

/**
 * 永久删除账号的三阶段确认。
 *
 * 三个阶段各有各的职责，缺一不可：
 * 1. **警告**：读完会发生什么，并给一次导出备份的机会。强制等待 8 秒才放行，
 *    因为「点两下就删掉整个账号」这件事不该做得太顺手。
 * 2. **密码**：证明操作者确实是账号本人。
 * 3. **输入用户名**：证明他清楚自己在删的是哪个账号。密码只能证明「是你」，
 *    证明不了「你知道自己在删什么」——这是 GitHub 删仓库那个做的理由。
 *
 * 任何阶段都可以放弃：令牌丢弃，服务端不会有任何变化。
 */
@Composable
internal fun DeleteAccountSheet(state: SettingsUiState, viewModel: SettingsViewModel) {
    val dialog = state.deleteAccount ?: return
    val colors = TodoTheme.colors
    val username = state.sync.account?.username.orEmpty()

    var password by remember { mutableStateOf("") }
    var typedName by remember { mutableStateOf("") }
    var remaining by remember { mutableIntStateOf(WARNING_SECONDS) }

    LaunchedEffect(dialog.stage) {
        if (dialog.stage != DeleteStage.WARNING) return@LaunchedEffect
        remaining = WARNING_SECONDS
        while (remaining > 0) {
            delay(1_000)
            remaining -= 1
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let(viewModel::exportBackup) }

    val preflight = dialog.preflight
    val blocked = preflight?.blocked.orEmpty()
    val canProceed = preflight != null && preflight.canDelete && blocked.isEmpty() && !dialog.busy

    AlertDialog(
        onDismissRequest = viewModel::cancelDeleteAccount,
        containerColor = colors.card,
        title = {
            Text(
                when (dialog.stage) {
                    DeleteStage.WARNING -> "永久删除账号"
                    DeleteStage.PASSWORD -> "验证身份"
                    DeleteStage.CONFIRM -> "最后确认"
                },
                style = Tokens.Type.pageTitle,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (dialog.stage) {
                    DeleteStage.WARNING -> WarningStage(
                        state = state,
                        dialog = dialog,
                        canProceed = canProceed,
                        username = username,
                        onExport = { exportLauncher.launch("todo-backup.zip") },
                    )
                    DeleteStage.PASSWORD -> PasswordStage(
                        password = password,
                        onPasswordChange = { password = it },
                        onExport = { exportLauncher.launch("todo-backup.zip") },
                    )
                    DeleteStage.CONFIRM -> ConfirmStage(
                        username = username,
                        typedName = typedName,
                        onTypedChange = { typedName = it },
                        preflight = preflight,
                    )
                }
                dialog.error?.let {
                    Text(it, style = Tokens.Type.meta, color = colors.danger)
                }
                if (dialog.busy) {
                    Text("正在处理…", style = Tokens.Type.meta, color = colors.text3)
                }
            }
        },
        confirmButton = {
            when (dialog.stage) {
                DeleteStage.WARNING -> TextButton(
                    onClick = viewModel::continueToPassword,
                    enabled = canProceed && remaining == 0,
                ) {
                    Text(if (remaining > 0) "请等待 $remaining 秒" else "继续")
                }
                DeleteStage.PASSWORD -> TextButton(
                    onClick = { viewModel.submitDeletePassword(password) },
                    enabled = password.isNotBlank() && !dialog.busy,
                ) {
                    Text("验证", color = colors.danger)
                }
                DeleteStage.CONFIRM -> TextButton(
                    onClick = viewModel::confirmDeleteAccount,
                    enabled = typedName.trim() == username && username.isNotEmpty() && !dialog.busy,
                ) {
                    Text("永久删除", color = colors.danger)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = viewModel::cancelDeleteAccount, enabled = !dialog.busy) {
                Text("放弃")
            }
        },
    )
}

@Composable
private fun WarningStage(
    state: SettingsUiState,
    dialog: DeleteAccountUiState,
    canProceed: Boolean,
    username: String,
    onExport: () -> Unit,
) {
    val colors = TodoTheme.colors
    val preflight = dialog.preflight
    Text(
        "账号、设备与登录令牌会被永久删除，无法恢复。",
        style = Tokens.Type.body,
        color = colors.danger,
    )
    if (preflight != null) {
        Text(
            "将删除：独立工作区 ${preflight.ownedWorkspaces} 个 · " +
                "任务 ${preflight.counts.tasks} · 清单 ${preflight.counts.lists} · " +
                "标签 ${preflight.counts.tags}",
            style = Tokens.Type.meta,
            color = colors.text2,
        )
        if (preflight.sharedWorkspaces > 0) {
            Text(
                "另有 ${preflight.sharedWorkspaces} 个你参与的工作区会保留，你留下的内容会显示为「匿名」。",
                style = Tokens.Type.meta,
                color = colors.text3,
            )
        }
    }
    if (preflight?.lastAdmin == true) {
        Text(
            "你是唯一的管理员：删掉这个账号之后，管理面板就再没有人能进去。",
            style = Tokens.Type.meta,
            color = colors.danger,
        )
        Text(
            "请先在管理面板里把另一个账号设为管理员，再回来删除。",
            style = Tokens.Type.meta,
            color = colors.danger,
        )
    }
    if (preflight?.blocked?.isNotEmpty() == true) {
        Text("现在还不能删除，请先处理：", style = Tokens.Type.meta, color = colors.danger)
        preflight.blocked.forEach { item ->
            Text(
                "· ${item.name}（还有 ${item.memberCount} 名成员）：先转让所有权或移除成员",
                style = Tokens.Type.meta,
                color = colors.danger,
            )
        }
    }
    Text(
        "建议先导出一份备份。备份里不含登录令牌与 AI 配置。",
        style = Tokens.Type.meta,
        color = colors.text2,
    )
    Text(
        "导出备份",
        style = Tokens.Type.chip,
        color = colors.text2,
        modifier = Modifier
            .clickable(onClick = onExport)
            .padding(vertical = 2.dp),
    )
    if (!canProceed && preflight == null && dialog.error == null) {
        Text("正在检查…", style = Tokens.Type.meta, color = colors.text3)
    }
    if (username.isNotEmpty()) {
        Text("当前账号：$username", style = Tokens.Type.meta, color = colors.text3)
    }
}

@Composable
private fun PasswordStage(password: String, onPasswordChange: (String) -> Unit, onExport: () -> Unit) {
    val colors = TodoTheme.colors
    Text("请输入当前账号的登录密码。", style = Tokens.Type.body, color = colors.text2)
    OutlinedTextField(
        value = password,
        onValueChange = onPasswordChange,
        singleLine = true,
        label = { Text("登录密码") },
        visualTransformation = PasswordVisualTransformation(),
    )
    Text(
        "如果还没备份，现在仍然可以导出。",
        style = Tokens.Type.meta,
        color = colors.text3,
    )
    Text(
        "导出备份",
        style = Tokens.Type.chip,
        color = colors.text2,
        modifier = Modifier.clickable(onClick = onExport),
    )
}

@Composable
private fun ConfirmStage(
    username: String,
    typedName: String,
    onTypedChange: (String) -> Unit,
    preflight: DeletePreflightResponse?,
) {
    val colors = TodoTheme.colors
    Text(
        "这一步之后没有任何挽回余地。",
        style = Tokens.Type.body,
        color = colors.danger,
    )
    if (preflight != null) {
        Text(
            "独立工作区 ${preflight.ownedWorkspaces} 个（任务 ${preflight.counts.tasks} 条）将被连数据一起删除；" +
                "${preflight.sharedWorkspaces} 个共享工作区只移除你，内容保留并显示为「匿名」。",
            style = Tokens.Type.meta,
            color = colors.text2,
        )
    }
    Text(
        "请输入用户名 $username 以确认：",
        style = Tokens.Type.meta,
        color = colors.text2,
    )
    OutlinedTextField(
        value = typedName,
        onValueChange = onTypedChange,
        singleLine = true,
        label = { Text("用户名") },
    )
}
