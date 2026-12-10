package dev.synckit.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.synckit.protocol.model.Device

/** The account's devices (phones, browsers) with when they were last seen; sign out the others (a lost phone). */
@Composable
fun DevicesScreen(
    account: SyncAccount,
    onBack: () -> Unit,
    vm: DevicesViewModel = viewModel(key = "synckit-devices") { DevicesViewModel(account) },
) {
    val devices by vm.devices.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    var revoking by remember { mutableStateOf<Device?>(null) }

    Scaffold(topBar = { BackTopBar(stringResource(R.string.synckit_devices), onBack) }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            devices.orEmpty().forEach { d ->
                ListItem(
                    headlineContent = { Text(d.name) },
                    supportingContent = {
                        Text(if (d.current) stringResource(R.string.synckit_device_this) else stringResource(R.string.synckit_device_seen, formatDateTime(d.lastSeen)))
                    },
                    trailingContent = {
                        if (!d.current) TextButton(enabled = !busy, onClick = { revoking = d }) { Text(stringResource(R.string.synckit_device_revoke)) }
                    },
                )
            }
        }
    }
    revoking?.let { d ->
        ConfirmDialog(
            stringResource(R.string.synckit_device_revoke_title, d.name), stringResource(R.string.synckit_device_revoke_text),
            stringResource(R.string.synckit_device_revoke), onDismiss = { revoking = null },
        ) { revoking = null; vm.revoke(d) }
    }
    ErrorDialog(error) { vm.error.value = null }
}
