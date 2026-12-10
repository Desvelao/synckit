package dev.synckit.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.synckit.protocol.model.FeedVisibility

/**
 * Feeds: publish a shared space you own read-only (to its members or to everyone on the server), and
 * follow other users' feeds. Apps with their own feed rules (what goes into a feed) keep their own screen.
 */
@Composable
fun FeedsScreen(
    account: SyncAccount,
    onBack: () -> Unit,
    vm: FeedsViewModel = viewModel(key = "synckit-feeds") { FeedsViewModel(account) },
) {
    val mine by vm.mine.collectAsStateWithLifecycle()
    val available by vm.available.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()

    Scaffold(topBar = { BackTopBar(stringResource(R.string.synckit_feeds), onBack) }) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.synckit_feeds_mine), style = MaterialTheme.typography.titleMedium)
            val own = mine
            if (own != null && own.isEmpty()) Text(stringResource(R.string.synckit_feeds_mine_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            own.orEmpty().forEach { s ->
                Column(Modifier.testTag("publish-${s.id}")) {
                    Text(s.name, style = MaterialTheme.typography.titleSmall)
                    for ((v, label) in listOf(
                        FeedVisibility.NONE to R.string.synckit_feed_off,
                        FeedVisibility.MEMBERS to R.string.synckit_feed_members,
                        FeedVisibility.PUBLIC to R.string.synckit_feed_public,
                    )) {
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !busy && v != s.feedVisibility) { vm.publish(s, v) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = v == s.feedVisibility, onClick = null)
                            Text(stringResource(label), Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
            HorizontalDivider()
            Text(stringResource(R.string.synckit_feeds_follow), style = MaterialTheme.typography.titleMedium)
            val feeds = available
            if (feeds != null && feeds.isEmpty()) Text(stringResource(R.string.synckit_feeds_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            feeds.orEmpty().forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name)
                        Text(f.owner, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = f.subscribed, enabled = !busy, onCheckedChange = { vm.follow(f, it) },
                        modifier = Modifier.testTag("follow-${f.spaceId}"),
                    )
                }
            }
        }
    }
    ErrorDialog(error) { vm.error.value = null }
}
