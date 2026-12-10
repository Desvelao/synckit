package dev.synckit.gateway

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NoopSyncGatewayTest {
    @Test
    fun `noop gateway does nothing`() = runTest {
        NoopSyncGateway.notifyChanged("product", "1")
        assertEquals(SyncOutcome.Disabled, NoopSyncGateway.syncNow())
        assertFalse(NoopSyncGateway.isAvailable)
    }
}
