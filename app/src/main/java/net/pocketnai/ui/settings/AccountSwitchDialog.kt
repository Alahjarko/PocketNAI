package net.pocketnai.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import net.pocketnai.R
import net.pocketnai.data.security.CredentialStore
import net.pocketnai.data.security.CredentialType
import net.pocketnai.domain.account.SavedAccount
import net.pocketnai.ui.common.messageRes
import net.pocketnai.ui.connect.AccountDisconnectConfirmation
import net.pocketnai.ui.connect.AccountEmailField
import net.pocketnai.ui.connect.AccountPasswordField
import net.pocketnai.ui.connect.NovelAiDisconnectTarget
import net.pocketnai.ui.connect.PersistentTokenField

/** 添加账号的两种来源，与连接页的 [net.pocketnai.ui.connect.AuthMode] 同义。 */
private enum class AddAccountMode {
    TOKEN,
    LOGIN,
}

@Composable
fun AccountSwitchDialog(
    credentialStore: CredentialStore,
    addAccountUi: SettingsViewModel.AddAccountUi,
    onAddWithToken: (name: String, token: String) -> Unit,
    onAddWithLogin: (name: String, email: String, password: String) -> Unit,
    onDismissAddError: () -> Unit,
    onAccountSwitched: () -> Unit,
    onDismiss: () -> Unit,
) {
    var accounts by remember { mutableStateOf(credentialStore.listAccounts()) }
    var addDialogOpen by remember { mutableStateOf(false) }
    var renamingAccount by remember { mutableStateOf<SavedAccount?>(null) }
    var removalTarget by remember { mutableStateOf<Pair<SavedAccount, NovelAiDisconnectTarget>?>(null) }

    // 添加成功（VM 给出新账号 id）→ 刷新列表、关弹窗、走统一的切换后刷新。
    LaunchedEffect(addAccountUi.lastAddedId) {
        if (addAccountUi.lastAddedId != null) {
            accounts = credentialStore.listAccounts()
            addDialogOpen = false
            onAccountSwitched()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("账号管理与切换") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (accounts.isEmpty()) {
                    Text(
                        text = "暂无已保存账号，请添加第一个 NovelAI 账号。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    accounts.forEach { account ->
                        AccountItemCard(
                            account = account,
                            onSwitch = {
                                if (credentialStore.switchAccount(account.id)) {
                                    accounts = credentialStore.listAccounts()
                                    onAccountSwitched()
                                }
                            },
                            onRename = { renamingAccount = account },
                            onDelete = {
                                val snapshot = NovelAiDisconnectTarget.capture(credentialStore)
                                if (account in snapshot.accounts) removalTarget = account to snapshot
                                else accounts = credentialStore.listAccounts()
                            },
                        )
                    }
                }

                OutlinedButton(
                    onClick = { addDialogOpen = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("添加新账号", modifier = Modifier.padding(start = 4.dp))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_confirm))
            }
        },
    )

    removalTarget?.let { (account, snapshot) ->
        AccountDisconnectConfirmation(
            title = "移除 NovelAI 账号？",
            message = "将从本机移除“${account.name}”（指纹 ${account.tokenFingerprint}）及其凭据。再次使用需重新添加令牌或登录。" +
                (if (account.isActive) {
                    if (snapshot.accounts.size > 1) "\n\n这是当前账号，移除后将尝试切换到其他已保存账号。"
                    else "\n\n这是当前唯一账号，移除后将断开 NovelAI 连接。"
                } else "\n\n当前连接与其他已保存账号不受影响。") +
                "\n\n本机历史图片、收藏、生成草稿与已导出的图片会保留；不会注销服务端账号或撤销服务端令牌。",
            confirmLabel = "确认移除",
            onConfirm = {
                if (snapshot.isCurrent(credentialStore) && credentialStore.deleteAccount(account.id)) {
                    accounts = credentialStore.listAccounts()
                    onAccountSwitched()
                    true
                } else false
            },
            onDismiss = {
                removalTarget = null
                accounts = credentialStore.listAccounts()
            },
        )
    }

    // 添加新账号弹窗
    if (addDialogOpen) {
        AddAccountDialog(
            submitting = addAccountUi.submitting,
            error = addAccountUi.error,
            onDismissError = onDismissAddError,
            onSaveToken = onAddWithToken,
            onSaveLogin = onAddWithLogin,
            onDismiss = { addDialogOpen = false },
        )
    }

    // 重命名账号弹窗
    renamingAccount?.let { target ->
        RenameAccountDialog(
            initialName = target.name,
            onConfirm = { newName ->
                credentialStore.renameAccount(target.id, newName)
                accounts = credentialStore.listAccounts()
                renamingAccount = null
            },
            onDismiss = { renamingAccount = null },
        )
    }
}

