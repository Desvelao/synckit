package dev.synckit.android.ui

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space

private sealed interface SpaceDialog {
    data object Create : SpaceDialog
    data object Join : SpaceDialog
    data class Rename(val space: Space) : SpaceDialog
    data class Leave(val space: Space) : SpaceDialog
    data class Delete(val space: Space) : SpaceDialog
    data class AddMember(val space: Space) : SpaceDialog
}

/**
 * Shared spaces: create, rename and delete (owner), members (add with a role, remove), one-time invite codes
 * (shown and shared), join with a code, leave. What lives in a space is up to the app (move records there
 * with its own action).
 */
@Composable
fun SpacesScreen(
    account: SyncAccount,
    onBack: () -> Unit,
    vm: SpacesViewModel = viewModel(key = "synckit-spaces") { SpacesViewModel(account) },
) {
    val spaces by vm.spaces.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val members by vm.members.collectAsStateWithLifecycle()
    val invite by vm.invite.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf<SpaceDialog?>(null) }
    val context = LocalContext.current

    Scaffold(topBar = { BackTopBar(stringResource(R.string.synckit_spaces), onBack) }) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val list = spaces
            if (list != null && list.isEmpty()) Text(stringResource(R.string.synckit_spaces_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            list.orEmpty().forEach { s ->
                Card(Modifier.fillMaxWidth().testTag("space-${s.id}")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(s.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.synckit_space_owner_role, s.owner, roleLabel(s.role)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row {
                            TextButton(enabled = !busy, onClick = { vm.openMembers(s) }) { Text(stringResource(R.string.synckit_space_members)) }
                            if (s.role == Role.OWNER) {
                                TextButton(enabled = !busy, onClick = { vm.createInvite(s, Role.EDITOR) }) { Text(stringResource(R.string.synckit_space_invite)) }
                                TextButton(enabled = !busy, onClick = { dialog = SpaceDialog.Rename(s) }) { Text(stringResource(R.string.synckit_space_rename)) }
                            }
                        }
                        Row {
                            if (s.role == Role.OWNER) {
                                TextButton(enabled = !busy, onClick = { dialog = SpaceDialog.Delete(s) }) {
                                    Text(stringResource(R.string.synckit_space_delete), color = MaterialTheme.colorScheme.error)
                                }
                            } else {
                                TextButton(enabled = !busy, onClick = { dialog = SpaceDialog.Leave(s) }) {
                                    Text(stringResource(R.string.synckit_space_leave), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
            Row {
                TextButton(enabled = !busy, onClick = { dialog = SpaceDialog.Create }) { Text(stringResource(R.string.synckit_space_new)) }
                TextButton(enabled = !busy, onClick = { dialog = SpaceDialog.Join }) { Text(stringResource(R.string.synckit_space_join)) }
            }
        }
    }

    val close = { dialog = null }
    when (val d = dialog) {
        null -> Unit
        SpaceDialog.Create -> TextFieldDialog(stringResource(R.string.synckit_space_new), stringResource(R.string.synckit_space_name), busy, onDismiss = close) { vm.create(it); close() }
        SpaceDialog.Join -> TextFieldDialog(stringResource(R.string.synckit_space_join), stringResource(R.string.synckit_space_invite_code), busy, onDismiss = close) { vm.join(it); close() }
        is SpaceDialog.Rename -> TextFieldDialog(stringResource(R.string.synckit_space_rename), stringResource(R.string.synckit_space_name), busy, initial = d.space.name, onDismiss = close) { vm.rename(d.space, it); close() }
        is SpaceDialog.Delete -> ConfirmDialog(
            stringResource(R.string.synckit_space_delete_title, d.space.name), stringResource(R.string.synckit_space_delete_text),
            stringResource(R.string.synckit_space_delete), onDismiss = close,
        ) { vm.delete(d.space); close() }
        is SpaceDialog.Leave -> ConfirmDialog(
            stringResource(R.string.synckit_space_leave_title, d.space.name), stringResource(R.string.synckit_space_leave_text),
            stringResource(R.string.synckit_space_leave), onDismiss = close,
        ) { vm.leave(d.space); close() }
        is SpaceDialog.AddMember -> AddMemberDialog(busy, onDismiss = close) { name, role -> vm.addMember(d.space, name, role); close() }
    }

    members?.let { (space, list) ->
        AlertDialog(
            onDismissRequest = vm::closeMembers,
            title = { Text(stringResource(R.string.synckit_space_members_of, space.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    list.forEach { m ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${m.username} · ${roleLabel(m.role)}", Modifier.weight(1f))
                            if (space.role == Role.OWNER && m.role != Role.OWNER) {
                                TextButton(enabled = !busy, onClick = { vm.removeMember(space, m) }) { Text(stringResource(R.string.synckit_space_remove)) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = vm::closeMembers) { Text(stringResource(R.string.synckit_ok)) } },
            dismissButton = {
                if (space.role == Role.OWNER) {
                    TextButton(onClick = { vm.closeMembers(); dialog = SpaceDialog.AddMember(space) }) { Text(stringResource(R.string.synckit_space_add_member)) }
                }
            },
        )
    }

    invite?.let { (space, inv) ->
        val code = inv.code.chunked(4).joinToString("-")
        val shareText = stringResource(R.string.synckit_space_invite_share, space.name, code)
        AlertDialog(
            onDismissRequest = vm::closeInvite,
            title = { Text(stringResource(R.string.synckit_space_invite_code)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(code, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("invite-code"))
                    Text(stringResource(R.string.synckit_space_invite_text, formatDateTime(inv.expiresAt)))
                }
            },
            confirmButton = { TextButton(onClick = vm::closeInvite) { Text(stringResource(R.string.synckit_ok)) } },
            dismissButton = {
                TextButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText)
                    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }) { Text(stringResource(R.string.synckit_share)) }
            },
        )
    }

    ErrorDialog(error) { vm.error.value = null }
}

@Composable
private fun AddMemberDialog(busy: Boolean, onDismiss: () -> Unit, onAdd: (String, Role) -> Unit) {
    var name by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(Role.EDITOR) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.synckit_space_add_member)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.synckit_username)) }, modifier = Modifier.testTag("dialog-field"))
                for ((r, hint) in listOf(Role.EDITOR to R.string.synckit_role_editor_hint, Role.VIEWER to R.string.synckit_role_viewer_hint)) {
                    Row(Modifier.fillMaxWidth().clickable { role = r }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = role == r, onClick = { role = r })
                        Column {
                            Text(roleLabel(r))
                            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy && name.isNotBlank(), onClick = { onAdd(name, role) }) { Text(stringResource(R.string.synckit_ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.synckit_cancel)) } },
    )
}
