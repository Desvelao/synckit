package dev.synckit.android.ui

import android.os.Build
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The sync part of an app's settings screen. Signed out: "Set up sync" (server address, optional custom
 * CA, sign in or register with an invite code). Signed in: account, sync status with "Sync now", quota and
 * update warnings, storage, links to the other screens, the Wi-Fi-only switch for files, sign out.
 *
 * Pass null for [onOpenFeeds] when the app does not use feeds.
 */
@Composable
fun SyncSettingsSection(
    account: SyncAccount,
    onOpenSpaces: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenFeeds: (() -> Unit)? = null,
    deviceName: String = Build.MODEL ?: "Android",
    vm: SyncSettingsViewModel = viewModel(key = "synckit-settings") { SyncSettingsViewModel(account) },
) {
    val status by vm.account.status.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val usage by vm.usage.collectAsStateWithLifecycle()
    val unmeteredOnly by vm.unmeteredOnly.collectAsStateWithLifecycle()
    val signInError by vm.signInError.collectAsStateWithLifecycle()
    var signingIn by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(status.signedIn, status.lastSyncAt) { if (status.signedIn) vm.loadUsage() }

    Column(Modifier.testTag("synckit-settings")) {
        Text(stringResource(R.string.synckit_sync), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp))
        if (!status.signedIn) {
            Row(stringResource(R.string.synckit_setup), status.lastError ?: stringResource(R.string.synckit_setup_hint)) { signingIn = true }
        } else {
            val host = vm.account.serverUrl?.removePrefix("https://")?.removePrefix("http://").orEmpty()
            Row(stringResource(R.string.synckit_account), listOfNotNull(vm.account.username, host).joinToString(" · "))
            val state = when {
                busy || status.running -> stringResource(R.string.synckit_syncing)
                status.updateRequired -> stringResource(R.string.synckit_update_required)
                status.lastError != null -> stringResource(R.string.synckit_sync_failed, status.lastError!!)
                status.lastSyncAt != null -> stringResource(R.string.synckit_last_sync, formatDateTime(status.lastSyncAt!!))
                else -> stringResource(R.string.synckit_never_synced)
            }
            val report = status.lastReport?.takeIf { !busy && status.lastError == null }
            val lines = listOfNotNull(
                state,
                report?.let { stringResource(R.string.synckit_sync_result, it.pushed, it.pulled) },
                report?.rejected?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.synckit_rejected, it, it) },
                if (status.quotaExceeded) stringResource(R.string.synckit_quota_full) else null,
            )
            Row(stringResource(R.string.synckit_sync_now), lines.joinToString("\n"), warn = status.quotaExceeded || status.updateRequired) {
                if (!busy) vm.syncNow()
            }
            usage?.let { u ->
                fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
                Row(
                    stringResource(R.string.synckit_storage),
                    stringResource(R.string.synckit_storage_used, size(u.usedBytes), size(u.quotaBytes)) + "\n" +
                        stringResource(R.string.synckit_storage_detail, size(u.recordBytes), size(u.fileBytes)),
                ) { vm.loadUsage() }
            }
            Row(stringResource(R.string.synckit_spaces), stringResource(R.string.synckit_spaces_hint), onClick = onOpenSpaces)
            if (onOpenFeeds != null) Row(stringResource(R.string.synckit_feeds), stringResource(R.string.synckit_feeds_hint), onClick = onOpenFeeds)
            Row(stringResource(R.string.synckit_devices), stringResource(R.string.synckit_devices_hint), onClick = onOpenDevices)
            ListItem(
                headlineContent = { Text(stringResource(R.string.synckit_unmetered)) },
                supportingContent = { Text(stringResource(R.string.synckit_unmetered_hint)) },
                trailingContent = { Switch(checked = unmeteredOnly, onCheckedChange = vm::setUnmeteredOnly) },
            )
            Row(stringResource(R.string.synckit_sign_out), null) { confirmSignOut = true }
        }
    }

    if (signingIn) {
        SignInDialog(
            server0 = vm.account.serverUrl.orEmpty(), user0 = vm.account.username.orEmpty(), busy = busy,
            error = signInError?.let { syncErrorMessage(it) },
            onDismiss = { signingIn = false; vm.signInError.value = null },
        ) { server, ca, user, password, register, invite ->
            vm.signIn(server, ca, user, password, deviceName, register, invite) { signingIn = false }
        }
    }
    if (confirmSignOut) {
        ConfirmDialog(
            stringResource(R.string.synckit_sign_out_title), stringResource(R.string.synckit_sign_out_text), stringResource(R.string.synckit_sign_out),
            onDismiss = { confirmSignOut = false },
        ) { confirmSignOut = false; vm.signOut() }
    }
    ErrorDialog(error) { vm.error.value = null }
}

@Composable
private fun Row(title: String, detail: String?, warn: Boolean = false, onClick: (() -> Unit)? = null) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = detail?.let {
            { Text(it, color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
        },
        modifier = if (onClick != null) Modifier.fillMaxWidth().clickable(onClick = onClick) else Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SignInDialog(
    server0: String, user0: String, busy: Boolean, error: String?, onDismiss: () -> Unit,
    onSubmit: (server: String, ca: String?, user: String, password: String, register: Boolean, invite: String?) -> Unit,
) {
    var server by remember { mutableStateOf(server0) }
    var user by remember { mutableStateOf(user0) }
    var password by remember { mutableStateOf("") }
    var invite by remember { mutableStateOf("") }
    var ca by remember { mutableStateOf("") }
    var showCa by remember { mutableStateOf(false) }
    val ready = !busy && server.isNotBlank() && user.isNotBlank() && password.isNotEmpty()
    fun submit(register: Boolean) = onSubmit(server.trim(), ca.takeIf { it.isNotBlank() }, user, password, register, invite.takeIf { it.isNotBlank() })
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.synckit_setup)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // First, so it is seen without scrolling.
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    server, { server = it }, singleLine = true, label = { Text(stringResource(R.string.synckit_server_address)) },
                    placeholder = { Text(stringResource(R.string.synckit_server_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.testTag("server"),
                )
                OutlinedTextField(user, { user = it }, singleLine = true, label = { Text(stringResource(R.string.synckit_username)) }, modifier = Modifier.testTag("username"))
                OutlinedTextField(
                    password, { password = it }, singleLine = true, label = { Text(stringResource(R.string.synckit_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.testTag("password"),
                )
                OutlinedTextField(invite, { invite = it }, singleLine = true, label = { Text(stringResource(R.string.synckit_invite_optional)) })
                if (showCa) {
                    OutlinedTextField(ca, { ca = it }, minLines = 3, label = { Text(stringResource(R.string.synckit_custom_ca)) })
                } else {
                    TextButton(onClick = { showCa = true }) { Text(stringResource(R.string.synckit_custom_ca)) }
                }
            }
        },
        confirmButton = { TextButton(enabled = ready, onClick = { submit(register = false) }) { Text(stringResource(R.string.synckit_sign_in)) } },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                TextButton(enabled = ready, onClick = { submit(register = true) }) { Text(stringResource(R.string.synckit_register)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.synckit_cancel)) }
            }
        },
    )
}