@Composable
private fun AccountItemCard(
    account: SavedAccount,
    onSwitch: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (account.isActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Default.Person,
                        contentDescription = null,
                        tint = if (account.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = account.name,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(onClick = onRename, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Default.Edit, contentDescription = "重命名", modifier = Modifier.size(14.dp))
                    }
                }

                if (account.isActive) {
                    SuggestionChip(
                        onClick = {},
                        label = { Text("当前激活") },
                        icon = { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(14.dp)) },
                        colors = SuggestionChipDefaults.suggestionChipColors(
                            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        ),
                    )
                } else {
                    OutlinedButton(
                        onClick = onSwitch,
                        modifier = Modifier.padding(start = 4.dp),
                    ) {
                        Text("切换")
                    }
                }

                IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "移除账号",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Text(
                text = "凭据指纹: ${account.tokenFingerprint} · ${if (account.type == CredentialType.PERSISTENT_API_TOKEN) "Persistent Token" else "Session"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 添加账号：粘贴 PST 或邮箱密码登录，两种来源都**先验证再落盘**（[net.pocketnai.data.account.AccountAdder]）。
 *
 * 密码只活在这个弹窗的状态里：提交后弹窗关闭、组合离开组合树，状态即丢弃；
 * 切换模式时也会立刻清掉，与连接页的约定一致。
 */
@Composable
private fun AddAccountDialog(
    submitting: Boolean,
    error: net.pocketnai.core.AppError?,
    onDismissError: () -> Unit,
    onSaveToken: (name: String, token: String) -> Unit,
    onSaveLogin: (name: String, email: String, password: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(AddAccountMode.TOKEN) }
    var name by rememberSaveable { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    val canSubmitToken = !submitting && token.isNotBlank()
    val canSubmitLogin = !submitting && email.isNotBlank() && password.isNotEmpty()
    val submitToken = { if (canSubmitToken) onSaveToken(name, token) }
    val submitLogin = { if (canSubmitLogin) onSaveLogin(name, email, password) }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text("添加 NovelAI 账号") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mode == AddAccountMode.TOKEN,
                        onClick = {
                            mode = AddAccountMode.TOKEN
                            password = ""
                            passwordVisible = false
                            onDismissError()
                        },
                        label = { Text("Persistent Token") },
                    )
                    FilterChip(
                        selected = mode == AddAccountMode.LOGIN,
                        onClick = {
                            mode = AddAccountMode.LOGIN
                            tokenVisible = false
                            password = ""
                            passwordVisible = false
                            onDismissError()
                        },
                        label = { Text("账号登录") },
                    )
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("账号别名 (例如: 主号 Opus / 小号)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (mode == AddAccountMode.TOKEN) {
                    PersistentTokenField(
                        value = token,
                        onValueChange = { token = it.trim() },
                        label = "Persistent API Token",
                        visible = tokenVisible,
                        onToggleVisibility = { tokenVisible = !tokenVisible },
                        canSubmit = canSubmitToken,
                        onSubmit = submitToken,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    AccountEmailField(
                        value = email,
                        onValueChange = { email = it.trim() },
                        label = "邮箱",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AccountPasswordField(
                        value = password,
                        onValueChange = { password = it },
                        label = "密码",
                        visible = passwordVisible,
                        onToggleVisibility = { passwordVisible = !passwordVisible },
                        canSubmit = canSubmitLogin,
                        onSubmit = submitLogin,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                error?.let { err ->
                    Text(
                        text = stringResource(err.code.messageRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Text(
                    text = "添加前会先用该凭据请求一次 /user/data 验证；验证失败不会保存。" +
                        "凭据由本机 Keystore 独立加密，绝不进入日志或普通存储。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    when (mode) {
                        AddAccountMode.TOKEN -> onSaveToken(name, token)
                        AddAccountMode.LOGIN -> onSaveLogin(name, email, password)
                    }
                },
                enabled = if (mode == AddAccountMode.TOKEN) canSubmitToken else canSubmitLogin,
            ) {
                Text(if (submitting) "验证中…" else "保存并切换")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitting) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun RenameAccountDialog(
    initialName: String,
    onConfirm: (newName: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initialName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名账号") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("账号名称") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) onConfirm(name) }),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
            ) {
                Text(stringResource(R.string.action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
