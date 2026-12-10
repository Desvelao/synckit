package dev.synckit.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.synckit.android.SyncHttpException
import dev.synckit.protocol.model.Role
import java.text.DateFormat
import java.util.Date

/** A message for [error]: the server's own text when it sent one, otherwise a translated generic one. */
@Composable
fun syncErrorMessage(error: Throwable): String = when {
    error is SyncHttpException && error.clientTooOld -> stringResource(R.string.synckit_err_update)
    error is SyncHttpException && error.signedOut && error.error == null -> stringResource(R.string.synckit_err_signed_out)
    error is SyncHttpException -> error.error?.message ?: stringResource(R.string.synckit_err_server)
    error is java.io.IOException -> stringResource(R.string.synckit_err_unreachable)
    error is IllegalArgumentException -> error.message ?: stringResource(R.string.synckit_err_other)
    else -> stringResource(R.string.synckit_err_other)
}

@Composable
internal fun roleLabel(role: Role?) = stringResource(
    when (role) {
        Role.OWNER -> R.string.synckit_role_owner
        Role.VIEWER -> R.string.synckit_role_viewer
        else -> R.string.synckit_role_editor
    },
)

internal fun formatDateTime(ms: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.synckit_back))
            }
        },
    )
}

@Composable
internal fun TextFieldDialog(title: String, label: String, busy: Boolean, initial: String = "", onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, singleLine = true, label = { Text(label) }, modifier = Modifier.testTag("dialog-field")) },
        confirmButton = { TextButton(enabled = !busy && text.isNotBlank(), onClick = { onSubmit(text) }) { Text(stringResource(R.string.synckit_ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.synckit_cancel)) } },
    )
}

@Composable
internal fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.testTag("confirm")) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.synckit_cancel)) } },
    )
}

/** Shows [error] (if any) in a dialog; [onDismiss] clears it. */
@Composable
internal fun ErrorDialog(error: Throwable?, onDismiss: () -> Unit) {
    if (error == null) return
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(syncErrorMessage(error)) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.synckit_ok)) } },
    )
}
